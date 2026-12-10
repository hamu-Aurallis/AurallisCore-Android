#include "nonuniform_fir.hpp"
#include "cuda_fir.hpp"
#include "fft_fir.hpp"

#include <algorithm>
#include <cstddef>
#include <utility>
#include <bit>
#include <mutex>
#include <stdexcept>
#include <tuple>

namespace dsd {
namespace {
using Complex=FftPlan::Complex;

struct PreparedTier {
    PreparedTier(std::span<const double> kernel,size_t block,size_t delay,unsigned stride)
        : block(block),delay(delay),count((kernel.size()+block-1)/block),
          input_length(2*block/stride),input_plan(input_length),plan(2*block),filters(2*block*count) {
        std::vector<Complex> scratch(2*block);
        for (size_t partition=0;partition<count;++partition) {
            std::fill(scratch.begin(),scratch.end(),Complex{});
            const auto section=kernel.subspan(partition*block,std::min(block,kernel.size()-partition*block));
            std::copy(section.begin(),section.end(),scratch.begin());
            plan.apply(scratch);
            std::copy(scratch.begin(),scratch.end(),filters.begin()+partition*2*block);
        }
    }
    size_t block,delay,count;
    size_t input_length;
    FftPlan input_plan,plan;
    std::vector<Complex> filters;
};

struct PreparedTiers {
    PreparedTiers(std::span<const double> kernel,unsigned head,unsigned stride) {
        size_t block=head,offset=0;
        while (offset<kernel.size()) {
            // Align to the next tier so contributions arrive before playback.
            const auto next=block*4;
            const auto alignment=next-(offset%next);
            const auto count=std::min(kernel.size()-offset,block>=65536?kernel.size()-offset:alignment);
            tiers.emplace_back(kernel.subspan(offset,count),block,offset,stride);
            horizon=std::max(horizon,offset+block);
            offset+=count;
            block=next;
        }
    }
    std::vector<PreparedTier> tiers;
    size_t horizon=0;
};

std::shared_ptr<const PreparedTiers> long_coefficients(unsigned taps,unsigned stride,double beta,
                                                      Band band,unsigned head,bool& cache_hit) {
    using Key=std::tuple<unsigned,unsigned,double,Band,unsigned,unsigned>;
    struct Entry { Key key{}; std::shared_ptr<const PreparedTiers> data; };
    static std::array<Entry,2> cache;
    static std::mutex lock;
    const Key key{taps,stride,beta,band,taps/2,head};
    const std::lock_guard guard(lock);
    if (cache[1].data && cache[1].key==key) std::swap(cache[0],cache[1]);
    cache_hit=cache[0].data && cache[0].key==key;
    if (!cache_hit) {
        const auto kernel=long_kernel(taps,stride,beta,band);
        auto data=std::make_shared<PreparedTiers>(kernel,head,stride);
        cache[1]=std::move(cache[0]);
        cache[0]={key,std::move(data)};
    }
    return cache[0].data;
}

class Tier {
public:
    explicit Tier(const PreparedTier& prepared,const std::filesystem::path& module,const wchar_t* selector)
        :prepared_(prepared),
         history_(std::make_unique_for_overwrite<Frame[]>(prepared.input_length*prepared.count)),
         input_(prepared.input_length),scratch_(2*prepared.block),overlap_(prepared.block) {
        if (prepared.block==65536 && !module.empty())
            gpu_=std::make_unique<CudaFdl>(module,prepared.filters,static_cast<unsigned>(2*prepared.block),
                                           static_cast<unsigned>(prepared.input_length),selector);
    }
    bool gpu_active() const { return gpu_ && gpu_->active(); }
    std::string gpu_backend() const { return gpu_active()?gpu_->backend_name():std::string{}; }
    uint64_t gpu_blocks() const { return gpu_blocks_; }
    void use_cpu() { gpu_.reset(); }

    void place(uint64_t time,unsigned stride,Frame input,std::span<Frame> ring) {
        const auto& [block,delay,count,input_length,input_plan,plan,filters]=prepared_;
        const size_t position=time&(block-1);
        input_[position/stride]={input.l,input.r};
        if (position+stride<block) return;

        // Zero insertion repeats the short spectrum exactly. Store each FFT bin
        // once in the delay line and reuse it for each copy on the output grid.
        input_plan.apply(input_);
        const size_t length=2*block;
        auto* newest=history_.get()+cursor_*input_length;
        for (size_t i=0;i<input_length;++i) newest[i]={input_[i].real(),input_[i].imag()};
        active_=std::min(active_+1,count);
        if (gpu_active() && gpu_->run(input_,static_cast<unsigned>(cursor_),static_cast<unsigned>(active_),scratch_)) {
            ++gpu_blocks_;
        } else {
            // Keep the host history current even with GPU enabled, so a
            // transfer or launch failure cannot drop a partition.
            use_cpu();
            std::fill(scratch_.begin(),scratch_.end(),Complex{});
            auto* sum=reinterpret_cast<double*>(scratch_.data());
            for (size_t p=0, index=cursor_;p<active_;++p,index=index==0?count-1:index-1) {
                const auto* h=filters.data()+p*length;
                const auto* x=history_.get()+index*input_length;
                const auto* coefficients=reinterpret_cast<const double*>(h);
                for (size_t start=0;start<length;start+=input_length) {
                    accumulate_complex(sum+2*start,coefficients+2*start,&x[0].l,input_length);
                }
            }
        }
        std::fill(input_.begin()+input_length/2,input_.end(),Complex{});
        plan.apply(scratch_,true);
        const uint64_t start=time+stride-block+delay;
        const auto mask=ring.size()-1;
        for (size_t i=0;i<block;++i) {
            const auto y=scratch_[i]+overlap_[i];
            auto& slot=ring[(start+i)&mask];
            slot.l+=y.real();
            slot.r+=y.imag();
        }
        std::copy(scratch_.begin()+block,scratch_.end(),overlap_.begin());
        cursor_=(cursor_+1)%count;
    }

private:
    const PreparedTier& prepared_;
    size_t cursor_=0,active_=0;
    std::unique_ptr<Frame[]> history_;
    std::vector<Complex> input_,scratch_,overlap_;
    std::unique_ptr<CudaFdl> gpu_;
    uint64_t gpu_blocks_=0;
};
}

struct NonuniformFir::Impl {
    Impl(unsigned taps,unsigned stride,unsigned anchor,unsigned head)
        :stride(stride),anchor(anchor),head(head) {
        if (!taps || !std::has_single_bit(head) || !std::has_single_bit(stride) || stride>head)
            throw std::invalid_argument("Invalid partitioned FIR geometry");
    }
    void use(std::shared_ptr<const PreparedTiers> coefficients,const std::filesystem::path& module={},
             const wchar_t* selector=nullptr) {
        prepared=std::move(coefficients);
        tiers.reserve(prepared->tiers.size());
        for (const auto& tier:prepared->tiers) tiers.emplace_back(tier,module,selector);
        ring.resize(std::bit_ceil(prepared->horizon+head));
    }
    unsigned stride,anchor,head;
    uint64_t cursor=0;
    bool cache_hit=false;
    std::shared_ptr<const PreparedTiers> prepared;
    std::vector<Tier> tiers;
    std::vector<Frame> ring,output;
};

NonuniformFir::NonuniformFir(std::span<const double> kernel,unsigned stride,unsigned anchor,unsigned head)
    :impl_(std::make_unique<Impl>(static_cast<unsigned>(kernel.size()),stride,anchor,head)) {
    impl_->use(std::make_shared<PreparedTiers>(kernel,head,stride));
}
NonuniformFir::NonuniformFir(unsigned taps,unsigned stride,double beta,Band band,unsigned head,
                            const std::filesystem::path& module,const wchar_t* selector)
    :impl_(std::make_unique<Impl>(taps,stride,taps/2,head)) {
    impl_->use(long_coefficients(taps,stride,beta,band,head,impl_->cache_hit),module,selector);
}
NonuniformFir::~NonuniformFir()=default;
bool NonuniformFir::cached_coefficients() const { return impl_->cache_hit; }
bool NonuniformFir::gpu_active() const {
    return std::any_of(impl_->tiers.begin(),impl_->tiers.end(),[](const auto& tier){return tier.gpu_active();});
}
std::string NonuniformFir::gpu_backend() const {
    for (const auto& tier:impl_->tiers) {
        auto name=tier.gpu_backend();
        if (!name.empty()) return name;
    }
    return {};
}
uint64_t NonuniformFir::gpu_blocks() const {
    uint64_t total=0;
    for (const auto& tier:impl_->tiers) total+=tier.gpu_blocks();
    return total;
}
void NonuniformFir::use_cpu() {
    for (auto& tier:impl_->tiers) tier.use_cpu();
}

const std::vector<Frame>& NonuniformFir::run(std::span<const Frame> input) {
    auto& f=*impl_;
    f.output.clear();
    for (const auto& frame:input) {
        for (auto& tier:f.tiers) tier.place(f.cursor,f.stride,frame,f.ring);
        f.cursor+=f.stride;
        if (f.cursor%f.head) continue;
        for (uint64_t t=f.cursor-f.head;t<f.cursor;++t) {
            auto& slot=f.ring[t&(f.ring.size()-1)];
            if (t>=f.anchor) f.output.push_back(slot);
            slot={};
        }
    }
    return f.output;
}
}

#include "fft_fir.hpp"
#include "cuda_fir.hpp"

#include <algorithm>
#include <cstddef>
#include <utility>
#include <bit>
#include <cmath>
#include <numbers>
#include <mutex>
#include <array>
#include <tuple>
#include <stdexcept>

namespace dsd {
constexpr double pi=std::numbers::pi;
double sinc(double x) { return std::abs(x)<1e-14?1:std::sin(pi*x)/(pi*x); }

double bessel_i0(double x) {
    const double y=x*x*.25;
    double sum=1, term=1;
    for (double k=1;;++k) {
        term*=y/(k*k);
        sum+=term;
        if (term<=sum*1e-17) return sum;
    }
}

FftPlan::FftPlan(size_t size):indices_(size),roots_(size?size-1:0) {
    if (!std::has_single_bit(size)) throw std::invalid_argument("FFT size must be a power of two");
    for (size_t i=1;i<size;++i)
        indices_[i]=(indices_[i>>1]>>1)|((i&1)?size>>1:0);
    for (size_t half=1;half<size;half*=2)
        for (size_t i=0;i<half;++i)
            roots_[half-1+i]=std::polar(1.,-pi*double(i)/half);
}

void FftPlan::apply(std::vector<Complex>& a,bool inverse) const {
    const size_t size=indices_.size();
    for (size_t i=0;i<size;++i) if (indices_[i]>i) std::swap(a[i],a[indices_[i]]);
    if (inverse) for (auto& x:a) x=std::conj(x);
    size_t span=1;
    if (std::countr_zero(size)%2) {
        // The residual radix-2 stage handles transforms with an odd log2 size.
        for (size_t i=0;i<size;i+=2) {
            const auto even=a[i],odd=a[i+1];
            a[i]=even+odd;
            a[i+1]=even-odd;
        }
        span=2;
    } else if (size>=4) {
        for (size_t i=0;i<size;i+=4) {
            const auto sum0=a[i]+a[i+1],diff0=a[i]-a[i+1];
            const auto sum1=a[i+2]+a[i+3],diff1=a[i+2]-a[i+3];
            const Complex rotated{diff1.imag(),-diff1.real()};
            a[i]=sum0+sum1;
            a[i+1]=diff0+rotated;
            a[i+2]=sum0-sum1;
            a[i+3]=diff0-rotated;
        }
        span=4;
    }
    for (;span<size;span*=4) {
        const auto* first=reinterpret_cast<const double*>(roots_.data()+span-1);
        const auto* second=reinterpret_cast<const double*>(roots_.data()+2*span-1);
        for (size_t i=0;i<size;i+=4*span) {
            auto* row0=reinterpret_cast<double*>(a.data()+i);
            auto* row1=row0+2*span;
            auto* row2=row1+2*span;
            auto* row3=row2+2*span;
            size_t j=0;
#if defined(__aarch64__)
            for (;j<2*span;j+=2) {
                const float64x2_t w=vld1q_f64(first+j);
                const float64x2_t a0=vld1q_f64(row0+j);
                const float64x2_t a1=multiply_complex_neon(w,vld1q_f64(row1+j));
                const float64x2_t a2=vld1q_f64(row2+j);
                const float64x2_t a3=multiply_complex_neon(w,vld1q_f64(row3+j));
                const float64x2_t sum0=vaddq_f64(a0,a1),diff0=vsubq_f64(a0,a1);
                const float64x2_t sum1=multiply_complex_neon(vld1q_f64(second+j),vaddq_f64(a2,a3));
                const float64x2_t diff1=multiply_complex_neon(vld1q_f64(second+j+2*span),vsubq_f64(a2,a3));
                vst1q_f64(row0+j,vaddq_f64(sum0,sum1));
                vst1q_f64(row1+j,vaddq_f64(diff0,diff1));
                vst1q_f64(row2+j,vsubq_f64(sum0,sum1));
                vst1q_f64(row3+j,vsubq_f64(diff0,diff1));
            }
#elif defined(__x86_64__) || defined(_M_X64)
#if defined(__AVX512F__)
            for (;j+8<=2*span;j+=8) {
                const auto w=_mm512_loadu_pd(first+j);
                const auto a0=_mm512_loadu_pd(row0+j);
                const auto a1=multiply_complex_quad(w,_mm512_loadu_pd(row1+j));
                const auto a2=_mm512_loadu_pd(row2+j);
                const auto a3=multiply_complex_quad(w,_mm512_loadu_pd(row3+j));
                const auto sum0=_mm512_add_pd(a0,a1),diff0=_mm512_sub_pd(a0,a1);
                const auto sum1=multiply_complex_quad(_mm512_loadu_pd(second+j),_mm512_add_pd(a2,a3));
                const auto diff1=multiply_complex_quad(_mm512_loadu_pd(second+j+2*span),_mm512_sub_pd(a2,a3));
                _mm512_storeu_pd(row0+j,_mm512_add_pd(sum0,sum1));
                _mm512_storeu_pd(row1+j,_mm512_add_pd(diff0,diff1));
                _mm512_storeu_pd(row2+j,_mm512_sub_pd(sum0,sum1));
                _mm512_storeu_pd(row3+j,_mm512_sub_pd(diff0,diff1));
            }
#endif
            for (;j<2*span;j+=4) {
                const auto w=_mm256_loadu_pd(first+j);
                const auto a0=_mm256_loadu_pd(row0+j);
                const auto a1=multiply_complex_pair(w,_mm256_loadu_pd(row1+j));
                const auto a2=_mm256_loadu_pd(row2+j);
                const auto a3=multiply_complex_pair(w,_mm256_loadu_pd(row3+j));
                const auto sum0=_mm256_add_pd(a0,a1),diff0=_mm256_sub_pd(a0,a1);
                const auto sum1=multiply_complex_pair(_mm256_loadu_pd(second+j),_mm256_add_pd(a2,a3));
                const auto diff1=multiply_complex_pair(_mm256_loadu_pd(second+j+2*span),_mm256_sub_pd(a2,a3));
                _mm256_storeu_pd(row0+j,_mm256_add_pd(sum0,sum1));
                _mm256_storeu_pd(row1+j,_mm256_add_pd(diff0,diff1));
                _mm256_storeu_pd(row2+j,_mm256_sub_pd(sum0,sum1));
                _mm256_storeu_pd(row3+j,_mm256_sub_pd(diff0,diff1));
            }
#else
            for (size_t k=0;k<span;++k) {
                const Complex w=roots_[span-1+k];
                const Complex a0=a[i+k];
                const Complex a1=w*a[i+span+k];
                const Complex a2=a[i+2*span+k];
                const Complex a3=w*a[i+3*span+k];
                const Complex sum0=a0+a1, diff0=a0-a1;
                const Complex sum1=roots_[2*span-1+k]*(a2+a3);
                const Complex diff1=roots_[3*span-1+k]*(a2-a3);
                a[i+k]=sum0+sum1;
                a[i+span+k]=diff0+diff1;
                a[i+2*span+k]=sum0-sum1;
                a[i+3*span+k]=diff0-diff1;
            }
#endif
        }
    }
    if (inverse) {
        const auto scale=1./size;
        for (auto& x:a) x={x.real()*scale,-x.imag()*scale};
    }
}

std::vector<double> long_kernel(unsigned taps,unsigned upsampling,double beta,Band band) {
    std::vector<double> h(taps);
    const size_t center=taps/2;
    const double rolloff=std::max(4.,beta*.60);
    const double cutoff=(band==Band::apodizing?.471:.5)/upsampling-rolloff/taps;
    const double normalization=bessel_i0(beta);
    long double dc=0;
    for (size_t k=0;k<=center;++k) {
        const double x=double(k)/center;
        const double w=bessel_i0(beta*std::sqrt(1-x*x))/normalization;
        const double v=2*cutoff*sinc(2*cutoff*k)*w;
        h[center+k]=h[center-k]=v;
        dc+=k==0?v:2*v;
    }
    const double scale=upsampling/double(dc);
    for (auto& v:h) v*=scale;
    return h;
}

struct PartitionedFir::Coefficients {
    FftPlan plan{length};
    std::vector<Complex> filters;

    Coefficients(unsigned taps,unsigned upsampling,double beta,Band band)
        :filters(((taps+block-1)/block)*length) {
        const auto h=long_kernel(taps,upsampling,beta,band);
        std::vector<Complex> kernel(length);
        for (size_t part=0;part<filters.size()/length;++part) {
            std::fill(kernel.begin(),kernel.end(),Complex{});
            const auto count=std::min(block,h.size()-part*block);
            for (size_t i=0;i<count;++i) kernel[i]=h[part*block+i];
            plan.apply(kernel);
            std::copy(kernel.begin(),kernel.end(),filters.begin()+part*length);
        }
    }
};

std::shared_ptr<const PartitionedFir::Coefficients> PartitionedFir::coefficients(
    unsigned rate,unsigned taps,double beta,Band band,unsigned upsampling,bool& hit) {
    using Key=std::tuple<unsigned,unsigned,double,Band>;
    struct Entry { Key key{}; std::shared_ptr<const Coefficients> data; };
    static std::array<Entry,2> cache;
    static std::mutex lock;
    const Key key{rate,taps,beta,band};
    std::lock_guard guard(lock);
    if (cache[1].data && cache[1].key==key) std::swap(cache[0],cache[1]);
    hit=cache[0].data && cache[0].key==key;
    if (!hit) {
        auto next=std::make_shared<Coefficients>(taps,upsampling,beta,band);
        cache[1]=std::move(cache[0]);
        cache[0]={key,std::move(next)};
    }
    return cache[0].data;
}

PartitionedFir::PartitionedFir(unsigned rate,unsigned taps,double beta,Band band,
                               const std::filesystem::path& fdl_module,const wchar_t* gpu_selector)
    :input_rate_(rate),upsampling_(std::min(16u,std::bit_floor(768000u/rate))),half_(taps/2),
     partitions_((taps+block-1)/block),discard_(half_),
     coefficients_(coefficients(rate,taps,beta,band,upsampling_,cached_)),
     history_(std::make_unique_for_overwrite<Frame[]>(partitions_*length)),scratch_(length),overlap_(block) {
    if (!fdl_module.empty() && partitions_>=4) {
        gpu_=std::make_unique<CudaFdl>(fdl_module,coefficients_->filters,
                                       static_cast<unsigned>(length),static_cast<unsigned>(length),
                                       gpu_selector);
    }
}

PartitionedFir::~PartitionedFir()=default;
bool PartitionedFir::gpu_active() const { return gpu_ && gpu_->active(); }
std::string PartitionedFir::gpu_backend() const { return gpu_active()?gpu_->backend_name():std::string{}; }
void PartitionedFir::use_cpu() { gpu_.reset(); }

const std::vector<Frame>& PartitionedFir::run(std::span<const Frame> input) {
    output_.clear();
    for (const auto& f:input) {
        scratch_[filled_]={f.l,f.r};
        filled_+=upsampling_;
        if (filled_==block) render_block();
    }
    return output_;
}

void PartitionedFir::render_block() {
    coefficients_->plan.apply(scratch_);
    auto* newest=history_.get()+cursor_*length;
    for (size_t i=0;i<length;++i) newest[i]={scratch_[i].real(),scratch_[i].imag()};
    active_=std::min(active_+1,partitions_);
    if (gpu_active() && gpu_->run(scratch_,static_cast<unsigned>(cursor_),static_cast<unsigned>(active_),scratch_)) {
        ++gpu_blocks_;
    } else {
        use_cpu();
        std::fill(scratch_.begin(),scratch_.end(),Complex{});
        for (size_t p=0, tap=cursor_;p<active_;++p,tap=tap==0?partitions_-1:tap-1) {
            const auto* h=coefficients_->filters.data()+p*length;
            const auto* x=history_.get()+tap*length;
            accumulate_complex(reinterpret_cast<double*>(scratch_.data()),reinterpret_cast<const double*>(h),&x[0].l,length);
        }
    }
    coefficients_->plan.apply(scratch_,true);
    const auto skip=std::min(discard_,block);
    output_.reserve(output_.size()+block-skip);
    for (size_t i=skip;i<block;++i) {
        const auto sample=scratch_[i]+overlap_[i];
        output_.push_back({sample.real(),sample.imag()});
    }
    std::copy(scratch_.begin()+block,scratch_.end(),overlap_.begin());
    std::fill(scratch_.begin(),scratch_.end(),Complex{});
    discard_-=skip;
    cursor_=(cursor_+1)%partitions_;
    filled_=0;
}
}

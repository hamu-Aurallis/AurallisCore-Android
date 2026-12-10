#include "dsp.hpp"
#include "cuda_fir.hpp"
#include "fft_fir.hpp"
#include "profiles.hpp"
#include "reference_fir.hpp"
#include "nonuniform_fir.hpp"
#include "safe_headroom.hpp"
#include "modulation.hpp"
#include "adaptive_transient_fir.hpp"
#include "pcm_quantizer.hpp"

#include <algorithm>
#include <bit>
#include <chrono>
#include <cmath>
#include <complex>
#include <cstddef>
#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) || defined(_M_X64)
#include <immintrin.h>
#endif
#include <numbers>
#include <numeric>
#include <stdexcept>
#include <utility>

namespace dsd {
namespace {
constexpr double pi = std::numbers::pi;

using Complex = std::complex<double>;
void fft(std::vector<Complex>& a, bool inverse) {
    const size_t n = a.size();
    for (size_t i=1, j=0; i<n; ++i) {
        size_t bit=n>>1;
        for (; j&bit; bit>>=1) j^=bit;
        j^=bit;
        if (i<j) std::swap(a[i],a[j]);
    }
    for (size_t width=2; width<=n; width*=2) {
        const auto step=std::polar(1.0, (inverse?2:-2)*pi/width);
        for (size_t i=0; i<n; i+=width) {
            Complex z=1;
            for (size_t j=0; j<width/2; ++j, z*=step) {
                const auto even=a[i+j], odd=z*a[i+j+width/2];
                a[i+j]=even+odd;
                a[i+j+width/2]=even-odd;
            }
        }
    }
    if (inverse) for (auto& z:a) z/=n;
}

class Impulse {
public:
    Impulse(double cutoff, int half, Filter filter) : cutoff_(cutoff), half_(half), filter_(filter),
        normalization_(filter.window==Window::kaiser?bessel_i0(filter.shape):1.) {
        if (filter.phase==Phase::linear) return;
        const size_t n=std::bit_ceil(size_t(half)*grid*8);
        std::vector<Complex> spectrum(n), cepstrum(n);
        for (int j=-half*grid; j<=half*grid; ++j)
            spectrum[(n+j)&(n-1)]=prototype(double(j)/grid)/grid;
        fft(spectrum,false);
        for (size_t i=0;i<n;++i) cepstrum[i]=std::log(std::max(1e-14,std::abs(spectrum[i])));
        fft(cepstrum,true);
        for (size_t i=1;i<n/2;++i) cepstrum[i]=2*cepstrum[i].real();
        for (size_t i=n/2+1;i<n;++i) cepstrum[i]=0;
        fft(cepstrum,false);
        const double blend=filter.phase==Phase::minimum?1:.5;
        for (size_t i=0;i<n;++i)
            spectrum[i]=std::polar(std::max(1e-14,std::abs(spectrum[i])),blend*cepstrum[i].imag());
        fft(spectrum,true);
        samples_.resize(n);
        for (size_t i=0;i<n;++i) samples_[i]=spectrum[i].real()*grid;
    }

    double at(double time) const {
        if (samples_.empty()) return prototype(time);
        const double x=time*grid;
        const auto floor=static_cast<int>(std::floor(x));
        const double f=x-floor;
        if (f<1e-12) return sample(floor);
        constexpr std::array<double,8> weights={-1,7,-21,35,-35,21,-7,1};
        double y=0, norm=0;
        for(int j=0;j<8;++j) {
            const int k=j-3;
            const double w=weights[j]/(f-k);
            y+=w*sample(floor+k);
            norm+=w;
        }
        return y/norm;
    }
private:
    static constexpr int grid=32;
    double cutoff_;
    int half_;
    Filter filter_;
    double normalization_;
    std::vector<double> samples_;

    double prototype(double t) const {
        if (std::abs(t)>half_) return 0;
        const double x=t/half_;
        const double z=t/(half_/filter_.shape);
        const double w=filter_.window==Window::gaussian?std::exp(-.5*z*z):
            bessel_i0(filter_.shape*std::sqrt(std::max(0.,1-x*x)))/normalization_;
        return 2*cutoff_*sinc(2*cutoff_*t)*w;
    }
    double sample(int i) const {
        return samples_[static_cast<size_t>(i)&(samples_.size()-1)];
    }
};

double cutoff_for(Filter f,unsigned input_rate,unsigned output_rate) {
    const double limit=std::min(1.,double(output_rate)/input_rate);
    if (!f.half) return (f.long_kernel?.475:.462)*limit;
    // A Gaussian window has a spectral standard deviation of shape / (2*pi*half).
    // Target roughly six standard deviations between the cutoff and the stop edge.
    const double margin=std::min(.045,(f.window==Window::gaussian?6.*f.shape:1.12*f.shape)/(2*pi*f.half));
    if (f.band==Band::halfband) return .5*limit;
    const double edge=f.band==Band::apodizing?.471:f.band==Band::hires && input_rate>=88200?.46:.5;
    return (edge-margin)*limit;
}

Frame dot(const Frame* input,const double* weights,unsigned taps) {
#if defined(__aarch64__)
    float64x2_t a=vdupq_n_f64(0.0),b=a,c=a,d=a;
    unsigned i=0;
    for (;i+4<=taps;i+=4) {
        a=vfmaq_f64(a,vld1q_f64(&input[i].l),vdupq_n_f64(weights[i]));
        b=vfmaq_f64(b,vld1q_f64(&input[i+1].l),vdupq_n_f64(weights[i+1]));
        c=vfmaq_f64(c,vld1q_f64(&input[i+2].l),vdupq_n_f64(weights[i+2]));
        d=vfmaq_f64(d,vld1q_f64(&input[i+3].l),vdupq_n_f64(weights[i+3]));
    }
    float64x2_t sum=vaddq_f64(vaddq_f64(a,b),vaddq_f64(c,d));
    for (;i<taps;++i) sum=vfmaq_f64(sum,vld1q_f64(&input[i].l),vdupq_n_f64(weights[i]));
    Frame out{};
    vst1q_f64(&out.l,sum);
    return out;
#elif defined(__x86_64__) || defined(_M_X64)
    const auto pair=[&](unsigned i,__m256d sum) {
        const auto coeffs=_mm256_castpd128_pd256(_mm_loadu_pd(weights+i));
        const auto duplicated=_mm256_permute4x64_pd(coeffs,_MM_SHUFFLE(1,1,0,0));
        return _mm256_fmadd_pd(_mm256_loadu_pd(&input[i].l),duplicated,sum);
    };
    __m256d a=_mm256_setzero_pd(),b=a,c=a,d=a;
    unsigned i=0;
    for (;i+8<=taps;i+=8) {
        a=pair(i,a);
        b=pair(i+2,b);
        c=pair(i+4,c);
        d=pair(i+6,d);
    }
    auto sum=_mm256_add_pd(_mm256_add_pd(a,b),_mm256_add_pd(c,d));
    for (;i<taps;i+=2) sum=pair(i,sum);
    const __m128d both=_mm_add_pd(_mm256_castpd256_pd128(sum),_mm256_extractf128_pd(sum,1));
    Frame out{};
    _mm_storeu_pd(&out.l,both);
    return out;
#else
    double sl=0.0, sr=0.0;
    for (unsigned i=0;i<taps;++i) {
        const double w=weights[i];
        sl+=input[i].l*w;
        sr+=input[i].r*w;
    }
    return {sl,sr};
#endif
}

class Resampler {
public:
    Resampler(DspOptions options, unsigned output_rate) : adaptive_(options.adaptive_clock),
        cubic_(options.filter.precision_grid),grid_(cubic_?4096:2048) {
        input_rate_=options.input_rate;
        const auto divisor=std::gcd(options.input_rate,output_rate);
        step_=options.input_rate/divisor;
        denominator_=output_rate/divisor;
        adaptive_=adaptive_ || denominator_>4096;
        const int half=options.filter.half?options.filter.half:options.filter.long_kernel?384:96;
        const auto phase=options.filter.phase;
        const unsigned left=phase==Phase::linear?half:half*2;
        const unsigned right=phase==Phase::minimum?8:half;
        future_=right+2;
        taps_=left+right+2;
        input_.resize(left);
        input_.reserve(taps_+2048);
        const unsigned phases=adaptive_?grid_+(cubic_?3:1):denominator_;
        coefficients_.resize(size_t(taps_)*phases);
        const double cutoff=cutoff_for(options.filter,options.input_rate,output_rate);
        const Impulse impulse(cutoff,half,options.filter);
        for (unsigned p=0;p<phases;++p) {
            auto* row=coefficients_.data()+size_t(p)*taps_;
            const double fraction=adaptive_?(double(p)-(cubic_?1:0))/grid_:double(p)/denominator_;
            double dc=0;
            for (unsigned i=0;i<taps_;++i)
                dc+=(row[i]=impulse.at(fraction+left-i));
            for (unsigned i=0;i<taps_;++i) row[i]/=dc;
        }
        if (!adaptive_ && options.cuda_module)
            cuda_=std::make_unique<CudaFir>(options.cuda_module,coefficients_,taps_,options.gpu_device);
    }

    const std::vector<Frame>& run(std::span<const Frame> in, double ppm) {
        input_.insert(input_.end(),in.begin(),in.end());
        result_.clear();
        if (input_.size()<taps_) return result_;
        const auto limit=input_.size()-taps_;
        if (adaptive_) {
            const double stride=double(step_)/denominator_*(1+std::clamp(ppm,-1500.,1500.)*1e-6);
            while (static_cast<size_t>(position_)<=limit) {
                const auto index=static_cast<size_t>(position_);
                const auto fractional=(position_-index)*grid_;
                const auto phase=std::min(static_cast<unsigned>(fractional),grid_-1);
                const double f=fractional-phase;
                const auto* w=coefficients_.data()+size_t(phase+(cubic_?1:0))*taps_;
                const auto a=dot(input_.data()+index,w,taps_);
                const auto b=dot(input_.data()+index,w+taps_,taps_);
                if (cubic_) {
                    const auto z=dot(input_.data()+index,w-taps_,taps_);
                    const auto c=dot(input_.data()+index,w+2*taps_,taps_);
                    const auto cubic=[f](double p,double q,double r,double s) {
                        return q+f*((-p/3-q/2+r-s/6)+f*((p/2-q+r/2)+f*((-p+3*q-3*r+s)/6)));
                    };
                    result_.push_back({cubic(z.l,a.l,b.l,c.l),cubic(z.r,a.r,b.r,c.r)});
                } else {
                    result_.push_back({std::lerp(a.l,b.l,f),std::lerp(a.r,b.r,f)});
                }
                const double increment=stride-position_error_;
                const double next=position_+increment;
                position_error_=(next-position_)-increment;
                position_=next;
            }
            const auto consumed=std::min(input_.size(),static_cast<size_t>(position_));
            position_-=consumed;
            input_.erase(input_.begin(),input_.begin()+consumed);
        } else {
            jobs_.clear();
            while (numerator_/denominator_<=limit) {
                jobs_.push_back({static_cast<uint32_t>(numerator_/denominator_),
                                 static_cast<uint32_t>(numerator_%denominator_)});
                numerator_+=step_;
            }
            result_.resize(jobs_.size());
            if (!result_.empty() && !(cuda_ && cuda_->run(input_,jobs_,result_))) {
                for (size_t i=0;i<jobs_.size();++i) {
                    const auto [index, phase]=jobs_[i];
                    result_[i]=dot(input_.data()+index,coefficients_.data()+size_t(phase)*taps_,taps_);
                }
            }
            const auto consumed=std::min<uint64_t>(input_.size(),numerator_/denominator_);
            numerator_-=consumed*denominator_;
            input_.erase(input_.begin(),input_.begin()+consumed);
        }
        return result_;
    }

    bool gpu_active() const { return cuda_ && cuda_->active(); }
    std::string gpu_backend() const { return gpu_active()?cuda_->backend_name():std::string{}; }
    unsigned taps() const { return taps_; }
    double future_seconds() const { return double(future_)/input_rate_; }
private:
    bool adaptive_,cubic_;
    unsigned grid_;
    unsigned step_,denominator_,taps_,input_rate_,future_;
    uint64_t numerator_=0;
    double position_=0,position_error_=0;
    std::vector<Frame> input_,result_;
    std::vector<double> coefficients_;
    std::vector<FirJob> jobs_;
    std::unique_ptr<CudaFir> cuda_;
};

class DoubleRate {
public:
    explicit DoubleRate(unsigned pairs,double beta=20.) : pairs_(pairs),coefficients_(halfband_pairs(pairs,beta)) {
        scratch_.resize(2*pairs_-1);
    }

    const std::vector<Frame>& run(std::span<const Frame> input) {
        output_.resize(2*input.size());
        scratch_.insert(scratch_.end(),input.begin(),input.end());
        size_t i=0;
#if defined(__aarch64__)
        for (;i+1<input.size();i+=2) {
            const auto* p=scratch_.data()+i;
            output_[2*i]=p[pairs_-1];
            output_[2*i+2]=p[pairs_];
            float64x2_t sum0=vdupq_n_f64(0.0);
            float64x2_t sum1=vdupq_n_f64(0.0);
            for (unsigned j=0;j<pairs_;++j) {
                const float64x2_t c=vdupq_n_f64(coefficients_[j]);
                const float64x2_t pair0=vaddq_f64(vld1q_f64(&p[j].l),vld1q_f64(&p[2*pairs_-1-j].l));
                const float64x2_t pair1=vaddq_f64(vld1q_f64(&p[j+1].l),vld1q_f64(&p[2*pairs_-j].l));
                sum0=vfmaq_f64(sum0,pair0,c);
                sum1=vfmaq_f64(sum1,pair1,c);
            }
            vst1q_f64(&output_[2*i+1].l,sum0);
            vst1q_f64(&output_[2*i+3].l,sum1);
        }
        if (i<input.size()) {
            const auto* p=scratch_.data()+i;
            output_[2*i]=p[pairs_-1];
            float64x2_t sum=vdupq_n_f64(0.0);
            for (unsigned j=0;j<pairs_;++j) {
                const float64x2_t pair=vaddq_f64(vld1q_f64(&p[j].l),vld1q_f64(&p[2*pairs_-1-j].l));
                sum=vfmaq_f64(sum,pair,vdupq_n_f64(coefficients_[j]));
            }
            vst1q_f64(&output_[2*i+1].l,sum);
        }
#elif defined(__x86_64__) || defined(_M_X64)
#if defined(__AVX512F__)
        for (;i+3<input.size();i+=4) {
            const auto* p=scratch_.data()+i;
            auto sum=_mm512_setzero_pd();
            for (unsigned j=0;j<pairs_;++j) {
                const auto pair=_mm512_add_pd(_mm512_loadu_pd(&p[j].l),_mm512_loadu_pd(&p[2*pairs_-1-j].l));
                sum=_mm512_fmadd_pd(pair,_mm512_set1_pd(coefficients_[j]),sum);
            }
            output_[2*i]=p[pairs_-1];
            output_[2*i+2]=p[pairs_];
            output_[2*i+4]=p[pairs_+1];
            output_[2*i+6]=p[pairs_+2];
            _mm_storeu_pd(&output_[2*i+1].l,_mm512_castpd512_pd128(sum));
            _mm_storeu_pd(&output_[2*i+3].l,_mm512_extractf64x2_pd(sum,1));
            _mm_storeu_pd(&output_[2*i+5].l,_mm512_extractf64x2_pd(sum,2));
            _mm_storeu_pd(&output_[2*i+7].l,_mm512_extractf64x2_pd(sum,3));
        }
#endif
        for (;i+1<input.size();i+=2) {
            const auto* p=scratch_.data()+i;
            output_[2*i]=p[pairs_-1];
            output_[2*i+2]=p[pairs_];
            auto sum=_mm256_setzero_pd();
            for (unsigned j=0;j<pairs_;++j) {
                const auto pair=_mm256_add_pd(_mm256_loadu_pd(&p[j].l),_mm256_loadu_pd(&p[2*pairs_-1-j].l));
                sum=_mm256_fmadd_pd(pair,_mm256_set1_pd(coefficients_[j]),sum);
            }
            _mm_storeu_pd(&output_[2*i+1].l,_mm256_castpd256_pd128(sum));
            _mm_storeu_pd(&output_[2*i+3].l,_mm256_extractf128_pd(sum,1));
        }
        if (i<input.size()) {
            const auto* p=scratch_.data()+i;
            output_[2*i]=p[pairs_-1];
            __m128d sum=_mm_setzero_pd();
            for (unsigned j=0;j<pairs_;++j) {
                const auto pair=_mm_add_pd(_mm_loadu_pd(&p[j].l),_mm_loadu_pd(&p[2*pairs_-1-j].l));
                sum=_mm_fmadd_pd(pair,_mm_set1_pd(coefficients_[j]),sum);
            }
            _mm_storeu_pd(&output_[2*i+1].l,sum);
        }
#else
        for (;i<input.size();++i) {
            const auto* p=scratch_.data()+i;
            output_[2*i]=p[pairs_-1];
            double sl=0.0, sr=0.0;
            for (unsigned j=0;j<pairs_;++j) {
                const double c=coefficients_[j];
                sl+=(p[j].l+p[2*pairs_-1-j].l)*c;
                sr+=(p[j].r+p[2*pairs_-1-j].r)*c;
            }
            output_[2*i+1]={sl,sr};
        }
#endif
        const auto history=2*pairs_-1;
        std::copy_n(scratch_.end()-history,history,scratch_.begin());
        scratch_.resize(history);
        return output_;
    }
private:
    unsigned pairs_;
    std::vector<double> coefficients_;
    std::vector<Frame> scratch_,output_;
};

unsigned validate(DspOptions o) {
    if (o.pcm_output) {
        if (o.input_rate<32000 || o.input_rate>192000
            || o.pcm_output_rate<44100 || o.pcm_output_rate>768000
            || (o.pcm_bits!=24 && o.pcm_bits!=32)
            || !(o.volume_db>=-99 && o.volume_db<=0))
            throw std::invalid_argument("Unsupported PCM output rate, bit depth or volume");
        return o.pcm_output_rate;
    }
    if (o.input_rate<32000 || o.input_rate>192000
        || (o.base_rate!=44100 && o.base_rate!=48000)
        || (o.multiplier!=64 && o.multiplier!=128 && o.multiplier!=256 && o.multiplier!=512)
        || !(o.drive>0 && o.drive<=.48) || !(o.volume_db>=-99 && o.volume_db<=0))
        throw std::invalid_argument("Unsupported PCM/DSD rate or drive");
    if (o.noise.high_rate && o.multiplier<512)
        throw std::invalid_argument("512+fs modulator requires DSD512 or higher");
    if (o.noise.beam && (o.noise.order!=7 || (o.noise.beam!=4 && o.noise.beam!=8) ||
                        o.noise.traceback<2 || o.noise.traceback>64))
        throw std::invalid_argument("Invalid trellis dimensions");
    return o.base_rate*o.filter.stage;
}
}

std::vector<double> halfband_pairs(unsigned pairs,double beta) {
    const double norm=bessel_i0(beta);
    double sum=0;
    std::vector<double> coefficients(pairs);
    for (unsigned j=0;j<pairs;++j) {
        const auto distance=j+.5-pairs;
        const double x=distance/(pairs+.5);
        coefficients[j]=bessel_i0(beta*std::sqrt(1-x*x))/norm*sinc(distance);
        sum+=2*coefficients[j];
    }
    for (auto& w:coefficients) w/=sum;
    return coefficients;
}

std::vector<double> interpolation_impulse(Filter f,unsigned input_rate,unsigned output_rate) {
    Resampler resampler({input_rate,input_rate,256,f},output_rate);
    const auto taps=resampler.taps();
    std::vector<Frame> input(4*taps+128);
    input[2*taps].l=1.;
    std::vector<double> result;
    for (const auto frame:resampler.run(input,0)) result.push_back(frame.l);
    return result;
}

struct Converter::Impl {
    explicit Impl(DspOptions o) : options(o) {
        const auto intermediate_rate=validate(o);
        if (!valid_amp_options(o.amp)) throw std::invalid_argument("Invalid tube amplifier settings");
        intermediate=intermediate_rate;
        amp_supported=!o.pcm_output || o.pcm_output_rate>=AmpOptions::minimum_pcm_rate;
        amp_rate=o.pcm_output?intermediate:std::max(intermediate,o.base_rate*16u);
        init_volume_db=o.volume_db;
        output_sample_rate=o.pcm_output?double(o.pcm_output_rate):double(o.base_rate)*double(o.multiplier);
        const auto gain=(o.drive/.4)*std::pow(10.,o.volume_db/20.);
        if (o.safe_headroom) {
            if (o.pcm_output) {
                headroom=std::make_unique<SafeHeadroom>(o.pcm_output_rate,.9999/gain);
            } else {
                const auto drive=gain*o.noise.drive;
                headroom=std::make_unique<SafeHeadroom>(o.base_rate*o.multiplier,.999999*o.noise.clamp_limit/drive);
            }
        }
        const bool reference=o.filter.reference!=ReferenceDesign::none;
        const bool analog_short=o.filter.reference==ReferenceDesign::analog_asym ||
                                o.filter.reference==ReferenceDesign::analog_nonring;
        const bool high_quality=reference || o.filter.nonuniform;
        if (high_quality) {
            unsigned current_rate=o.input_rate*2;
            if (o.filter.reference==ReferenceDesign::analog_adaptive) {
                const auto steady=reference_kernel(ReferenceDesign::dpss_long,Phase::linear,o.input_rate);
                const auto transient=reference_kernel(ReferenceDesign::analog_nonring,Phase::linear,o.input_rate);
                adaptive_fir=std::make_unique<AdaptiveTransientFir>(steady,transient);
                nonuniform_delay=double(steady.anchor)/current_rate;
                nonuniform_taps=static_cast<unsigned>(steady.taps.size());
            } else if (reference) {
                const auto kernel=reference_kernel(o.filter.reference,o.filter.phase,o.input_rate);
                nonuniform=std::make_unique<NonuniformFir>(kernel.taps,2,kernel.anchor,256);
                nonuniform_delay=double(kernel.anchor)/current_rate;
                nonuniform_taps=static_cast<unsigned>(kernel.taps.size());
            } else {
                // Keep the expensive FIR at 16x or below. The remaining upsampling
                // uses the spectrally equivalent dyadic image-rejection stages.
                const auto ratio=std::max(1u,intermediate/o.input_rate);
                const auto stride=std::min(16u,std::bit_floor(ratio));
                current_rate=o.input_rate*stride;
                std::filesystem::path module;
                if (o.cuda_module)
                    module=std::filesystem::path(o.cuda_module).parent_path()/L"nupols_fdl.ptx";
                nonuniform=std::make_unique<NonuniformFir>(o.filter.fft_taps,stride,o.filter.shape,o.filter.band,1024,
                                                           module,o.gpu_device);
                nonuniform_delay=double(o.filter.fft_taps/2)/current_rate;
                nonuniform_taps=o.filter.fft_taps;
            }
            if (!o.pcm_output && current_rate>=o.base_rate*16u && uint64_t(current_rate)*10<uint64_t(intermediate)*9) {
                amp_in_before_grid=true;
                before_amp_index=0;
                amp_rate=current_rate;
            }
            for (;uint64_t(current_rate)*10<uint64_t(intermediate)*9;current_rate*=2) {
                const unsigned ratio=std::max(1u,current_rate/o.input_rate);
                const unsigned pairs=analog_short?analog_grid_pairs(ratio):reference_grid_pairs(ratio);
                before_grid.emplace_back(pairs,analog_short?16.:24.);
                before_delay=2*before_delay+2*pairs;
                const unsigned next_rate=current_rate*2;
                if (!o.pcm_output && !amp_in_before_grid && next_rate>=o.base_rate*16u &&
                    uint64_t(next_rate)*10<uint64_t(intermediate)*9) {
                    amp_in_before_grid=true;
                    before_amp_index=before_grid.size();
                    amp_rate=next_rate;
                }
            }
            nonuniform_delay+=double(before_delay)/current_rate;
            if (current_rate!=intermediate || o.adaptive_clock) {
                o.input_rate=current_rate;
                o.filter=fir(31,Phase::linear,Window::kaiser,Band::standard,22);
                o.filter.precision_grid=true;
                primary=std::make_unique<Resampler>(o,intermediate);
            }
        } else if (o.filter.fft_taps) {
            std::filesystem::path module;
            if (o.cuda_module)
                module=std::filesystem::path(o.cuda_module).parent_path()/L"nupols_fdl.ptx";
            long_fir=std::make_unique<PartitionedFir>(o.input_rate,o.filter.fft_taps,o.filter.shape,o.filter.band,
                                                      module,o.gpu_device);
            if (long_fir->grid_rate()!=intermediate || o.adaptive_clock) {
                o.input_rate=long_fir->grid_rate();
                o.filter=fir(48);
                primary=std::make_unique<Resampler>(o,intermediate);
            }
        } else {
            primary=std::make_unique<Resampler>(o,intermediate);
        }
        tube_stage=std::make_unique<TubeAmpStage>(amp_rate,amp_supported?o.amp:AmpOptions{});
        if (o.pcm_output) {
            pcm_quantizer=std::make_unique<PcmQuantizer>(o.pcm_output_rate,o.pcm_bits,o.pcm_shaper,gain);
        } else {
            const auto steps=std::countr_zero(options.multiplier/options.filter.stage);
            unsigned delay_bits=0;
            for (int i=0;i<steps;++i) {
                const unsigned pairs=analog_short?8:high_quality?16:i==0?(options.filter.stage==8?24:20):i==1?16:12;
                delay_bits=2*delay_bits+2*pairs;
                stages.emplace_back(pairs,analog_short?16.:high_quality?22.:20.);
            }
            modulation=std::make_unique<ModulationPipeline>(options.noise,options.base_rate*options.multiplier,
                gain,delay_bits,options.parallel_modulation && (options.multiplier>=128 || options.noise.beam),
                options.trellis_segment_threads,options.trellis_segment_ms,options.trellis_warmup_ms,
                options.trellis_force_ecores);
        }
    }
    DspOptions options;
    unsigned intermediate=0,amp_rate=0;
    bool amp_supported=false,amp_in_before_grid=false;
    size_t before_amp_index=0;
    std::unique_ptr<TubeAmpStage> tube_stage;
    std::vector<Frame> amp_scratch;
    std::unique_ptr<Resampler> primary;
    std::unique_ptr<PartitionedFir> long_fir;
    std::unique_ptr<NonuniformFir> nonuniform;
    std::unique_ptr<AdaptiveTransientFir> adaptive_fir;
    std::vector<DoubleRate> before_grid;
    unsigned before_delay=0,nonuniform_taps=0;
    double nonuniform_delay=0;
    std::vector<DoubleRate> stages;
    std::unique_ptr<ModulationPipeline> modulation;
    std::unique_ptr<PcmQuantizer> pcm_quantizer;
    std::unique_ptr<SafeHeadroom> headroom;
    std::vector<Frame> modulation_input;
    std::vector<Frame> gain_scratch;
    double init_volume_db=0.;
    double output_sample_rate=0.;
    double current_rel_gain=1.;
    double target_rel_gain=1.;
    double fade_from=1.;
    double fade_to=1.;
    size_t fade_pos=0;
    size_t fade_len=0;
    std::vector<BytePair> result;
    std::vector<PcmFrame32> pcm_result;
    long double target_bytes=0;
    uint64_t delivered=0;
    double last_ppm=0;
    double total_fir_sec=0.;
    double stage_fir_sec=0., stage_amp_sec=0., stage_pre_dsp_sec=0., stage_mod_wait_sec=0.;
    double live_peak_fallback=0.;
    std::vector<BytePair> tail;
    std::vector<PcmFrame32> pcm_tail;
    bool draining=false, finished=false;

    void start_ramp(double from_gain,double to_gain,double duration_seconds) {
        current_rel_gain=from_gain;
        target_rel_gain=to_gain;
        fade_from=from_gain;
        fade_to=to_gain;
        fade_pos=0;
        const auto len=static_cast<size_t>(std::llround(std::max(0.001,duration_seconds)*output_sample_rate));
        fade_len=std::max<size_t>(1,len);
        if (std::abs(fade_to-fade_from)<1e-12) {
            current_rel_gain=to_gain;
            fade_len=0;
        }
    }

    std::span<const Frame> apply_live_gain(std::span<const Frame> frames) {
        if (frames.empty()) return frames;
        if (fade_len==0 && current_rel_gain==1.0) return frames;
        gain_scratch.resize(frames.size());
        if (fade_len==0) {
            if (current_rel_gain==0.0) {
                std::fill(gain_scratch.begin(),gain_scratch.end(),Frame{0.,0.});
                return gain_scratch;
            }
#if defined(__aarch64__)
            const float64x2_t gv=vdupq_n_f64(current_rel_gain);
            for (size_t i=0;i<frames.size();++i)
                vst1q_f64(&gain_scratch[i].l,vmulq_f64(vld1q_f64(&frames[i].l),gv));
#elif defined(__x86_64__) || defined(_M_X64)
            const __m256d gv=_mm256_set1_pd(current_rel_gain);
            size_t i=0;
            for (;i+1<frames.size();i+=2) {
                const auto v=_mm256_loadu_pd(&frames[i].l);
                _mm256_storeu_pd(&gain_scratch[i].l,_mm256_mul_pd(v,gv));
            }
            for (;i<frames.size();++i)
                gain_scratch[i]={frames[i].l*current_rel_gain,frames[i].r*current_rel_gain};
#else
            for (size_t i=0;i<frames.size();++i)
                gain_scratch[i]={frames[i].l*current_rel_gain,frames[i].r*current_rel_gain};
#endif
            return gain_scratch;
        }
        // Piecewise-linear cosine ramp (knot spacing <= 64 samples; < 22 us at DSD rates, C1-smooth)
        const size_t knot=options.pcm_output?16u:64u;
        size_t i=0;
        while (i<frames.size() && fade_pos<fade_len) {
            const size_t n=std::min({knot,frames.size()-i,fade_len-fade_pos});
            const double w0=0.5*(1.0-std::cos(pi*double(fade_pos)/double(fade_len)));
            const double w1=0.5*(1.0-std::cos(pi*double(fade_pos+n)/double(fade_len)));
            const double g0=fade_from+(fade_to-fade_from)*w0;
            const double g1=fade_from+(fade_to-fade_from)*w1;
            const double dg=(g1-g0)/double(n);
            for (size_t k=0;k<n;++k) {
                const double g=g0+dg*double(k+1);
                gain_scratch[i+k]={frames[i+k].l*g,frames[i+k].r*g};
            }
            fade_pos+=n;
            i+=n;
            current_rel_gain=g1;
        }
        if (fade_pos>=fade_len) {
            fade_len=0;
            fade_pos=0;
            current_rel_gain=target_rel_gain;
        }
        if (i<frames.size()) {
            const double g=current_rel_gain;
            if (g==0.0) {
                std::fill(gain_scratch.begin()+i,gain_scratch.end(),Frame{0.,0.});
            } else {
#if defined(__aarch64__)
                const float64x2_t gv=vdupq_n_f64(g);
                for (;i<frames.size();++i)
                    vst1q_f64(&gain_scratch[i].l,vmulq_f64(vld1q_f64(&frames[i].l),gv));
#elif defined(__x86_64__) || defined(_M_X64)
                const __m256d gv=_mm256_set1_pd(g);
                for (;i+1<frames.size();i+=2) {
                    const auto v=_mm256_loadu_pd(&frames[i].l);
                    _mm256_storeu_pd(&gain_scratch[i].l,_mm256_mul_pd(v,gv));
                }
                for (;i<frames.size();++i)
                    gain_scratch[i]={frames[i].l*g,frames[i].r*g};
#else
                for (;i<frames.size();++i)
                    gain_scratch[i]={frames[i].l*g,frames[i].r*g};
#endif
            }
        }
        return gain_scratch;
    }

    std::span<const Frame> apply_tube_stage(std::span<const Frame> frames) {
        if (!tube_stage || !tube_stage->active() || frames.empty()) return frames;
        const auto t0=std::chrono::steady_clock::now();
        amp_scratch.assign(frames.begin(),frames.end());
        tube_stage->process(amp_scratch);
        stage_amp_sec+=std::chrono::duration<double>(std::chrono::steady_clock::now()-t0).count();
        return amp_scratch;
    }

    std::span<const Frame> interpolate(std::span<const Frame> frames,double ppm) {
        const bool tube_active=tube_stage && tube_stage->active();
        if (adaptive_fir) {
            frames=adaptive_fir->run(frames);
            for (size_t i=0;i<before_grid.size();++i) {
                if (tube_active && amp_in_before_grid && i==before_amp_index)
                    frames=apply_tube_stage(frames);
                frames=before_grid[i].run(frames);
            }
            if (tube_active && amp_in_before_grid && before_amp_index==before_grid.size())
                frames=apply_tube_stage(frames);
            const auto skip=std::min<size_t>(before_delay,frames.size());
            before_delay-=static_cast<unsigned>(skip);
            frames=frames.subspan(skip);
        } else if (nonuniform) {
            frames=nonuniform->run(frames);
            for (size_t i=0;i<before_grid.size();++i) {
                if (tube_active && amp_in_before_grid && i==before_amp_index)
                    frames=apply_tube_stage(frames);
                frames=before_grid[i].run(frames);
            }
            if (tube_active && amp_in_before_grid && before_amp_index==before_grid.size())
                frames=apply_tube_stage(frames);
            const auto skip=std::min<size_t>(before_delay,frames.size());
            before_delay-=static_cast<unsigned>(skip);
            frames=frames.subspan(skip);
        } else if (long_fir) frames=long_fir->run(frames);
        if (primary) frames=primary->run(frames,ppm);
        size_t stage_index=0;
        if (tube_active && !amp_in_before_grid && !frames.empty()) {
            for (unsigned rate=intermediate;rate<amp_rate && stage_index<stages.size();rate*=2)
                frames=stages[stage_index++].run(frames);
            frames=apply_tube_stage(frames);
        }
        for (;stage_index<stages.size();++stage_index) frames=stages[stage_index].run(frames);
        return frames;
    }
};

Converter::Converter(DspOptions options) : impl(std::make_unique<Impl>(options)) {}
Converter::~Converter()=default;
void Converter::set_amp(const AmpOptions& options) {
    if (!valid_amp_options(options)) throw std::invalid_argument("Invalid tube amplifier settings");
    if (!impl->amp_supported || !impl->tube_stage) return;
    impl->tube_stage->set_options(options);
}
void Converter::set_volume(double volume_db, bool muted) {
    auto& s=*impl;
    const double clamped=std::clamp(volume_db,-99.0,0.0);
    const double next=muted?0.0:std::pow(10.0,(clamped-s.init_volume_db)/20.0);
    s.start_ramp(s.current_rel_gain,next,0.015);
}
void Converter::begin_fade_in(double duration_seconds) {
    auto& s=*impl;
    s.start_ramp(0.0,s.target_rel_gain,duration_seconds);
}
void Converter::begin_fade_out(double duration_seconds) {
    auto& s=*impl;
    s.start_ramp(s.current_rel_gain,0.0,duration_seconds);
}
std::span<const BytePair> Converter::process(std::span<const Frame> input, double ppm) {
    auto& s=*impl;
    if (s.finished) throw std::logic_error("Converter has finished");
    if (!s.draining) {
        const auto trim=s.options.adaptive_clock?std::clamp(ppm,-1500.,1500.):0;
        s.last_ppm=trim;
        s.target_bytes+=static_cast<long double>(input.size())*s.options.base_rate*s.options.multiplier
            /(8.L*s.options.input_rate*(1+trim*1e-6L));
    }
    const auto t_fir0=std::chrono::steady_clock::now();
    const auto amp_before=s.stage_amp_sec;
    const auto raw_frames=s.interpolate(input,ppm);
    const auto t_fir1=std::chrono::steady_clock::now();
    const auto frames=s.apply_live_gain(raw_frames);
    if (s.headroom) {
        s.modulation_input.reserve(frames.size());
        s.headroom->run(frames,[&s](Frame frame){s.modulation_input.push_back(frame);});
    } else {
        double pk=s.live_peak_fallback;
        for (const auto& f:frames) pk=std::max({pk,std::abs(f.l),std::abs(f.r)});
        s.live_peak_fallback=pk;
        s.modulation_input.assign(frames.begin(),frames.end());
    }
    const auto t_pre1=std::chrono::steady_clock::now();
    s.stage_fir_sec+=std::chrono::duration<double>(t_fir1-t_fir0).count()-(s.stage_amp_sec-amp_before);
    s.stage_pre_dsp_sec+=std::chrono::duration<double>(t_pre1-t_fir1).count();
    s.total_fir_sec+=std::chrono::duration<double>(t_pre1-t_fir0).count();
    s.result.clear();
    if (s.modulation->parallel()) s.modulation->collect(s.result);
    if (!s.draining || s.delivered+s.result.size()<static_cast<uint64_t>(std::floor(s.target_bytes+1e-7L))) {
        s.modulation->submit(s.modulation_input);
        if (!s.modulation->parallel()) s.modulation->collect(s.result);
    } else s.modulation_input.clear();
    const auto t_mod1=std::chrono::steady_clock::now();
    s.stage_mod_wait_sec+=std::chrono::duration<double>(t_mod1-t_pre1).count();
    if (s.draining) {
        const auto target=static_cast<uint64_t>(std::floor(s.target_bytes+1e-7L));
        s.result.resize(std::min<uint64_t>(s.result.size(),target> s.delivered?target-s.delivered:0));
    }
    s.delivered+=s.result.size();
    return s.result;
}
std::span<const BytePair> Converter::finish(const std::function<void()>& on_block) {
    auto& s=*impl;
    if (s.finished) return {};
    std::array<Frame,2048> quiet{};
    s.draining=true;
    const auto target=static_cast<uint64_t>(std::floor(s.target_bytes+1e-7L));
    const auto limit=static_cast<unsigned>(s.options.input_rate*(fir_delay_seconds()+.5))/quiet.size()+4;
    for (size_t i=0;s.delivered<target && i<limit;++i) {
        if (on_block) on_block();
        const auto generated=process(quiet,s.last_ppm);
        s.tail.insert(s.tail.end(),generated.begin(),generated.end());
    }
    if (s.delivered<target) {
        s.result.clear();
        s.modulation->flush(s.result);
        const auto take=std::min<uint64_t>(s.result.size(),target-s.delivered);
        s.tail.insert(s.tail.end(),s.result.begin(),s.result.begin()+static_cast<std::ptrdiff_t>(take));
        s.delivered+=take;
    }
    if (s.delivered!=target && (!s.options.adaptive_clock || s.delivered<target))
        throw std::runtime_error("Failed to drain the FIR to the exact stream length");
    s.modulation->collect(s.result);
    s.finished=true;
    return s.tail;
}
std::span<const PcmFrame32> Converter::process_pcm(std::span<const Frame> input, double ppm) {
    auto& s=*impl;
    if (!s.options.pcm_output) throw std::logic_error("Converter is not configured for PCM output");
    if (s.finished) throw std::logic_error("Converter has finished");
    if (!s.draining) {
        const auto trim=s.options.adaptive_clock?std::clamp(ppm,-1500.,1500.):0;
        s.last_ppm=trim;
        s.target_bytes+=static_cast<long double>(input.size())*s.options.pcm_output_rate
            /(static_cast<long double>(s.options.input_rate)*(1+trim*1e-6L));
    }
    const auto t_fir0=std::chrono::steady_clock::now();
    const auto raw_frames=s.interpolate(input,ppm);
    const auto frames=s.apply_live_gain(raw_frames);
    s.pcm_result.clear();
    s.pcm_result.reserve(frames.size());
    const auto emit=[&s](Frame frame){ s.pcm_result.push_back(s.pcm_quantizer->quantize(frame)); };
    if (s.headroom) s.headroom->run(frames,emit);
    else {
        double pk=s.live_peak_fallback;
        for (const auto& frame:frames) {
            pk=std::max({pk,std::abs(frame.l),std::abs(frame.r)});
            emit(frame);
        }
        s.live_peak_fallback=pk;
    }
    s.total_fir_sec+=std::chrono::duration<double>(std::chrono::steady_clock::now()-t_fir0).count();
    if (s.draining) {
        const auto target=static_cast<uint64_t>(std::floor(s.target_bytes+1e-7L));
        s.pcm_result.resize(std::min<uint64_t>(s.pcm_result.size(),target>s.delivered?target-s.delivered:0));
    }
    s.delivered+=s.pcm_result.size();
    return s.pcm_result;
}
std::span<const PcmFrame32> Converter::finish_pcm(const std::function<void()>& on_block) {
    auto& s=*impl;
    if (!s.options.pcm_output) throw std::logic_error("Converter is not configured for PCM output");
    if (s.finished) return {};
    std::array<Frame,2048> quiet{};
    s.draining=true;
    const auto target=static_cast<uint64_t>(std::floor(s.target_bytes+1e-7L));
    const auto limit=static_cast<unsigned>(s.options.input_rate*(fir_delay_seconds()+.5))/quiet.size()+6;
    for (size_t i=0;s.delivered<target && i<limit;++i) {
        if (on_block) on_block();
        const auto generated=process_pcm(quiet,s.last_ppm);
        s.pcm_tail.insert(s.pcm_tail.end(),generated.begin(),generated.end());
    }
    if (s.delivered!=target && (!s.options.adaptive_clock || s.delivered<target))
        throw std::runtime_error("Failed to drain the FIR to the exact PCM stream length");
    s.finished=true;
    return s.pcm_tail;
}
bool Converter::gpu_active() const { return gpu_fdl_active() || gpu_polyphase_active(); }
bool Converter::gpu_fdl_active() const {
    return (impl->nonuniform && impl->nonuniform->gpu_active()) ||
           (impl->long_fir && impl->long_fir->gpu_active());
}
bool Converter::gpu_polyphase_active() const { return impl->primary && impl->primary->gpu_active(); }
std::string Converter::gpu_backend() const {
    if (impl->nonuniform) {
        auto b=impl->nonuniform->gpu_backend();
        if (!b.empty()) return b;
    }
    if (impl->long_fir) {
        auto b=impl->long_fir->gpu_backend();
        if (!b.empty()) return b;
    }
    if (impl->primary) {
        auto b=impl->primary->gpu_backend();
        if (!b.empty()) return b;
    }
    return {};
}
uint64_t Converter::gpu_fdl_blocks() const {
    if (impl->nonuniform) return impl->nonuniform->gpu_blocks();
    if (impl->long_fir) return impl->long_fir->gpu_blocks();
    return 0;
}
unsigned Converter::fir_taps() const {
    if (impl->nonuniform || impl->adaptive_fir) return impl->nonuniform_taps;
    return impl->long_fir?impl->long_fir->taps():impl->primary->taps();
}
double Converter::fir_delay_seconds() const {
    return (impl->long_fir?impl->long_fir->delay_seconds():impl->nonuniform_delay) +
           (impl->primary?impl->primary->future_seconds():0);
}
uint64_t Converter::overloads() const {
    return impl->pcm_quantizer?impl->pcm_quantizer->overloads():impl->modulation->stats().overloads;
}
uint64_t Converter::resets() const {
    return impl->pcm_quantizer?impl->pcm_quantizer->resets():impl->modulation->stats().resets;
}
double Converter::peak_linear() const {
    if (impl->headroom) return impl->headroom->peak();
    return impl->pcm_quantizer?impl->pcm_quantizer->peak():impl->modulation->stats().peak;
}
double Converter::peak_gain_reduction_db() const { return impl->headroom?impl->headroom->reduction_db():0.; }
void Converter::take_live_meters(double& peak_dbtp, double& gr_db) {
    double pk=0.;
    gr_db=0.;
    if (impl->headroom) {
        impl->headroom->take_live(pk,gr_db);
    } else {
        pk=impl->live_peak_fallback;
        impl->live_peak_fallback=0.;
    }
    peak_dbtp=pk>1e-6?20.*std::log10(pk):-120.;
}
double Converter::fir_busy_seconds() const { return impl->total_fir_sec; }
double Converter::mod_busy_seconds() const { return impl->modulation?impl->modulation->busy_seconds():0.; }
StageTimings Converter::stage_timings() const {
    return {
        impl->stage_fir_sec,
        impl->stage_amp_sec,
        impl->stage_pre_dsp_sec,
        impl->stage_mod_wait_sec,
        impl->modulation?impl->modulation->trellis_seconds(0):0.,
        impl->modulation?impl->modulation->trellis_seconds(1):0.
    };
}
bool Converter::parallel_modulation() const { return impl->modulation && impl->modulation->parallel(); }
bool Converter::segment_parallel_modulation() const { return impl->modulation && impl->modulation->segment_parallel(); }
double Converter::modulation_buffered_seconds() const { return impl->modulation?impl->modulation->buffered_seconds():0.; }
int32_t Converter::modulation_worker_tid() const { return impl->modulation?impl->modulation->worker_tid():0; }
unsigned Converter::pcm_active_shaper_order() const {
    return impl->pcm_quantizer?impl->pcm_quantizer->active_order():0;
}

std::vector<double> reference_cascade_impulse(DspOptions options) {
    if (options.filter.reference==ReferenceDesign::none)
        throw std::invalid_argument("Reference filter required");
    options.safe_headroom=false;
    options.parallel_modulation=false;
    Converter converter(options);
    auto& engine=*converter.impl;
    std::vector<double> result;
    std::array<Frame,256> input{};
    const auto kernel=reference_kernel(options.filter.reference,options.filter.phase,options.input_rate);
    const auto history=kernel.taps.size()/2;
    const auto pulse=(history+256+255)&~size_t(255);
    for (size_t first=0;first<=pulse+history+512;first+=input.size()) {
        input[0].l=first==pulse?1.:0.;
        for (const auto& frame:engine.interpolate(input,0)) result.push_back(frame.l);
    }
    return result;
}

std::vector<double> adaptive_grid_tone_error(size_t length,double tone,double ppm) {
    constexpr unsigned input=48000*64,output=44100*64;
    constexpr size_t warmup=128;
    auto filter=fir(31,Phase::linear,Window::kaiser,Band::standard,22);
    filter.precision_grid=true;
    Resampler grid({input,44100,512,filter,.4,true},output);
    const auto omega=2*std::numbers::pi_v<long double>*tone/input;
    const double step=double(input)/output*(1+ppm*1e-6);
    std::vector<double> error;
    error.reserve(length);
    std::array<bool,4096> phases{};
    std::array<Frame,1024> frames{};
    size_t produced=0;
    for (size_t at=0;error.size()<length;at+=frames.size()) {
        for (size_t i=0;i<frames.size();++i)
            frames[i].l=static_cast<double>(std::sin(omega*(at+i)));
        for (const auto& frame:grid.run(frames,ppm)) {
            const size_t position=produced++;
            if (position<warmup) continue;
            const auto time=static_cast<long double>(position)*step;
            const auto phase=static_cast<size_t>((time-std::floor(time))*phases.size());
            phases[phase]=true;
            const auto expected=std::sin(omega*time);
            error.push_back(frame.l-static_cast<double>(expected));
            if (error.size()==length) break;
        }
    }
    if (std::any_of(phases.begin(),phases.end(),[](bool visited){ return !visited; }))
        throw std::runtime_error("Adaptive SRC probe did not sweep all phase intervals");
    return error;
}

uint8_t reverse_bits(uint8_t b) {
    b=((b&0x55u)<<1)|((b&0xAAu)>>1);
    b=((b&0x33u)<<2)|((b&0xCCu)>>2);
    return (b<<4)|(b>>4);
}

void pack_dop(std::span<const BytePair> src,uint8_t* dst,unsigned sample_bytes,bool& marker_high) {
    for (size_t i=0;i+1<src.size();i+=2) {
        const uint8_t marker=marker_high?0xfa:0x05;
        marker_high=!marker_high;
        for (auto [old_byte,new_byte] : {BytePair{src[i].l,src[i+1].l},BytePair{src[i].r,src[i+1].r}}) {
            if (sample_bytes==4) *dst++=0;
            *dst++=reverse_bits(new_byte);
            *dst++=reverse_bits(old_byte);
            *dst++=marker;
        }
    }
}
}

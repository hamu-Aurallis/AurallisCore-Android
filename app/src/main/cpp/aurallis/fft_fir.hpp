#pragma once

#include "dsp.hpp"

#include <complex>
#include <filesystem>
#include <string>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) || defined(_M_X64)
#include <immintrin.h>
#endif

namespace dsd {
class CudaFdl;
double sinc(double x);
double bessel_i0(double x);

#if defined(__aarch64__)
inline float64x2_t multiply_complex_neon(float64x2_t a, float64x2_t b) {
    static constexpr double kSign[2] = {-1.0, 1.0};
    const float64x2_t ar = vdupq_laneq_f64(a, 0);
    const float64x2_t ai = vdupq_laneq_f64(a, 1);
    const float64x2_t b_swap = vextq_f64(b, b, 1);
    const float64x2_t prod_i = vmulq_f64(vmulq_f64(ai, b_swap), vld1q_f64(kSign));
    return vfmaq_f64(prod_i, ar, b);
}
#elif defined(__x86_64__) || defined(_M_X64)
inline __m256d multiply_complex_pair(__m256d a, __m256d b) {
    const auto same = _mm256_mul_pd(_mm256_permute_pd(a, 15), _mm256_permute_pd(b, 5));
    return _mm256_fmaddsub_pd(_mm256_movedup_pd(a), b, same);
}
#if defined(__AVX512F__)
inline __m512d multiply_complex_quad(__m512d a, __m512d b) {
    const auto same = _mm512_mul_pd(_mm512_permute_pd(a, 255), _mm512_permute_pd(b, 85));
    return _mm512_fmaddsub_pd(_mm512_movedup_pd(a), b, same);
}
#endif
#endif

inline void accumulate_complex(double* sum, const double* h, const double* x, size_t bins) {
    size_t i = 0;
#if defined(__aarch64__)
    for (; i < bins; ++i) {
        const float64x2_t prod = multiply_complex_neon(vld1q_f64(h + 2 * i), vld1q_f64(x + 2 * i));
        vst1q_f64(sum + 2 * i, vaddq_f64(vld1q_f64(sum + 2 * i), prod));
    }
#elif defined(__x86_64__) || defined(_M_X64)
#if defined(__AVX512F__)
    for (; i + 4 <= bins; i += 4) {
        const auto product = multiply_complex_quad(_mm512_loadu_pd(h + 2 * i), _mm512_loadu_pd(x + 2 * i));
        _mm512_storeu_pd(sum + 2 * i, _mm512_add_pd(_mm512_loadu_pd(sum + 2 * i), product));
    }
#endif
    for (; i + 2 <= bins; i += 2) {
        const auto product = multiply_complex_pair(_mm256_loadu_pd(h + 2 * i), _mm256_loadu_pd(x + 2 * i));
        _mm256_storeu_pd(sum + 2 * i, _mm256_add_pd(_mm256_loadu_pd(sum + 2 * i), product));
    }
    for (; i < bins; ++i) {
        const double hr = h[2 * i], hi = h[2 * i + 1];
        const double xr = x[2 * i], xi = x[2 * i + 1];
        sum[2 * i] += hr * xr - hi * xi;
        sum[2 * i + 1] += hr * xi + hi * xr;
    }
#else
    for (; i < bins; ++i) {
        const double hr = h[2 * i], hi = h[2 * i + 1];
        const double xr = x[2 * i], xi = x[2 * i + 1];
        sum[2 * i] += hr * xr - hi * xi;
        sum[2 * i + 1] += hr * xi + hi * xr;
    }
#endif
}

class FftPlan {
public:
    using Complex = std::complex<double>;
    explicit FftPlan(size_t size);
    void apply(std::vector<Complex>& data, bool inverse = false) const;
private:
    std::vector<size_t> indices_;
    std::vector<Complex> roots_;
};

class PartitionedFir {
public:
    using Complex = FftPlan::Complex;
    PartitionedFir(unsigned input_rate, unsigned taps, double beta, Band band = Band::standard,
                   const std::filesystem::path& fdl_module = {}, const wchar_t* gpu_selector = nullptr);
    ~PartitionedFir();
    const std::vector<Frame>& run(std::span<const Frame> input);
    unsigned grid_rate() const { return input_rate_ * upsampling_; }
    double delay_seconds() const { return double(half_) / grid_rate(); }
    unsigned taps() const { return half_ * 2 + 1; }
    bool cached_coefficients() const { return cached_; }
    bool gpu_active() const;
    std::string gpu_backend() const;
    uint64_t gpu_blocks() const { return gpu_blocks_; }
    void use_cpu();

private:
    static constexpr size_t block = 65536, length = 2 * block;
    struct Coefficients;
    static std::shared_ptr<const Coefficients> coefficients(unsigned rate, unsigned taps, double beta, Band band,
                                                            unsigned upsampling, bool& hit);
    unsigned input_rate_, upsampling_, half_;
    size_t partitions_, cursor_ = 0, filled_ = 0, active_ = 0, discard_;
    bool cached_ = false;
    std::shared_ptr<const Coefficients> coefficients_;
    std::unique_ptr<Frame[]> history_;
    std::vector<Complex> scratch_, overlap_;
    std::vector<Frame> output_;
    std::unique_ptr<CudaFdl> gpu_;
    uint64_t gpu_blocks_ = 0;
    void render_block();
};

std::vector<double> long_kernel(unsigned taps, unsigned upsampling, double beta, Band band = Band::standard);
}

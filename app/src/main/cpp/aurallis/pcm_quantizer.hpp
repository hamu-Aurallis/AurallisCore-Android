#pragma once

#include "dsp.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstdint>
#include <numbers>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) || defined(_M_X64)
#include <immintrin.h>
#endif

namespace dsd {

// Multi-bit PCM quantizer with 24/32-bit output, 64-bit SplitMix64 independent L/R
// TPDF dither, and high-order monic error-feedback noise shapers (5th / 9th / 15th order).
class PcmQuantizer {
public:
    PcmQuantizer(unsigned output_rate, unsigned bits, PcmShaper shaper, double gain)
        : bits_(bits == 24 ? 24u : 32u),
          shift_(bits_ == 24 ? 8u : 0u),
          shaper_(shaper),
          gain_(gain),
          levels_(bits_ == 24 ? 8388608.0 : 2147483648.0),
          min_code_(bits_ == 24 ? -8388608.0 : -2147483648.0),
          max_code_(bits_ == 24 ? 8388607.0 : 2147483647.0) {
        init_ntf(output_rate);
    }

    PcmFrame32 quantize(Frame input) {
        const double l_in = std::isfinite(input.l) ? input.l : 0.0;
        const double r_in = std::isfinite(input.r) ? input.r : 0.0;
        peak_ = std::max({peak_, std::abs(l_in), std::abs(r_in)});
        const double xl = l_in * gain_ * levels_;
        const double xr = r_in * gain_ * levels_;

        if (order_ == 0) {
            return {quantize_plain(xl, 0), quantize_plain(xr, 1)};
        }

#if defined(__aarch64__)
        const double xv[2] = {xl, xr};
        const float64x2_t x = vld1q_f64(xv);
        float64x2_t fb = vdupq_n_f64(0.0);
        for (unsigned i = 0; i < pairs_; ++i)
            fb = vaddq_f64(fb, states_[2 * i]);
        fb = vaddq_f64(fb, states_[2 * pairs_]);

        const uint64x2_t ok = vandq_u64(
            vcgeq_f64(fb, vdupq_n_f64(-65536.0)),
            vcleq_f64(fb, vdupq_n_f64(65536.0)));
        if ((vgetq_lane_u64(ok, 0) & vgetq_lane_u64(ok, 1)) == 0) {
            for (auto& s : states_) s = vdupq_n_f64(0.0);
            ++resets_;
            fb = vdupq_n_f64(0.0);
        }

        const float64x2_t t = vaddq_f64(x, fb);
        alignas(16) double tv[2];
        vst1q_f64(tv, t);
        const double dl = tpdf(0);
        const double dr = tpdf(1);
        double ql = std::nearbyint(tv[0] + dl);
        double qr = std::nearbyint(tv[1] + dr);
        if (ql < min_code_ || ql > max_code_) { ++overloads_; ql = std::clamp(ql, min_code_, max_code_); }
        if (qr < min_code_ || qr > max_code_) { ++overloads_; qr = std::clamp(qr, min_code_, max_code_); }

        const double qv[2] = {ql, qr};
        const float64x2_t q = vld1q_f64(qv);
        float64x2_t e = vsubq_f64(q, t);
        for (unsigned i = 0; i < pairs_; ++i) {
            const float64x2_t v = vaddq_f64(e, states_[2 * i]);
            const float64x2_t tmp = vfmaq_f64(states_[2 * i + 1], vdupq_n_f64(b1_[i]), e);
            states_[2 * i] = vfmsq_f64(tmp, vdupq_n_f64(a1_[i]), v);
            states_[2 * i + 1] = vfmsq_f64(e, vdupq_n_f64(a2_[i]), v);
            e = v;
        }
        auto& last_state = states_[2 * pairs_];
        last_state = vfmaq_f64(vnegq_f64(e), vdupq_n_f64(last_), vaddq_f64(e, last_state));
        return {pack_code(ql), pack_code(qr)};
#elif defined(__x86_64__) || defined(_M_X64)
        const __m128d x = _mm_setr_pd(xl, xr);
        __m128d fb = _mm_setzero_pd();
        for (unsigned i = 0; i < pairs_; ++i)
            fb = _mm_add_pd(fb, states_[2 * i]);
        fb = _mm_add_pd(fb, states_[2 * pairs_]);

        if (_mm_movemask_pd(_mm_and_pd(_mm_cmpge_pd(fb, _mm_set1_pd(-65536.0)),
                                       _mm_cmple_pd(fb, _mm_set1_pd(65536.0)))) != 3) {
            for (auto& s : states_) s = _mm_setzero_pd();
            ++resets_;
            fb = _mm_setzero_pd();
        }

        const __m128d t = _mm_add_pd(x, fb);
        alignas(16) double tv[2];
        _mm_store_pd(tv, t);
        const double dl = tpdf(0);
        const double dr = tpdf(1);
        double ql = std::nearbyint(tv[0] + dl);
        double qr = std::nearbyint(tv[1] + dr);
        if (ql < min_code_ || ql > max_code_) { ++overloads_; ql = std::clamp(ql, min_code_, max_code_); }
        if (qr < min_code_ || qr > max_code_) { ++overloads_; qr = std::clamp(qr, min_code_, max_code_); }

        const __m128d q = _mm_setr_pd(ql, qr);
        __m128d e = _mm_sub_pd(q, t);
        for (unsigned i = 0; i < pairs_; ++i) {
            const __m128d v = _mm_add_pd(e, states_[2 * i]);
            states_[2 * i] = _mm_fnmadd_pd(_mm_set1_pd(a1_[i]), v,
                _mm_fmadd_pd(_mm_set1_pd(b1_[i]), e, states_[2 * i + 1]));
            states_[2 * i + 1] = _mm_fnmadd_pd(_mm_set1_pd(a2_[i]), v, e);
            e = v;
        }
        auto& last_state = states_[2 * pairs_];
        last_state = _mm_fmsub_pd(_mm_set1_pd(last_), _mm_add_pd(e, last_state), e);
        return {pack_code(ql), pack_code(qr)};
#else
        double fbl = 0.0, fbr = 0.0;
        for (unsigned i = 0; i < pairs_; ++i) {
            fbl += states_[2 * i].l;
            fbr += states_[2 * i].r;
        }
        fbl += states_[2 * pairs_].l;
        fbr += states_[2 * pairs_].r;
        if (!(fbl >= -65536.0 && fbl <= 65536.0 && fbr >= -65536.0 && fbr <= 65536.0)) {
            for (auto& s : states_) s = {0.0, 0.0};
            ++resets_;
            fbl = fbr = 0.0;
        }
        const double tl = xl + fbl, tr = xr + fbr;
        double ql = std::nearbyint(tl + tpdf(0));
        double qr = std::nearbyint(tr + tpdf(1));
        if (ql < min_code_ || ql > max_code_) { ++overloads_; ql = std::clamp(ql, min_code_, max_code_); }
        if (qr < min_code_ || qr > max_code_) { ++overloads_; qr = std::clamp(qr, min_code_, max_code_); }
        double el = ql - tl, er = qr - tr;
        for (unsigned i = 0; i < pairs_; ++i) {
            const double vl = el + states_[2 * i].l;
            const double vr = er + states_[2 * i].r;
            states_[2 * i].l = std::fma(b1_[i], el, states_[2 * i + 1].l) - a1_[i] * vl;
            states_[2 * i].r = std::fma(b1_[i], er, states_[2 * i + 1].r) - a1_[i] * vr;
            states_[2 * i + 1].l = el - a2_[i] * vl;
            states_[2 * i + 1].r = er - a2_[i] * vr;
            el = vl; er = vr;
        }
        auto& ls = states_[2 * pairs_];
        ls.l = last_ * (el + ls.l) - el;
        ls.r = last_ * (er + ls.r) - er;
        return {pack_code(ql), pack_code(qr)};
#endif
    }

    uint64_t overloads() const { return overloads_; }
    uint64_t resets() const { return resets_; }
    double peak() const { return peak_; }
    unsigned active_order() const { return order_; }

private:
    static constexpr unsigned max_pairs = 7; // up to 15th order (shaper-15)
    unsigned bits_, shift_;
    PcmShaper shaper_;
    double gain_, levels_, min_code_, max_code_;
    unsigned order_ = 0, pairs_ = 0;
    std::array<double, max_pairs> a1_{}, a2_{}, b1_{};
    double last_ = 0.0;
#if defined(__aarch64__)
    alignas(16) std::array<float64x2_t, 2 * max_pairs + 1> states_{};
#elif defined(__x86_64__) || defined(_M_X64)
    alignas(16) std::array<__m128d, 2 * max_pairs + 1> states_{};
#else
    std::array<Frame, 2 * max_pairs + 1> states_{};
#endif
    uint64_t seed_[2] = {0x9b27a14f6c3d8215ull, 0xd41e583b7a0f9623ull};
    double prev_u_[2] = {0.0, 0.0};
    uint64_t overloads_ = 0, resets_ = 0;
    double peak_ = 0.0;

    uint64_t random(unsigned ch) {
        constexpr uint64_t step[2] = {0x9e3779b97f4a7c15ull, 0xd1342543de82ef95ull};
        uint64_t z = (seed_[ch] += step[ch]);
        z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ull;
        z = (z ^ (z >> 27)) * 0x94d049bb133111ebull;
        return z ^ (z >> 31);
    }

    double tpdf(unsigned ch) {
        const uint64_t z = random(ch);
        const double u1 = static_cast<double>(static_cast<uint32_t>(z)) * 0x1p-32 - 0.5;
        const double u2 = static_cast<double>(static_cast<uint32_t>(z >> 32)) * 0x1p-32 - 0.5;
        return u1 + u2;
    }

    double shaped_tpdf(unsigned ch) {
        const double u = static_cast<double>(random(ch) >> 11) * 0x1p-53 - 0.5;
        const double d = u - prev_u_[ch];
        prev_u_[ch] = u;
        return d;
    }

    int32_t pack_code(double q) const {
        if (shift_ == 0) return static_cast<int32_t>(static_cast<int64_t>(q));
        return static_cast<int32_t>(static_cast<uint32_t>(static_cast<int32_t>(q)) << shift_);
    }

    int32_t quantize_plain(double x_lsb, unsigned ch) {
        double d = 0.0;
        if (shaper_ == PcmShaper::tpdf) d = tpdf(ch);
        else if (shaper_ == PcmShaper::shaped_tpdf) d = shaped_tpdf(ch);
        double q = std::nearbyint(x_lsb + d);
        if (q < min_code_ || q > max_code_) {
            ++overloads_;
            q = std::clamp(q, min_code_, max_code_);
        }
        return pack_code(q);
    }

    void init_ntf(unsigned rate) {
        if (shaper_ == PcmShaper::none || shaper_ == PcmShaper::tpdf || shaper_ == PcmShaper::shaped_tpdf) {
            order_ = 0;
            return;
        }
        unsigned target_order = shaper_ == PcmShaper::shaper15 ? 15u
                              : shaper_ == PcmShaper::shaper9  ? 9u
                                                               : 5u;
        if (target_order == 15 && rate < 352800) target_order = rate >= 176400 ? 9u : 5u;
        if (target_order == 9 && rate < 176400) target_order = 5u;
        if (rate < 88200) target_order = 3u;
        order_ = target_order;
        pairs_ = (order_ - 1) / 2;

        constexpr std::array<double, 1> nodes3 = {0.7745966692};
        constexpr std::array<double, 2> nodes5 = {0.5384693101, 0.9061798459};
        constexpr std::array<double, 4> nodes9 = {0.3242534234, 0.6133714327, 0.8360311073, 0.9681602395};
        constexpr std::array<double, 7> nodes15 = {
            0.2011940940, 0.3941513471, 0.5709721726, 0.7244177314,
            0.8482065834, 0.9372733924, 0.9879925180
        };

        const double zero_band = std::min(21500.0, 0.24 * static_cast<double>(rate));
        const double target_peak = order_ >= 15 ? 2.25
                                 : order_ >= 9  ? (rate >= 352800 ? 2.05 : 1.85)
                                 : order_ >= 5  ? (rate >= 176400 ? 1.80 : 1.60)
                                                : 1.45;

        constexpr double pi = std::numbers::pi;
        double numerator = 2.0;
        for (unsigned i = 0; i < pairs_; ++i) {
            const double node = order_ == 15 ? nodes15[i]
                              : order_ == 9  ? nodes9[i]
                              : order_ == 5  ? nodes5[i]
                                             : nodes3[i];
            const double angle = 2.0 * pi * zero_band * node / static_cast<double>(rate);
            b1_[i] = -2.0 * std::cos(angle);
            numerator *= 2.0 - b1_[i];
        }

        const auto poles = [&](double cutoff) {
            double denominator = 1.0;
            for (unsigned i = 0; i <= pairs_; ++i) {
                const double angle = pi * (2.0 * i + order_ + 1.0) / (2.0 * order_);
                const auto analog = std::polar(cutoff, angle);
                const auto pole = (1.0 + analog) / (1.0 - analog);
                if (i == pairs_) {
                    last_ = pole.real();
                    denominator *= 1.0 + last_;
                } else {
                    a1_[i] = -2.0 * pole.real();
                    a2_[i] = std::norm(pole);
                    denominator *= 1.0 - a1_[i] + a2_[i];
                }
            }
            return numerator / denominator;
        };

        double lo = 0.0, hi = 4.0;
        for (unsigned i = 0; i < 64; ++i) {
            const double mid = 0.5 * (lo + hi);
            if (poles(mid) < target_peak) lo = mid;
            else hi = mid;
        }
        poles(0.5 * (lo + hi));
    }
};

}

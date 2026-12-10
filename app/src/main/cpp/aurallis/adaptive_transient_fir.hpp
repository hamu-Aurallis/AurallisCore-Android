#pragma once
#include "nonuniform_fir.hpp"
#include "reference_fir.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>

namespace dsd {

// Design 4: Zero-phase, stereo-linked, block-size-invariant Transient-Adaptive Dual-Path 2x FIR.
// - Steady-state path: aura-dpss-gauss-long (1537 taps, anchor 768, -220 dB stopband, 1e-13 dB ripple)
// - Transient path:    aura-analog-nonring-gauss (129 taps, anchor 64 -> aligned to exact anchor 768, 5.47% overshoot, -135 dB)
// Uses the look-ahead already present in the steady-state anchor (384 input samples = 8.7 ms @ 44.1 kHz)
// to compute a symmetric zero-phase transientness envelope alpha[n] in [0, 1] with ZERO extra latency:
//   - Stationary signals (any sine, multitone, CCIF 19+20 kHz, sustained chords): alpha == 0.0 identically.
//   - Sharp transients (impulses, drum hits, step edges): alpha smoothly glides 0 -> 1 -> 0 centered on the peak.
class AdaptiveTransientFir {
public:
    AdaptiveTransientFir(ReferenceKernel steady, ReferenceKernel transient)
        : steady_fir_(steady.taps, 2, steady.anchor, 256),
          anchor_(steady.anchor),
          tr_half_(static_cast<unsigned>(transient.taps.size() / 2)),
          tr_in_half_(tr_half_ / 2),
          tr_even_(tr_in_half_ * 2 + 1),
          tr_odd_(tr_in_half_ * 2),
          t_emit_(steady.anchor) {
        for (size_t p = 0; p < tr_even_.size(); ++p) tr_even_[p] = transient.taps[2 * p];
        for (size_t p = 0; p < tr_odd_.size(); ++p) tr_odd_[p] = transient.taps[2 * p + 1];
        double sum = 0.;
        for (int d = -smooth_r; d <= smooth_r; ++d) {
            const double w = std::exp(-0.5 * (double(d) / smooth_sigma) * (double(d) / smooth_sigma));
            gauss_[static_cast<size_t>(d + smooth_r)] = w;
            sum += w;
        }
        for (auto& w : gauss_) w /= sum;
    }

    const std::vector<Frame>& run(std::span<const Frame> input) {
        // Append incoming input frames to our history buffer before running steady_fir_.
        hist_.insert(hist_.end(), input.begin(), input.end());
        const auto& steady_out = steady_fir_.run(input);
        output_.resize(steady_out.size());
        if (steady_out.empty()) return output_;

        const uint64_t u_first = t_emit_ - anchor_;
        const uint64_t u_last = u_first + steady_out.size() - 1;
        const int64_t k_min = static_cast<int64_t>(u_first / 2);
        const int64_t k_max = static_cast<int64_t>(u_last / 2) + 1;

        // Precompute stereo-linked transient energy e_inst over the exact required window.
        constexpr int64_t pad_raw = dilate_r + smooth_r;
        const int64_t e_lo = k_min - pad_raw - slow_r;
        const int64_t e_hi = k_max + pad_raw + slow_r;
        const size_t e_len = static_cast<size_t>(e_hi - e_lo + 1);
        prefix_.resize(e_len + 1);
        prefix_[0] = 0.;
        for (size_t i = 0; i < e_len; ++i) {
            const int64_t j = e_lo + static_cast<int64_t>(i);
            const Frame xm = at(j - 1);
            const Frame x0 = at(j);
            const Frame xp = at(j + 1);
            const double hpl = xp.l - 2. * x0.l + xm.l;
            const double hpr = xp.r - 2. * x0.r + xm.r;
            const double d1l = 0.5 * (xp.l - xm.l);
            const double d1r = 0.5 * (xp.r - xm.r);
            const double el = hpl * hpl + 0.25 * d1l * d1l;
            const double er = hpr * hpr + 0.25 * d1r * d1r;
            prefix_[i + 1] = prefix_[i] + std::max(el, er);
        }

        // Compute raw transientness over [k_min - pad_raw .. k_max + pad_raw]
        const int64_t r_lo = k_min - pad_raw;
        const int64_t r_hi = k_max + pad_raw;
        const size_t r_len = static_cast<size_t>(r_hi - r_lo + 1);
        raw_.resize(r_len);
        constexpr double inv_fast = 1. / double(2 * fast_r + 1);
        constexpr double inv_slow = 1. / double(2 * slow_r + 1);
        for (size_t i = 0; i < r_len; ++i) {
            const int64_t m = r_lo + static_cast<int64_t>(i);
            const size_t idx = static_cast<size_t>(m - e_lo);
            const double e_fast = (prefix_[idx + fast_r + 1] - prefix_[idx - fast_r]) * inv_fast;
            const double e_slow = (prefix_[idx + slow_r + 1] - prefix_[idx - slow_r]) * inv_slow;
            const double ratio = e_fast / (e_slow + 1e-16);
            const double t = std::clamp((ratio - 3.2) / (8.5 - 3.2), 0., 1.);
            raw_[i] = t * t * (3. - 2. * t);
        }

        // Symmetric max-dilation over +-dilate_r (preserves exact 0.0 on stationary signals!)
        const int64_t d_lo = k_min - smooth_r;
        const int64_t d_hi = k_max + smooth_r;
        const size_t d_len = static_cast<size_t>(d_hi - d_lo + 1);
        dilated_.resize(d_len);
        for (size_t i = 0; i < d_len; ++i) {
            const size_t center = static_cast<size_t>((d_lo + static_cast<int64_t>(i)) - r_lo);
            double mx = 0.;
            for (int64_t o = -dilate_r; o <= dilate_r; ++o)
                mx = std::max(mx, raw_[center + static_cast<size_t>(o)]);
            dilated_[i] = mx;
        }

        // Zero-phase Gaussian smooth over +-smooth_r -> alpha_[k - k_min]
        const size_t a_len = static_cast<size_t>(k_max - k_min + 1);
        alpha_.resize(a_len);
        bool any_active = false;
        for (size_t i = 0; i < a_len; ++i) {
            const size_t center = static_cast<size_t>((k_min + static_cast<int64_t>(i)) - d_lo);
            double s = 0.;
            for (int d = -smooth_r; d <= smooth_r; ++d)
                s += gauss_[static_cast<size_t>(d + smooth_r)] * dilated_[center + static_cast<size_t>(d)];
            alpha_[i] = s;
            any_active |= (s > 0.);
        }

        if (!any_active) {
            std::copy(steady_out.begin(), steady_out.end(), output_.begin());
        } else {
            for (size_t idx = 0; idx < steady_out.size(); ++idx) {
                const uint64_t u = u_first + idx;
                const int64_t k = static_cast<int64_t>(u / 2);
                const bool odd = (u & 1u) != 0;
                const double a = odd
                    ? 0.5 * (alpha_[static_cast<size_t>(k - k_min)] + alpha_[static_cast<size_t>(k + 1 - k_min)])
                    : alpha_[static_cast<size_t>(k - k_min)];
                if (a <= 0.) {
                    output_[idx] = steady_out[idx];
                    continue;
                }
                const Frame tr = odd ? eval_odd(k) : eval_even(k);
                const Frame st = steady_out[idx];
                output_[idx] = {st.l + a * (tr.l - st.l), st.r + a * (tr.r - st.r)};
            }
        }

        t_emit_ += steady_out.size();

        // Trim input history no longer needed by future blocks.
        const int64_t keep_from = k_max - (pad_raw + slow_r + 8);
        if (keep_from > hist_base_) {
            const size_t drop = std::min<size_t>(hist_.size(), static_cast<size_t>(keep_from - hist_base_));
            hist_.erase(hist_.begin(), hist_.begin() + drop);
            hist_base_ += static_cast<int64_t>(drop);
        }
        return output_;
    }

private:
    static constexpr int64_t fast_r = 4;
    static constexpr int64_t slow_r = 96;
    static constexpr int64_t dilate_r = 24;
    static constexpr int smooth_r = 12;
    static constexpr double smooth_sigma = 4.0;

    Frame at(int64_t j) const {
        if (j < hist_base_) return {0., 0.};
        const size_t idx = static_cast<size_t>(j - hist_base_);
        return idx < hist_.size() ? hist_[idx] : Frame{0., 0.};
    }

    Frame eval_even(int64_t k) const {
        double sl = 0., sr = 0.;
        const int64_t top = k + static_cast<int64_t>(tr_in_half_);
        for (size_t p = 0; p < tr_even_.size(); ++p) {
            const Frame f = at(top - static_cast<int64_t>(p));
            const double w = tr_even_[p];
            sl += w * f.l;
            sr += w * f.r;
        }
        return {sl, sr};
    }

    Frame eval_odd(int64_t k) const {
        double sl = 0., sr = 0.;
        const int64_t top = k + static_cast<int64_t>(tr_in_half_);
        for (size_t p = 0; p < tr_odd_.size(); ++p) {
            const Frame f = at(top - static_cast<int64_t>(p));
            const double w = tr_odd_[p];
            sl += w * f.l;
            sr += w * f.r;
        }
        return {sl, sr};
    }

    NonuniformFir steady_fir_;
    unsigned anchor_, tr_half_, tr_in_half_;
    std::vector<double> tr_even_, tr_odd_;
    std::array<double, 2 * smooth_r + 1> gauss_{};
    std::vector<Frame> hist_, output_;
    int64_t hist_base_ = 0;
    uint64_t t_emit_ = 0;
    std::vector<double> prefix_, raw_, dilated_, alpha_;
};

} // namespace dsd

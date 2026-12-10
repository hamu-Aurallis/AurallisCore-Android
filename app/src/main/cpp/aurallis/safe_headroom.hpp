#pragma once
#include "dsp.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) || defined(_M_X64)
#include <immintrin.h>
#endif

namespace dsd {
class SafeHeadroom {
public:
    SafeHeadroom(unsigned bit_rate, double threshold)
        : attack_(std::max(1u, static_cast<unsigned>(std::ceil(.002 * bit_rate / block)))),
          hold_limit_(static_cast<unsigned>(std::ceil(.050 * bit_rate / block))),
          release_(1. - std::exp(-double(block) / (.100 * bit_rate))),
          threshold_(threshold), queue_(attack_ + 1) {}

    template<class Sink> void run(std::span<const Frame> input, Sink&& emit) {
        size_t at = 0;
        while (at < input.size()) {
            auto& tail = queue_[(read_ + queued_) % queue_.size()];
            const auto count = std::min(block - used_, input.size() - at);
            std::copy_n(input.begin() + at, count, tail.frames.begin() + used_);
            used_ += count;
            at += count;
            if (used_ != block) continue;

            const auto peak = peak_of(tail.frames);
            peak_ = std::max(peak_, peak);
            live_peak_ = std::max(live_peak_, peak);
            tail.ceiling = peak > threshold_ ? threshold_ / peak : 1.;
            used_ = 0;
            if (++queued_ > attack_) publish(emit);
        }
    }
    double peak() const { return peak_; }
    double reduction_db() const { return minimum_ < 1. ? -20. * std::log10(minimum_) : 0.; }
    void take_live(double& out_peak, double& out_gr_db) {
        out_peak = live_peak_;
        out_gr_db = live_min_gain_ < 1. ? -20. * std::log10(live_min_gain_) : 0.;
        live_peak_ = 0.;
        live_min_gain_ = 1.;
    }

private:
    static constexpr size_t block = 512;
    struct Slot { std::array<Frame, block> frames; double ceiling = 1.; };
    unsigned attack_, hold_limit_, hold_ = 0;
    double release_, threshold_, gain_ = 1., minimum_ = 1., peak_ = 0.;
    double live_peak_ = 0., live_min_gain_ = 1.;
    size_t read_ = 0, queued_ = 0, used_ = 0;
    std::vector<Slot> queue_;
    Slot pending_;
    double pending_start_ = 1., pending_end_ = 1., pending_slope_ = 0.;
    bool pending_ready_ = false;

    static double peak_of(const std::array<Frame, block>& frames) {
#if defined(__aarch64__)
        const float64x2_t zero = vdupq_n_f64(0.0);
        float64x2_t maximum = zero;
        for (const auto& frame : frames) {
            const float64x2_t x = vld1q_f64(&frame.l);
            const float64x2_t absolute = vabsq_f64(x);
            const uint64x2_t finite = vceqq_f64(vsubq_f64(x, x), zero);
            maximum = vmaxq_f64(maximum, vbslq_f64(finite, absolute, zero));
        }
        return std::max(vgetq_lane_f64(maximum, 0), vgetq_lane_f64(maximum, 1));
#elif defined(__x86_64__) || defined(_M_X64)
        __m128d maximum = _mm_setzero_pd();
        for (const auto& frame : frames) {
            const auto x = _mm_loadu_pd(&frame.l);
            const auto absolute = _mm_andnot_pd(_mm_set1_pd(-0.), x);
            maximum = _mm_max_pd(maximum, _mm_and_pd(absolute,
                _mm_cmpord_pd(_mm_sub_pd(x, x), _mm_setzero_pd())));
        }
        return _mm_cvtsd_f64(_mm_max_sd(maximum, _mm_unpackhi_pd(maximum, maximum)));
#else
        double maximum = 0.0;
        for (const auto& frame : frames) {
            if (std::isfinite(frame.l)) maximum = std::max(maximum, std::abs(frame.l));
            if (std::isfinite(frame.r)) maximum = std::max(maximum, std::abs(frame.r));
        }
        return maximum;
#endif
    }

    static double tangent(double before, double after) {
        return before * after > 0 ? 2. * before * after / (before + after) : 0.;
    }

    template<class Sink> void publish(Sink& emit) {
        const auto& front = queue_[read_];
        const auto& next = queue_[(read_ + 1) % queue_.size()];
        const double start = std::min(gain_, front.ceiling);
        double slope = 0.;
        bool future_peak = false;
        for (size_t step = 1; step < queued_; ++step) {
            const auto ceiling = queue_[(read_ + step) % queue_.size()].ceiling;
            slope = std::min(slope, (ceiling - start) / step);
            future_peak |= ceiling < 1.;
        }
        if (future_peak || front.ceiling < 1.) hold_ = hold_limit_;
        else if (hold_) --hold_;
        const double planned = slope < 0 ? start + slope : hold_ ? start : start + (1. - start) * release_;
        const double end = std::min({front.ceiling, next.ceiling, planned});
        minimum_ = std::min({minimum_, start, end});
        live_min_gain_ = std::min({live_min_gain_, start, end});

        const double delta = pending_end_ - pending_start_;
        const double slope_at_knot = tangent(delta, end - start);
        if (pending_ready_) {
            if (pending_start_ == 1. && pending_end_ == 1.) {
                for (const auto& frame : pending_.frames) emit(frame);
            } else {
                const double quadratic = 3 * delta - 2 * pending_slope_ - slope_at_knot;
                const double cubic = -2 * delta + pending_slope_ + slope_at_knot;
                for (size_t i = 0; i < block; ++i) {
                    const double t = double(i + 1) / block;
                    const double gain = pending_start_ + t * (pending_slope_ + t * (quadratic + t * cubic));
                    emit(Frame{pending_.frames[i].l * gain, pending_.frames[i].r * gain});
                }
            }
        }
        pending_ = front;
        pending_start_ = start;
        pending_end_ = end;
        pending_slope_ = slope_at_knot;
        pending_ready_ = true;
        gain_ = end;
        read_ = (read_ + 1) % queue_.size();
        --queued_;
    }
};
}

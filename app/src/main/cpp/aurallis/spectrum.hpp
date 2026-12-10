#pragma once

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <mutex>
#include <span>
#include <string>
#include <vector>

#include "dsp.hpp"

namespace dsd {

// Lightweight, zero-allocation real-time 32-band FFT spectrum & stereo peak analyzer.
// Audio is pushed from DspWorker (post Pre-DSP, even in 250 ms segment-parallel bursts)
// into a lock-protected audio-time FIFO, and consumed/FFT'd at a steady 40 Hz (25 ms)
// cadence on the stream() polling thread so the UI spectrum never stutters or stalls.
class RealtimeSpectrum {
public:
    static constexpr size_t kFftSize = 2048;
    static constexpr size_t kBands = 32;
    static constexpr double kMinFreq = 24.0;
    static constexpr double kMaxFreq = 20000.0;
    static constexpr double kFloorDb = -78.0;
    static constexpr size_t kFifoCap = 131072; // ~2.73 s at 48 kHz, ~2.97 s at 44.1 kHz
    static constexpr int kEmitIntervalMs = 25; // 40 Hz steady emission

    RealtimeSpectrum() : fifo_(kFifoCap) {
        constexpr double two_pi = 6.28318530717958647692;
        for (size_t i = 0; i < kFftSize; ++i) {
            window_[i] = static_cast<float>(0.5 * (1.0 - std::cos(two_pi * double(i) / double(kFftSize - 1))));
        }
        // Precompute bit-reversal table and twiddle factors for radix-2 DIT FFT
        for (size_t i = 0; i < kFftSize; ++i) {
            size_t x = i, r = 0;
            for (size_t b = 1; b < kFftSize; b <<= 1) {
                r = (r << 1) | (x & 1u);
                x >>= 1;
            }
            bitrev_[i] = static_cast<uint16_t>(r);
        }
        for (size_t i = 0; i < kFftSize / 2; ++i) {
            const double angle = -two_pi * double(i) / double(kFftSize);
            twiddle_re_[i] = static_cast<float>(std::cos(angle));
            twiddle_im_[i] = static_cast<float>(std::sin(angle));
        }
        // Precompute logarithmic band edge frequencies (32 bands from 24 Hz to 20 kHz)
        const double ratio = kMaxFreq / kMinFreq;
        for (size_t b = 0; b <= kBands; ++b) {
            band_edges_[b] = kMinFreq * std::pow(ratio, double(b) / double(kBands));
        }
        pop_buf_.reserve(8192);
        line_.reserve(256);
        last_emit_ = Clock::now();
    }

    void reset() {
        std::lock_guard<std::mutex> guard(mutex_);
        fifo_read_ = 0;
        fifo_write_ = 0;
        fifo_count_ = 0;
        dec_acc_ = 0.0;
        dec_peak_l_ = 0.0;
        dec_peak_r_ = 0.0;
        dec_count_ = 0;
        eff_rate_ = 0.0;
        active_ = false;
        ++reset_gen_;
    }

    void push(unsigned sample_rate, std::span<const Frame> frames, double out_gain = 1.0) {
        if (!sample_rate || frames.empty()) return;
        const unsigned dec = std::max(1u, sample_rate / 48000u);
        const double next_eff = double(sample_rate) / double(dec);
        const double g = std::max(0.0, out_gain);
        const auto now = Clock::now();

        std::lock_guard<std::mutex> guard(mutex_);
        if (std::abs(next_eff - eff_rate_) > 1.0) {
            fifo_read_ = 0;
            fifo_write_ = 0;
            fifo_count_ = 0;
            dec_acc_ = 0.0;
            dec_peak_l_ = 0.0;
            dec_peak_r_ = 0.0;
            dec_count_ = 0;
            eff_rate_ = next_eff;
            ++reset_gen_;
        }
        active_ = true;
        last_audio_ = now;

        for (const auto& f : frames) {
            const double al = std::abs(f.l) * g;
            const double ar = std::abs(f.r) * g;
            const double mono = g > 0.0 ? (0.5 * (f.l + f.r)) : 0.0;
            if (dec == 1u) {
                enqueue_locked(static_cast<float>(mono), static_cast<float>(al), static_cast<float>(ar));
            } else {
                dec_acc_ += mono;
                if (al > dec_peak_l_) dec_peak_l_ = al;
                if (ar > dec_peak_r_) dec_peak_r_ = ar;
                if (++dec_count_ >= dec) {
                    enqueue_locked(static_cast<float>(dec_acc_ / double(dec)),
                                   static_cast<float>(dec_peak_l_),
                                   static_cast<float>(dec_peak_r_));
                    dec_acc_ = 0.0;
                    dec_peak_l_ = 0.0;
                    dec_peak_r_ = 0.0;
                    dec_count_ = 0;
                }
            }
        }
    }

    // Call periodically from stream() 1 ms loop; emits compact @spec line at steady ~40 Hz.
    // Format: @spec\t<delay_ms>,<L>,<R>,<b0>,...,<b31>,<dbLx10>,<dbRx10>,<ovrMask>
    template <typename EmitFn>
    void maybe_emit_with(EmitFn&& emit, int downstream_delay_ms = 0, bool output_started = true) {
        const auto now = Clock::now();
        if (now - last_emit_ < std::chrono::milliseconds(kEmitIntervalMs)) return;
        const double dt_sec = std::clamp(std::chrono::duration<double>(now - last_emit_).count(), 0.012, 0.060);

        double eff_rate = 0.0;
        double rem_fifo_ms = 0.0;
        bool emit_zero = false;
        pop_buf_.clear();

        {
            std::lock_guard<std::mutex> guard(mutex_);
            if (reset_gen_ != last_seen_reset_gen_) {
                last_seen_reset_gen_ = reset_gen_;
                ring_.fill(0.0f);
                write_pos_ = 0;
                filled_ = 0;
                delay_init_ = false;
                smooth_delay_ = 0.0;
                sent_zero_ = true;
            }
            if (!active_) {
                last_emit_ = now;
                return;
            }
            eff_rate = eff_rate_;
            if (eff_rate <= 0.0) {
                last_emit_ = now;
                return;
            }

            if (fifo_count_ == 0) {
                last_emit_ = now;
                if (now - last_audio_ > std::chrono::milliseconds(600)) {
                    if (!sent_zero_) {
                        emit_zero = true;
                        sent_zero_ = true;
                    }
                }
            } else {
                const double fifo_sec = double(fifo_count_) / eff_rate;
                // Hold off consuming initial pre-buffer until DAC actually starts playing
                // (unless FIFO gets deep enough that we should begin draining).
                if (!output_started && fifo_sec < 1.5) {
                    last_emit_ = now;
                    return;
                }

                // Gentle rate adjustment if FIFO accumulates deeply (e.g., after large pre-buffering)
                // while staying strictly 1.0x during normal and 250 ms segment-parallel operation.
                double rate_scale = 1.0;
                if (fifo_sec > 1.8) rate_scale = 1.15;
                else if (fifo_sec > 1.2) rate_scale = 1.08;

                const size_t desired = std::clamp<size_t>(
                    static_cast<size_t>(std::lround(eff_rate * dt_sec * rate_scale)),
                    64u, 8192u);
                const size_t min_slice = std::max<size_t>(64u, static_cast<size_t>(eff_rate * 0.010));
                if (fifo_count_ < min_slice && (now - last_audio_) < std::chrono::milliseconds(50)) {
                    // Wait a few milliseconds for the next audio block rather than emitting a tiny slice.
                    return;
                }

                const size_t take = std::min(fifo_count_, desired);
                pop_buf_.resize(take);
                for (size_t i = 0; i < take; ++i) {
                    pop_buf_[i] = fifo_[fifo_read_];
                    fifo_read_ = (fifo_read_ + 1u) & (kFifoCap - 1u);
                }
                fifo_count_ -= take;
                rem_fifo_ms = 1000.0 * double(fifo_count_) / eff_rate;
                last_emit_ = now;
                sent_zero_ = false;
            }
        }

        if (emit_zero) {
            const int clamped_delay = std::clamp(downstream_delay_ms, 0, 7000);
            line_.clear();
            line_ += "@spec\t";
            line_ += std::to_string(clamped_delay);
            line_ += ",0,0";
            for (size_t b = 0; b < kBands; ++b) line_ += ",0";
            line_ += ",-999,-999,0\n";
            emit(line_);
            return;
        }
        if (pop_buf_.empty()) return;

        double peak_l = 0.0;
        double peak_r = 0.0;
        bool ovr_l = false;
        bool ovr_r = false;
        for (const auto& s : pop_buf_) {
            if (s.peak_l > peak_l) peak_l = s.peak_l;
            if (s.peak_r > peak_r) peak_r = s.peak_r;
            if (s.peak_l >= 0.9999f) ovr_l = true;
            if (s.peak_r >= 0.9999f) ovr_r = true;
            ring_[write_pos_] = s.mono;
            write_pos_ = (write_pos_ + 1u) & (kFftSize - 1u);
            if (filled_ < kFftSize) ++filled_;
        }
        if (filled_ < 256) return;

        // Copy latest kFftSize samples with Hann window into bit-reversed FFT buffer
        const size_t start = write_pos_;
        for (size_t i = 0; i < kFftSize; ++i) {
            const float sample = ring_[(start + i) & (kFftSize - 1u)] * window_[i];
            const uint16_t rev = bitrev_[i];
            re_[rev] = sample;
            im_[rev] = 0.0f;
        }

        // Iterative radix-2 Cooley-Tukey FFT
        for (size_t len = 2; len <= kFftSize; len <<= 1) {
            const size_t half = len >> 1;
            const size_t step = kFftSize / len;
            for (size_t i = 0; i < kFftSize; i += len) {
                for (size_t j = 0; j < half; ++j) {
                    const float wr = twiddle_re_[j * step];
                    const float wi = twiddle_im_[j * step];
                    const size_t u = i + j;
                    const size_t v = u + half;
                    const float tr = re_[v] * wr - im_[v] * wi;
                    const float ti = re_[v] * wi + im_[v] * wr;
                    re_[v] = re_[u] - tr;
                    im_[v] = im_[u] - ti;
                    re_[u] += tr;
                    im_[u] += ti;
                }
            }
        }

        // Remaining speaker delay = downstream pipeline delay minus unconsumed FIFO depth.
        const int raw_delay = std::clamp(downstream_delay_ms - static_cast<int>(std::lround(rem_fifo_ms)), 0, 7000);
        if (!delay_init_ || std::abs(double(raw_delay) - smooth_delay_) > 350.0) {
            smooth_delay_ = double(raw_delay);
            delay_init_ = true;
        } else {
            smooth_delay_ += 0.15 * (double(raw_delay) - smooth_delay_);
        }
        const int emitted_delay = std::clamp(static_cast<int>(std::lround(smooth_delay_)), 0, 7000);

        // Hann coherent gain normalization: 2 / (0.5 * N) = 4 / N
        const double norm = 4.0 / double(kFftSize);
        const double bin_hz = eff_rate / double(kFftSize);
        const size_t max_bin = kFftSize / 2 - 1;

        const int lvl_l = to_level(peak_l);
        const int lvl_r = to_level(peak_r);
        const int db_l_x10 = to_db_x10(peak_l);
        const int db_r_x10 = to_db_x10(peak_r);
        const int ovr_mask = (ovr_l ? 1 : 0) | (ovr_r ? 2 : 0);

        line_.clear();
        line_ += "@spec\t";
        line_ += std::to_string(emitted_delay);
        line_ += ',';
        line_ += std::to_string(lvl_l);
        line_ += ',';
        line_ += std::to_string(lvl_r);

        for (size_t b = 0; b < kBands; ++b) {
            const double f0 = band_edges_[b];
            const double f1 = band_edges_[b + 1];
            const double fc = std::sqrt(f0 * f1);
            size_t k0 = static_cast<size_t>(std::floor(f0 / bin_hz));
            size_t k1 = static_cast<size_t>(std::ceil(f1 / bin_hz));
            k0 = std::clamp<size_t>(k0, 1u, max_bin);
            k1 = std::clamp<size_t>(k1, k0, max_bin);

            // Peak-weighted RMS blend gives crisp transients without noisy jitter
            double sum_sq = 0.0;
            double max_mag = 0.0;
            for (size_t k = k0; k <= k1; ++k) {
                const double mag = std::hypot(double(re_[k]), double(im_[k])) * norm;
                sum_sq += mag * mag;
                if (mag > max_mag) max_mag = mag;
            }
            const double rms = std::sqrt(sum_sq / double(k1 - k0 + 1u));
            const double mag = 0.65 * max_mag + 0.35 * rms;
            // Subtle +2.8 dB/decade perceptual tilt above 250 Hz (classic audiophile RTA visual balance)
            const double tilt_db = fc > 250.0 ? 2.8 * std::log10(fc / 250.0) : 0.0;
            const double db = (mag > 1e-12 ? 20.0 * std::log10(mag) : -120.0) + tilt_db;
            const int pct = std::clamp<int>(static_cast<int>(std::lround((db - kFloorDb) / (-kFloorDb) * 99.0)), 0, 99);
            last_snapshot_[3 + b] = pct;
            line_ += ',';
            line_ += std::to_string(pct);
        }
        line_ += ',';
        line_ += std::to_string(db_l_x10);
        line_ += ',';
        line_ += std::to_string(db_r_x10);
        line_ += ',';
        line_ += std::to_string(ovr_mask);
        line_ += '\n';
        last_snapshot_[0] = emitted_delay;
        last_snapshot_[1] = lvl_l;
        last_snapshot_[2] = lvl_r;
        last_snapshot_[35] = db_l_x10;
        last_snapshot_[36] = db_r_x10;
        last_snapshot_[37] = ovr_mask;
        emit(line_);
    }

    bool poll_snapshot(int out38[38], int downstream_delay_ms = 0, bool output_started = true) {
        bool updated = false;
        maybe_emit_with([&](const std::string& line) {
            if (line.starts_with("@spec\t0,0,0,0,0")) {
                std::fill(last_snapshot_.begin(), last_snapshot_.end(), 0);
                last_snapshot_[35] = -999;
                last_snapshot_[36] = -999;
            }
            updated = true;
        }, downstream_delay_ms, output_started);
        std::copy(last_snapshot_.begin(), last_snapshot_.end(), out38);
        return updated;
    }

    void maybe_emit(std::ostream& out, int downstream_delay_ms = 0, bool output_started = true) {
        maybe_emit_with([&](const std::string& line) { out << line; }, downstream_delay_ms, output_started);
    }

private:
    using Clock = std::chrono::steady_clock;

    struct Sample {
        float mono = 0.0f;
        float peak_l = 0.0f;
        float peak_r = 0.0f;
    };

    void enqueue_locked(float mono, float peak_l, float peak_r) {
        if (fifo_count_ == kFifoCap) {
            fifo_read_ = (fifo_read_ + 1u) & (kFifoCap - 1u);
            --fifo_count_;
        }
        fifo_[fifo_write_] = {mono, peak_l, peak_r};
        fifo_write_ = (fifo_write_ + 1u) & (kFifoCap - 1u);
        ++fifo_count_;
    }

    static int to_level(double peak) {
        if (peak <= 1e-12) return 0;
        const double db = 20.0 * std::log10(peak);
        return std::clamp<int>(static_cast<int>(std::lround((db + 60.0) / 60.0 * 99.0)), 0, 99);
    }

    static int to_db_x10(double peak) {
        if (peak <= 1e-5) return -999;
        return std::clamp<int>(static_cast<int>(std::lround(200.0 * std::log10(peak))), -960, 240);
    }

    std::array<float, kFftSize> window_{};
    std::array<uint16_t, kFftSize> bitrev_{};
    std::array<float, kFftSize / 2> twiddle_re_{};
    std::array<float, kFftSize / 2> twiddle_im_{};
    std::array<double, kBands + 1> band_edges_{};

    // Shared producer (DspWorker) / consumer (stream) state
    std::mutex mutex_;
    std::vector<Sample> fifo_;
    size_t fifo_read_ = 0;
    size_t fifo_write_ = 0;
    size_t fifo_count_ = 0;
    double dec_acc_ = 0.0;
    double dec_peak_l_ = 0.0;
    double dec_peak_r_ = 0.0;
    unsigned dec_count_ = 0;
    double eff_rate_ = 0.0;
    bool active_ = false;
    uint64_t reset_gen_ = 0;
    Clock::time_point last_audio_{};

    // Consumer-only state (touched solely on stream() thread)
    std::array<float, kFftSize> ring_{};
    std::array<float, kFftSize> re_{};
    std::array<float, kFftSize> im_{};
    std::vector<Sample> pop_buf_;
    size_t write_pos_ = 0;
    size_t filled_ = 0;
    uint64_t last_seen_reset_gen_ = 0;
    bool sent_zero_ = true;
    bool delay_init_ = false;
    double smooth_delay_ = 0.0;
    Clock::time_point last_emit_{};
    std::string line_;
    std::array<int, 38> last_snapshot_{};
};

} // namespace dsd

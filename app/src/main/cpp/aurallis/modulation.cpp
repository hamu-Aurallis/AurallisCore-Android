#include "modulation.hpp"
#include "noise_transfer.hpp"
#include "realtime_qos.hpp"

#include <atomic>
#include <algorithm>
#include <array>
#include <bit>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstddef>
#include <cstdint>
#include <exception>
#include <functional>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <thread>
#include <utility>
#include <vector>

#if defined(__aarch64__)
#include <arm_neon.h>
#elif defined(__x86_64__) || defined(_M_X64)
#include <immintrin.h>
#endif

namespace dsd {
namespace {

// Lightweight stereo FP64 5th/7th-order SDM modulator (sdm5-* / sdm7-*) for Android ARM64 NEON.
class Modulator {
public:
    Modulator(NoiseShaper preset, unsigned bit_rate, double gain)
        : transfer_(preset, bit_rate),
          dither_(preset.dither),
#if defined(__aarch64__)
          gain_(vdupq_n_f64(gain * preset.drive)),
          maximum_(vdupq_n_f64(preset.clamp_limit)),
          minimum_(vdupq_n_f64(-preset.clamp_limit)),
          max_pcm_(vdupq_n_f64(0.0))
#elif defined(__x86_64__) || defined(_M_X64)
          gain_(_mm_set1_pd(gain * preset.drive)),
          maximum_(_mm_set1_pd(preset.clamp_limit)),
          minimum_(_mm_set1_pd(-preset.clamp_limit)),
          max_pcm_(_mm_setzero_pd())
#else
          gain_(gain * preset.drive),
          maximum_(preset.clamp_limit),
          minimum_(-preset.clamp_limit),
          max_pcm_(0.0)
#endif
    {}

    uint32_t bit(Frame input) {
#if defined(__aarch64__)
        const float64x2_t zero = vdupq_n_f64(0.0);
        const float64x2_t pcm = vld1q_f64(&input.l);
        const float64x2_t absolute = vabsq_f64(pcm);
        const uint64x2_t finite = vceqq_f64(vsubq_f64(pcm, pcm), zero);
        max_pcm_ = vmaxq_f64(max_pcm_, vbslq_f64(finite, absolute, zero));
        const float64x2_t x = vmulq_f64(vbslq_f64(finite, pcm, zero), gain_);
        const uint64x2_t ov = vorrq_u64(vcgtq_f64(x, maximum_), vcltq_f64(x, minimum_));
        if (vgetq_lane_u64(ov, 0)) ++overloads;
        if (vgetq_lane_u64(ov, 1)) ++overloads;

        float64x2_t feedback = vaddq_f64(states_[0], states_[2]);
        feedback = vaddq_f64(feedback, transfer_.pairs == 3 ? vaddq_f64(states_[4], states_[6]) : states_[4]);
        const float64x2_t t = vaddq_f64(vminq_f64(maximum_, vmaxq_f64(minimum_, x)), feedback);
        const uint64x2_t safe = vandq_u64(vcgeq_f64(t, vdupq_n_f64(-8.0)), vcleq_f64(t, vdupq_n_f64(8.0)));
        if ((vgetq_lane_u64(safe, 0) & vgetq_lane_u64(safe, 1)) == 0) {
            for (auto& state : states_) state = zero;
            ++resets;
            return (sequence_++ & 1) ? 3u : 0u;
        }
        float64x2_t u = t;
        if (dither_ != 0.0) {
            const double nv[2] = {noise(0), noise(1)};
            u = vaddq_f64(t, vld1q_f64(nv));
        }
        const uint64x2_t positive = vcgeq_f64(u, zero);
        const float64x2_t quantized = vbslq_f64(positive, vdupq_n_f64(1.0), vdupq_n_f64(-1.0));
        float64x2_t e = vsubq_f64(quantized, t);
        for (unsigned i = 0; i < transfer_.pairs; ++i) {
            const float64x2_t v = vaddq_f64(e, states_[2 * i]);
            const float64x2_t tmp = vfmaq_f64(states_[2 * i + 1], vdupq_n_f64(transfer_.b1[i]), e);
            states_[2 * i] = vfmsq_f64(tmp, vdupq_n_f64(transfer_.a1[i]), v);
            states_[2 * i + 1] = vfmsq_f64(e, vdupq_n_f64(transfer_.a2[i]), v);
            e = v;
        }
        auto& last = states_[2 * transfer_.pairs];
        last = vfmaq_f64(vnegq_f64(e), vdupq_n_f64(transfer_.last), vaddq_f64(e, last));
        const uint32_t b0 = vgetq_lane_u64(positive, 0) ? 1u : 0u;
        const uint32_t b1 = vgetq_lane_u64(positive, 1) ? 2u : 0u;
        return b0 | b1;
#elif defined(__x86_64__) || defined(_M_X64)
        const auto pcm = _mm_loadu_pd(&input.l);
        const auto absolute = _mm_andnot_pd(_mm_set1_pd(-0.), pcm);
        const auto finite = _mm_cmpord_pd(_mm_sub_pd(pcm, pcm), _mm_setzero_pd());
        max_pcm_ = _mm_max_pd(max_pcm_, _mm_and_pd(absolute, finite));
        const auto x = _mm_mul_pd(_mm_and_pd(pcm, finite), gain_);
        overloads += std::popcount(static_cast<unsigned>(_mm_movemask_pd(
            _mm_or_pd(_mm_cmpgt_pd(x, maximum_), _mm_cmplt_pd(x, minimum_)))));
        auto feedback = _mm_add_pd(states_[0], states_[2]);
        feedback = _mm_add_pd(feedback, transfer_.pairs == 3 ? _mm_add_pd(states_[4], states_[6]) : states_[4]);
        const auto t = _mm_add_pd(_mm_min_pd(maximum_, _mm_max_pd(minimum_, x)), feedback);
        if (_mm_movemask_pd(_mm_and_pd(_mm_cmpge_pd(t, _mm_set1_pd(-8.)),
                                       _mm_cmple_pd(t, _mm_set1_pd(8.)))) != 3) {
            for (auto& state : states_) state = _mm_setzero_pd();
            ++resets;
            return (sequence_++ & 1) ? 3u : 0u;
        }
        const auto u = dither_ == 0 ? t : _mm_add_pd(t, _mm_setr_pd(noise(0), noise(1)));
        const auto positive = _mm_cmpge_pd(u, _mm_setzero_pd());
        const auto quantized = _mm_blendv_pd(_mm_set1_pd(-1), _mm_set1_pd(1), positive);
        auto e = _mm_sub_pd(quantized, t);
        for (unsigned i = 0; i < transfer_.pairs; ++i) {
            const auto v = _mm_add_pd(e, states_[2 * i]);
            states_[2 * i] = _mm_fnmadd_pd(_mm_set1_pd(transfer_.a1[i]), v,
                _mm_fmadd_pd(_mm_set1_pd(transfer_.b1[i]), e, states_[2 * i + 1]));
            states_[2 * i + 1] = _mm_fnmadd_pd(_mm_set1_pd(transfer_.a2[i]), v, e);
            e = v;
        }
        auto& last = states_[2 * transfer_.pairs];
        last = _mm_fmsub_pd(_mm_set1_pd(transfer_.last), _mm_add_pd(e, last), e);
        return static_cast<uint32_t>(_mm_movemask_pd(positive));
#else
        const double pl = std::isfinite(input.l) ? input.l : 0.0;
        const double pr = std::isfinite(input.r) ? input.r : 0.0;
        max_pcm_ = std::max({max_pcm_, std::abs(pl), std::abs(pr)});
        const double xl = pl * gain_, xr = pr * gain_;
        if (xl > maximum_ || xl < minimum_) ++overloads;
        if (xr > maximum_ || xr < minimum_) ++overloads;
        double fbl = states_[0].l + states_[2].l + states_[4].l + (transfer_.pairs == 3 ? states_[6].l : 0.0);
        double fbr = states_[0].r + states_[2].r + states_[4].r + (transfer_.pairs == 3 ? states_[6].r : 0.0);
        const double tl = std::clamp(xl, minimum_, maximum_) + fbl;
        const double tr = std::clamp(xr, minimum_, maximum_) + fbr;
        if (!(tl >= -8.0 && tl <= 8.0 && tr >= -8.0 && tr <= 8.0)) {
            for (auto& state : states_) state = {0.0, 0.0};
            ++resets;
            return (sequence_++ & 1) ? 3u : 0u;
        }
        const double ul = dither_ == 0.0 ? tl : tl + noise(0);
        const double ur = dither_ == 0.0 ? tr : tr + noise(1);
        const bool pos_l = ul >= 0.0, pos_r = ur >= 0.0;
        double el = (pos_l ? 1.0 : -1.0) - tl;
        double er = (pos_r ? 1.0 : -1.0) - tr;
        for (unsigned i = 0; i < transfer_.pairs; ++i) {
            const double vl = el + states_[2 * i].l;
            const double vr = er + states_[2 * i].r;
            states_[2 * i].l = std::fma(transfer_.b1[i], el, states_[2 * i + 1].l) - transfer_.a1[i] * vl;
            states_[2 * i].r = std::fma(transfer_.b1[i], er, states_[2 * i + 1].r) - transfer_.a1[i] * vr;
            states_[2 * i + 1].l = el - transfer_.a2[i] * vl;
            states_[2 * i + 1].r = er - transfer_.a2[i] * vr;
            el = vl; er = vr;
        }
        auto& last = states_[2 * transfer_.pairs];
        last.l = transfer_.last * (el + last.l) - el;
        last.r = transfer_.last * (er + last.r) - er;
        return (pos_l ? 1u : 0u) | (pos_r ? 2u : 0u);
#endif
    }

    double peak() const {
#if defined(__aarch64__)
        return std::max(vgetq_lane_f64(max_pcm_, 0), vgetq_lane_f64(max_pcm_, 1));
#elif defined(__x86_64__) || defined(_M_X64)
        return _mm_cvtsd_f64(_mm_max_sd(max_pcm_, _mm_unpackhi_pd(max_pcm_, max_pcm_)));
#else
        return max_pcm_;
#endif
    }

    uint64_t overloads = 0, resets = 0;

private:
    NoiseTransfer transfer_;
    double dither_ = 0;
#if defined(__aarch64__)
    float64x2_t gain_, maximum_, minimum_, max_pcm_;
    alignas(16) float64x2_t states_[7]{};
#elif defined(__x86_64__) || defined(_M_X64)
    __m128d gain_, maximum_, minimum_, max_pcm_;
    alignas(16) __m128d states_[7]{};
#else
    double gain_, maximum_, minimum_, max_pcm_;
    Frame states_[7]{};
#endif
    uint64_t seed_[2] = {0x89b62a4bef0c5915ull, 0xac872e47e3c42ca9ull};
    unsigned sequence_ = 0;

    uint64_t random(unsigned ch) {
        constexpr uint64_t step[] = {0x9e3779b97f4a7c15ull, 0xd1342543de82ef95ull};
        uint64_t z = (seed_[ch] += step[ch]);
        z = (z ^ (z >> 30)) * 0xbf58476d1ce4e5b9ull;
        z = (z ^ (z >> 27)) * 0x94d049bb133111ebull;
        return z ^ (z >> 31);
    }
    double noise(unsigned ch) {
        const auto first = random(ch) >> 11;
        const auto second = random(ch) >> 11;
        return (double(first) + double(second) - 0x1p53) * (dither_ * 0x1p-53);
    }
};

class BlockWorker {
public:
    explicit BlockWorker(std::function<void()> work)
        : work_(std::move(work)), thread_([this] { run(); }) {}
    ~BlockWorker() {
        {
            const std::lock_guard guard(lock_);
            stopping_ = true;
        }
        changed_.notify_one();
        thread_.join();
    }
    void start() {
        {
            const std::lock_guard guard(lock_);
            busy_ = true;
        }
        changed_.notify_one();
    }
    void wait() {
        std::unique_lock guard(lock_);
        changed_.wait(guard, [this] { return !busy_; });
        if (error_) std::rethrow_exception(error_);
    }

    int32_t tid() const { return tid_.load(std::memory_order_acquire); }

private:
    std::function<void()> work_;
    std::mutex lock_;
    std::condition_variable changed_;
    std::exception_ptr error_;
    bool busy_ = false, stopping_ = false;
    std::atomic<int32_t> tid_{0};
    std::thread thread_;

    void run() {
        const RealtimeDspThread realtime_qos("AurallisMod", false);
        tid_.store(current_thread_tid(), std::memory_order_release);
        std::unique_lock guard(lock_);
        for (;;) {
            changed_.wait(guard, [this] { return busy_ || stopping_; });
            if (!busy_) return;
            guard.unlock();
            try { work_(); }
            catch (...) { error_ = std::current_exception(); }
            guard.lock();
            busy_ = false;
            changed_.notify_all();
            if (stopping_) return;
        }
    }
};

} // namespace

struct ModulationPipeline::Impl {
    Impl(NoiseShaper preset, unsigned rate, double gain, unsigned skip, bool parallel)
        : stereo(preset, rate, gain), discard(skip) {
        if (parallel) {
            worker = std::make_unique<BlockWorker>([this] { render(); });
        }
    }
    ~Impl() {
        // Always stop and join the modulation worker BEFORE destroying input/output buffers!
        worker.reset();
    }

    Modulator stereo;
    unsigned discard = 0;
    std::vector<Frame> input;
    std::vector<BytePair> output;
    BytePair partial{};
    unsigned used = 0;
    bool in_flight = false;
    ModulationStats published{};
    double last_sec = 0.0;
    double total_mod_sec = 0.0;
    std::unique_ptr<BlockWorker> worker;

    void render() {
        const auto t0 = std::chrono::steady_clock::now();
        const auto skip = std::min<size_t>(discard, input.size());
        for (size_t i = 0; i < skip; ++i) stereo.bit(input[i]);
        discard -= static_cast<unsigned>(skip);
        size_t at = skip;
        if (used) {
            while (at < input.size() && used < 8) {
                const auto bits = stereo.bit(input[at++]);
                partial.l |= (bits & 1u) << used;
                partial.r |= (bits >> 1u) << used++;
            }
            if (used == 8) {
                output.push_back(partial);
                used = 0;
                partial = {};
            }
        }
        const auto blocks = (input.size() - at) / 8;
        const auto first = output.size();
        output.resize(first + blocks);
        for (size_t i = 0; i < blocks; ++i) {
            unsigned left = 0, right = 0;
            for (unsigned bit = 0; bit < 8; ++bit) {
                const auto bits = stereo.bit(input[at++]);
                left |= (bits & 1u) << bit;
                right |= (bits >> 1u) << bit;
            }
            output[first + i] = {static_cast<uint8_t>(left), static_cast<uint8_t>(right)};
        }
        for (; at < input.size(); ++at) {
            const auto bits = stereo.bit(input[at]);
            partial.l |= (bits & 1u) << used;
            partial.r |= (bits >> 1u) << used++;
        }
        last_sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    }
};

ModulationPipeline::ModulationPipeline(NoiseShaper preset, unsigned rate, double gain, unsigned discard, bool parallel,
                                       unsigned, unsigned, unsigned, bool)
    : impl_(std::make_unique<Impl>(preset, rate, gain, discard, parallel)) {}
ModulationPipeline::~ModulationPipeline() = default;

void ModulationPipeline::submit(std::vector<Frame>& frames) {
    auto& s = *impl_;
    if (s.in_flight) throw std::logic_error("Modulation block still in flight");
    if (frames.empty()) return;
    frames.swap(s.input);
    frames.clear();
    s.output.clear();
    s.in_flight = true;
    if (s.worker) {
        s.worker->start();
        return;
    }
    s.render();
}

void ModulationPipeline::collect(std::vector<BytePair>& out) {
    auto& s = *impl_;
    if (!s.in_flight) return;
    if (s.worker) s.worker->wait();
    s.total_mod_sec += s.last_sec;
    out.swap(s.output);
    s.published = {s.stereo.overloads, s.stereo.resets, s.stereo.peak()};
    s.in_flight = false;
}

void ModulationPipeline::flush(std::vector<BytePair>& out) { collect(out); }
const ModulationStats& ModulationPipeline::stats() const { return impl_->published; }
bool ModulationPipeline::parallel() const { return impl_->worker != nullptr; }
bool ModulationPipeline::segment_parallel() const { return false; }
double ModulationPipeline::buffered_seconds() const { return 0.0; }
double ModulationPipeline::busy_seconds() const { return impl_->total_mod_sec; }
double ModulationPipeline::trellis_seconds(unsigned) const { return 0.0; }
int32_t ModulationPipeline::worker_tid() const { return impl_->worker ? impl_->worker->tid() : 0; }

} // namespace dsd

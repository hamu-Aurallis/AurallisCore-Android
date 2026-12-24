#include <jni.h>
#include <android/log.h>
#include <aaudio/AAudio.h>

#include "aurallis/dsp.hpp"
#include "aurallis/pre_dsp.hpp"
#include "aurallis/profiles.hpp"
#include "aurallis/realtime_qos.hpp"
#include "aurallis/spectrum.hpp"
#include "android_file_reader.hpp"
#include "uac2_usb_driver.hpp"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <fstream>
#include <sys/system_properties.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <vector>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "AurallisCore", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AurallisCore", __VA_ARGS__)

namespace {

std::string jstring_to_utf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const char* p = env->GetStringUTFChars(s, nullptr);
    std::string out(p ? p : "");
    if (p) env->ReleaseStringUTFChars(s, p);
    return out;
}

dsd::Filter select_mobile_filter(const std::string& name) {
    // Reject heavy multi-million tap filters on mobile for RAM/battery safety
    if (name == "aura-sinc-4m-nupols" || name == "sinc-4m" || name == "sinc-2m" || name == "sinc-1m") {
        return dsd::filter_from("aura-dpss-gauss-medium");
    }
    try {
        return dsd::filter_from(name);
    } catch (...) {
        return dsd::filter_from("aura-dpss-gauss-medium");
    }
}

dsd::NoiseShaper select_mobile_modulator(const std::string& name) {
    try {
        auto ns = dsd::modulator_from(name);
        if (ns.beam > 0 || ns.high_rate) {
            return dsd::modulator_from("sdm7-balanced");
        }
        return ns;
    } catch (...) {
        return dsd::modulator_from("sdm7-balanced");
    }
}

dsd::PcmShaper select_pcm_shaper(const std::string& name) {
    try {
        return dsd::pcm_shaper_from(name);
    } catch (...) {
        return dsd::PcmShaper::shaper9;
    }
}

dsd::TubeMode parse_topology(const std::string& name) {
    dsd::TubeMode t = dsd::TubeMode::warm;
    if (dsd::parse_tube_mode(name, t)) return t;
    return dsd::TubeMode::warm;
}

struct AurallisEngine {
    std::mutex lock;
    dsd::PreDspProcessor pre_dsp;
    dsd::PreDspConfig pre_dsp_cfg;
    dsd::AmpOptions amp_cfg{};
    std::unique_ptr<dsd::Converter> converter;
    dsd::RealtimeSpectrum spectrum;

    unsigned input_rate = 44100;
    unsigned output_rate = 176400;
    int output_mode = 0; // 0=PCM, 1=DoP64, 2=DoP128, 3=DoP256, 4=NativeDSD64, 5=NativeDSD128, 6=NativeDSD256
    unsigned dsd_multiplier = 64;
    double volume_db = -6.0;
    double max_volume_db = -3.0;
    bool muted = false;
    bool dop_marker_high = false;

    std::vector<dsd::Frame> in_frames;
    std::vector<dsd::BytePair> dsd_pending;
    std::atomic<double> last_rt_speed{0.0};
    std::atomic<double> last_peak_dbtp{-120.0};
    std::atomic<double> last_gr_db{0.0};
    std::atomic<double> last_norm_gain_db{0.0};
    std::atomic<unsigned> active_fir_taps{0};
    std::atomic<unsigned> active_shaper_order{0};
    std::atomic<bool> app_foreground{true};
    std::atomic<int32_t> mod_worker_tid{0};

    int configure(unsigned in_rate, int mode, unsigned target_pcm_rate, int dsd_base_family,
                  const std::string& filter_name, const std::string& mod_name,
                  const std::string& shaper_name, double vol_db, bool is_muted,
                  bool safe_headroom) {
        std::lock_guard<std::mutex> guard(lock);
        input_rate = std::clamp(in_rate, 32000u, 192000u);
        output_mode = std::clamp(mode, 0, 6);
        volume_db = std::clamp(vol_db, -99.0, max_volume_db);
        muted = is_muted;
        dop_marker_high = false;
        dsd_pending.clear();

        const unsigned auto_base = (input_rate % 48000u == 0) ? 48000u : 44100u;
        const unsigned base_rate = (output_mode == 0)
            ? auto_base
            : (dsd_base_family == 1 ? 44100u : (dsd_base_family == 2 ? 48000u : auto_base));
        auto filter = select_mobile_filter(filter_name);

        dsd::DspOptions opt{};
        opt.input_rate = input_rate;
        opt.base_rate = base_rate;
        opt.filter = filter;
        opt.volume_db = volume_db;
        opt.safe_headroom = safe_headroom;
        opt.parallel_modulation = false;
        opt.amp = amp_cfg;

        if (output_mode == 0) {
            // PCM mode
            unsigned rate = target_pcm_rate == 0 ? input_rate : target_pcm_rate;
            rate = std::clamp(rate, 44100u, 768000u);
            opt.pcm_output = true;
            opt.pcm_output_rate = rate;
            opt.pcm_bits = 32;
            opt.pcm_shaper = select_pcm_shaper(shaper_name);
            opt.multiplier = 64;
            output_rate = rate;
        } else if (output_mode <= 3) {
            // DoP DSD64 (176.4/192k), DSD128 (352.8/384k), DSD256 (705.6/768k)
            dsd_multiplier = (output_mode == 3) ? 256u : (output_mode == 2) ? 128u : 64u;
            opt.pcm_output = false;
            opt.multiplier = dsd_multiplier;
            opt.parallel_modulation = (dsd_multiplier >= 128u);
            opt.noise = select_mobile_modulator(mod_name);
            if (opt.filter.stage > opt.multiplier) opt.filter.stage = opt.multiplier;
            output_rate = base_rate * (dsd_multiplier / 16u);
        } else {
            // Native UAC2 DSD_U32_BE: DSD64 (88.2/96k), DSD128 (176.4/192k), DSD256 (352.8/384k)
            dsd_multiplier = (output_mode == 6) ? 256u : (output_mode == 5) ? 128u : 64u;
            opt.pcm_output = false;
            opt.multiplier = dsd_multiplier;
            opt.parallel_modulation = (dsd_multiplier >= 128u);
            opt.noise = select_mobile_modulator(mod_name);
            if (opt.filter.stage > opt.multiplier) opt.filter.stage = opt.multiplier;
            output_rate = base_rate * (dsd_multiplier / 32u);
        }

        pre_dsp.configure(pre_dsp_cfg, input_rate, false, volume_db);
        converter = std::make_unique<dsd::Converter>(opt);
        if (muted) converter->set_volume(volume_db, true);
        converter->begin_fade_in(0.045);
        spectrum.reset();
        const unsigned taps = converter->fir_taps();
        const unsigned eff_shaper_order = (output_mode == 0) ? converter->pcm_active_shaper_order() : 0u;
        active_fir_taps.store(taps, std::memory_order_relaxed);
        active_shaper_order.store(eff_shaper_order, std::memory_order_relaxed);
        last_rt_speed.store(0.0, std::memory_order_relaxed);
        int32_t wtid = 0;
        if (converter->parallel_modulation()) {
            for (int i = 0; i < 20; ++i) {
                wtid = converter->modulation_worker_tid();
                if (wtid != 0) break;
                usleep(1000);
            }
        }
        mod_worker_tid.store(wtid, std::memory_order_release);

        const bool amp_active_here = amp_cfg.enabled && (output_mode != 0 || output_rate >= dsd::AmpOptions::minimum_pcm_rate);
        LOGI("Configured AurallisEngine: in=%u mode=%d base=%u(fam=%d) out=%u filter=%s taps=%u shaper=%s(effOrder=%u) amp=%d(active=%d) parallel=%d modTid=%d",
             input_rate, output_mode, base_rate, dsd_base_family, output_rate, filter_name.c_str(), taps,
             shaper_name.c_str(), eff_shaper_order,
             amp_cfg.enabled ? 1 : 0, amp_active_here ? 1 : 0,
             converter->parallel_modulation() ? 1 : 0, wtid);
        return static_cast<int>(output_rate);
    }

    // out_format: 0 = PCM_FLOAT (float32), 1 = PCM_32BIT (int32 LE), 2 = PCM_24BIT_PACKED (int24 LE), 3 = PCM_16BIT (int16 LE)
    int process_frames(const float* in_interleaved, int frame_count, uint8_t* out_bytes, int out_cap_bytes, int out_format) {
        std::lock_guard<std::mutex> guard(lock);
        if (!converter || frame_count <= 0) return 0;

        const auto t0 = std::chrono::steady_clock::now();
        in_frames.resize(static_cast<size_t>(frame_count));
        for (int i = 0; i < frame_count; ++i) {
            const double fl = static_cast<double>(in_interleaved[2 * i]);
            const double fr = static_cast<double>(in_interleaved[2 * i + 1]);
            in_frames[i] = {
                std::isfinite(fl) ? std::clamp(fl, -1.0, 1.0) : 0.0,
                std::isfinite(fr) ? std::clamp(fr, -1.0, 1.0) : 0.0
            };
        }

        const auto post_pre = pre_dsp.process(in_frames);
        last_norm_gain_db.store(pre_dsp.loudness_norm_gain_db(), std::memory_order_relaxed);
        if (app_foreground.load(std::memory_order_relaxed)) {
            const double vis_gain = muted ? 0.0 : std::pow(10.0, volume_db / 20.0);
            spectrum.push(input_rate, post_pre, vis_gain);
        }

        // out_format:
        //   0 = PCM_FLOAT, 1 = PCM_32BIT (S32_LE), 2 = PCM_24BIT_PACKED (S24_3LE),
        //   3 = PCM_16BIT, 4 = PCM_24_IN_32_LSB (S24_LE right-justified), 5 = DSD_U32_BE
        int written_bytes = 0;
        if (output_mode == 0) {
            const auto pcm = converter->process_pcm(post_pre, 0.0);
            const size_t n = pcm.size();
            if (out_format == 0) {
                const size_t take = std::min(n, static_cast<size_t>(out_cap_bytes) / 8);
                auto* dst = reinterpret_cast<float*>(out_bytes);
                constexpr float inv = 1.0f / 2147483648.0f;
                for (size_t i = 0; i < take; ++i) {
                    dst[2 * i] = static_cast<float>(pcm[i].l) * inv;
                    dst[2 * i + 1] = static_cast<float>(pcm[i].r) * inv;
                }
                written_bytes = static_cast<int>(take * 8);
            } else if (out_format == 1) {
                const size_t take = std::min(n, static_cast<size_t>(out_cap_bytes) / 8);
                auto* dst = reinterpret_cast<int32_t*>(out_bytes);
                for (size_t i = 0; i < take; ++i) {
                    dst[2 * i] = pcm[i].l;
                    dst[2 * i + 1] = pcm[i].r;
                }
                written_bytes = static_cast<int>(take * 8);
            } else if (out_format == 4) {
                // S24_LE (24-bit right-justified in 32-bit LE container: bytes 0..2 = 24-bit, byte 3 = sign/0)
                const size_t take = std::min(n, static_cast<size_t>(out_cap_bytes) / 8);
                auto* dst = reinterpret_cast<int32_t*>(out_bytes);
                for (size_t i = 0; i < take; ++i) {
                    dst[2 * i] = pcm[i].l >> 8;
                    dst[2 * i + 1] = pcm[i].r >> 8;
                }
                written_bytes = static_cast<int>(take * 8);
            } else if (out_format == 2) {
                const size_t take = std::min(n, static_cast<size_t>(out_cap_bytes) / 6);
                uint8_t* dst = out_bytes;
                for (size_t i = 0; i < take; ++i) {
                    const uint32_t ul = static_cast<uint32_t>(pcm[i].l);
                    const uint32_t ur = static_cast<uint32_t>(pcm[i].r);
                    dst[0] = static_cast<uint8_t>((ul >> 8) & 0xFFu);
                    dst[1] = static_cast<uint8_t>((ul >> 16) & 0xFFu);
                    dst[2] = static_cast<uint8_t>((ul >> 24) & 0xFFu);
                    dst[3] = static_cast<uint8_t>((ur >> 8) & 0xFFu);
                    dst[4] = static_cast<uint8_t>((ur >> 16) & 0xFFu);
                    dst[5] = static_cast<uint8_t>((ur >> 24) & 0xFFu);
                    dst += 6;
                }
                written_bytes = static_cast<int>(take * 6);
            } else {
                const size_t take = std::min(n, static_cast<size_t>(out_cap_bytes) / 4);
                auto* dst = reinterpret_cast<int16_t*>(out_bytes);
                for (size_t i = 0; i < take; ++i) {
                    dst[2 * i] = static_cast<int16_t>(pcm[i].l >> 16);
                    dst[2 * i + 1] = static_cast<int16_t>(pcm[i].r >> 16);
                }
                written_bytes = static_cast<int>(take * 4);
            }
        } else if (output_mode <= 3) {
            // DoP mode with exact byte carryover across chunks
            const auto dsd_bytes = converter->process(post_pre, 0.0);
            dsd_pending.insert(dsd_pending.end(), dsd_bytes.begin(), dsd_bytes.end());
            const unsigned sample_bytes = (out_format == 2) ? 3u : 4u;
            const bool right_justified_24 = (out_format == 4);
            const size_t frame_bytes = sample_bytes * 2;
            const size_t avail_pairs = dsd_pending.size() / 2;
            const size_t max_pairs = static_cast<size_t>(out_cap_bytes) / frame_bytes;
            const size_t take_pairs = std::min(avail_pairs, max_pairs);
            if (take_pairs > 0) {
                uint8_t* dst = out_bytes;
                for (size_t p = 0; p < take_pairs; ++p) {
                    const auto& b0 = dsd_pending[2 * p];
                    const auto& b1 = dsd_pending[2 * p + 1];
                    const uint8_t marker = dop_marker_high ? 0xFA : 0x05;
                    dop_marker_high = !dop_marker_high;
                    for (auto [old_b, new_b] : {std::pair{b0.l, b1.l}, std::pair{b0.r, b1.r}}) {
                        if (sample_bytes == 4 && !right_justified_24) *dst++ = 0x00;
                        *dst++ = dsd::reverse_bits(new_b);
                        *dst++ = dsd::reverse_bits(old_b);
                        *dst++ = marker;
                        if (right_justified_24) *dst++ = 0x00;
                    }
                }
                dsd_pending.erase(dsd_pending.begin(), dsd_pending.begin() + static_cast<std::ptrdiff_t>(take_pairs * 2));
                written_bytes = static_cast<int>(take_pairs * frame_bytes);
            }
        } else {
            // Native DSD packing with exact carryover:
            //   5 = DSD_U32_BE (4 bytes/ch, oldest byte first)
            //   6 = DSD_U32_LE (4 bytes/ch, 32-bit LE word: newest byte first)
            //   7 = DSD_U16_LE (2 bytes/ch, 16-bit LE word: newest byte first)
            //   8 = FIIO_DSD_NATIVE (AudioTrack format 254/21, 8 bytes/frame:
            //       16-bit L/R interleaved with high/low byte swapped per 16-bit word:
            //       [L1, L0, R1, R0, L3, L2, R3, R2] @ 88.2/176.4/352.8 kHz)
            const auto dsd_bytes = converter->process(post_pre, 0.0);
            dsd_pending.insert(dsd_pending.end(), dsd_bytes.begin(), dsd_bytes.end());
            if (out_format == 8) {
                const size_t avail_quads = dsd_pending.size() / 4;
                const size_t max_quads = static_cast<size_t>(out_cap_bytes) / 8;
                const size_t take_quads = std::min(avail_quads, max_quads);
                if (take_quads > 0) {
                    uint8_t* dst = out_bytes;
                    for (size_t q = 0; q < take_quads; ++q) {
                        const size_t base = 4 * q;
                        // FiiO DSD Native Adaptation Guide (H8L8 swapped 16-bit L/R interleaved):
                        // pDsd = [L0, L1, L2, L3, R0, R1, R2, R3] (MSB-first chronological order)
                        // pDsdOutput[0]=pDsd[1], [1]=pDsd[0], [2]=pDsd[5], [3]=pDsd[4],
                        // pDsdOutput[4]=pDsd[3], [5]=pDsd[2], [6]=pDsd[7], [7]=pDsd[6]
                        dst[0] = dsd::reverse_bits(dsd_pending[base + 1].l);
                        dst[1] = dsd::reverse_bits(dsd_pending[base + 0].l);
                        dst[2] = dsd::reverse_bits(dsd_pending[base + 5 - 4].r);
                        dst[3] = dsd::reverse_bits(dsd_pending[base + 4 - 4].r);
                        dst[4] = dsd::reverse_bits(dsd_pending[base + 3].l);
                        dst[5] = dsd::reverse_bits(dsd_pending[base + 2].l);
                        dst[6] = dsd::reverse_bits(dsd_pending[base + 7 - 4].r);
                        dst[7] = dsd::reverse_bits(dsd_pending[base + 6 - 4].r);
                        dst += 8;
                    }
                    dsd_pending.erase(dsd_pending.begin(), dsd_pending.begin() + static_cast<std::ptrdiff_t>(take_quads * 4));
                    written_bytes = static_cast<int>(take_quads * 8);
                }
            } else if (out_format == 7) {
                const size_t avail_pairs = dsd_pending.size() / 2;
                const size_t max_pairs = static_cast<size_t>(out_cap_bytes) / 4;
                const size_t take_pairs = std::min(avail_pairs, max_pairs);
                if (take_pairs > 0) {
                    uint8_t* dst = out_bytes;
                    for (size_t p = 0; p < take_pairs; ++p) {
                        const size_t base = 2 * p;
                        dst[0] = dsd::reverse_bits(dsd_pending[base + 1].l);
                        dst[1] = dsd::reverse_bits(dsd_pending[base + 0].l);
                        dst[2] = dsd::reverse_bits(dsd_pending[base + 1].r);
                        dst[3] = dsd::reverse_bits(dsd_pending[base + 0].r);
                        dst += 4;
                    }
                    dsd_pending.erase(dsd_pending.begin(), dsd_pending.begin() + static_cast<std::ptrdiff_t>(take_pairs * 2));
                    written_bytes = static_cast<int>(take_pairs * 4);
                }
            } else {
                const bool little_endian = (out_format == 6);
                const size_t avail_quads = dsd_pending.size() / 4;
                const size_t max_quads = static_cast<size_t>(out_cap_bytes) / 8;
                const size_t take_quads = std::min(avail_quads, max_quads);
                if (take_quads > 0) {
                    uint8_t* dst = out_bytes;
                    for (size_t q = 0; q < take_quads; ++q) {
                        const size_t base = 4 * q;
                        if (little_endian) {
                            dst[0] = dsd::reverse_bits(dsd_pending[base + 3].l);
                            dst[1] = dsd::reverse_bits(dsd_pending[base + 2].l);
                            dst[2] = dsd::reverse_bits(dsd_pending[base + 1].l);
                            dst[3] = dsd::reverse_bits(dsd_pending[base + 0].l);
                            dst[4] = dsd::reverse_bits(dsd_pending[base + 3].r);
                            dst[5] = dsd::reverse_bits(dsd_pending[base + 2].r);
                            dst[6] = dsd::reverse_bits(dsd_pending[base + 1].r);
                            dst[7] = dsd::reverse_bits(dsd_pending[base + 0].r);
                        } else {
                            // Big-Endian 32-bit word: oldest DSD byte first, MSB-first bit order
                            dst[0] = dsd::reverse_bits(dsd_pending[base + 0].l);
                            dst[1] = dsd::reverse_bits(dsd_pending[base + 1].l);
                            dst[2] = dsd::reverse_bits(dsd_pending[base + 2].l);
                            dst[3] = dsd::reverse_bits(dsd_pending[base + 3].l);
                            dst[4] = dsd::reverse_bits(dsd_pending[base + 0].r);
                            dst[5] = dsd::reverse_bits(dsd_pending[base + 1].r);
                            dst[6] = dsd::reverse_bits(dsd_pending[base + 2].r);
                            dst[7] = dsd::reverse_bits(dsd_pending[base + 3].r);
                        }
                        dst += 8;
                    }
                    dsd_pending.erase(dsd_pending.begin(), dsd_pending.begin() + static_cast<std::ptrdiff_t>(take_quads * 4));
                    written_bytes = static_cast<int>(take_quads * 8);
                }
            }
        }

        const double elapsed = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        const double audio_sec = double(frame_count) / double(input_rate);
        if (elapsed > 1e-6) {
            const double inst = audio_sec / elapsed;
            const double prev = last_rt_speed.load(std::memory_order_relaxed);
            last_rt_speed.store((prev <= 0.01) ? inst : (0.85 * prev + 0.15 * inst), std::memory_order_relaxed);
        }
        double pk = -120.0, gr = 0.0;
        converter->take_live_meters(pk, gr);
        last_peak_dbtp.store(pk, std::memory_order_relaxed);
        last_gr_db.store(gr, std::memory_order_relaxed);
        return written_bytes;
    }
};

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_aurallis_core_AurallisNative_nativeCreate(JNIEnv*, jclass) {
    return reinterpret_cast<jlong>(new AurallisEngine());
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeDestroy(JNIEnv*, jclass, jlong handle) {
    delete reinterpret_cast<AurallisEngine*>(handle);
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeConfigure(
    JNIEnv* env, jclass, jlong handle,
    jint input_rate, jint output_mode, jint pcm_target_rate, jint dsd_base_family,
    jstring jfilter, jstring jmod, jstring jshaper,
    jdouble volume_db, jboolean muted, jboolean safe_headroom) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng) return 0;
    try {
        return eng->configure(
            static_cast<unsigned>(input_rate), output_mode, static_cast<unsigned>(pcm_target_rate),
            static_cast<int>(dsd_base_family),
            jstring_to_utf8(env, jfilter), jstring_to_utf8(env, jmod), jstring_to_utf8(env, jshaper),
            volume_db, muted == JNI_TRUE, safe_headroom == JNI_TRUE);
    } catch (const std::exception& e) {
        LOGE("nativeConfigure failed: %s", e.what());
        return -1;
    }
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeSetVolume(
    JNIEnv*, jclass, jlong handle, jdouble volume_db, jboolean muted) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng) return;
    std::lock_guard<std::mutex> guard(eng->lock);
    eng->volume_db = std::clamp(volume_db, -99.0, eng->max_volume_db);
    eng->muted = (muted == JNI_TRUE);
    eng->pre_dsp.update_volume(eng->volume_db);
    if (eng->converter) eng->converter->set_volume(eng->volume_db, eng->muted);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeSetMaxVolume(
    JNIEnv*, jclass, jlong handle, jdouble max_volume_db) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng) return;
    std::lock_guard<std::mutex> guard(eng->lock);
    eng->max_volume_db = std::clamp(max_volume_db, -40.0, 0.0);
    if (eng->volume_db > eng->max_volume_db) {
        eng->volume_db = eng->max_volume_db;
        eng->pre_dsp.update_volume(eng->volume_db);
        if (eng->converter) eng->converter->set_volume(eng->volume_db, eng->muted);
    }
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeFadeOut(
    JNIEnv*, jclass, jlong handle, jdouble duration_sec) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng) return;
    std::lock_guard<std::mutex> guard(eng->lock);
    if (eng->converter) eng->converter->begin_fade_out(std::clamp(duration_sec, 0.005, 0.1));
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeFadeIn(
    JNIEnv*, jclass, jlong handle, jdouble duration_sec) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng) return;
    std::lock_guard<std::mutex> guard(eng->lock);
    if (eng->converter) eng->converter->begin_fade_in(std::clamp(duration_sec, 0.005, 0.15));
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeSetAmp(
    JNIEnv* env, jclass, jlong handle,
    jboolean enabled, jstring jtopology,
    jdouble drive, jdouble iron, jdouble harmonic, jboolean voicing) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng) return;
    std::lock_guard<std::mutex> guard(eng->lock);
    dsd::AmpOptions amp{};
    amp.enabled = (enabled == JNI_TRUE);
    amp.mode = parse_topology(jstring_to_utf8(env, jtopology));
    amp.drive = static_cast<unsigned>(std::lround(std::clamp(drive, 0.0, 100.0)));
    amp.iron = static_cast<unsigned>(std::lround(std::clamp(iron, 0.0, 100.0)));
    amp.harmonic = static_cast<unsigned>(std::lround(std::clamp(harmonic, 0.0, 100.0)));
    amp.voicing = (voicing == JNI_TRUE);
    eng->amp_cfg = amp;
    if (eng->converter) eng->converter->set_amp(amp);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeSetPreDsp(
    JNIEnv* env, jclass, jlong handle,
    jboolean peq_enabled, jdouble peq_preamp_db,
    jbooleanArray jband_enabled, jintArray jband_types,
    jdoubleArray jband_freqs, jdoubleArray jband_gains, jdoubleArray jband_qs,
    jint crossfeed_mode, jint crossfeed_level,
    jboolean loudness_enabled, jdouble loudness_bass, jdouble loudness_treble, jdouble loudness_vol_ref,
    jboolean loudness_norm_enabled, jint loudness_norm_mode, jdouble loudness_norm_target_lufs, jdouble loudness_norm_track_gain_db,
    jboolean nos_comp, jdouble balance_db, jboolean invert_polarity) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng) return;

    dsd::PreDspConfig cfg{};
    cfg.peq_enabled = (peq_enabled == JNI_TRUE);
    cfg.peq_preamp_db = std::clamp(peq_preamp_db, -24.0, 12.0);
    cfg.crossfeed_mode = (crossfeed_mode == 1) ? 1 : 0;
    cfg.crossfeed_level = std::clamp<int>(crossfeed_level, 0, 10);
    cfg.loudness_enabled = (loudness_enabled == JNI_TRUE);
    cfg.loudness_bass_db = std::clamp(loudness_bass, 0.0, 10.0);
    cfg.loudness_treble_db = std::clamp(loudness_treble, 0.0, 10.0);
    cfg.loudness_vol_ref_db = std::clamp(loudness_vol_ref, -60.0, 0.0);
    cfg.loudness_norm_enabled = (loudness_norm_enabled == JNI_TRUE);
    cfg.loudness_norm_mode = (loudness_norm_mode == 1) ? 1 : 0;
    cfg.loudness_norm_target_lufs = std::clamp(loudness_norm_target_lufs, -23.0, -10.0);
    cfg.loudness_norm_track_gain_db = std::clamp(loudness_norm_track_gain_db, -18.0, 6.0);
    cfg.nos_sinc_comp = (nos_comp == JNI_TRUE);
    cfg.balance_db = std::clamp(balance_db, -6.0, 6.0);
    cfg.invert_polarity = (invert_polarity == JNI_TRUE);

    if (jband_enabled && jband_types && jband_freqs && jband_gains && jband_qs) {
        const jsize n = std::min<jsize>(env->GetArrayLength(jband_enabled), 12);
        auto* en = env->GetBooleanArrayElements(jband_enabled, nullptr);
        auto* ty = env->GetIntArrayElements(jband_types, nullptr);
        auto* fr = env->GetDoubleArrayElements(jband_freqs, nullptr);
        auto* gn = env->GetDoubleArrayElements(jband_gains, nullptr);
        auto* qs = env->GetDoubleArrayElements(jband_qs, nullptr);
        cfg.peq_bands.reserve(static_cast<size_t>(n));
        for (jsize i = 0; i < n; ++i) {
            dsd::PeqBand b{};
            b.enabled = (en[i] == JNI_TRUE);
            switch (ty[i]) {
                case 1: b.type = dsd::PeqType::low_shelf; break;
                case 2: b.type = dsd::PeqType::high_shelf; break;
                case 3: b.type = dsd::PeqType::low_pass; break;
                case 4: b.type = dsd::PeqType::high_pass; break;
                default: b.type = dsd::PeqType::peak; break;
            }
            b.freq_hz = std::clamp(fr[i], 10.0, 40000.0);
            b.gain_db = std::clamp(gn[i], -24.0, 24.0);
            b.q = std::clamp(qs[i], 0.1, 20.0);
            cfg.peq_bands.push_back(b);
        }
        env->ReleaseBooleanArrayElements(jband_enabled, en, JNI_ABORT);
        env->ReleaseIntArrayElements(jband_types, ty, JNI_ABORT);
        env->ReleaseDoubleArrayElements(jband_freqs, fr, JNI_ABORT);
        env->ReleaseDoubleArrayElements(jband_gains, gn, JNI_ABORT);
        env->ReleaseDoubleArrayElements(jband_qs, qs, JNI_ABORT);
    }

    std::lock_guard<std::mutex> guard(eng->lock);
    eng->pre_dsp_cfg = std::move(cfg);
    eng->pre_dsp.configure(eng->pre_dsp_cfg, eng->input_rate, true, eng->volume_db);
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeProcessFloat(
    JNIEnv* env, jclass, jlong handle,
    jfloatArray jin, jint frame_count, jbyteArray jout, jint out_format) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng || !jin || !jout || frame_count <= 0) return 0;

    const jsize in_floats = static_cast<jsize>(frame_count) * 2;
    const jsize out_cap = env->GetArrayLength(jout);
    if (out_cap <= 0) return 0;

    // Thread-local reusable buffers avoid pinning ART's 512KB ByteArray and copy ONLY actual output bytes!
    thread_local std::vector<float> tl_in;
    thread_local std::vector<uint8_t> tl_out;
    if (tl_in.size() < static_cast<size_t>(in_floats)) tl_in.resize(static_cast<size_t>(in_floats));
    if (tl_out.size() < static_cast<size_t>(out_cap)) tl_out.resize(static_cast<size_t>(out_cap));

    env->GetFloatArrayRegion(jin, 0, in_floats, tl_in.data());

    int written = 0;
    try {
        written = eng->process_frames(tl_in.data(), frame_count, tl_out.data(), out_cap, out_format);
    } catch (const std::exception& e) {
        LOGE("nativeProcessFloat error: %s", e.what());
        written = -1;
    }

    if (written > 0) {
        env->SetByteArrayRegion(jout, 0, written, reinterpret_cast<const jbyte*>(tl_out.data()));
    }
    return written;
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeSetForeground(JNIEnv*, jclass, jlong handle, jboolean foreground) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (eng) eng->app_foreground.store(foreground == JNI_TRUE, std::memory_order_relaxed);
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeGetWorkerTid(JNIEnv*, jclass, jlong handle) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    return eng ? static_cast<jint>(eng->mod_worker_tid.load(std::memory_order_acquire)) : 0;
}

JNIEXPORT jdouble JNICALL
Java_com_aurallis_core_AurallisNative_nativeGetLoudnessNormGainDb(JNIEnv*, jclass, jlong handle) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    return eng ? eng->last_norm_gain_db.load(std::memory_order_relaxed) : 0.0;
}

JNIEXPORT jboolean JNICALL
Java_com_aurallis_core_AurallisNative_nativePollTelemetry(
    JNIEnv* env, jclass, jlong handle, jintArray jspec38, jdoubleArray jstats4) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    if (!eng || !jspec38 || !jstats4) return JNI_FALSE;

    int spec[38]{};
    const bool updated = eng->spectrum.poll_snapshot(spec, 60, true);
    // Lock-free atomic read: ZERO contention or priority inversion with AurallisPlayback!
    const double stats[4] = {
        eng->last_rt_speed.load(std::memory_order_relaxed),
        eng->last_peak_dbtp.load(std::memory_order_relaxed),
        eng->last_gr_db.load(std::memory_order_relaxed),
        static_cast<double>(eng->active_fir_taps.load(std::memory_order_relaxed))
    };

    env->SetIntArrayRegion(jspec38, 0, 38, spec);
    env->SetDoubleArrayRegion(jstats4, 0, 4, stats);
    return updated ? JNI_TRUE : JNI_FALSE;
}

// ---- Native File Reader (WAV / AIFF / DSF) ----

JNIEXPORT jlong JNICALL
Java_com_aurallis_core_AurallisNative_nativeFileOpen(JNIEnv* env, jclass, jint fd, jstring jext) {
    auto reader = std::make_unique<dsd::AndroidNativeFileReader>();
    if (!reader->open_fd(fd, jstring_to_utf8(env, jext))) return 0;
    return reinterpret_cast<jlong>(reader.release());
}

JNIEXPORT jlong JNICALL
Java_com_aurallis_core_AurallisNative_nativeFileOpenStream(
    JNIEnv* env, jclass, jobject source, jlong total_size, jstring jext) {
    auto reader = std::make_unique<dsd::AndroidNativeFileReader>();
    if (!reader->open_callback(env, source, static_cast<int64_t>(total_size), jstring_to_utf8(env, jext))) return 0;
    return reinterpret_cast<jlong>(reader.release());
}

JNIEXPORT jdoubleArray JNICALL
Java_com_aurallis_core_AurallisNative_nativeFileGetInfo(JNIEnv* env, jclass, jlong fhandle) {
    auto* r = reinterpret_cast<dsd::AndroidNativeFileReader*>(fhandle);
    if (!r || !r->is_open()) return nullptr;
    const auto& info = r->info();
    jdouble vals[5] = {
        static_cast<double>(info.sample_rate),
        static_cast<double>(info.channels),
        static_cast<double>(info.bits_per_sample),
        info.duration_sec,
        static_cast<double>(info.codec_id)
    };
    jdoubleArray arr = env->NewDoubleArray(5);
    env->SetDoubleArrayRegion(arr, 0, 5, vals);
    return arr;
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeFileReadFloat(
    JNIEnv* env, jclass, jlong fhandle, jfloatArray jout, jint max_frames) {
    auto* r = reinterpret_cast<dsd::AndroidNativeFileReader*>(fhandle);
    if (!r || !r->is_open() || !jout || max_frames <= 0) return 0;
    std::vector<dsd::Frame> tmp;
    const size_t got = r->read(tmp, static_cast<size_t>(max_frames), env);
    if (!got) return 0;
    jfloat* dst = env->GetFloatArrayElements(jout, nullptr);
    for (size_t i = 0; i < got; ++i) {
        dst[2 * i] = static_cast<float>(tmp[i].l);
        dst[2 * i + 1] = static_cast<float>(tmp[i].r);
    }
    env->ReleaseFloatArrayElements(jout, dst, 0);
    return static_cast<jint>(got);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeFileSeek(JNIEnv* env, jclass, jlong fhandle, jdouble seconds) {
    auto* r = reinterpret_cast<dsd::AndroidNativeFileReader*>(fhandle);
    if (r && r->is_open()) r->seek(seconds, env);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeFileClose(JNIEnv* env, jclass, jlong fhandle) {
    auto* r = reinterpret_cast<dsd::AndroidNativeFileReader*>(fhandle);
    if (r) {
        r->close(env);
        delete r;
    }
}

namespace {
bool analyze_reader_loudness(dsd::AndroidNativeFileReader& reader, JNIEnv* env, int budget_ms, double& out_lufs, double& out_peak) {
    const auto info = reader.info();
    const unsigned fs = info.sample_rate;
    if (fs < 8000 || fs > 768000) return false;

    dsd::detail::Biquad64 shelf{}, hp{};
    dsd::detail::LoudnessNormalizer64::design_k_weighting_pair(fs, shelf, hp);
    const size_t block_frames = std::max<size_t>(256, static_cast<size_t>(std::llround(0.400 * double(fs))));
    const auto t_deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(budget_ms);

    std::vector<double> window_starts;
    double window_sec = 3.0;
    if (info.duration_sec <= 16.0 || info.duration_sec <= 0.1) {
        window_starts = {0.0};
        window_sec = (info.duration_sec > 0.5) ? info.duration_sec : 12.0;
    } else {
        window_starts = {
            info.duration_sec * 0.15,
            info.duration_sec * 0.38,
            info.duration_sec * 0.60,
            info.duration_sec * 0.78
        };
        window_sec = 2.8;
    }

    std::vector<double> block_powers;
    block_powers.reserve(64);
    double peak_lin = 0.0;
    std::vector<dsd::Frame> chunk;

    for (double start_sec : window_starts) {
        if (std::chrono::steady_clock::now() >= t_deadline) break;
        if (start_sec > 0.1) reader.seek(start_sec, env);
        shelf.z1l = shelf.z2l = shelf.z1r = shelf.z2r = 0.0;
        hp.z1l = hp.z2l = hp.z1r = hp.z2r = 0.0;

        const size_t target_frames = static_cast<size_t>(std::llround(window_sec * double(fs)));
        size_t read_total = 0;
        double acc_pwr = 0.0;
        size_t acc_cnt = 0;

        while (read_total < target_frames && std::chrono::steady_clock::now() < t_deadline) {
            const size_t want = std::min<size_t>(4096, target_frames - read_total);
            const size_t got = reader.read(chunk, want, env);
            if (got == 0) break;
            read_total += got;
            for (size_t i = 0; i < got; ++i) {
                const double l = std::isfinite(chunk[i].l) ? std::clamp(chunk[i].l, -1.0, 1.0) : 0.0;
                const double r = std::isfinite(chunk[i].r) ? std::clamp(chunk[i].r, -1.0, 1.0) : 0.0;
                peak_lin = std::max(peak_lin, std::max(std::abs(l), std::abs(r)));
                const dsd::Frame k = hp.process(shelf.process({l, r}));
                acc_pwr += k.l * k.l + k.r * k.r;
                if (++acc_cnt >= block_frames) {
                    block_powers.push_back(acc_pwr / double(acc_cnt));
                    acc_pwr = 0.0;
                    acc_cnt = 0;
                }
            }
        }
        if (acc_cnt >= block_frames / 2) {
            block_powers.push_back(acc_pwr / double(acc_cnt));
        }
    }

    if (block_powers.empty()) return false;
    // ITU-R BS.1770-4 two-stage gating: absolute (-70 LUFS), then relative (-10 LU)
    constexpr double kAbsGate = 1.17246e-7; // 10^((-70 + 0.691) / 10)
    double sum1 = 0.0;
    size_t cnt1 = 0;
    for (double p : block_powers) {
        if (p > kAbsGate) { sum1 += p; ++cnt1; }
    }
    if (cnt1 == 0) return false;
    const double mean1 = sum1 / double(cnt1);
    const double rel_gate = mean1 * 0.1; // -10 LU in linear power
    double sum2 = 0.0;
    size_t cnt2 = 0;
    for (double p : block_powers) {
        if (p > rel_gate) { sum2 += p; ++cnt2; }
    }
    const double final_pwr = (cnt2 > 0) ? (sum2 / double(cnt2)) : mean1;
    out_lufs = std::clamp(-0.691 + 10.0 * std::log10(std::max(final_pwr, 1e-12)), -60.0, 0.0);
    out_peak = std::clamp(peak_lin, 0.0, 1.0);
    return true;
}
} // namespace

JNIEXPORT jdoubleArray JNICALL
Java_com_aurallis_core_AurallisNative_nativeAnalyzeFileLoudness(
    JNIEnv* env, jclass, jint fd, jstring jext, jint budget_ms) {
    dsd::AndroidNativeFileReader reader;
    if (!reader.open_fd(fd, jstring_to_utf8(env, jext))) return nullptr;
    double lufs = -14.0, peak = 0.8;
    const bool ok = analyze_reader_loudness(reader, env, std::clamp(budget_ms, 80, 1500), lufs, peak);
    reader.close(env);
    if (!ok) return nullptr;
    jdouble vals[2] = {lufs, peak};
    jdoubleArray arr = env->NewDoubleArray(2);
    env->SetDoubleArrayRegion(arr, 0, 2, vals);
    return arr;
}

JNIEXPORT jdoubleArray JNICALL
Java_com_aurallis_core_AurallisNative_nativeAnalyzeStreamLoudness(
    JNIEnv* env, jclass, jobject source, jlong total_size, jstring jext, jint budget_ms) {
    dsd::AndroidNativeFileReader reader;
    if (!reader.open_callback(env, source, static_cast<int64_t>(total_size), jstring_to_utf8(env, jext))) return nullptr;
    double lufs = -14.0, peak = 0.8;
    const bool ok = analyze_reader_loudness(reader, env, std::clamp(budget_ms, 80, 1000), lufs, peak);
    reader.close(env);
    if (!ok) return nullptr;
    jdouble vals[2] = {lufs, peak};
    jdoubleArray arr = env->NewDoubleArray(2);
    env->SetDoubleArrayRegion(arr, 0, 2, vals);
    return arr;
}

// ---- Native NDK AAudio Output (bypasses Java AudioFormat 192 kHz cap when HAL supports 352.8/384 kHz) ----

namespace {
aaudio_format_t to_aaudio_format(int fmt_code) {
    switch (fmt_code) {
        case 1: return AAUDIO_FORMAT_PCM_I32;
        case 2: return AAUDIO_FORMAT_PCM_I24_PACKED;
        case 3: return AAUDIO_FORMAT_PCM_I16;
        default: return AAUDIO_FORMAT_PCM_FLOAT;
    }
}
const char* aaudio_format_name(aaudio_format_t f) {
    switch (f) {
        case AAUDIO_FORMAT_PCM_I32: return "I32";
        case AAUDIO_FORMAT_PCM_I24_PACKED: return "I24";
        case AAUDIO_FORMAT_PCM_FLOAT: return "F32";
        case AAUDIO_FORMAT_PCM_I16: return "I16";
        default: return "?";
    }
}
} // namespace

JNIEXPORT jlong JNICALL
Java_com_aurallis_core_AurallisNative_nativeAAudioOpen(
    JNIEnv*, jclass, jint sample_rate, jint format_code, jboolean exclusive, jint device_id) {
    AAudioStreamBuilder* builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK || !builder) return 0;

    AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setSampleRate(builder, sample_rate);
    AAudioStreamBuilder_setFormat(builder, to_aaudio_format(format_code));
    AAudioStreamBuilder_setSharingMode(builder, exclusive ? AAUDIO_SHARING_MODE_EXCLUSIVE : AAUDIO_SHARING_MODE_SHARED);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_NONE);
    AAudioStreamBuilder_setUsage(builder, AAUDIO_USAGE_MEDIA);
    AAudioStreamBuilder_setContentType(builder, AAUDIO_CONTENT_TYPE_MUSIC);
    if (device_id > 0) {
        AAudioStreamBuilder_setDeviceId(builder, device_id);
    }

    AAudioStream* stream = nullptr;
    aaudio_result_t res = AAudioStreamBuilder_openStream(builder, &stream);
    AAudioStreamBuilder_delete(builder);
    if (res != AAUDIO_OK || !stream) {
        LOGI("AAudio open failed rate=%d fmt=%d excl=%d err=%d", sample_rate, format_code, exclusive ? 1 : 0, res);
        return 0;
    }

    const int32_t actual_rate = AAudioStream_getSampleRate(stream);
    const aaudio_format_t actual_fmt = AAudioStream_getFormat(stream);
    LOGI("AAudio opened: req=%d actual=%d fmt=%s excl=%d",
         sample_rate, actual_rate, aaudio_format_name(actual_fmt),
         AAudioStream_getSharingMode(stream) == AAUDIO_SHARING_MODE_EXCLUSIVE ? 1 : 0);

    // Reject if HAL silently downsampled away from requested sample rate or changed format
    if (actual_rate != sample_rate || actual_fmt != to_aaudio_format(format_code)) {
        AAudioStream_close(stream);
        return 0;
    }

    // Set ~100ms buffer size for glitch-free playback
    const int32_t cap = AAudioStream_getBufferCapacityInFrames(stream);
    const int32_t want = std::min(cap, std::max(AAudioStream_getFramesPerBurst(stream) * 4, sample_rate / 10));
    if (want > 0) AAudioStream_setBufferSizeInFrames(stream, want);

    if (AAudioStream_requestStart(stream) != AAUDIO_OK) {
        AAudioStream_close(stream);
        return 0;
    }
    return reinterpret_cast<jlong>(stream);
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeAAudioWrite(
    JNIEnv* env, jclass, jlong handle, jbyteArray jdata, jint byte_offset, jint byte_count, jint bytes_per_frame) {
    auto* stream = reinterpret_cast<AAudioStream*>(handle);
    if (!stream || !jdata || byte_count <= 0 || bytes_per_frame <= 0) return 0;
    const int32_t frames = byte_count / bytes_per_frame;
    if (frames <= 0) return 0;
    jbyte* ptr = env->GetByteArrayElements(jdata, nullptr);
    aaudio_result_t written = AAudioStream_write(stream, ptr + byte_offset, frames, 500000000LL);
    env->ReleaseByteArrayElements(jdata, ptr, JNI_ABORT);
    return written > 0 ? (written * bytes_per_frame) : static_cast<jint>(written);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeAAudioPause(JNIEnv*, jclass, jlong handle) {
    auto* stream = reinterpret_cast<AAudioStream*>(handle);
    if (stream) AAudioStream_requestPause(stream);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeAAudioResume(JNIEnv*, jclass, jlong handle) {
    auto* stream = reinterpret_cast<AAudioStream*>(handle);
    if (stream) AAudioStream_requestStart(stream);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeAAudioFlush(JNIEnv*, jclass, jlong handle) {
    auto* stream = reinterpret_cast<AAudioStream*>(handle);
    if (stream) {
        AAudioStream_requestPause(stream);
        AAudioStream_requestFlush(stream);
        AAudioStream_requestStart(stream);
    }
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeAAudioClose(JNIEnv*, jclass, jlong handle) {
    auto* stream = reinterpret_cast<AAudioStream*>(handle);
    if (stream) {
        AAudioStream_requestStop(stream);
        AAudioStream_close(stream);
    }
}

JNIEXPORT jstring JNICALL
Java_com_aurallis_core_AurallisNative_nativeProbeAAudio(JNIEnv* env, jclass, jint device_id) {
    std::ostringstream oss;
    const int rates[] = {44100, 48000, 96000, 176400, 192000, 352800, 384000};
    const int fmts[] = {1, 2, 0}; // I32, I24, F32
    oss << "[AAudio HAL Probe]\n";
    for (int rate : rates) {
        bool any = false;
        for (int fmt : fmts) {
            AAudioStreamBuilder* b = nullptr;
            if (AAudio_createStreamBuilder(&b) != AAUDIO_OK || !b) continue;
            AAudioStreamBuilder_setDirection(b, AAUDIO_DIRECTION_OUTPUT);
            AAudioStreamBuilder_setChannelCount(b, 2);
            AAudioStreamBuilder_setSampleRate(b, rate);
            AAudioStreamBuilder_setFormat(b, to_aaudio_format(fmt));
            AAudioStreamBuilder_setSharingMode(b, AAUDIO_SHARING_MODE_SHARED);
            AAudioStreamBuilder_setPerformanceMode(b, AAUDIO_PERFORMANCE_MODE_NONE);
            if (device_id > 0) AAudioStreamBuilder_setDeviceId(b, device_id);
            AAudioStream* s = nullptr;
            aaudio_result_t r = AAudioStreamBuilder_openStream(b, &s);
            AAudioStreamBuilder_delete(b);
            if (r == AAUDIO_OK && s) {
                int32_t got_r = AAudioStream_getSampleRate(s);
                aaudio_format_t got_f = AAudioStream_getFormat(s);
                AAudioStream_close(s);
                if (got_r == rate) {
                    if (!any) { oss << "  " << rate << "Hz: "; any = true; }
                    oss << aaudio_format_name(got_f) << " ";
                }
            }
        }
        if (any) oss << "\n";
        else oss << "  " << rate << "Hz: (非対応/リサンプル)\n";
    }
    return env->NewStringUTF(oss.str().c_str());
}

// ---- Direct UAC2 USB Audio Driver (usbfs) ----

JNIEXPORT jstring JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbProbe(
    JNIEnv* env, jclass, jint usbfs_fd, jbyteArray jraw_desc) {
    if (!jraw_desc) return env->NewStringUTF("[Direct UAC2 USB] no descriptors\n");
    const jsize len = env->GetArrayLength(jraw_desc);
    jbyte* ptr = env->GetByteArrayElements(jraw_desc, nullptr);
    std::string rep = dsd::Uac2UsbDriver::probe_device(
        usbfs_fd, reinterpret_cast<const uint8_t*>(ptr), static_cast<size_t>(len));
    env->ReleaseByteArrayElements(jraw_desc, ptr, JNI_ABORT);
    return env->NewStringUTF(rep.c_str());
}

JNIEXPORT jlong JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbOpen(
    JNIEnv* env, jclass, jint usbfs_fd, jbyteArray jraw_desc,
    jint requested_rate, jboolean want_dop, jboolean want_native_dsd,
    jint override_alt_setting, jint max_rate_hz, jint dsd_packing_code, jint dop_alignment_code,
    jintArray jout_params7, jobjectArray jout_err1) {
    if (!jraw_desc) return 0;
    const jsize len = env->GetArrayLength(jraw_desc);
    jbyte* ptr = env->GetByteArrayElements(jraw_desc, nullptr);
    auto drv = std::make_unique<dsd::Uac2UsbDriver>();
    dsd::UacStreamParams params{};
    std::string err;
    const bool ok = drv->open(
        usbfs_fd, reinterpret_cast<const uint8_t*>(ptr), static_cast<size_t>(len),
        static_cast<uint32_t>(requested_rate), want_dop == JNI_TRUE, want_native_dsd == JNI_TRUE,
        params, err,
        static_cast<int>(override_alt_setting),
        static_cast<uint32_t>(std::max(0, static_cast<int>(max_rate_hz))),
        static_cast<int>(dsd_packing_code),
        static_cast<int>(dop_alignment_code));
    env->ReleaseByteArrayElements(jraw_desc, ptr, JNI_ABORT);

    if (!ok) {
        if (jout_err1 && env->GetArrayLength(jout_err1) >= 1) {
            env->SetObjectArrayElement(jout_err1, 0, env->NewStringUTF(err.c_str()));
        }
        return 0;
    }
    if (jout_params7) {
        const jsize n = env->GetArrayLength(jout_params7);
        jint p[7] = {
            static_cast<jint>(params.sample_rate),
            params.subslot_bytes,
            params.has_feedback ? 1 : 0,
            params.is_native_dsd ? 1 : 0,
            params.bit_resolution,
            params.alt_setting,
            params.dop_right_justified_24 ? 1 : 0
        };
        if (n >= 6) {
            env->SetIntArrayRegion(jout_params7, 0, std::min<jsize>(n, 7), p);
        }
    }
    return reinterpret_cast<jlong>(drv.release());
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbWrite(
    JNIEnv* env, jclass, jlong handle, jbyteArray jdata, jint offset, jint len) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (!drv || !jdata || len <= 0) return 0;
    thread_local std::vector<uint8_t> tl_usb;
    if (tl_usb.size() < static_cast<size_t>(len)) tl_usb.resize(static_cast<size_t>(len));
    env->GetByteArrayRegion(jdata, offset, len, reinterpret_cast<jbyte*>(tl_usb.data()));
    return drv->write(tl_usb.data(), static_cast<size_t>(len));
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbSetPaused(JNIEnv*, jclass, jlong handle, jboolean paused) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (drv) drv->set_paused(paused == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbSetBackground(JNIEnv*, jclass, jlong handle, jboolean bg) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (drv) drv->set_background_mode(bg == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbAbortWrite(JNIEnv*, jclass, jlong handle) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (drv) drv->abort_write();
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbClearWriteAbort(JNIEnv*, jclass, jlong handle) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (drv) drv->clear_write_abort();
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbDrainToSilence(JNIEnv*, jclass, jlong handle, jint max_wait_ms) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (drv) drv->drain_to_silence(max_wait_ms);
}

JNIEXPORT jboolean JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbIsOpen(JNIEnv*, jclass, jlong handle) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    return (drv && drv->is_open()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbConsumeNeedFadeIn(JNIEnv*, jclass, jlong handle) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    return (drv && drv->consume_need_fade_in()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbFlush(JNIEnv*, jclass, jlong handle) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (drv) drv->flush();
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbGetIoTid(JNIEnv*, jclass, jlong handle) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    return drv ? static_cast<jint>(drv->io_thread_tid()) : 0;
}

JNIEXPORT jlong JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbUnderruns(JNIEnv*, jclass, jlong handle) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    return drv ? static_cast<jlong>(drv->underrun_count()) : 0L;
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbGetDiag(JNIEnv* env, jclass, jlong handle, jlongArray jout) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (!jout) return;
    const jsize n = env->GetArrayLength(jout);
    if (n < 6) return;
    jlong d[8] = {0, 0, 0, 0, 0, 0, 0, 0};
    if (drv) {
        const auto diag = drv->diagnostics();
        d[0] = static_cast<jlong>(diag.ring_underruns);
        d[1] = static_cast<jlong>(diag.io_drains);
        d[2] = static_cast<jlong>(diag.iso_pkt_errors);
        d[3] = static_cast<jlong>(diag.max_io_gap_ms);
        d[4] = static_cast<jlong>(diag.min_inflight_out);
        d[5] = static_cast<jlong>(diag.primed_out_urbs);
        d[6] = static_cast<jlong>(diag.shallow_underruns);
        d[7] = static_cast<jlong>(diag.ring_fill_min_ms);
    }
    env->SetLongArrayRegion(jout, 0, std::min<jsize>(n, 8), d);
}

JNIEXPORT jstring JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbGetLastTelemetryHistory(JNIEnv* env, jclass) {
    const std::string hist = dsd::Uac2UsbDriver::last_telemetry_history();
    return env->NewStringUTF(hist.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_aurallis_core_AurallisNative_nativeGetLastQoSStatus(JNIEnv* env, jclass) {
    const std::string s = dsd::last_qos_status();
    return env->NewStringUTF(s.empty() ? "(not yet initialized)" : s.c_str());
}

JNIEXPORT jint JNICALL
Java_com_aurallis_core_AurallisNative_nativeGetActiveShaperOrder(JNIEnv*, jclass, jlong handle) {
    auto* eng = reinterpret_cast<AurallisEngine*>(handle);
    return eng ? static_cast<jint>(eng->active_shaper_order.load(std::memory_order_relaxed)) : 0;
}

JNIEXPORT void JNICALL
Java_com_aurallis_core_AurallisNative_nativeUsbClose(JNIEnv*, jclass, jlong handle, jboolean reattach_kernel) {
    auto* drv = reinterpret_cast<dsd::Uac2UsbDriver*>(handle);
    if (drv) {
        drv->drain_silence_and_close(reattach_kernel == JNI_TRUE);
        delete drv;
    }
}

// ---- ALSA /dev/snd Diagnostic Probe (for Android DAPs such as Cayin N7) ----

JNIEXPORT jstring JNICALL
Java_com_aurallis_core_AurallisNative_nativeProbeAlsa(JNIEnv* env, jclass) {
    std::ostringstream oss;
    oss << "[ALSA /dev/snd Probe]\n";
    {
        std::ifstream f("/proc/asound/cards");
        if (f) {
            std::string line;
            while (std::getline(f, line)) {
                if (!line.empty()) oss << "  card: " << line << "\n";
            }
        } else {
            oss << "  /proc/asound/cards: unreadable (errno=" << errno << ")\n";
        }
    }
    {
        std::ifstream f("/proc/asound/pcm");
        if (f) {
            std::string line;
            int count = 0;
            while (std::getline(f, line) && count < 12) {
                if (!line.empty()) { oss << "  pcm: " << line << "\n"; ++count; }
            }
        } else {
            oss << "  /proc/asound/pcm: unreadable (errno=" << errno << ")\n";
        }
    }
    DIR* dir = ::opendir("/dev/snd");
    if (!dir) {
        oss << "  /dev/snd: opendir denied (errno=" << errno << ")\n";
    } else {
        int found = 0;
        while (auto* ent = ::readdir(dir)) {
            if (std::strncmp(ent->d_name, "pcmC", 4) == 0 && std::strchr(ent->d_name, 'p')) {
                std::string path = std::string("/dev/snd/") + ent->d_name;
                int fd = ::open(path.c_str(), O_RDWR | O_NONBLOCK);
                if (fd >= 0) {
                    oss << "  " << path << ": OPEN OK!\n";
                    ::close(fd);
                } else {
                    oss << "  " << path << ": denied (errno=" << errno << ")\n";
                }
                if (++found >= 12) break;
            }
        }
        ::closedir(dir);
        if (found == 0) oss << "  /dev/snd: no pcmC*p nodes visible\n";
    }
    return env->NewStringUTF(oss.str().c_str());
}

JNIEXPORT jstring JNICALL
Java_com_aurallis_core_AurallisNative_nativeGetSystemProperty(JNIEnv* env, jclass, jstring jkey) {
    const std::string key = jstring_to_utf8(env, jkey);
    if (key.empty()) return env->NewStringUTF("");
    char value[PROP_VALUE_MAX] = {};
    const int len = __system_property_get(key.c_str(), value);
    if (len <= 0) return env->NewStringUTF("");
    return env->NewStringUTF(value);
}

// ---- On-device ARM64 FP64 DSP Self-Test ----
JNIEXPORT jstring JNICALL
Java_com_aurallis_core_AurallisNative_nativeSelfTest(JNIEnv* env, jclass) {
    try {
        constexpr unsigned rate = 44100;
        constexpr size_t total = rate * 1; // 1 second test tone
        std::vector<dsd::Frame> tone(total);
        for (size_t i = 0; i < total; ++i) {
            const double s = 0.5 * std::sin(2.0 * 3.14159265358979323846 * 1000.0 * double(i) / double(rate));
            tone[i] = {s, s};
        }

        // 1. PCM 176.4 kHz + aura-dpss-gauss-medium + Organic Engine (warm) + shaper-9
        dsd::DspOptions pcm_opt{};
        pcm_opt.input_rate = rate;
        pcm_opt.base_rate = 44100;
        pcm_opt.pcm_output = true;
        pcm_opt.pcm_output_rate = 176400;
        pcm_opt.pcm_bits = 32;
        pcm_opt.pcm_shaper = dsd::PcmShaper::shaper9;
        pcm_opt.filter = dsd::filter_from("aura-dpss-gauss-medium");
        pcm_opt.amp = {true, dsd::TubeMode::warm, 45u, 40u, 45u, true};
        pcm_opt.parallel_modulation = false;

        const auto t0 = std::chrono::steady_clock::now();
        dsd::Converter pcm_conv(pcm_opt);
        size_t pcm_out = 0;
        for (size_t off = 0; off < total; off += 2048) {
            const size_t n = std::min<size_t>(2048, total - off);
            pcm_out += pcm_conv.process_pcm(std::span<const dsd::Frame>(tone.data() + off, n), 0.0).size();
        }
        const double pcm_sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        const double pcm_rt = 1.0 / std::max(1e-6, pcm_sec);

        // 2. DSD128 + aura-apod-minimax-Linear + Organic Engine + sdm7-balanced
        dsd::DspOptions dsd_opt{};
        dsd_opt.input_rate = rate;
        dsd_opt.base_rate = 44100;
        dsd_opt.multiplier = 128;
        dsd_opt.pcm_output = false;
        dsd_opt.filter = dsd::filter_from("aura-apod-minimax-Linear");
        dsd_opt.noise = dsd::modulator_from("sdm7-balanced");
        dsd_opt.amp = {true, dsd::TubeMode::warm, 45u, 40u, 45u, true};
        dsd_opt.parallel_modulation = false;

        const auto t1 = std::chrono::steady_clock::now();
        dsd::Converter dsd_conv(dsd_opt);
        size_t dsd_bytes = 0;
        for (size_t off = 0; off < total; off += 2048) {
            const size_t n = std::min<size_t>(2048, total - off);
            dsd_bytes += dsd_conv.process(std::span<const dsd::Frame>(tone.data() + off, n), 0.0).size();
        }
        const double dsd_sec = std::chrono::duration<double>(std::chrono::steady_clock::now() - t1).count();
        const double dsd_rt = 1.0 / std::max(1e-6, dsd_sec);

        std::ostringstream oss;
        oss.setf(std::ios::fixed);
        oss.precision(2);
#if defined(__aarch64__)
        oss << "ARM64 NEON FP64 OK\n";
#else
        oss << "Portable FP64 OK\n";
#endif
        oss << "PCM 176.4k + Organic: " << pcm_rt << "x (frames=" << pcm_out << ", resets=" << pcm_conv.resets() << ")\n";
        oss << "DSD128 SDM7 + Organic: " << dsd_rt << "x (bytes=" << dsd_bytes << ", resets=" << dsd_conv.resets() << ")";
        return env->NewStringUTF(oss.str().c_str());
    } catch (const std::exception& e) {
        return env->NewStringUTF((std::string("FAIL: ") + e.what()).c_str());
    }
}

} // extern "C"

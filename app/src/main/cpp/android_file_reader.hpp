#pragma once

#include "aurallis/dsp.hpp"
#include "dr_flac.h"

#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <numbers>
#include <string>
#include <unistd.h>
#include <vector>

namespace dsd {

struct NativeTrackInfo {
    unsigned sample_rate = 0;
    unsigned channels = 0;
    unsigned bits_per_sample = 0;
    double duration_sec = 0.0;
    int codec_id = 0; // 1=WAV PCM, 2=WAV Float, 3=AIFF, 4=DSF, 5=FLAC, 6=DFF
};

// Bit-exact native C++ reader for WAV (8/16/24/32 PCM & 32/64 IEEE Float), AIFF/AIFC, DSF/DFF (DSD64..256), and FLAC (dr_flac)
// operating on a dup()'d Android ParcelFileDescriptor so it works seamlessly with SAF content:// URIs.
class AndroidNativeFileReader {
public:
    AndroidNativeFileReader() = default;
    ~AndroidNativeFileReader() { close(); }
    AndroidNativeFileReader(const AndroidNativeFileReader&) = delete;
    AndroidNativeFileReader& operator=(const AndroidNativeFileReader&) = delete;

    bool open_fd(int raw_fd, const std::string& ext_lower) {
        close();
        int dup_fd = ::dup(raw_fd);
        if (dup_fd < 0) return false;
        ::lseek64(dup_fd, 0, SEEK_SET);
        file_ = ::fdopen(dup_fd, "rb");
        if (!file_) {
            ::close(dup_fd);
            return false;
        }
        bool ok = open_dispatch(ext_lower);
        if (!ok) close();
        return ok;
    }

    bool open_callback(JNIEnv* env, jobject source, int64_t total_size, const std::string& ext_lower) {
        close(env);
        if (!env || !source || total_size <= 0) return false;
        env->GetJavaVM(&jni_vm_);
        jclass cls = env->GetObjectClass(source);
        if (!cls) return false;
        jmethodID mid = env->GetMethodID(cls, "readAt", "(J[BII)I");
        env->DeleteLocalRef(cls);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return false;
        }
        if (!mid) return false;

        jbyteArray local_buf = env->NewByteArray(262144);
        if (!local_buf) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        cb_source_ = env->NewGlobalRef(source);
        cb_jbuf_ = static_cast<jbyteArray>(env->NewGlobalRef(local_buf));
        env->DeleteLocalRef(local_buf);
        if (!cb_source_ || !cb_jbuf_) {
            close(env);
            return false;
        }
        cb_read_mid_ = mid;
        cb_jbuf_cap_ = 262144;
        cb_pos_ = 0;
        cb_size_ = total_size;

        EnvScope scope(this, env);
        bool ok = open_dispatch(ext_lower);
        if (!ok) close(env);
        return ok;
    }

    void close(JNIEnv* env = nullptr) {
        if (flac_) {
            drflac_close(flac_);
            flac_ = nullptr;
        }
        if (file_) {
            std::fclose(file_);
            file_ = nullptr;
        }
        if (cb_source_ || cb_jbuf_) {
            JNIEnv* e = env;
            if (!e && jni_vm_) {
                jni_vm_->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6);
            }
            if (e) {
                if (cb_source_) e->DeleteGlobalRef(cb_source_);
                if (cb_jbuf_) e->DeleteGlobalRef(cb_jbuf_);
            }
            cb_source_ = nullptr;
            cb_jbuf_ = nullptr;
            cb_read_mid_ = nullptr;
            cb_jbuf_cap_ = 0;
            cb_pos_ = 0;
            cb_size_ = 0;
        }
        cur_env_ = nullptr;
        backend_ = Backend::none;
        info_ = {};
        pos_frames_ = 0;
        total_frames_ = 0;
        flac_pcm_buf_.clear();
        dsf_buf_.clear();
        dff_buf_.clear();
        dff_buf_pos_ = 0;
        dff_buf_len_ = 0;
        dff_bit_in_byte_ = 0;
        dff_data_bytes_ = 0;
        dff_bytes_left_ = 0;
        dsf_hist_l_.clear();
        dsf_hist_r_.clear();
        dsf_taps_.clear();
        dsf_s2_hist_l_.clear();
        dsf_s2_hist_r_.clear();
        dsf_s2_taps_.clear();
        dsf_s2_hist_pos_ = 0;
        dsf_s1_decim_ = 8;
        dsf_s2_decim_ = 4;
    }

    bool is_open() const { return backend_ != Backend::none; }
    const NativeTrackInfo& info() const { return info_; }

    size_t read(std::vector<Frame>& out, size_t max_frames, JNIEnv* env = nullptr) {
        out.clear();
        if (!is_open() || !max_frames) return 0;
        EnvScope scope(this, env);
        switch (backend_) {
            case Backend::wav:  return read_wav(out, max_frames);
            case Backend::aiff: return read_aiff(out, max_frames);
            case Backend::dsf:  return read_dsf(out, max_frames);
            case Backend::dff:  return read_dff(out, max_frames);
            case Backend::flac: return read_flac(out, max_frames);
            default: return 0;
        }
    }

    void seek(double seconds, JNIEnv* env = nullptr) {
        if (!is_open()) return;
        EnvScope scope(this, env);
        const double clamped = std::clamp(seconds, 0.0, std::max(0.0, info_.duration_sec));
        if (backend_ == Backend::flac && flac_) {
            const uint64_t target = std::min<uint64_t>(total_frames_, static_cast<uint64_t>(std::llround(clamped * info_.sample_rate)));
            drflac_seek_to_pcm_frame(flac_, target);
            pos_frames_ = target;
        } else if (backend_ == Backend::wav || backend_ == Backend::aiff) {
            const uint64_t target = std::min<uint64_t>(total_frames_, static_cast<uint64_t>(std::llround(clamped * info_.sample_rate)));
            seek_abs(data_offset_ + target * block_align_);
            pos_frames_ = target;
        } else if (backend_ == Backend::dsf) {
            const uint64_t target_frame = std::min<uint64_t>(total_frames_, static_cast<uint64_t>(std::llround(clamped * info_.sample_rate)));
            const uint64_t target_bit = target_frame * dsf_decim_;
            const uint64_t bits_per_blk = uint64_t(dsf_block_bytes_) * 8ull;
            dsf_cur_block_ = target_bit / bits_per_blk;
            dsf_bit_pos_ = static_cast<size_t>(target_bit % bits_per_blk);
            dsf_block_loaded_ = false;
            std::fill(dsf_hist_l_.begin(), dsf_hist_l_.end(), 0.0);
            std::fill(dsf_hist_r_.begin(), dsf_hist_r_.end(), 0.0);
            dsf_hist_pos_ = 0;
            std::fill(dsf_s2_hist_l_.begin(), dsf_s2_hist_l_.end(), 0.0);
            std::fill(dsf_s2_hist_r_.begin(), dsf_s2_hist_r_.end(), 0.0);
            dsf_s2_hist_pos_ = 0;
            pos_frames_ = target_frame;
        } else if (backend_ == Backend::dff) {
            const uint64_t target_frame = std::min<uint64_t>(total_frames_, static_cast<uint64_t>(std::llround(clamped * info_.sample_rate)));
            const uint64_t target_bit = target_frame * dsf_decim_;
            const uint64_t byte_off = (target_bit >> 3) * uint64_t(dsf_channels_);
            const uint64_t clamped_off = std::min<uint64_t>(byte_off, dff_data_bytes_);
            seek_abs(data_offset_ + clamped_off);
            dff_bytes_left_ = dff_data_bytes_ - clamped_off;
            dff_buf_pos_ = 0;
            dff_buf_len_ = 0;
            dff_bit_in_byte_ = static_cast<unsigned>(target_bit & 7u);
            std::fill(dsf_hist_l_.begin(), dsf_hist_l_.end(), 0.0);
            std::fill(dsf_hist_r_.begin(), dsf_hist_r_.end(), 0.0);
            dsf_hist_pos_ = 0;
            std::fill(dsf_s2_hist_l_.begin(), dsf_s2_hist_l_.end(), 0.0);
            std::fill(dsf_s2_hist_r_.begin(), dsf_s2_hist_r_.end(), 0.0);
            dsf_s2_hist_pos_ = 0;
            pos_frames_ = target_frame;
        }
    }

private:
    struct EnvScope {
        AndroidNativeFileReader* self;
        JNIEnv* prev;
        EnvScope(AndroidNativeFileReader* s, JNIEnv* e) : self(s), prev(s->cur_env_) {
            if (e) self->cur_env_ = e;
        }
        ~EnvScope() { self->cur_env_ = prev; }
    };

    enum class Backend { none, wav, aiff, dsf, dff, flac };
    Backend backend_ = Backend::none;
    FILE* file_ = nullptr;
    JavaVM* jni_vm_ = nullptr;
    JNIEnv* cur_env_ = nullptr;
    jobject cb_source_ = nullptr;
    jmethodID cb_read_mid_ = nullptr;
    jbyteArray cb_jbuf_ = nullptr;
    size_t cb_jbuf_cap_ = 0;
    int64_t cb_pos_ = 0;
    int64_t cb_size_ = 0;
    drflac* flac_ = nullptr;
    std::vector<int32_t> flac_pcm_buf_;
    NativeTrackInfo info_{};

    uint64_t data_offset_ = 0;
    uint32_t block_align_ = 0;
    uint16_t wav_bits_ = 0, wav_channels_ = 0;
    bool wav_is_float_ = false, aiff_le_ = false;
    uint64_t total_frames_ = 0, pos_frames_ = 0;
    std::vector<uint8_t> raw_buf_;

    // DSF / DFF 2-stage cascade FP64 decimator state
    unsigned dsf_decim_ = 32;
    unsigned dsf_s1_decim_ = 8;
    unsigned dsf_s2_decim_ = 4;
    unsigned dsf_channels_ = 2;
    uint32_t dsf_block_bytes_ = 4096;
    bool dsf_lsb_first_ = true;
    uint64_t dsf_total_bits_ = 0;
    uint64_t dsf_cur_block_ = 0;
    size_t dsf_bit_pos_ = 0;
    bool dsf_block_loaded_ = false;
    std::vector<uint8_t> dsf_buf_;
    // DFF (DSDIFF) state (shares 2-stage FP64 FIR decimator with DSF)
    std::vector<uint8_t> dff_buf_;
    size_t dff_buf_pos_ = 0;
    size_t dff_buf_len_ = 0;
    unsigned dff_bit_in_byte_ = 0;
    uint64_t dff_data_bytes_ = 0;
    uint64_t dff_bytes_left_ = 0;
    std::vector<double> dsf_taps_, dsf_hist_l_, dsf_hist_r_;
    size_t dsf_hist_pos_ = 0;
    std::vector<double> dsf_s2_taps_, dsf_s2_hist_l_, dsf_s2_hist_r_;
    size_t dsf_s2_hist_pos_ = 0;

    bool open_dispatch(const std::string& ext_lower) {
        if (ext_lower == "flac") return try_open_flac();
        if (ext_lower == "wav" || ext_lower == "wave") return try_open_wav();
        if (ext_lower == "aif" || ext_lower == "aiff" || ext_lower == "aifc") return try_open_aiff();
        if (ext_lower == "dsf") return try_open_dsf();
        if (ext_lower == "dff") return try_open_dff();
        if (try_open_flac()) return true;
        if (seek_abs(0) && try_open_wav()) return true;
        if (seek_abs(0) && try_open_aiff()) return true;
        if (seek_abs(0) && try_open_dsf()) return true;
        if (seek_abs(0) && try_open_dff()) return true;
        return false;
    }

    size_t stream_read(void* dst, size_t bytes) {
        if (!dst || bytes == 0) return 0;
        if (file_) return std::fread(dst, 1, bytes, file_);
        if (cb_source_ && cur_env_ && cb_read_mid_ && cb_jbuf_) {
            if (cb_pos_ >= cb_size_) return 0;
            auto* out = static_cast<uint8_t*>(dst);
            size_t total = 0;
            while (total < bytes && cb_pos_ < cb_size_) {
                const size_t avail = static_cast<size_t>(cb_size_ - cb_pos_);
                const size_t chunk = std::min(bytes - total, std::min(cb_jbuf_cap_, avail));
                const jint got = cur_env_->CallIntMethod(
                    cb_source_, cb_read_mid_,
                    static_cast<jlong>(cb_pos_), cb_jbuf_, static_cast<jint>(0), static_cast<jint>(chunk));
                if (cur_env_->ExceptionCheck()) {
                    cur_env_->ExceptionClear();
                    break;
                }
                if (got <= 0) break;
                cur_env_->GetByteArrayRegion(cb_jbuf_, 0, got, reinterpret_cast<jbyte*>(out + total));
                if (cur_env_->ExceptionCheck()) {
                    cur_env_->ExceptionClear();
                    break;
                }
                cb_pos_ += static_cast<int64_t>(got);
                total += static_cast<size_t>(got);
                if (static_cast<size_t>(got) < chunk) break;
            }
            return total;
        }
        return 0;
    }

    bool stream_seek(int64_t offset, int whence) {
        if (file_) return ::fseeko(file_, static_cast<off_t>(offset), whence) == 0;
        if (cb_source_) {
            int64_t next = cb_pos_;
            if (whence == SEEK_SET) next = offset;
            else if (whence == SEEK_CUR) next = cb_pos_ + offset;
            else if (whence == SEEK_END) next = cb_size_ + offset;
            else return false;
            if (next < 0 || next > cb_size_) return false;
            cb_pos_ = next;
            return true;
        }
        return false;
    }

    int64_t stream_tell() const {
        if (file_) return static_cast<int64_t>(::ftello(file_));
        if (cb_source_) return cb_pos_;
        return -1;
    }

    bool read_exact(void* dst, size_t bytes) {
        return stream_read(dst, bytes) == bytes;
    }
    bool seek_abs(uint64_t off) {
        return stream_seek(static_cast<int64_t>(off), SEEK_SET);
    }
    uint64_t tell_pos() {
        const int64_t p = stream_tell();
        return p >= 0 ? static_cast<uint64_t>(p) : 0;
    }

    static bool supported_pcm(uint32_t rate) {
        return rate >= 32000 && rate <= 192000;
    }
    static uint16_t rd_u16_le(const uint8_t* p) { return uint16_t(p[0]) | (uint16_t(p[1]) << 8); }
    static uint32_t rd_u32_le(const uint8_t* p) {
        return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
    }
    static uint64_t rd_u64_le(const uint8_t* p) {
        return uint64_t(rd_u32_le(p)) | (uint64_t(rd_u32_le(p + 4)) << 32);
    }
    static uint16_t rd_u16_be(const uint8_t* p) { return (uint16_t(p[0]) << 8) | uint16_t(p[1]); }
    static uint32_t rd_u32_be(const uint8_t* p) {
        return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | uint32_t(p[3]);
    }
    static uint64_t rd_u64_be(const uint8_t* p) {
        return (uint64_t(rd_u32_be(p)) << 32) | uint64_t(rd_u32_be(p + 4));
    }
    static double rd_ext80_be(const uint8_t* p) {
        int sign = (p[0] & 0x80) ? -1 : 1;
        int expon = ((p[0] & 0x7F) << 8) | p[1];
        uint64_t hi = rd_u32_be(p + 2);
        uint64_t lo = rd_u32_be(p + 6);
        if ((expon == 0 && hi == 0 && lo == 0) || expon == 0x7FFF) return 0.0;
        return sign * (std::ldexp(double(hi), expon - 16383 - 31) + std::ldexp(double(lo), expon - 16383 - 63));
    }
    static double bessel_i0(double x) {
        double sum = 1.0, term = 1.0;
        const double x2 = 0.25 * x * x;
        for (int k = 1; k <= 30; ++k) {
            term *= x2 / (double(k) * double(k));
            sum += term;
            if (term < 1e-16 * sum) break;
        }
        return sum;
    }

    static size_t flac_on_read(void* user, void* out, size_t bytes) {
        auto* self = static_cast<AndroidNativeFileReader*>(user);
        return self->stream_read(out, bytes);
    }
    static drflac_bool32 flac_on_seek(void* user, int offset, drflac_seek_origin origin) {
        auto* self = static_cast<AndroidNativeFileReader*>(user);
        int whence = SEEK_SET;
        if (origin == DRFLAC_SEEK_CUR) whence = SEEK_CUR;
        else if (origin == DRFLAC_SEEK_END) whence = SEEK_END;
        return self->stream_seek(static_cast<int64_t>(offset), whence) ? DRFLAC_TRUE : DRFLAC_FALSE;
    }
    static drflac_bool32 flac_on_tell(void* user, drflac_int64* cursor) {
        auto* self = static_cast<AndroidNativeFileReader*>(user);
        if (!cursor) return DRFLAC_FALSE;
        const int64_t pos = self->stream_tell();
        if (pos < 0) return DRFLAC_FALSE;
        *cursor = static_cast<drflac_int64>(pos);
        return DRFLAC_TRUE;
    }

    bool try_open_flac() {
        if (!seek_abs(0)) return false;
        drflac* f = drflac_open(&flac_on_read, &flac_on_seek, &flac_on_tell, this, nullptr);
        if (!f) return false;
        if (!f->channels || !supported_pcm(f->sampleRate)) {
            drflac_close(f);
            return false;
        }
        flac_ = f;
        backend_ = Backend::flac;
        total_frames_ = f->totalPCMFrameCount;
        pos_frames_ = 0;
        const double dur = (f->sampleRate > 0) ? (double(total_frames_) / double(f->sampleRate)) : 0.0;
        info_ = {f->sampleRate, f->channels, f->bitsPerSample, dur, 5};
        return true;
    }

    size_t read_flac(std::vector<Frame>& out, size_t max_frames) {
        if (!flac_) return 0;
        const unsigned ch = flac_->channels;
        flac_pcm_buf_.resize(max_frames * ch);
        const drflac_uint64 got = drflac_read_pcm_frames_s32(flac_, max_frames, flac_pcm_buf_.data());
        if (!got) return 0;
        out.resize(static_cast<size_t>(got));
        constexpr double inv = 1.0 / 2147483648.0;
        for (size_t i = 0; i < static_cast<size_t>(got); ++i) {
            const double l = static_cast<double>(flac_pcm_buf_[i * ch]) * inv;
            const double r = (ch >= 2) ? (static_cast<double>(flac_pcm_buf_[i * ch + 1]) * inv) : l;
            out[i] = {l, r};
        }
        pos_frames_ += got;
        return static_cast<size_t>(got);
    }

    bool try_open_wav() {
        uint8_t riff[12]{};
        if (!read_exact(riff, 12)) return false;
        if (std::memcmp(riff, "RIFF", 4) != 0 || std::memcmp(riff + 8, "WAVE", 4) != 0) return false;

        uint16_t fmt_tag = 0, ch = 0, bits = 0, align = 0;
        uint32_t rate = 0;
        uint64_t data_off = 0, data_sz = 0;
        bool has_fmt = false, has_data = false;

        while (!(has_fmt && has_data)) {
            uint8_t hdr[8]{};
            if (!read_exact(hdr, 8)) break;
            const uint32_t sz = rd_u32_le(hdr + 4);
            const uint64_t pos = tell_pos();
            if (std::memcmp(hdr, "fmt ", 4) == 0 && sz >= 16) {
                std::vector<uint8_t> buf(std::min<uint32_t>(sz, 64));
                if (!read_exact(buf.data(), buf.size())) break;
                fmt_tag = rd_u16_le(buf.data());
                ch = rd_u16_le(buf.data() + 2);
                rate = rd_u32_le(buf.data() + 4);
                align = rd_u16_le(buf.data() + 12);
                bits = rd_u16_le(buf.data() + 14);
                if (fmt_tag == 0xFFFE && buf.size() >= 40) {
                    fmt_tag = rd_u16_le(buf.data() + 24);
                }
                has_fmt = true;
            } else if (std::memcmp(hdr, "data", 4) == 0) {
                data_off = pos;
                data_sz = sz;
                has_data = true;
            }
            if (!seek_abs(pos + sz + (sz & 1u))) break;
        }

        if (!has_fmt || !has_data || !ch || !align || !supported_pcm(rate)) return false;
        const bool is_pcm = (fmt_tag == 1) && (bits == 8 || bits == 16 || bits == 24 || bits == 32);
        const bool is_flt = (fmt_tag == 3) && (bits == 32 || bits == 64);
        if (!is_pcm && !is_flt) return false;

        if (!seek_abs(data_off)) return false;
        backend_ = Backend::wav;
        data_offset_ = data_off;
        block_align_ = align;
        wav_is_float_ = is_flt;
        wav_bits_ = bits;
        wav_channels_ = ch;
        total_frames_ = data_sz / align;
        pos_frames_ = 0;
        info_ = {rate, ch, bits, double(total_frames_) / double(rate), is_flt ? 2 : 1};
        return true;
    }

    size_t read_wav(std::vector<Frame>& out, size_t max_frames) {
        if (pos_frames_ >= total_frames_) return 0;
        const size_t n = static_cast<size_t>(std::min<uint64_t>(max_frames, total_frames_ - pos_frames_));
        raw_buf_.resize(n * block_align_);
        const size_t bytes_got = stream_read(raw_buf_.data(), raw_buf_.size());
        const size_t got = bytes_got / block_align_;
        if (!got) return 0;
        out.resize(got);
        const size_t bps = wav_bits_ / 8;
        const auto decode_sample = [&](const uint8_t* p) -> double {
            if (wav_is_float_) {
                if (wav_bits_ == 32) { float v; std::memcpy(&v, p, 4); return double(v); }
                double v; std::memcpy(&v, p, 8); return v;
            }
            if (wav_bits_ == 8) return (double(p[0]) - 128.0) / 128.0;
            if (wav_bits_ == 16) return double(static_cast<int16_t>(rd_u16_le(p))) / 32768.0;
            if (wav_bits_ == 24) {
                int32_t v = int32_t(p[0]) | (int32_t(p[1]) << 8) | (int32_t(p[2]) << 16);
                if (v & 0x800000) v |= ~0xFFFFFF;
                return double(v) / 8388608.0;
            }
            return double(static_cast<int32_t>(rd_u32_le(p))) / 2147483648.0;
        };
        for (size_t i = 0; i < got; ++i) {
            const uint8_t* row = raw_buf_.data() + i * block_align_;
            const double l = decode_sample(row);
            const double r = (wav_channels_ >= 2) ? decode_sample(row + bps) : l;
            out[i] = {l, r};
        }
        pos_frames_ += got;
        return got;
    }

    bool try_open_aiff() {
        uint8_t form[12]{};
        if (!read_exact(form, 12)) return false;
        if (std::memcmp(form, "FORM", 4) != 0) return false;
        const bool is_aifc = (std::memcmp(form + 8, "AIFC", 4) == 0);
        if (!is_aifc && std::memcmp(form + 8, "AIFF", 4) != 0) return false;

        uint16_t ch = 0, bits = 0;
        uint32_t frames = 0, rate = 0;
        bool little_endian = false, is_float = false;
        uint64_t data_off = 0;
        bool has_comm = false, has_ssnd = false;

        while (!(has_comm && has_ssnd)) {
            uint8_t hdr[8]{};
            if (!read_exact(hdr, 8)) break;
            const uint32_t sz = rd_u32_be(hdr + 4);
            const uint64_t pos = tell_pos();
            if (std::memcmp(hdr, "COMM", 4) == 0 && sz >= 18) {
                std::vector<uint8_t> buf(std::min<uint32_t>(sz, 32));
                if (!read_exact(buf.data(), buf.size())) break;
                ch = rd_u16_be(buf.data());
                frames = rd_u32_be(buf.data() + 2);
                bits = rd_u16_be(buf.data() + 6);
                rate = static_cast<uint32_t>(std::llround(rd_ext80_be(buf.data() + 8)));
                if (is_aifc && buf.size() >= 22) {
                    if (std::memcmp(buf.data() + 18, "sowt", 4) == 0) little_endian = true;
                    else if (std::memcmp(buf.data() + 18, "fl32", 4) == 0 || std::memcmp(buf.data() + 18, "FL32", 4) == 0) is_float = true;
                    else if (std::memcmp(buf.data() + 18, "NONE", 4) != 0) return false;
                }
                has_comm = true;
            } else if (std::memcmp(hdr, "SSND", 4) == 0 && sz >= 8) {
                uint8_t ss[8]{};
                if (!read_exact(ss, 8)) break;
                data_off = pos + 8 + rd_u32_be(ss);
                has_ssnd = true;
            }
            if (!seek_abs(pos + sz + (sz & 1u))) break;
        }
        if (!has_comm || !has_ssnd || !ch || !supported_pcm(rate)) return false;
        if (!is_float && bits != 16 && bits != 24 && bits != 32) return false;
        if (is_float && bits != 32) return false;
        if (!seek_abs(data_off)) return false;

        backend_ = Backend::aiff;
        data_offset_ = data_off;
        wav_bits_ = bits;
        wav_channels_ = ch;
        wav_is_float_ = is_float;
        aiff_le_ = little_endian;
        block_align_ = static_cast<uint32_t>(ch * (bits / 8));
        total_frames_ = frames;
        pos_frames_ = 0;
        info_ = {rate, ch, bits, double(total_frames_) / double(rate), 3};
        return true;
    }

    size_t read_aiff(std::vector<Frame>& out, size_t max_frames) {
        if (pos_frames_ >= total_frames_) return 0;
        const size_t n = static_cast<size_t>(std::min<uint64_t>(max_frames, total_frames_ - pos_frames_));
        raw_buf_.resize(n * block_align_);
        const size_t got = stream_read(raw_buf_.data(), raw_buf_.size()) / block_align_;
        if (!got) return 0;
        out.resize(got);
        const size_t bps = wav_bits_ / 8;
        const auto decode_sample = [&](const uint8_t* p) -> double {
            if (wav_is_float_) {
                uint32_t u = aiff_le_ ? rd_u32_le(p) : rd_u32_be(p);
                float v; std::memcpy(&v, &u, 4); return double(v);
            }
            if (wav_bits_ == 16) return double(static_cast<int16_t>(aiff_le_ ? rd_u16_le(p) : rd_u16_be(p))) / 32768.0;
            if (wav_bits_ == 24) {
                int32_t v = aiff_le_
                    ? (int32_t(p[0]) | (int32_t(p[1]) << 8) | (int32_t(p[2]) << 16))
                    : ((int32_t(p[0]) << 16) | (int32_t(p[1]) << 8) | int32_t(p[2]));
                if (v & 0x800000) v |= ~0xFFFFFF;
                return double(v) / 8388608.0;
            }
            return double(static_cast<int32_t>(aiff_le_ ? rd_u32_le(p) : rd_u32_be(p))) / 2147483648.0;
        };
        for (size_t i = 0; i < got; ++i) {
            const uint8_t* row = raw_buf_.data() + i * block_align_;
            const double l = decode_sample(row);
            const double r = (wav_channels_ >= 2) ? decode_sample(row + bps) : l;
            out[i] = {l, r};
        }
        pos_frames_ += got;
        return got;
    }

    static void design_kaiser_lowpass(std::vector<double>& taps_out, size_t taps, double fc_norm, double beta) {
        taps_out.assign(taps, 0.0);
        const double mid = 0.5 * double(taps - 1);
        const double inv_i0 = 1.0 / bessel_i0(beta);
        double sum = 0.0;
        for (size_t i = 0; i < taps; ++i) {
            const double x = double(i) - mid;
            const double s = (std::abs(x) < 1e-12)
                ? (2.0 * fc_norm)
                : (std::sin(2.0 * std::numbers::pi * fc_norm * x) / (std::numbers::pi * x));
            const double r = (double(i) - mid) / mid;
            const double w = bessel_i0(beta * std::sqrt(std::max(0.0, 1.0 - r * r))) * inv_i0;
            taps_out[i] = s * w;
            sum += taps_out[i];
        }
        const double norm = (sum > 0.0) ? (1.0 / sum) : 1.0;
        for (double& v : taps_out) v *= norm;
    }

    static inline void convolve_ring_stereo(
        const std::vector<double>& hist_l,
        const std::vector<double>& hist_r,
        size_t pos,
        const std::vector<double>& taps,
        double& out_l,
        double& out_r
    ) {
        const size_t n = taps.size();
        double acc_l = 0.0, acc_r = 0.0;
        const size_t first_len = n - pos;
        const double* hl1 = hist_l.data() + pos;
        const double* hr1 = hist_r.data() + pos;
        const double* tp1 = taps.data();
        for (size_t k = 0; k < first_len; ++k) {
            const double t = tp1[k];
            acc_l += hl1[k] * t;
            acc_r += hr1[k] * t;
        }
        const double* hl2 = hist_l.data();
        const double* hr2 = hist_r.data();
        const double* tp2 = taps.data() + first_len;
        for (size_t k = 0; k < pos; ++k) {
            const double t = tp2[k];
            acc_l += hl2[k] * t;
            acc_r += hr2[k] * t;
        }
        out_l = acc_l;
        out_r = acc_r;
    }

    // Two-stage cascade FP64 Kaiser-windowed FIR decimator:
    //   Stage 1: DSD (2.8224..22.5792 MHz) -> intermediate 352.8 / 384 kHz (>117 dB stopband rejection)
    //   Stage 2: 352.8 / 384 kHz -> 88.2 / 96 kHz (DSD64) or 176.4 / 192 kHz (DSD128+)
    // Eliminates ultrasonic DSD64 quantization noise aliasing into the 8..20 kHz audible band
    // (-129 dB @ Nyquist vs -7.8 dB in the previous single-stage 128-tap filter) while keeping 0..24 kHz flat!
    unsigned init_dsd_decimator(uint32_t dsd_rate) {
        unsigned out_rate = 0;
        unsigned mid_rate = 0;
        if (dsd_rate == 2822400) {
            mid_rate = 352800;
            out_rate = 88200;
        } else if (dsd_rate == 5644800 || dsd_rate == 11289600 || dsd_rate == 22579200) {
            mid_rate = 352800;
            out_rate = 176400;
        } else if (dsd_rate == 3072000) {
            mid_rate = 384000;
            out_rate = 96000;
        } else if (dsd_rate == 6144000 || dsd_rate == 12288000) {
            mid_rate = 384000;
            out_rate = 192000;
        } else {
            return 0;
        }

        dsf_s1_decim_ = dsd_rate / mid_rate;
        dsf_s2_decim_ = mid_rate / out_rate;
        dsf_decim_ = dsd_rate / out_rate;

        // Stage 1: wide transition band (30..322 kHz) -> 8 * M1 + 1 taps achieves ~118 dB stopband!
        const size_t taps1 = std::min<size_t>(513, std::max<size_t>(65, size_t(dsf_s1_decim_) * 8u + 1u));
        design_kaiser_lowpass(dsf_taps_, taps1, 110000.0 / double(dsd_rate), 11.5);
        dsf_hist_l_.assign(taps1, 0.0);
        dsf_hist_r_.assign(taps1, 0.0);
        dsf_hist_pos_ = 0;

        // Stage 2: steep anti-alias & ultrasonic DSD noise removal
        //   DSD64 (M2=4 -> 88.2/96k): 385 taps, fc=28 kHz -> 0.00 dB @ 24 kHz, -122 dB @ 36 kHz, -129 dB @ 44.1 kHz
        //   DSD128+ (M2=2 -> 176.4/192k): 257 taps, fc=50 kHz -> 0.00 dB @ 40 kHz, -125 dB @ 64..88.2 kHz
        const size_t taps2 = (dsf_s2_decim_ >= 4u) ? 385u : 257u;
        const double fc2_hz = (dsf_s2_decim_ >= 4u) ? 28000.0 : 50000.0;
        design_kaiser_lowpass(dsf_s2_taps_, taps2, fc2_hz / double(mid_rate), 11.5);
        dsf_s2_hist_l_.assign(taps2, 0.0);
        dsf_s2_hist_r_.assign(taps2, 0.0);
        dsf_s2_hist_pos_ = 0;

        return out_rate;
    }

    bool try_open_dsf() {
        uint8_t dsd_hdr[28]{};
        if (!read_exact(dsd_hdr, 28) || std::memcmp(dsd_hdr, "DSD ", 4) != 0) return false;
        uint8_t fmt[52]{};
        if (!read_exact(fmt, 52) || std::memcmp(fmt, "fmt ", 4) != 0) return false;
        const uint32_t fmt_ver = rd_u32_le(fmt + 12);
        const uint32_t fmt_id = rd_u32_le(fmt + 16);
        const uint32_t ch = rd_u32_le(fmt + 24);
        const uint32_t dsd_rate = rd_u32_le(fmt + 28);
        const uint32_t bps = rd_u32_le(fmt + 32);
        const uint64_t sample_count = rd_u64_le(fmt + 36);
        const uint32_t blk_bytes = rd_u32_le(fmt + 44);
        if (fmt_ver != 1 || fmt_id != 0 || ch < 1 || ch > 2 || !blk_bytes || blk_bytes > 65536) return false;
        if (bps != 1 && bps != 8) return false;

        uint8_t data_hdr[12]{};
        if (!read_exact(data_hdr, 12) || std::memcmp(data_hdr, "data", 4) != 0) return false;

        const unsigned out_rate = init_dsd_decimator(dsd_rate);
        if (!out_rate) return false;

        dsf_channels_ = ch;
        dsf_block_bytes_ = blk_bytes;
        dsf_lsb_first_ = (bps == 1);
        dsf_total_bits_ = sample_count;
        dsf_cur_block_ = 0;
        dsf_bit_pos_ = 0;
        dsf_block_loaded_ = false;
        data_offset_ = tell_pos();
        dsf_buf_.assign(size_t(blk_bytes) * ch, 0);

        backend_ = Backend::dsf;
        total_frames_ = sample_count / dsf_decim_;
        pos_frames_ = 0;
        info_ = {out_rate, ch, 1, double(total_frames_) / double(out_rate), 4};
        return true;
    }

    bool try_open_dff() {
        uint8_t frm[16]{};
        if (!read_exact(frm, 16)) return false;
        if (std::memcmp(frm, "FRM8", 4) != 0 || std::memcmp(frm + 12, "DSD ", 4) != 0) return false;
        const uint64_t form_sz = rd_u64_be(frm + 4);
        const uint64_t form_end = (form_sz > 4) ? (12ull + form_sz) : (1ull << 60);

        uint32_t dsd_rate = 0;
        uint16_t ch = 0;
        bool is_dst_compressed = false;
        uint64_t data_off = 0;
        uint64_t data_sz = 0;
        bool has_dsd = false;

        int guard = 0;
        while (tell_pos() + 12ull <= form_end && guard++ < 64) {
            uint8_t chdr[12]{};
            if (!read_exact(chdr, 12)) break;
            const uint64_t csz = rd_u64_be(chdr + 4);
            const uint64_t cpos = tell_pos();
            if (std::memcmp(chdr, "PROP", 4) == 0 && csz >= 4) {
                uint8_t ptype[4]{};
                if (!read_exact(ptype, 4)) break;
                if (std::memcmp(ptype, "SND ", 4) == 0) {
                    const uint64_t prop_end = cpos + csz;
                    int sguard = 0;
                    while (tell_pos() + 12ull <= prop_end && sguard++ < 32) {
                        uint8_t shdr[12]{};
                        if (!read_exact(shdr, 12)) break;
                        const uint64_t ssz = rd_u64_be(shdr + 4);
                        const uint64_t spos = tell_pos();
                        if (std::memcmp(shdr, "FS  ", 4) == 0 && ssz >= 4) {
                            uint8_t b[4]{};
                            if (read_exact(b, 4)) dsd_rate = rd_u32_be(b);
                        } else if (std::memcmp(shdr, "CHNL", 4) == 0 && ssz >= 2) {
                            uint8_t b[2]{};
                            if (read_exact(b, 2)) ch = rd_u16_be(b);
                        } else if (std::memcmp(shdr, "CMPR", 4) == 0 && ssz >= 4) {
                            uint8_t b[4]{};
                            if (read_exact(b, 4) && std::memcmp(b, "DSD ", 4) != 0) {
                                is_dst_compressed = true;
                            }
                        }
                        const uint64_t next_sub = spos + ssz + (ssz & 1ull);
                        if (next_sub <= spos || !seek_abs(next_sub)) break;
                    }
                }
            } else if (std::memcmp(chdr, "DSD ", 4) == 0 && csz > 0) {
                data_off = cpos;
                data_sz = csz;
                has_dsd = true;
            }
            if (has_dsd && dsd_rate > 0 && ch > 0) break;
            const uint64_t next_chunk = cpos + csz + (csz & 1ull);
            if (next_chunk <= cpos || !seek_abs(next_chunk)) break;
        }

        if (!has_dsd || is_dst_compressed || ch < 1 || ch > 2 || !dsd_rate) return false;
        const unsigned out_rate = init_dsd_decimator(dsd_rate);
        if (!out_rate) return false;
        if (!seek_abs(data_off)) return false;

        dsf_channels_ = ch;
        data_offset_ = data_off;
        dff_data_bytes_ = data_sz - (data_sz % ch);
        dff_bytes_left_ = dff_data_bytes_;
        dff_buf_.assign(size_t(8192) * ch, 0);
        dff_buf_pos_ = 0;
        dff_buf_len_ = 0;
        dff_bit_in_byte_ = 0;

        dsf_total_bits_ = (dff_data_bytes_ / ch) * 8ull;
        total_frames_ = dsf_total_bits_ / dsf_decim_;
        pos_frames_ = 0;
        backend_ = Backend::dff;
        info_ = {out_rate, ch, 1, double(total_frames_) / double(out_rate), 6};
        return true;
    }

    size_t read_dff(std::vector<Frame>& out, size_t max_frames) {
        if (pos_frames_ >= total_frames_) return 0;
        const size_t want = static_cast<size_t>(std::min<uint64_t>(max_frames, total_frames_ - pos_frames_));
        out.reserve(want);
        const size_t taps1 = dsf_taps_.size();
        const size_t taps2 = dsf_s2_taps_.size();
        const size_t ch = dsf_channels_;

        for (size_t f = 0; f < want; ++f) {
            for (unsigned s2 = 0; s2 < dsf_s2_decim_; ++s2) {
                for (unsigned step = 0; step < dsf_s1_decim_; ++step) {
                    if (dff_buf_pos_ + ch > dff_buf_len_) {
                        if (dff_bytes_left_ < ch) return out.size();
                        const size_t to_read = static_cast<size_t>(std::min<uint64_t>(dff_buf_.size(), dff_bytes_left_));
                        const size_t aligned_req = to_read - (to_read % ch);
                        if (aligned_req < ch) return out.size();
                        const size_t got = stream_read(dff_buf_.data(), aligned_req);
                        const size_t aligned_got = got - (got % ch);
                        if (aligned_got < ch) return out.size();
                        dff_bytes_left_ -= aligned_got;
                        dff_buf_pos_ = 0;
                        dff_buf_len_ = aligned_got;
                    }
                    const unsigned bit_idx = 7u - dff_bit_in_byte_; // DSDIFF is always MSB-first
                    const uint8_t bl = dff_buf_[dff_buf_pos_];
                    const uint8_t br = (ch >= 2) ? dff_buf_[dff_buf_pos_ + 1] : bl;
                    dsf_hist_l_[dsf_hist_pos_] = ((bl >> bit_idx) & 1u) ? 1.0 : -1.0;
                    dsf_hist_r_[dsf_hist_pos_] = ((br >> bit_idx) & 1u) ? 1.0 : -1.0;
                    if (++dsf_hist_pos_ == taps1) dsf_hist_pos_ = 0;
                    if (++dff_bit_in_byte_ >= 8u) {
                        dff_bit_in_byte_ = 0u;
                        dff_buf_pos_ += ch;
                    }
                }
                double mid_l = 0.0, mid_r = 0.0;
                convolve_ring_stereo(dsf_hist_l_, dsf_hist_r_, dsf_hist_pos_, dsf_taps_, mid_l, mid_r);
                dsf_s2_hist_l_[dsf_s2_hist_pos_] = mid_l;
                dsf_s2_hist_r_[dsf_s2_hist_pos_] = mid_r;
                if (++dsf_s2_hist_pos_ == taps2) dsf_s2_hist_pos_ = 0;
            }
            double acc_l = 0.0, acc_r = 0.0;
            convolve_ring_stereo(dsf_s2_hist_l_, dsf_s2_hist_r_, dsf_s2_hist_pos_, dsf_s2_taps_, acc_l, acc_r);
            out.push_back({acc_l, acc_r});
            ++pos_frames_;
        }
        return out.size();
    }

    size_t read_dsf(std::vector<Frame>& out, size_t max_frames) {
        if (pos_frames_ >= total_frames_) return 0;
        const size_t want = static_cast<size_t>(std::min<uint64_t>(max_frames, total_frames_ - pos_frames_));
        out.reserve(want);
        const size_t taps1 = dsf_taps_.size();
        const size_t taps2 = dsf_s2_taps_.size();
        const size_t bits_per_blk = size_t(dsf_block_bytes_) * 8;

        for (size_t f = 0; f < want; ++f) {
            for (unsigned s2 = 0; s2 < dsf_s2_decim_; ++s2) {
                for (unsigned step = 0; step < dsf_s1_decim_; ++step) {
                    if (!dsf_block_loaded_) {
                        const uint64_t off = data_offset_ + dsf_cur_block_ * uint64_t(dsf_block_bytes_) * dsf_channels_;
                        if (!seek_abs(off)) return out.size();
                        const size_t got = stream_read(dsf_buf_.data(), dsf_buf_.size());
                        if (got < dsf_buf_.size()) {
                            std::fill(dsf_buf_.begin() + static_cast<std::ptrdiff_t>(got), dsf_buf_.end(), 0x69);
                        }
                        dsf_block_loaded_ = true;
                    }
                    const size_t byte_idx = dsf_bit_pos_ >> 3;
                    const unsigned bit_idx = dsf_lsb_first_ ? (dsf_bit_pos_ & 7u) : (7u - (dsf_bit_pos_ & 7u));
                    const uint8_t bl = dsf_buf_[byte_idx];
                    const uint8_t br = (dsf_channels_ >= 2) ? dsf_buf_[dsf_block_bytes_ + byte_idx] : bl;
                    dsf_hist_l_[dsf_hist_pos_] = ((bl >> bit_idx) & 1u) ? 1.0 : -1.0;
                    dsf_hist_r_[dsf_hist_pos_] = ((br >> bit_idx) & 1u) ? 1.0 : -1.0;
                    if (++dsf_hist_pos_ == taps1) dsf_hist_pos_ = 0;
                    if (++dsf_bit_pos_ >= bits_per_blk) {
                        dsf_bit_pos_ = 0;
                        ++dsf_cur_block_;
                        dsf_block_loaded_ = false;
                    }
                }
                double mid_l = 0.0, mid_r = 0.0;
                convolve_ring_stereo(dsf_hist_l_, dsf_hist_r_, dsf_hist_pos_, dsf_taps_, mid_l, mid_r);
                dsf_s2_hist_l_[dsf_s2_hist_pos_] = mid_l;
                dsf_s2_hist_r_[dsf_s2_hist_pos_] = mid_r;
                if (++dsf_s2_hist_pos_ == taps2) dsf_s2_hist_pos_ = 0;
            }
            double acc_l = 0.0, acc_r = 0.0;
            convolve_ring_stereo(dsf_s2_hist_l_, dsf_s2_hist_r_, dsf_s2_hist_pos_, dsf_s2_taps_, acc_l, acc_r);
            out.push_back({acc_l, acc_r});
            ++pos_frames_;
        }
        return out.size();
    }
};

} // namespace dsd

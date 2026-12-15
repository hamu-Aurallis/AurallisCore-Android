#pragma once

#include <atomic>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace dsd {

struct UacAltSetting {
    int iface_num = -1;
    int alt_setting = 0;
    int terminal_link = 0;
    int channels = 2;
    int subslot_bytes = 4; // 2, 3, or 4 bytes per channel sample
    int bit_resolution = 24;
    uint32_t bm_formats = 0;
    bool is_raw_dsd = false; // UAC2 RAW_DATA (bmFormats bit 31)
    uint8_t out_ep = 0;
    uint16_t out_max_pkt = 0;
    uint8_t out_interval = 1;
    uint8_t sync_type = 1; // 1=Async, 2=Adaptive, 3=Sync
    uint8_t fb_ep = 0;
    uint16_t fb_max_pkt = 0;
    uint8_t fb_interval = 4;
    std::vector<uint32_t> uac1_rates;
};

struct UacClockSource {
    int id = 0;
    uint8_t attrs = 0;
};

struct UacClockSelector {
    int id = 0;
    std::vector<int> pins;
};

struct UacTerminal {
    int id = 0;
    uint16_t type = 0;
    int source_id = 0;
    int clock_id = 0;
    bool is_input = true;
};

struct UacFeatureUnit {
    int id = 0;
    int source_id = 0;
    bool has_mute = false;
};

struct UacDeviceInfo {
    bool valid = false;
    bool is_uac2 = false;
    int ac_iface = -1;
    std::vector<UacClockSource> clocks;
    std::vector<UacClockSelector> clock_selectors;
    std::vector<UacTerminal> terminals;
    std::vector<UacFeatureUnit> feature_units;
    std::vector<UacAltSetting> alt_settings;
    std::vector<uint32_t> supported_pcm_rates;
};

struct UacStreamParams {
    uint32_t sample_rate = 0;       // PCM rate or DoP container rate or DSD container frame rate
    int subslot_bytes = 4;          // 2, 3, or 4
    int bit_resolution = 24;
    bool is_dop = false;
    bool is_native_dsd = false;
    bool has_feedback = false;
    int alt_setting = 0;
    bool dop_right_justified_24 = false; // Unified DoP 24-in-32 LSB alignment shared by Kotlin/JNI/USB
    std::string summary;
};

struct UacDiagnostics {
    uint64_t ring_underruns = 0;    // Deep producer ring underruns (rebuffer triggered)
    uint64_t io_drains = 0;         // xHCI hardware ISO queue drained to 0
    uint64_t iso_pkt_errors = 0;    // Non-zero URB status or ISO packet status (-EXDEV etc.)
    uint32_t max_io_gap_ms = 0;     // Worst inter-reap wakeup gap (ms)
    uint32_t min_inflight_out = 0;  // Lowest remaining in-flight OUT URBs observed
    uint32_t primed_out_urbs = 0;   // Active target OUT URB pool size (FG=20 / BG=40)
    uint64_t shallow_underruns = 0; // PCM partial-URB soft fade recoveries (no rebuffer hole)
    uint32_t ring_fill_min_ms = 0;  // Lowest ring fill observed during last 1s window (ms)
};

// Pure C++20 userspace USB Audio Class 2.0 (and UAC1 fallback) driver over Linux usbfs ioctls.
// Works on Android without root using the file descriptor from UsbManager.openDevice().
class Uac2UsbDriver {
public:
    Uac2UsbDriver() = default;
    ~Uac2UsbDriver() { close(); }
    Uac2UsbDriver(const Uac2UsbDriver&) = delete;
    Uac2UsbDriver& operator=(const Uac2UsbDriver&) = delete;

    static std::string probe_device(int usbfs_fd, const uint8_t* raw_desc, size_t desc_len);
    // Returns last 60 seconds of 1-second live USB telemetry lines (persists after close() for diagnostics!).
    static std::string last_telemetry_history();

    bool open(int usbfs_fd, const uint8_t* raw_desc, size_t desc_len,
              uint32_t requested_rate, bool want_dop, bool want_native_dsd,
              UacStreamParams& out_params, std::string& out_error,
              int override_alt_setting = 0, uint32_t max_rate_hz = 0,
              int dsd_packing_code = 0, int dop_alignment_code = 0);

    // Blocking write of wire-formatted stereo bytes into the lock-free SPSC ring buffer.
    // Returns bytes written, or <0 on disconnect/stop/fatal error.
    int write(const uint8_t* data, size_t bytes);

    void set_paused(bool paused);
    void set_background_mode(bool background);
    void abort_write();
    void clear_write_abort();
    void flush();
    // Smoothly drains all remaining bytes in the ring to silence WITHOUT closing USB (for seamless track switch!).
    void drain_to_silence(int max_wait_ms);
    void drain_silence_and_close(bool reattach_kernel = true);
    void close(bool reattach_kernel = true);

    bool is_open() const { return running_.load(std::memory_order_acquire) && !io_error_.load(std::memory_order_acquire); }
    int32_t io_thread_tid() const { return io_tid_.load(std::memory_order_acquire); }
    uint64_t underrun_count() const { return underruns_.load(std::memory_order_relaxed); }
    bool consume_need_fade_in() { return need_fade_in_.exchange(false, std::memory_order_acq_rel); }
    double measured_feedback_hz() const { return last_fb_hz_.load(std::memory_order_relaxed); }
    UacDiagnostics diagnostics() const;

private:
    static UacDeviceInfo parse_descriptors(const uint8_t* raw, size_t len);
    static int resolve_clock_id(int fd, const UacDeviceInfo& dev, const UacAltSetting& alt);
    static std::vector<uint32_t> query_uac2_rates(int fd, int ac_iface, int clock_id);
    static bool set_uac2_rate(int fd, int ac_iface, int clock_id, uint32_t rate);
    static bool set_uac1_rate(int fd, uint8_t out_ep, uint32_t rate);
    static void set_feature_unit_mute(int fd, const UacDeviceInfo& dev, bool mute);
    static bool detach_and_claim(int fd, int iface);
    static void release_iface(int fd, int iface, bool reattach_kernel);

    void io_loop();
    void fill_iso_urb(void* urb_ptr, uint8_t* buf, int packets, int max_pkt, int frame_bytes);

    int fd_ = -1;
    UacDeviceInfo dev_{};
    UacAltSetting active_alt_{};
    UacStreamParams params_{};

    std::atomic<bool> running_{false};
    std::atomic<bool> stop_req_{false};
    std::atomic<bool> write_abort_{false};
    std::atomic<bool> paused_{false};
    std::atomic<bool> force_silence_{false};
    std::atomic<bool> draining_to_silence_{false};
    std::atomic<bool> background_mode_{false};
    std::atomic<bool> need_fade_in_{false};
    std::atomic<bool> io_error_{false};
    std::atomic<int32_t> io_tid_{0};

    // Real-time diagnostics (lock-free atomics)
    std::atomic<uint64_t> underruns_{0};
    std::atomic<uint64_t> shallow_underruns_{0};
    std::atomic<uint64_t> io_drains_{0};
    std::atomic<uint64_t> iso_pkt_errors_{0};
    std::atomic<uint32_t> max_io_gap_ms_{0};
    std::atomic<uint32_t> min_inflight_out_{0};
    std::atomic<uint32_t> primed_out_urbs_{0};
    std::atomic<uint32_t> ring_fill_min_ms_{0};
    std::atomic<double> last_fb_hz_{0.0};

    // Lock-free SPSC ring buffer (producer: AurallisPlayback, consumer: io_thread_)
    std::vector<uint8_t> ring_;
    size_t ring_cap_ = 0;
    size_t initial_fg_watermark_bytes_ = 0;
    std::atomic<size_t> fg_watermark_bytes_{0}; // Snappy 300-350ms FG watermark (auto-grows on jitter), 800ms BG!
    alignas(64) std::atomic<uint64_t> ring_write_pos_{0};
    alignas(64) std::atomic<uint64_t> ring_read_pos_{0};
    std::atomic<bool> flush_pending_{false};

    size_t prebuffer_target_ = 0;
    size_t ring_ms_ = 800;
    bool prebuffer_done_ = false;
    int preroll_urbs_left_ = 0;
    bool unmuted_after_preroll_ = false;
    uint32_t consecutive_deep_ur_ = 0;
    uint32_t clean_urbs_since_ur_ = 0;

    // Per-1-second ring fill tracking (touched only on io_thread_)
    uint32_t win_fill_min_ms_ = 99999u;
    uint64_t win_fill_sum_ms_ = 0;
    uint32_t win_fill_samples_ = 0;
    uint32_t win_fb_updates_ = 0;

    // Pacing state (touched only on io_thread_)
    double frames_per_pkt_nominal_ = 0.0;
    double frames_per_pkt_current_ = 0.0;
    double frame_frac_acc_ = 0.0;
    bool dop_silence_marker_ = false;
    uint32_t pkts_per_sec_ = 8000;
    int pkts_per_urb_ = 32;
    double urb_ms_ = 4.0;
    // Soft-ramp state for click-free PCM underrun recovery & instant stop fade-out
    float pcm_ramp_gain_ = 0.0f;
    bool pcm_ramping_down_ = false;
    bool pcm_ramping_up_ = true;
    bool pcm_fast_ramp_ = false;

    std::thread io_thread_;
};

} // namespace dsd

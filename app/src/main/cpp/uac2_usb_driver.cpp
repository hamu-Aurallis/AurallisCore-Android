#include "uac2_usb_driver.hpp"
#include "aurallis/realtime_qos.hpp"

#include <android/log.h>
#include <errno.h>
#include <linux/usbdevice_fs.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <sstream>

#ifndef USBDEVFS_GET_SPEED
#define USBDEVFS_GET_SPEED _IO('U', 31)
#endif

#define ULOGI(...) __android_log_print(ANDROID_LOG_INFO, "AurallisUAC2", __VA_ARGS__)
#define ULOGE(...) __android_log_print(ANDROID_LOG_ERROR, "AurallisUAC2", __VA_ARGS__)

namespace dsd {
namespace {

constexpr uint8_t USB_DT_CONFIGURATION = 0x02;
constexpr uint8_t USB_DT_INTERFACE = 0x04;
constexpr uint8_t USB_DT_ENDPOINT = 0x05;
constexpr uint8_t USB_DT_CS_INTERFACE = 0x24;

constexpr uint8_t USB_CLASS_AUDIO = 0x01;
constexpr uint8_t USB_SUBCLASS_AC = 0x01;
constexpr uint8_t USB_SUBCLASS_AS = 0x02;
constexpr uint8_t UAC_PROTO_V2 = 0x20;

constexpr uint8_t UAC2_CS_CUR = 0x01;
constexpr uint8_t UAC2_CS_RANGE = 0x02;

constexpr int kMaxIsoPacketsPerUrb = 64;
// Keep xHCI ISO OUT hardware queue at 20 URBs (20 x 4ms = 80ms = 640 uframes).
// Exceeding ~1024 uframes (e.g. 40 URBs = 1280 uframes = 160ms) deadlocks Qualcomm Snapdragon xHCI ISO OUT!
constexpr int kTargetOutUrbs = 20;
constexpr int kMinSafeOutUrbs = 6;   // Graceful fallback minimum if a host controller restricts queue depth
constexpr int kFeedbackUrbs = 4;     // 4 feedback IN URBs in flight

constexpr size_t kMaxTelemLines = 60;
std::mutex g_telem_mu;
std::deque<std::string> g_telem_lines;
std::string g_telem_header;
std::deque<std::string> g_prev_telem_lines;
std::string g_prev_telem_header;

void reset_telem_session(const std::string& header) {
    std::lock_guard<std::mutex> g(g_telem_mu);
    if (!g_telem_header.empty() || !g_telem_lines.empty()) {
        g_prev_telem_header = g_telem_header;
        g_prev_telem_lines = g_telem_lines;
    }
    g_telem_header = header;
    g_telem_lines.clear();
}

void push_telem_line(const std::string& line) {
    std::lock_guard<std::mutex> g(g_telem_mu);
    if (g_telem_lines.size() >= kMaxTelemLines) {
        g_telem_lines.pop_front();
    }
    g_telem_lines.push_back(line);
}

uint32_t detect_usb_base_hz(int fd, bool is_uac2, const char** out_speed_label = nullptr) {
    int spd = -1;
    if (fd >= 0) {
        spd = ::ioctl(fd, USBDEVFS_GET_SPEED, nullptr);
    }
    if (spd >= 5) {
        if (out_speed_label) *out_speed_label = "SuperSpeed(8000/s)";
        return 8000u;
    }
    if (spd >= 3) {
        if (out_speed_label) *out_speed_label = "High-Speed(8000/s)";
        return 8000u;
    }
    if (spd == 1 || spd == 2) {
        if (out_speed_label) *out_speed_label = "Full-Speed(1000/s)";
        return 1000u;
    }
    if (out_speed_label) *out_speed_label = is_uac2 ? "Fallback-HS(8000/s)" : "Fallback-FS(1000/s)";
    return is_uac2 ? 8000u : 1000u;
}

uint16_t rd16(const uint8_t* p) {
    return uint16_t(p[0]) | (uint16_t(p[1]) << 8);
}
uint32_t rd24(const uint8_t* p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16);
}
uint32_t rd32(const uint8_t* p) {
    return uint32_t(p[0]) | (uint32_t(p[1]) << 8) | (uint32_t(p[2]) << 16) | (uint32_t(p[3]) << 24);
}

int ctrl_transfer(int fd, uint8_t req_type, uint8_t req, uint16_t val, uint16_t idx,
                  void* data, uint16_t len, unsigned timeout_ms = 500) {
    usbdevfs_ctrltransfer ctrl{};
    ctrl.bRequestType = req_type;
    ctrl.bRequest = req;
    ctrl.wValue = val;
    ctrl.wIndex = idx;
    ctrl.wLength = len;
    ctrl.timeout = timeout_ms;
    ctrl.data = data;
    return ::ioctl(fd, USBDEVFS_CONTROL, &ctrl);
}

struct IsoUrbHolder {
    std::vector<uint8_t> urb_storage;
    std::vector<uint8_t> data_buf;
    int num_packets = 0;
    int max_pkt = 0;
    bool is_feedback = false;
    bool in_flight = false;

    usbdevfs_urb* urb() {
        return reinterpret_cast<usbdevfs_urb*>(urb_storage.data());
    }
};

void atomic_update_max(std::atomic<uint32_t>& target, uint32_t value) {
    uint32_t prev = target.load(std::memory_order_relaxed);
    while (value > prev && !target.compare_exchange_weak(prev, value, std::memory_order_relaxed)) {}
}

void atomic_update_min(std::atomic<uint32_t>& target, uint32_t value) {
    uint32_t prev = target.load(std::memory_order_relaxed);
    while (value < prev && !target.compare_exchange_weak(prev, value, std::memory_order_relaxed)) {}
}

} // namespace

UacDiagnostics Uac2UsbDriver::diagnostics() const {
    UacDiagnostics d{};
    d.ring_underruns = underruns_.load(std::memory_order_relaxed);
    d.io_drains = io_drains_.load(std::memory_order_relaxed);
    d.iso_pkt_errors = iso_pkt_errors_.load(std::memory_order_relaxed);
    d.max_io_gap_ms = max_io_gap_ms_.load(std::memory_order_relaxed);
    d.min_inflight_out = min_inflight_out_.load(std::memory_order_relaxed);
    d.primed_out_urbs = primed_out_urbs_.load(std::memory_order_relaxed);
    d.shallow_underruns = shallow_underruns_.load(std::memory_order_relaxed);
    d.ring_fill_min_ms = ring_fill_min_ms_.load(std::memory_order_relaxed);
    return d;
}

std::string Uac2UsbDriver::last_telemetry_history() {
    std::lock_guard<std::mutex> g(g_telem_mu);
    if (g_telem_header.empty() && g_telem_lines.empty() && g_prev_telem_header.empty()) {
        return "  (Direct UAC2 再生履歴なし)\n";
    }
    std::ostringstream oss;
    if (!g_telem_header.empty()) {
        oss << "  [Current] " << g_telem_header << "\n";
    }
    for (const auto& l : g_telem_lines) {
        oss << "  " << l << "\n";
    }
    if (!g_prev_telem_header.empty()) {
        oss << "  [Previous] " << g_prev_telem_header << "\n";
        const size_t start = g_prev_telem_lines.size() > 15 ? g_prev_telem_lines.size() - 15 : 0;
        for (size_t i = start; i < g_prev_telem_lines.size(); ++i) {
            oss << "  " << g_prev_telem_lines[i] << "\n";
        }
    }
    return oss.str();
}

UacDeviceInfo Uac2UsbDriver::parse_descriptors(const uint8_t* raw, size_t len) {
    UacDeviceInfo dev{};
    if (!raw || len < 18) return dev;

    int cur_iface = -1;
    int cur_alt = 0;
    int cur_class = -1;
    int cur_subclass = -1;
    int cur_proto = 0;
    int cur_alt_index = -1;
    int config_seen = 0;

    size_t pos = 0;
    while (pos + 2 <= len) {
        const uint8_t dlen = raw[pos];
        const uint8_t dtype = raw[pos + 1];
        if (dlen < 2 || pos + dlen > len) break;
        const uint8_t* d = raw + pos;

        if (dtype == USB_DT_CONFIGURATION && dlen >= 9) {
            // Only parse the active (first) USB Configuration descriptor so dual-config DACs
            // (e.g. Questyle M15 HS+FS configs) never duplicate Alt-Settings or Feature Units!
            if (++config_seen > 1) break;
        } else if (dtype == USB_DT_INTERFACE && dlen >= 9) {
            cur_iface = d[2];
            cur_alt = d[3];
            cur_class = d[5];
            cur_subclass = d[6];
            cur_proto = d[7];
            cur_alt_index = -1;

            if (cur_class == USB_CLASS_AUDIO && cur_subclass == USB_SUBCLASS_AC) {
                dev.ac_iface = cur_iface;
                if (cur_proto == UAC_PROTO_V2) dev.is_uac2 = true;
            } else if (cur_class == USB_CLASS_AUDIO && cur_subclass == USB_SUBCLASS_AS && cur_alt > 0) {
                if (cur_proto == UAC_PROTO_V2) dev.is_uac2 = true;
                UacAltSetting alt{};
                alt.iface_num = cur_iface;
                alt.alt_setting = cur_alt;
                dev.alt_settings.push_back(alt);
                cur_alt_index = static_cast<int>(dev.alt_settings.size()) - 1;
            }
        } else if (dtype == USB_DT_CS_INTERFACE && cur_class == USB_CLASS_AUDIO && dlen >= 3) {
            const uint8_t subtype = d[2];
            if (cur_subclass == USB_SUBCLASS_AC) {
                if (dev.is_uac2) {
                    if (subtype == 0x0A && dlen >= 8) {
                        dev.clocks.push_back({d[3], d[4]});
                    } else if (subtype == 0x0B && dlen >= 7) {
                        UacClockSelector cs{};
                        cs.id = d[3];
                        const uint8_t nr = d[4];
                        for (uint8_t k = 0; k < nr && (5 + k) < dlen; ++k) cs.pins.push_back(d[5 + k]);
                        dev.clock_selectors.push_back(std::move(cs));
                    } else if (subtype == 0x02 && dlen >= 12) {
                        UacTerminal t{};
                        t.id = d[3];
                        t.type = rd16(d + 4);
                        t.clock_id = d[7];
                        t.is_input = true;
                        dev.terminals.push_back(t);
                    } else if (subtype == 0x03 && dlen >= 12) {
                        UacTerminal t{};
                        t.id = d[3];
                        t.type = rd16(d + 4);
                        t.source_id = d[7];
                        t.clock_id = d[8];
                        t.is_input = false;
                        dev.terminals.push_back(t);
                    } else if (subtype == 0x06 && dlen >= 10) {
                        UacFeatureUnit fu{};
                        fu.id = d[3];
                        fu.source_id = d[4];
                        const uint32_t master_ctrl = rd32(d + 5);
                        fu.has_mute = ((master_ctrl & 0x03u) != 0);
                        dev.feature_units.push_back(fu);
                    }
                } else {
                    if (subtype == 0x06 && dlen >= 7) {
                        UacFeatureUnit fu{};
                        fu.id = d[3];
                        fu.source_id = d[4];
                        fu.has_mute = true;
                        dev.feature_units.push_back(fu);
                    }
                }
            } else if (cur_subclass == USB_SUBCLASS_AS && cur_alt_index >= 0) {
                auto& alt = dev.alt_settings[cur_alt_index];
                if (subtype == 0x01) {
                    if (dev.is_uac2 && dlen >= 16) {
                        alt.terminal_link = d[3];
                        const uint8_t fmt_type = d[5];
                        const uint32_t bm_formats = rd32(d + 6);
                        alt.bm_formats = bm_formats;
                        alt.channels = d[10];
                        if (fmt_type == 1 && (bm_formats & 0x80000000u) != 0) {
                            alt.is_raw_dsd = true;
                        }
                    } else if (!dev.is_uac2 && dlen >= 7) {
                        alt.terminal_link = d[3];
                    }
                } else if (subtype == 0x02) {
                    if (dev.is_uac2 && dlen >= 6 && d[3] == 1) {
                        alt.subslot_bytes = d[4];
                        alt.bit_resolution = d[5];
                    } else if (!dev.is_uac2 && dlen >= 11 && d[3] == 1) {
                        alt.channels = d[4];
                        alt.subslot_bytes = d[5];
                        alt.bit_resolution = d[6];
                        const uint8_t freq_type = d[7];
                        if (freq_type == 0 && dlen >= 14) {
                            const uint32_t lo = rd24(d + 8);
                            const uint32_t hi = rd24(d + 11);
                            for (uint32_t r : {44100u, 48000u, 88200u, 96000u, 176400u, 192000u}) {
                                if (r >= lo && r <= hi) alt.uac1_rates.push_back(r);
                            }
                        } else {
                            for (uint8_t k = 0; k < freq_type && (8 + k * 3 + 3) <= dlen; ++k) {
                                alt.uac1_rates.push_back(rd24(d + 8 + k * 3));
                            }
                        }
                    }
                }
            }
        } else if (dtype == USB_DT_ENDPOINT && cur_class == USB_CLASS_AUDIO &&
                   cur_subclass == USB_SUBCLASS_AS && cur_alt_index >= 0 && dlen >= 7) {
            auto& alt = dev.alt_settings[cur_alt_index];
            const uint8_t ep_addr = d[2];
            const uint8_t bm_attr = d[3];
            const uint16_t raw_max = rd16(d + 4);
            const uint16_t base_pkt = raw_max & 0x07FFu;
            const uint16_t mult = 1u + ((raw_max >> 11) & 0x03u);
            const uint16_t max_pkt = static_cast<uint16_t>(base_pkt * mult);
            const uint8_t interval = std::max<uint8_t>(1, d[6]);

            if ((bm_attr & 0x03u) == 0x01u) { // Isochronous
                if ((ep_addr & 0x80u) == 0) {
                    alt.out_ep = ep_addr;
                    alt.out_max_pkt = max_pkt;
                    alt.out_interval = interval;
                    alt.sync_type = (bm_attr >> 2) & 0x03u;
                } else {
                    alt.fb_ep = ep_addr;
                    alt.fb_max_pkt = max_pkt;
                    alt.fb_interval = interval;
                }
            }
        }
        pos += dlen;
    }

    std::erase_if(dev.alt_settings, [](const UacAltSetting& a) {
        return a.out_ep == 0 || a.out_max_pkt == 0 || a.channels < 2;
    });
    dev.valid = (dev.ac_iface >= 0 && !dev.alt_settings.empty());
    return dev;
}

int Uac2UsbDriver::resolve_clock_id(int fd, const UacDeviceInfo& dev, const UacAltSetting& alt) {
    int cid = 0;
    for (const auto& t : dev.terminals) {
        if (t.id == alt.terminal_link && t.clock_id > 0) {
            cid = t.clock_id;
            break;
        }
    }
    if (cid == 0 && !dev.clocks.empty()) {
        cid = dev.clocks.front().id;
    }
    for (const auto& cs : dev.clock_selectors) {
        if (cs.id == cid && !cs.pins.empty()) {
            uint8_t cur_pin = 1;
            const int r = ctrl_transfer(
                fd, 0xA1, UAC2_CS_CUR, (0x01u << 8),
                static_cast<uint16_t>((cs.id << 8) | (dev.ac_iface & 0xFF)),
                &cur_pin, 1, 200);
            if (r >= 1 && cur_pin >= 1 && cur_pin <= cs.pins.size()) {
                cid = cs.pins[cur_pin - 1];
            } else {
                cid = cs.pins.front();
            }
            break;
        }
    }
    return cid;
}

std::vector<uint32_t> Uac2UsbDriver::query_uac2_rates(int fd, int ac_iface, int clock_id) {
    std::vector<uint32_t> rates;
    if (clock_id <= 0 || ac_iface < 0) return rates;

    const uint16_t w_index = static_cast<uint16_t>((clock_id << 8) | (ac_iface & 0xFF));
    // Read 512 bytes FIRST (single transfer): many DAC bridges (e.g. Comtrue CT7601 / Questyle M15)
    // STALL EP0 on a 2-byte short GET_RANGE! Only expand if wNumSubRanges actually exceeds 512 bytes.
    std::vector<uint8_t> buf(512u, 0);
    int n = ctrl_transfer(fd, 0xA1, UAC2_CS_RANGE, (0x01u << 8), w_index,
                          buf.data(), static_cast<uint16_t>(buf.size()), 400);
    if (n < 2) return rates;

    const uint16_t num_sub = rd16(buf.data());
    const size_t full_len = 2u + size_t(num_sub) * 12u;
    if (num_sub > 0 && full_len > buf.size()) {
        const size_t exact_len = std::min<size_t>(4096u, full_len);
        std::vector<uint8_t> big(exact_len, 0);
        const int n2 = ctrl_transfer(fd, 0xA1, UAC2_CS_RANGE, (0x01u << 8), w_index,
                                     big.data(), static_cast<uint16_t>(exact_len), 400);
        if (n2 >= n) {
            buf = std::move(big);
            n = n2;
        }
    }

    const uint16_t eff_num_sub = rd16(buf.data());
    const std::vector<uint32_t> standard_rates = {
        44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000, 705600, 768000
    };
    for (uint16_t i = 0; i < eff_num_sub; ++i) {
        const size_t off = 2 + size_t(i) * 12;
        if (off + 12 > static_cast<size_t>(n)) break;
        const uint32_t mn = rd32(buf.data() + off);
        const uint32_t mx = rd32(buf.data() + off + 4);
        const uint32_t res = rd32(buf.data() + off + 8);
        if (mn == mx || res == 0) {
            if (mn >= 32000 && mn <= 768000) rates.push_back(mn);
        } else {
            for (uint32_t r : standard_rates) {
                if (r >= mn && r <= mx && ((r - mn) % res == 0)) rates.push_back(r);
            }
        }
    }
    std::sort(rates.begin(), rates.end());
    rates.erase(std::unique(rates.begin(), rates.end()), rates.end());
    return rates;
}

bool Uac2UsbDriver::set_uac2_rate(int fd, int ac_iface, int clock_id, uint32_t rate) {
    uint8_t payload[4] = {
        static_cast<uint8_t>(rate & 0xFFu),
        static_cast<uint8_t>((rate >> 8) & 0xFFu),
        static_cast<uint8_t>((rate >> 16) & 0xFFu),
        static_cast<uint8_t>((rate >> 24) & 0xFFu)
    };
    const uint16_t w_index = static_cast<uint16_t>((clock_id << 8) | (ac_iface & 0xFF));
    const int w = ctrl_transfer(fd, 0x21, UAC2_CS_CUR, (0x01u << 8), w_index, payload, 4, 500);
    if (w < 0) return false;

    uint32_t last_got = 0;
    for (int attempt = 0; attempt < 5; ++attempt) {
        usleep(12000);
        if (attempt == 2) {
            // Re-issue SET_CUR once if the bridge was still settling from Alt-Setting change
            ctrl_transfer(fd, 0x21, UAC2_CS_CUR, (0x01u << 8), w_index, payload, 4, 500);
            usleep(12000);
        }
        uint8_t verify[4]{};
        const int r = ctrl_transfer(fd, 0xA1, UAC2_CS_CUR, (0x01u << 8), w_index, verify, 4, 300);
        if (r == 4) {
            last_got = rd32(verify);
            if (last_got == rate || last_got == 0) {
                ULOGI("UAC2 clock set req=%u readback=%u (attempt=%d)", rate, last_got, attempt + 1);
                return true;
            }
        }
    }
    // Some DACs (e.g. Savitech/Comtrue bridges) defer clock-cur update until ISO streaming begins:
    // warn and continue rather than aborting open.
    ULOGE("UAC2 clock readback mismatch after 5 retries: req=%u readback=%u (continuing)", rate, last_got);
    return true;
}

bool Uac2UsbDriver::set_uac1_rate(int fd, uint8_t out_ep, uint32_t rate) {
    uint8_t payload[3] = {
        static_cast<uint8_t>(rate & 0xFFu),
        static_cast<uint8_t>((rate >> 8) & 0xFFu),
        static_cast<uint8_t>((rate >> 16) & 0xFFu)
    };
    const int w = ctrl_transfer(fd, 0x22, 0x01, 0x0100, out_ep, payload, 3, 500);
    return w >= 0;
}

void Uac2UsbDriver::set_feature_unit_mute(int fd, const UacDeviceInfo& dev, bool mute) {
    if (fd < 0) return;
    for (const auto& fu : dev.feature_units) {
        if (!fu.has_mute) continue;
        uint8_t val = mute ? 1 : 0;
        for (uint8_t ch = 0; ch <= 2; ++ch) {
            ctrl_transfer(
                fd, 0x21, UAC2_CS_CUR,
                static_cast<uint16_t>((0x01u << 8) | ch), // FU_MUTE_CONTROL = 0x01
                static_cast<uint16_t>((fu.id << 8) | (dev.ac_iface & 0xFF)),
                &val, 1, 120);
        }
    }
}

bool Uac2UsbDriver::detach_and_claim(int fd, int iface) {
    if (iface < 0) return false;
    usbdevfs_disconnect_claim dc{};
    dc.interface = static_cast<unsigned>(iface);
    dc.flags = 0;
    if (::ioctl(fd, USBDEVFS_DISCONNECT_CLAIM, &dc) == 0) return true;

    usbdevfs_ioctl cmd{};
    cmd.ifno = iface;
    cmd.ioctl_code = USBDEVFS_DISCONNECT;
    cmd.data = nullptr;
    ::ioctl(fd, USBDEVFS_IOCTL, &cmd);

    unsigned ifno = static_cast<unsigned>(iface);
    return ::ioctl(fd, USBDEVFS_CLAIMINTERFACE, &ifno) == 0;
}

void Uac2UsbDriver::release_iface(int fd, int iface, bool reattach_kernel) {
    if (fd < 0 || iface < 0) return;
    unsigned ifno = static_cast<unsigned>(iface);
    ::ioctl(fd, USBDEVFS_RELEASEINTERFACE, &ifno);
    if (!reattach_kernel) return;
    // Reattach kernel driver (snd-usb-audio) ONLY on full stop/release (never mid-mode-switch!)
    usbdevfs_ioctl cmd{};
    cmd.ifno = iface;
    cmd.ioctl_code = USBDEVFS_CONNECT;
    cmd.data = nullptr;
    const int r = ::ioctl(fd, USBDEVFS_IOCTL, &cmd);
    if (r != 0 && errno != ENODATA && errno != EBUSY) {
        ULOGI("USBDEVFS_CONNECT if=%d ret=%d errno=%d", iface, r, errno);
    }
}

std::string Uac2UsbDriver::probe_device(int usbfs_fd, const uint8_t* raw_desc, size_t desc_len) {
    std::ostringstream oss;
    const auto dev = parse_descriptors(raw_desc, desc_len);
    oss << "[Direct UAC2 USB Driver Probe]\n";
    if (!dev.valid) {
        oss << "  UAC Audio Streaming interface not found.\n";
        return oss.str();
    }
    const char* speed_label = "unknown";
    detect_usb_base_hz(usbfs_fd, dev.is_uac2, &speed_label);
    oss << "  Protocol: " << (dev.is_uac2 ? "UAC 2.0" : "UAC 1.0")
        << "  Bus=" << speed_label
        << "  AC_if=" << dev.ac_iface << "  Clocks=" << dev.clocks.size() << "\n";
    for (const auto& alt : dev.alt_settings) {
        oss << "  AS_if=" << alt.iface_num << " alt=" << alt.alt_setting
            << " " << (alt.is_raw_dsd ? "RAW_DSD" : "PCM")
            << " ch=" << alt.channels << " " << (alt.subslot_bytes * 8) << "b/" << alt.bit_resolution << "b"
            << " bmFmt=0x" << std::hex << alt.bm_formats
            << " ep=0x" << int(alt.out_ep) << std::dec
            << " maxPkt=" << alt.out_max_pkt << " intv=" << int(alt.out_interval);
        if (alt.fb_ep) {
            oss << " fb=0x" << std::hex << int(alt.fb_ep) << std::dec
                << "(intv=" << int(alt.fb_interval) << ")";
        }
        oss << "\n";
    }
    if (!dev.feature_units.empty()) {
        oss << "  FeatureUnits=";
        for (size_t i = 0; i < dev.feature_units.size(); ++i) {
            if (i) oss << ",";
            oss << "id:" << dev.feature_units[i].id << (dev.feature_units[i].has_mute ? "(mute)" : "");
        }
        oss << "\n";
    }
    if (dev.is_uac2 && !dev.alt_settings.empty() && usbfs_fd >= 0) {
        const int cid = resolve_clock_id(usbfs_fd, dev, dev.alt_settings.front());
        const auto rates = query_uac2_rates(usbfs_fd, dev.ac_iface, cid);
        oss << "  ClockID=" << cid << " Rates=[";
        for (size_t i = 0; i < rates.size(); ++i) {
            if (i) oss << ",";
            oss << rates[i];
        }
        oss << "]\n";
    }
    return oss.str();
}

bool Uac2UsbDriver::open(int usbfs_fd, const uint8_t* raw_desc, size_t desc_len,
                         uint32_t requested_rate, bool want_dop, bool want_native_dsd,
                         UacStreamParams& out_params, std::string& out_error,
                         int override_alt_setting, uint32_t max_rate_hz,
                         int dsd_packing_code, int dop_alignment_code) {
    close();
    if (usbfs_fd < 0 || !raw_desc || desc_len < 18) {
        out_error = "USB デバイスハンドルが無効です";
        return false;
    }

    dev_ = parse_descriptors(raw_desc, desc_len);
    if (!dev_.valid) {
        out_error = "UAC オーディオ再生インターフェースが見つかりません";
        return false;
    }

    const char* speed_label = "unknown";
    const uint32_t detected_base_hz = detect_usb_base_hz(usbfs_fd, dev_.is_uac2, &speed_label);

    auto fits_rate = [&](const UacAltSetting& a, uint32_t rate) -> bool {
        if (a.channels != 2 || a.subslot_bytes < 2 || a.subslot_bytes > 4) return false;
        const uint32_t shift = std::min<uint32_t>(3u, a.out_interval > 0 ? (a.out_interval - 1u) : 0u);
        const uint32_t pps = std::max(1000u, detected_base_hz >> shift);
        const uint32_t max_frames_per_pkt = static_cast<uint32_t>(std::ceil(double(rate) / double(pps))) + 1u;
        const uint32_t need_bytes = max_frames_per_pkt * static_cast<uint32_t>(a.subslot_bytes) * 2u;
        return a.out_max_pkt >= need_bytes;
    };

    // dsd_packing_code: 0=AUTO, 1=U32_BE, 2=U32_LE, 3=U16_LE
    // For AUTO Native DSD, caller supplies the 32-bit container rate (dsd_rate / 32).
    // If a 16-bit RAW alt (subslot==2) is selected in AUTO mode, container rate doubles (dsd_rate / 16)!
    auto native_rate_for_alt = [&](const UacAltSetting& a) -> uint32_t {
        if (want_native_dsd && dsd_packing_code == 0 && a.subslot_bytes == 2) {
            return requested_rate * 2u;
        }
        return requested_rate;
    };

    const int desired_dsd_subslot = (dsd_packing_code == 3) ? 2 : 4;

    // P0-1 & P0-3: Strict mode/channel/format validation — NEVER coerce PCM Alt into Native DSD or vice versa!
    const UacAltSetting* chosen = nullptr;
    if (override_alt_setting > 0) {
        for (const auto& a : dev_.alt_settings) {
            if (a.alt_setting == override_alt_setting) {
                chosen = &a;
                break;
            }
        }
        if (!chosen) {
            out_error = "指定された Alt-Setting (" + std::to_string(override_alt_setting) + ") はこの DAC に存在しません";
            return false;
        }
        if (chosen->channels != 2) {
            out_error = "指定された Alt-Setting (" + std::to_string(override_alt_setting) +
                        ") は 2ch ステレオではありません (ch=" + std::to_string(chosen->channels) + ")";
            return false;
        }
        if (want_native_dsd && !chosen->is_raw_dsd) {
            out_error = "指定された Alt-Setting (" + std::to_string(override_alt_setting) +
                        ") は PCM 用であり Native DSD (RAW_DATA) に対応していません（誤出力防止のため停止しました）";
            return false;
        }
        if (!want_native_dsd && chosen->is_raw_dsd) {
            out_error = "指定された Alt-Setting (" + std::to_string(override_alt_setting) +
                        ") は Native DSD (RAW_DATA) 専用のため PCM / DoP では使用できません";
            return false;
        }
        if (want_native_dsd && dsd_packing_code != 0 && chosen->subslot_bytes != desired_dsd_subslot) {
            out_error = "指定された Alt-Setting (" + std::to_string(override_alt_setting) +
                        ") のスロット幅 (" + std::to_string(chosen->subslot_bytes * 8) +
                        "bit) が選択中の DSD パッキング設定と一致しません";
            return false;
        }
    }

    if (!chosen && want_native_dsd) {
        for (const auto& a : dev_.alt_settings) {
            if (a.is_raw_dsd && a.channels == 2 && a.subslot_bytes == desired_dsd_subslot &&
                fits_rate(a, native_rate_for_alt(a))) {
                chosen = &a; break;
            }
        }
        if (!chosen && dsd_packing_code == 0) {
            for (const auto& a : dev_.alt_settings) {
                if (a.is_raw_dsd && a.channels == 2 && (a.subslot_bytes == 4 || a.subslot_bytes == 2) &&
                    fits_rate(a, native_rate_for_alt(a))) {
                    chosen = &a; break;
                }
            }
        }
        if (!chosen) {
            out_error = "この DAC は要求された Native DSD (2ch RAW_DATA / 帯域適合) に対応していません（DoP または PCM を選択してください）";
            return false;
        }
    }
    if (!chosen && want_dop) {
        for (const auto& a : dev_.alt_settings) {
            if (!a.is_raw_dsd && a.channels == 2 && a.subslot_bytes == 3 && a.bit_resolution == 24 && fits_rate(a, requested_rate)) {
                chosen = &a; break;
            }
        }
        if (!chosen) {
            for (const auto& a : dev_.alt_settings) {
                if (!a.is_raw_dsd && a.channels == 2 && a.subslot_bytes == 4 && a.bit_resolution == 32 && fits_rate(a, requested_rate)) {
                    chosen = &a; break;
                }
            }
        }
        if (!chosen) {
            for (const auto& a : dev_.alt_settings) {
                if (!a.is_raw_dsd && a.channels == 2 && a.subslot_bytes == 4 && a.bit_resolution >= 24 && fits_rate(a, requested_rate)) {
                    chosen = &a; break;
                }
            }
        }
        if (!chosen) {
            out_error = "この DAC は DoP (" + std::to_string(requested_rate) + "Hz / 24-32bit) の転送帯域に対応していません";
            return false;
        }
    }
    if (!chosen) {
        for (const auto& a : dev_.alt_settings) {
            if (!a.is_raw_dsd && a.channels == 2 && a.subslot_bytes == 4 && a.bit_resolution >= 24 && fits_rate(a, requested_rate)) {
                chosen = &a; break;
            }
        }
    }
    if (!chosen) {
        for (const auto& a : dev_.alt_settings) {
            if (!a.is_raw_dsd && a.channels == 2 && a.subslot_bytes == 3 && a.bit_resolution >= 24 && fits_rate(a, requested_rate)) {
                chosen = &a; break;
            }
        }
    }
    if (!chosen) {
        for (const auto& a : dev_.alt_settings) {
            if (!a.is_raw_dsd && a.channels == 2 && fits_rate(a, requested_rate)) { chosen = &a; break; }
        }
    }
    if (!chosen) {
        for (const auto& a : dev_.alt_settings) {
            if (!a.is_raw_dsd && a.channels == 2) { chosen = &a; break; }
        }
    }
    if (!chosen) {
        out_error = "対応する 2ch ステレオ再生フォーマットがありません";
        return false;
    }

    const bool effective_native_dsd = want_native_dsd && chosen->is_raw_dsd;
    uint32_t effective_req_rate = effective_native_dsd ? native_rate_for_alt(*chosen) : requested_rate;
    if (max_rate_hz > 0 && effective_req_rate > max_rate_hz) {
        if (want_dop || effective_native_dsd) {
            out_error = "要求レート " + std::to_string(effective_req_rate) + "Hz は上限設定 (" +
                        std::to_string(max_rate_hz) + "Hz) を超えています";
            return false;
        }
        effective_req_rate = max_rate_hz;
    }
    if (want_dop && !effective_native_dsd && chosen->subslot_bytes < 3) {
        out_error = "DAC の 24/32-bit Alt-Setting が見つからず DoP を開始できません";
        return false;
    }
    if ((want_dop || effective_native_dsd) && !fits_rate(*chosen, effective_req_rate)) {
        out_error = "選択された Alt-Setting(" + std::to_string(chosen->alt_setting) +
                    ") の maxPkt(" + std::to_string(chosen->out_max_pkt) + ") が要求レート " +
                    std::to_string(effective_req_rate) + "Hz に不足しています";
        return false;
    }

    active_alt_ = *chosen;
    fd_ = usbfs_fd;

    detach_and_claim(fd_, dev_.ac_iface);
    if (!detach_and_claim(fd_, active_alt_.iface_num)) {
        out_error = "USB オーディオインターフェースの占有に失敗しました (errno=" + std::to_string(errno) + ")";
        close();
        return false;
    }

    uint32_t target_rate = effective_req_rate;
    int clock_id = 0;
    if (dev_.is_uac2) {
        clock_id = resolve_clock_id(fd_, dev_, active_alt_);
        dev_.supported_pcm_rates = query_uac2_rates(fd_, dev_.ac_iface, clock_id);
        if (!dev_.supported_pcm_rates.empty()) {
            auto has = [&](uint32_t r) {
                return std::find(dev_.supported_pcm_rates.begin(), dev_.supported_pcm_rates.end(), r) != dev_.supported_pcm_rates.end();
            };
            if (!has(target_rate)) {
                if (want_dop || active_alt_.is_raw_dsd) {
                    out_error = "DAC が要求レート " + std::to_string(target_rate) + "Hz に未対応です";
                    close();
                    return false;
                }
                uint32_t best = 0;
                for (uint32_t r : dev_.supported_pcm_rates) {
                    if (r <= target_rate && fits_rate(active_alt_, r)) best = r;
                }
                if (best == 0) {
                    for (uint32_t r : dev_.supported_pcm_rates) {
                        if (fits_rate(active_alt_, r)) { best = r; break; }
                    }
                }
                target_rate = best ? best : dev_.supported_pcm_rates.front();
            }
        }
    } else if (!active_alt_.uac1_rates.empty()) {
        auto has = [&](uint32_t r) {
            return std::find(active_alt_.uac1_rates.begin(), active_alt_.uac1_rates.end(), r) != active_alt_.uac1_rates.end();
        };
        if (!has(target_rate)) {
            uint32_t best = 0;
            for (uint32_t r : active_alt_.uac1_rates) if (r <= target_rate && fits_rate(active_alt_, r)) best = r;
            target_rate = best ? best : active_alt_.uac1_rates.front();
        }
    }

    // P0-3 Final bandwidth re-check AFTER resolving target_rate (for ALL modes, including PCM!)
    if (!fits_rate(active_alt_, target_rate)) {
        out_error = "Alt-Setting(" + std::to_string(active_alt_.alt_setting) +
                    ") の maxPkt(" + std::to_string(active_alt_.out_max_pkt) + ") が確定レート " +
                    std::to_string(target_rate) + "Hz に不足しています";
        close();
        return false;
    }

    // Mute DAC Feature Unit BEFORE switching Alt-Setting & clock to suppress transition pops!
    set_feature_unit_mute(fd_, dev_, true);
    usleep(15000); // Allow DAC hardware mute to settle before Alt-Setting change

    usbdevfs_setinterface setif{static_cast<unsigned>(active_alt_.iface_num), static_cast<unsigned>(active_alt_.alt_setting)};
    if (::ioctl(fd_, USBDEVFS_SETINTERFACE, &setif) != 0) {
        out_error = "USB Alt-Setting(" + std::to_string(active_alt_.alt_setting) + ") 切替失敗 (errno=" + std::to_string(errno) + ")";
        close();
        return false;
    }

    bool rate_ok = false;
    if (dev_.is_uac2) {
        rate_ok = set_uac2_rate(fd_, dev_.ac_iface, clock_id, target_rate);
    } else {
        rate_ok = set_uac1_rate(fd_, active_alt_.out_ep, target_rate);
    }
    if (!rate_ok) {
        out_error = "USB クロック設定失敗 (" + std::to_string(target_rate) + "Hz)";
        close();
        return false;
    }

    // Compute exact USB packet cadence (~4 ms per URB, FG=20 URBs / BG=40 URBs hardware xHCI queue!)
    const uint32_t shift = std::min<uint32_t>(3u, active_alt_.out_interval > 0 ? (active_alt_.out_interval - 1u) : 0u);
    pkts_per_sec_ = std::max(1000u, detected_base_hz >> shift);
    pkts_per_urb_ = std::clamp<int>(static_cast<int>(pkts_per_sec_ / 250u), 4, 32);
    urb_ms_ = (double(pkts_per_urb_) * 1000.0) / double(pkts_per_sec_);

    frames_per_pkt_nominal_ = double(target_rate) / double(pkts_per_sec_);
    frames_per_pkt_current_ = frames_per_pkt_nominal_;
    frame_frac_acc_ = 0.0;
    dop_silence_marker_ = false;
    last_fb_hz_.store(double(target_rate), std::memory_order_relaxed);

    const size_t frame_bytes = static_cast<size_t>(active_alt_.subslot_bytes * 2);
    // Adaptive lock-free SPSC ring: 2500ms capacity (300-350ms foreground watermark for snappy switching,
    // expands to full 2500ms in background for DSP/CPU spike immunity during cold app launches & sleep!).
    ring_ms_ = 2500u;
    const size_t raw_ring = std::max<size_t>(524288, (static_cast<size_t>(target_rate) * ring_ms_ / 1000u) * frame_bytes);
    // Align ring capacity to exact multiple of 2 * frame_bytes (preserves DoP 0x05/0xFA pair alignment on wrap!)
    const size_t ring_align = frame_bytes * 2;
    const size_t ring_bytes = ((raw_ring + ring_align - 1) / ring_align) * ring_align;
    const size_t fg_ms = (want_dop || active_alt_.is_raw_dsd) ? 300u : 350u;
    const size_t raw_fg = (static_cast<size_t>(target_rate) * fg_ms / 1000u) * frame_bytes;
    initial_fg_watermark_bytes_ = std::clamp(((raw_fg + ring_align - 1) / ring_align) * ring_align,
                                             std::min(ring_bytes, size_t(262144)), ring_bytes);
    fg_watermark_bytes_.store(initial_fg_watermark_bytes_, std::memory_order_relaxed);
    const size_t prebuf_ms = (want_dop || active_alt_.is_raw_dsd) ? 180u : 120u;
    prebuffer_target_ = std::min(initial_fg_watermark_bytes_ * 2 / 3, (static_cast<size_t>(target_rate) * prebuf_ms / 1000u) * frame_bytes);
    prebuffer_done_ = false;
    consecutive_deep_ur_ = 0;
    clean_urbs_since_ur_ = 0;
    win_fill_min_ms_ = 99999u;
    win_fill_sum_ms_ = 0;
    win_fill_samples_ = 0;
    win_fb_updates_ = 0;
    // Account for kTargetOutUrbs primed at t=0 so the DAC ALWAYS clocks >= 160ms of pure silence BEFORE unmuting!
    preroll_urbs_left_ = kTargetOutUrbs + std::max(10, static_cast<int>(std::ceil(160.0 / std::max(1.0, urb_ms_))));
    unmuted_after_preroll_ = false;
    pcm_ramp_gain_ = 0.0f;
    pcm_ramping_down_ = false;
    pcm_ramping_up_ = true;
    pcm_fast_ramp_ = false;

    ring_.assign(ring_bytes, 0);
    ring_cap_ = ring_bytes;
    ring_write_pos_.store(0, std::memory_order_relaxed);
    ring_read_pos_.store(0, std::memory_order_relaxed);
    flush_pending_.store(false, std::memory_order_relaxed);

    params_.sample_rate = target_rate;
    params_.subslot_bytes = active_alt_.subslot_bytes;
    params_.bit_resolution = active_alt_.bit_resolution;
    params_.is_native_dsd = active_alt_.is_raw_dsd;
    params_.is_dop = (!active_alt_.is_raw_dsd && want_dop);
    params_.has_feedback = (active_alt_.fb_ep != 0);
    params_.alt_setting = active_alt_.alt_setting;
    // Unified DoP 24-in-32 LSB alignment (dop_alignment_code: 0=AUTO, 1=MSB, 2=LSB)
    params_.dop_right_justified_24 = params_.is_dop && (active_alt_.subslot_bytes == 4) &&
        (dop_alignment_code == 2 || (dop_alignment_code == 0 && active_alt_.bit_resolution == 24));
    params_.summary = (dev_.is_uac2 ? "UAC2" : "UAC1") + std::string(" Direct ") +
                      std::to_string(active_alt_.subslot_bytes * 8) + "b";
    out_params = params_;

    stop_req_.store(false, std::memory_order_relaxed);
    write_abort_.store(false, std::memory_order_relaxed);
    paused_.store(false, std::memory_order_relaxed);
    force_silence_.store(false, std::memory_order_relaxed);
    draining_to_silence_.store(false, std::memory_order_relaxed);
    need_fade_in_.store(false, std::memory_order_relaxed);
    io_error_.store(false, std::memory_order_relaxed);
    io_tid_.store(0, std::memory_order_relaxed);
    underruns_.store(0, std::memory_order_relaxed);
    shallow_underruns_.store(0, std::memory_order_relaxed);
    io_drains_.store(0, std::memory_order_relaxed);
    iso_pkt_errors_.store(0, std::memory_order_relaxed);
    max_io_gap_ms_.store(0, std::memory_order_relaxed);
    min_inflight_out_.store(static_cast<uint32_t>(kTargetOutUrbs), std::memory_order_relaxed);
    primed_out_urbs_.store(0, std::memory_order_relaxed);
    ring_fill_min_ms_.store(0, std::memory_order_relaxed);
    running_.store(true, std::memory_order_release);

    char hdr_buf[256];
    std::snprintf(hdr_buf, sizeof(hdr_buf),
                  "Stream: %s rate=%u alt=%d %db/%db ep=0x%02x fb=0x%02x(intv=%u) pps=%u pkts/urb=%d(%.1fms) Q=%d ring=%zums(fg=%zums)",
                  speed_label, target_rate, active_alt_.alt_setting,
                  active_alt_.subslot_bytes * 8, active_alt_.bit_resolution,
                  active_alt_.out_ep, active_alt_.fb_ep, unsigned(active_alt_.fb_interval),
                  pkts_per_sec_, pkts_per_urb_, urb_ms_, kTargetOutUrbs,
                  (ring_bytes * 1000u) / std::max<size_t>(1, size_t(target_rate) * frame_bytes),
                  (initial_fg_watermark_bytes_ * 1000u) / std::max<size_t>(1, size_t(target_rate) * frame_bytes));
    reset_telem_session(hdr_buf);
    ULOGI("UAC2 stream starting: %s prebuf=%zu preroll=%d", hdr_buf, prebuffer_target_, preroll_urbs_left_);

    io_thread_ = std::thread([this] { io_loop(); });
    // Wait briefly (up to 40ms) for io_thread_ to publish its Linux TID for ADPF hint session
    for (int i = 0; i < 40 && io_tid_.load(std::memory_order_acquire) == 0 && !io_error_.load(std::memory_order_acquire); ++i) {
        usleep(1000);
    }
    return true;
}

int Uac2UsbDriver::write(const uint8_t* data, size_t bytes) {
    if (!running_.load(std::memory_order_acquire) || io_error_.load(std::memory_order_acquire)) return -1;
    if (!data || bytes == 0) return 0;

    size_t written = 0;
    while (written < bytes) {
        if (stop_req_.load(std::memory_order_acquire) || io_error_.load(std::memory_order_acquire)) return -1;
        if (write_abort_.load(std::memory_order_acquire) && paused_.load(std::memory_order_acquire)) return -1;

        // Wait if consumer has not yet completed a pending seek/flush
        if (flush_pending_.load(std::memory_order_acquire)) {
            usleep(1000);
            continue;
        }

        const uint64_t wp = ring_write_pos_.load(std::memory_order_relaxed);
        const uint64_t rp = ring_read_pos_.load(std::memory_order_acquire);
        const size_t used = (wp >= rp) ? static_cast<size_t>(wp - rp) : 0u;
        // Foreground: adaptive watermark for snappy switching; Background: full ring capacity!
        const size_t active_cap = background_mode_.load(std::memory_order_relaxed)
            ? ring_cap_
            : fg_watermark_bytes_.load(std::memory_order_relaxed);
        const size_t free_space = (used < active_cap) ? (active_cap - used) : 0u;

        if (free_space == 0) {
            usleep(2000);
            continue;
        }

        const size_t take = std::min(free_space, bytes - written);
        const size_t write_idx = static_cast<size_t>(wp % ring_cap_);
        const size_t first = std::min(take, ring_cap_ - write_idx);
        std::memcpy(ring_.data() + write_idx, data + written, first);
        if (take > first) {
            std::memcpy(ring_.data(), data + written + first, take - first);
        }
        ring_write_pos_.store(wp + take, std::memory_order_release);
        written += take;
    }
    return static_cast<int>(written);
}

void Uac2UsbDriver::set_paused(bool paused) {
    if (params_.is_dop || params_.is_native_dsd) {
        if (paused) {
            set_feature_unit_mute(fd_, dev_, true);
            paused_.store(true, std::memory_order_release);
            flush(); // Discard stale mid-waveform DSD bytes so resume never jumps!
            need_fade_in_.store(true, std::memory_order_release);
        } else {
            need_fade_in_.store(true, std::memory_order_release);
            paused_.store(false, std::memory_order_release);
            set_feature_unit_mute(fd_, dev_, false);
        }
    } else {
        paused_.store(paused, std::memory_order_release);
    }
}

void Uac2UsbDriver::set_background_mode(bool background) {
    background_mode_.store(background, std::memory_order_relaxed);
}

void Uac2UsbDriver::abort_write() {
    write_abort_.store(true, std::memory_order_release);
}

void Uac2UsbDriver::clear_write_abort() {
    write_abort_.store(false, std::memory_order_release);
}

void Uac2UsbDriver::flush() {
    if (!running_.load(std::memory_order_acquire) || io_error_.load(std::memory_order_acquire)) return;
    flush_pending_.store(true, std::memory_order_release);
    // Consumer clears flush_pending_ on its very next URB fill (<= 4ms)
    for (int i = 0; i < 30; ++i) {
        if (!flush_pending_.load(std::memory_order_acquire) ||
            !running_.load(std::memory_order_acquire) ||
            io_error_.load(std::memory_order_acquire)) {
            break;
        }
        usleep(2000);
    }
}

void Uac2UsbDriver::drain_to_silence(int max_wait_ms) {
    if (!running_.load(std::memory_order_acquire) || io_error_.load(std::memory_order_acquire)) return;
    draining_to_silence_.store(true, std::memory_order_release);
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(std::max(50, max_wait_ms));
    while (std::chrono::steady_clock::now() < deadline && !io_error_.load(std::memory_order_acquire)) {
        const uint64_t wp = ring_write_pos_.load(std::memory_order_acquire);
        const uint64_t rp = ring_read_pos_.load(std::memory_order_acquire);
        if (wp <= rp) break;
        usleep(4000);
    }
    // Brief pure clocked 0x69 silence seam (16 ms) before next track's 45 ms fade-in begins
    usleep(16000);
    draining_to_silence_.store(false, std::memory_order_release);
}

void Uac2UsbDriver::drain_silence_and_close(bool reattach_kernel) {
    if (running_.load(std::memory_order_acquire) && !io_error_.load(std::memory_order_acquire)) {
        const int inflight_ms = static_cast<int>(std::ceil(double(primed_out_urbs_.load(std::memory_order_relaxed)) * urb_ms_));
        if (!params_.is_dop && !params_.is_native_dsd) {
            // PCM: instant 16ms wire-level fade-down inside io_loop + full 140ms actual silence after in-flight queue!
            force_silence_.store(true, std::memory_order_release);
            usleep(static_cast<useconds_t>((140 + inflight_ms) * 1000));
            set_feature_unit_mute(fd_, dev_, true);
            usleep(25000);
        } else if (paused_.load(std::memory_order_acquire)) {
            // Already paused (streaming pure DSD/DoP silence); ensure full silence tail + mute
            force_silence_.store(true, std::memory_order_release);
            flush();
            usleep(static_cast<useconds_t>((120 + inflight_ms) * 1000));
            set_feature_unit_mute(fd_, dev_, true);
            usleep(25000);
        } else {
            // DSD / DoP: cleanly drain ALL bytes (including partial final URB tail!) without false UR++
            draining_to_silence_.store(true, std::memory_order_release);
            const auto drain_ms = std::min<int64_t>(static_cast<int64_t>(ring_ms_ + 200u), 1200);
            const auto drain_deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(drain_ms);
            while (std::chrono::steady_clock::now() < drain_deadline && !io_error_.load(std::memory_order_acquire)) {
                const uint64_t wp = ring_write_pos_.load(std::memory_order_acquire);
                const uint64_t rp = ring_read_pos_.load(std::memory_order_acquire);
                if (wp <= rp) break;
                usleep(4000);
            }
            // Stream >= 160ms of actual DAC-clocked DSD (0x69) / DoP silence AFTER the in-flight xHCI queue!
            force_silence_.store(true, std::memory_order_release);
            flush();
            usleep(static_cast<useconds_t>((160 + inflight_ms) * 1000));
            set_feature_unit_mute(fd_, dev_, true);
            usleep(25000);
        }
    }
    close(reattach_kernel);
    // Brief settle pause after Alt-Setting 0 before any subsequent mode switch re-opens the DAC
    usleep(45000);
}

void Uac2UsbDriver::close(bool reattach_kernel) {
    stop_req_.store(true, std::memory_order_release);
    write_abort_.store(true, std::memory_order_release);
    if (io_thread_.joinable()) io_thread_.join();
    running_.store(false, std::memory_order_release);
    io_tid_.store(0, std::memory_order_relaxed);

    if (fd_ >= 0) {
        if (active_alt_.iface_num >= 0) {
            usbdevfs_setinterface idle{static_cast<unsigned>(active_alt_.iface_num), 0u};
            ::ioctl(fd_, USBDEVFS_SETINTERFACE, &idle);
        }
        if (reattach_kernel) {
            // Unmute Feature Unit while safely idle at Alt 0 so OS/other apps do not inherit a muted DAC!
            set_feature_unit_mute(fd_, dev_, false);
        }
        if (active_alt_.iface_num >= 0) {
            release_iface(fd_, active_alt_.iface_num, reattach_kernel);
        }
        release_iface(fd_, dev_.ac_iface, reattach_kernel);
        fd_ = -1;
    }
    active_alt_ = {};
    dev_ = {};
}

void Uac2UsbDriver::fill_iso_urb(void* urb_ptr, uint8_t* buf, int packets, int max_pkt, int frame_bytes) {
    auto* u = reinterpret_cast<usbdevfs_urb*>(urb_ptr);
    const int n_pkts = std::clamp(packets, 1, kMaxIsoPacketsPerUrb);
    int pkt_bytes[kMaxIsoPacketsPerUrb]; // Stack array: ZERO heap allocation on RT USB IO thread!
    size_t total_need = 0;

    for (int p = 0; p < n_pkts; ++p) {
        frame_frac_acc_ += frames_per_pkt_current_;
        int frames = static_cast<int>(std::floor(frame_frac_acc_));
        frame_frac_acc_ -= double(frames);
        int b = frames * frame_bytes;
        if (b > max_pkt) {
            const int max_frames = max_pkt / frame_bytes;
            b = max_frames * frame_bytes;
        }
        pkt_bytes[p] = b;
        total_need += static_cast<size_t>(b);
    }

    // Service lock-free flush request atomically on consumer side
    if (flush_pending_.load(std::memory_order_acquire)) {
        const uint64_t wp = ring_write_pos_.load(std::memory_order_acquire);
        ring_read_pos_.store(wp, std::memory_order_release);
        prebuffer_done_ = false;
        pcm_ramp_gain_ = 0.0f;
        pcm_ramping_up_ = true;
        flush_pending_.store(false, std::memory_order_release);
    }

    const bool is_pcm = (!params_.is_dop && !params_.is_native_dsd);
    const size_t total_frames = total_need / static_cast<size_t>(frame_bytes);
    const bool want_stop_or_pause = paused_.load(std::memory_order_acquire) || force_silence_.load(std::memory_order_acquire);
    const double urb_ms = (double(n_pkts) * 1000.0) / double(std::max(1u, pkts_per_sec_));
    const float ramp_down_step = std::clamp(static_cast<float>(urb_ms / 16.0), 0.12f, 0.35f);
    const float ramp_up_step = std::clamp(static_cast<float>(urb_ms / 22.0), 0.08f, 0.25f);

    auto apply_pcm_ramp = [&](uint8_t* ptr, size_t frames, float g_start, float g_end) {
        const int sb = params_.subslot_bytes;
        const float denom = frames > 0 ? float(frames) : 1.0f;
        for (size_t f = 0; f < frames; ++f) {
            const float t = float(f + 1) / denom;
            const float g = g_start + (g_end - g_start) * t;
            for (int ch = 0; ch < 2; ++ch) {
                uint8_t* s = ptr + f * static_cast<size_t>(frame_bytes) + static_cast<size_t>(ch * sb);
                if (sb == 4) {
                    int32_t v;
                    std::memcpy(&v, s, 4);
                    v = static_cast<int32_t>(std::llround(double(v) * double(g)));
                    std::memcpy(s, &v, 4);
                } else if (sb == 3) {
                    int32_t v = int32_t(s[0]) | (int32_t(s[1]) << 8) | (int32_t(s[2]) << 16);
                    if (v & 0x800000) v |= ~0xFFFFFF;
                    v = static_cast<int32_t>(std::llround(double(v) * double(g)));
                    s[0] = static_cast<uint8_t>(v & 0xFF);
                    s[1] = static_cast<uint8_t>((v >> 8) & 0xFF);
                    s[2] = static_cast<uint8_t>((v >> 16) & 0xFF);
                } else if (sb == 2) {
                    int16_t v;
                    std::memcpy(&v, s, 2);
                    v = static_cast<int16_t>(std::llround(double(v) * double(g)));
                    std::memcpy(s, &v, 2);
                }
            }
        }
    };

    auto fill_silence = [&](uint8_t* dst, size_t bytes) {
        if (bytes == 0) return;
        if (params_.is_native_dsd) {
            std::memset(dst, 0x69, bytes);
        } else if (params_.is_dop) {
            const int sb = params_.subslot_bytes;
            const bool right_justified_24 = params_.dop_right_justified_24;
            const size_t frames = bytes / static_cast<size_t>(frame_bytes);
            uint8_t* p = dst;
            for (size_t f = 0; f < frames; ++f) {
                const uint8_t m = dop_silence_marker_ ? 0xFA : 0x05;
                dop_silence_marker_ = !dop_silence_marker_;
                for (int ch = 0; ch < 2; ++ch) {
                    if (sb == 4 && !right_justified_24) *p++ = 0x00;
                    *p++ = 0x69;
                    *p++ = 0x69;
                    *p++ = m;
                    if (right_justified_24) *p++ = 0x00;
                }
            }
        } else {
            std::memset(dst, 0, bytes);
        }
    };

    auto lock_dop_markers = [&](uint8_t* ptr, size_t frames) {
        if (!params_.is_dop || frames == 0) return;
        const int sb = params_.subslot_bytes;
        const bool rj24 = params_.dop_right_justified_24;
        const size_t marker_off = (sb == 4 && !rj24) ? 3u : 2u;
        for (size_t f = 0; f < frames; ++f) {
            const uint8_t m = dop_silence_marker_ ? 0xFA : 0x05;
            dop_silence_marker_ = !dop_silence_marker_;
            ptr[f * static_cast<size_t>(frame_bytes) + marker_off] = m;
            ptr[f * static_cast<size_t>(frame_bytes) + static_cast<size_t>(sb) + marker_off] = m;
        }
    };

    auto pop_ring_bytes = [&](size_t take) {
        const uint64_t rp = ring_read_pos_.load(std::memory_order_relaxed);
        const size_t read_idx = static_cast<size_t>(rp % ring_cap_);
        const size_t first = std::min(take, ring_cap_ - read_idx);
        std::memcpy(buf, ring_.data() + read_idx, first);
        if (take > first) {
            std::memcpy(buf + first, ring_.data(), take - first);
        }
        ring_read_pos_.store(rp + take, std::memory_order_release);
    };

    auto pop_ring = [&](size_t need) -> bool {
        const uint64_t rp = ring_read_pos_.load(std::memory_order_relaxed);
        const uint64_t wp = ring_write_pos_.load(std::memory_order_acquire);
        const size_t avail = (wp >= rp) ? static_cast<size_t>(wp - rp) : 0u;
        if (avail < need) return false;
        pop_ring_bytes(need);
        return true;
    };

    const bool is_draining = draining_to_silence_.load(std::memory_order_acquire);
    bool have_audio = false;
    if (preroll_urbs_left_ > 0) {
        --preroll_urbs_left_;
        if (preroll_urbs_left_ == 0 && !unmuted_after_preroll_) {
            unmuted_after_preroll_ = true;
            set_feature_unit_mute(fd_, dev_, false);
        }
    } else if (is_pcm && want_stop_or_pause && pcm_ramp_gain_ > 0.001f) {
        // Wire-level instant smooth fade-down on PCM pause/stop (eliminates clicks completely!)
        if (pop_ring(total_need)) {
            const float step = std::min(pcm_ramp_gain_, ramp_down_step);
            const float next_g = std::max(0.0f, pcm_ramp_gain_ - step);
            apply_pcm_ramp(buf, total_frames, pcm_ramp_gain_, next_g);
            pcm_ramp_gain_ = next_g;
            pcm_ramping_up_ = true;
            pcm_fast_ramp_ = false;
            have_audio = true;
        } else {
            pcm_ramp_gain_ = 0.0f;
            pcm_ramping_up_ = true;
            pcm_fast_ramp_ = false;
        }
    } else if (!want_stop_or_pause) {
        const uint64_t rp = ring_read_pos_.load(std::memory_order_relaxed);
        const uint64_t wp = ring_write_pos_.load(std::memory_order_acquire);
        const size_t avail = (wp >= rp) ? static_cast<size_t>(wp - rp) : 0u;

        // Track ring buffer fill level (ms) for 1-second live telemetry
        const uint64_t bytes_per_sec = std::max<uint64_t>(1u, static_cast<uint64_t>(params_.sample_rate) * static_cast<uint64_t>(frame_bytes));
        const uint32_t fill_ms = static_cast<uint32_t>((static_cast<uint64_t>(avail) * 1000u) / bytes_per_sec);
        if (fill_ms < win_fill_min_ms_) win_fill_min_ms_ = fill_ms;
        win_fill_sum_ms_ += fill_ms;
        ++win_fill_samples_;

        if (!prebuffer_done_) {
            if (avail >= prebuffer_target_ || (is_draining && avail > 0)) {
                prebuffer_done_ = true;
                pcm_ramping_up_ = true;
                pcm_ramp_gain_ = 0.0f;
            }
        }
        if (prebuffer_done_ && avail >= total_need) {
            pop_ring(total_need);
            have_audio = true;

            if (is_pcm) {
                ++clean_urbs_since_ur_;
                if (consecutive_deep_ur_ > 0 && (double(clean_urbs_since_ur_) * urb_ms >= 1000.0)) {
                    consecutive_deep_ur_ = 0;
                }
                if (pcm_ramping_up_ || pcm_ramp_gain_ < 0.999f) {
                    if (pcm_fast_ramp_) {
                        // Crisp 1.5 ms fade-in after shallow/deep underrun recovery (click-free, minimal dip)
                        const size_t fade_frames = std::min<size_t>(total_frames, std::max<size_t>(16u, (static_cast<size_t>(params_.sample_rate) * 15u) / 10000u));
                        apply_pcm_ramp(buf, fade_frames, pcm_ramp_gain_, 1.0f);
                        pcm_ramp_gain_ = 1.0f;
                        pcm_ramping_up_ = false;
                        pcm_fast_ramp_ = false;
                    } else {
                        const float next_g = std::min(1.0f, pcm_ramp_gain_ + ramp_up_step);
                        apply_pcm_ramp(buf, total_frames, pcm_ramp_gain_, next_g);
                        pcm_ramp_gain_ = next_g;
                        if (pcm_ramp_gain_ >= 0.999f) pcm_ramping_up_ = false;
                    }
                }
            } else if (params_.is_dop) {
                lock_dop_markers(buf, total_frames);
            }
        } else if (is_draining) {
            // Intentional track-switch / stop drain: consume any final <1 URB tail cleanly without false UR++!
            if (avail > 0) {
                const size_t take_aligned = (avail / static_cast<size_t>(frame_bytes)) * static_cast<size_t>(frame_bytes);
                if (take_aligned > 0) {
                    pop_ring_bytes(take_aligned);
                    lock_dop_markers(buf, take_aligned / static_cast<size_t>(frame_bytes));
                }
                if (total_need > take_aligned) {
                    fill_silence(buf + take_aligned, total_need - take_aligned);
                }
                ring_read_pos_.store(wp, std::memory_order_release);
                have_audio = true;
            }
            prebuffer_done_ = false;
            pcm_ramp_gain_ = 0.0f;
            pcm_ramping_up_ = true;
            pcm_fast_ramp_ = false;
        } else if (prebuffer_done_) {
            if (is_pcm) {
                const size_t take_aligned = (avail / static_cast<size_t>(frame_bytes)) * static_cast<size_t>(frame_bytes);
                const size_t fade_frames_1_5ms = std::max<size_t>(16u, (static_cast<size_t>(params_.sample_rate) * 15u) / 10000u);
                if (take_aligned >= (total_need / 2u) && take_aligned >= static_cast<size_t>(frame_bytes)) {
                    // SHALLOW PCM UNDERRUN: consume available frames with 1.5ms tail fade-out + zero pad,
                    // staying in prebuffer_done_=true so we NEVER create a 200ms rebuffer hole!
                    pop_ring_bytes(take_aligned);
                    const size_t take_frames = take_aligned / static_cast<size_t>(frame_bytes);
                    const size_t tail_fade = std::min(take_frames, fade_frames_1_5ms);
                    if (tail_fade > 0) {
                        uint8_t* tail_ptr = buf + (take_frames - tail_fade) * static_cast<size_t>(frame_bytes);
                        apply_pcm_ramp(tail_ptr, tail_fade, pcm_ramp_gain_, 0.0f);
                    }
                    if (total_need > take_aligned) {
                        fill_silence(buf + take_aligned, total_need - take_aligned);
                    }
                    pcm_ramp_gain_ = 0.0f;
                    pcm_ramping_up_ = true;
                    pcm_fast_ramp_ = true;
                    shallow_underruns_.fetch_add(1, std::memory_order_relaxed);
                    have_audio = true;
                } else {
                    // DEEP PCM UNDERRUN: fade out any tiny residual tail, use progressive backoff (20->40->80->160ms),
                    // and adaptively grow FG watermark if repeated deep underruns occur!
                    if (take_aligned > 0 && pcm_ramp_gain_ > 0.01f) {
                        pop_ring_bytes(take_aligned);
                        const size_t take_frames = take_aligned / static_cast<size_t>(frame_bytes);
                        apply_pcm_ramp(buf, take_frames, pcm_ramp_gain_, 0.0f);
                        if (total_need > take_aligned) {
                            fill_silence(buf + take_aligned, total_need - take_aligned);
                        }
                        have_audio = true;
                    }
                    underruns_.fetch_add(1, std::memory_order_relaxed);
                    clean_urbs_since_ur_ = 0;
                    ++consecutive_deep_ur_;
                    const uint32_t shift_step = std::min<uint32_t>(consecutive_deep_ur_ - 1u, 3u);
                    const uint32_t backoff_ms = std::min<uint32_t>(160u, 20u << shift_step);

                    size_t cur_fg = fg_watermark_bytes_.load(std::memory_order_relaxed);
                    if (consecutive_deep_ur_ >= 2u && !background_mode_.load(std::memory_order_relaxed)) {
                        const size_t ring_align = static_cast<size_t>(frame_bytes) * 2u;
                        const size_t max_fg = std::min(ring_cap_, initial_fg_watermark_bytes_ * 2u);
                        const size_t grown = std::min(max_fg, ((cur_fg * 3u / 2u + ring_align - 1u) / ring_align) * ring_align);
                        if (grown > cur_fg) {
                            fg_watermark_bytes_.store(grown, std::memory_order_relaxed);
                            cur_fg = grown;
                            ULOGI("PCM auto-grew FG ring watermark to %zu bytes (~%llums)",
                                  cur_fg, static_cast<unsigned long long>((static_cast<uint64_t>(cur_fg) * 1000u) / bytes_per_sec));
                        }
                    }

                    prebuffer_done_ = false;
                    pcm_ramp_gain_ = 0.0f;
                    pcm_ramping_up_ = true;
                    pcm_fast_ramp_ = true;
                    const size_t raw_target = (static_cast<size_t>(params_.sample_rate) * backoff_ms / 1000u) * static_cast<size_t>(frame_bytes);
                    prebuffer_target_ = std::max<size_t>(total_need * 2u, std::min(cur_fg * 2u / 3u, raw_target));
                }
            } else {
                // DSD / DoP genuine unexpected underrun: strictly preserve 0x69 / 0x05-0xFA silence & need_fade_in_ (hearing safety!)
                underruns_.fetch_add(1, std::memory_order_relaxed);
                need_fade_in_.store(true, std::memory_order_release);
                prebuffer_done_ = false;
                pcm_ramp_gain_ = 0.0f;
                pcm_ramping_up_ = true;
                pcm_fast_ramp_ = false;
                const size_t cur_fg = fg_watermark_bytes_.load(std::memory_order_relaxed);
                prebuffer_target_ = std::min(cur_fg * 2u / 3u, static_cast<size_t>(params_.sample_rate) * 180u / 1000u * static_cast<size_t>(frame_bytes));
            }
        }
    }

    if (!have_audio) {
        fill_silence(buf, total_need);
    }

    u->buffer_length = static_cast<int>(total_need);
    for (int p = 0; p < n_pkts; ++p) {
        u->iso_frame_desc[p].length = static_cast<unsigned>(pkt_bytes[p]);
        u->iso_frame_desc[p].actual_length = 0;
        u->iso_frame_desc[p].status = 0;
    }
}

void Uac2UsbDriver::io_loop() {
    const RealtimeDspThread rt("AurallisUsbIO", true);
    io_tid_.store(current_thread_tid(), std::memory_order_release);

    const int frame_bytes = active_alt_.subslot_bytes * 2;
    const int max_pkt = static_cast<int>(active_alt_.out_max_pkt);
    const int pkts_per_urb = pkts_per_urb_;
    const double urb_ms = (double(pkts_per_urb) * 1000.0) / double(std::max(1u, pkts_per_sec_));

    std::vector<IsoUrbHolder> out_urbs(kTargetOutUrbs);
    for (int i = 0; i < kTargetOutUrbs; ++i) {
        auto& h = out_urbs[i];
        h.num_packets = pkts_per_urb;
        h.max_pkt = max_pkt;
        h.is_feedback = false;
        const size_t urb_sz = sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc) * pkts_per_urb;
        h.urb_storage.assign(urb_sz, 0);
        h.data_buf.assign(static_cast<size_t>(pkts_per_urb) * max_pkt, 0);

        auto* u = h.urb();
        u->type = USBDEVFS_URB_TYPE_ISO;
        u->endpoint = active_alt_.out_ep;
        u->flags = USBDEVFS_URB_ISO_ASAP;
        u->buffer = h.data_buf.data();
        u->number_of_packets = pkts_per_urb;
        u->usercontext = &h;
    }

    std::vector<IsoUrbHolder> fb_urbs;
    if (active_alt_.fb_ep != 0) {
        const int fb_pkt = std::max<int>(4, active_alt_.fb_max_pkt);
        fb_urbs.resize(kFeedbackUrbs);
        for (auto& h : fb_urbs) {
            h.num_packets = 1;
            h.max_pkt = fb_pkt;
            h.is_feedback = true;
            const size_t urb_sz = sizeof(usbdevfs_urb) + sizeof(usbdevfs_iso_packet_desc);
            h.urb_storage.assign(urb_sz, 0);
            h.data_buf.assign(fb_pkt, 0);
            auto* u = h.urb();
            u->type = USBDEVFS_URB_TYPE_ISO;
            u->endpoint = active_alt_.fb_ep;
            u->flags = USBDEVFS_URB_ISO_ASAP;
            u->buffer = h.data_buf.data();
            u->buffer_length = fb_pkt;
            u->number_of_packets = 1;
            u->iso_frame_desc[0].length = static_cast<unsigned>(fb_pkt);
            u->usercontext = &h;
        }
    }

    auto submit_urb = [&](IsoUrbHolder& h, bool quiet_on_limit = false) -> bool {
        if (!h.is_feedback) {
            fill_iso_urb(h.urb(), h.data_buf.data(), h.num_packets, h.max_pkt, frame_bytes);
        } else {
            h.urb()->iso_frame_desc[0].length = static_cast<unsigned>(h.max_pkt);
            h.urb()->iso_frame_desc[0].actual_length = 0;
            h.urb()->iso_frame_desc[0].status = 0;
        }
        if (::ioctl(fd_, USBDEVFS_SUBMITURB, h.urb()) == 0) {
            h.in_flight = true;
            return true;
        }
        if (!quiet_on_limit) {
            ULOGE("USBDEVFS_SUBMITURB failed ep=0x%02x errno=%d", h.urb()->endpoint, errno);
        }
        return false;
    };

    // Prime pipeline with safe 20-URB (80ms) xHCI queue depth (adapting gracefully if controller caps lower)
    int active_count = 0;
    int in_flight_out = 0;
    for (auto& h : fb_urbs) {
        if (submit_urb(h, true)) ++active_count;
    }
    for (auto& h : out_urbs) {
        if (submit_urb(h, in_flight_out >= kMinSafeOutUrbs)) {
            ++active_count;
            ++in_flight_out;
        } else {
            if (in_flight_out >= kMinSafeOutUrbs) {
                ULOGI("Host controller capped ISO OUT queue at %d URBs (%.1f ms)", in_flight_out, in_flight_out * urb_ms);
                break;
            }
            io_error_.store(true, std::memory_order_release);
            break;
        }
    }
    const int active_target_out = in_flight_out;
    primed_out_urbs_.store(static_cast<uint32_t>(active_target_out), std::memory_order_relaxed);
    min_inflight_out_.store(static_cast<uint32_t>(active_target_out), std::memory_order_relaxed);
    ULOGI("UAC2 io_loop primed: tid=%d outUrbs=%d (%.1fms xHCI buffer) fbUrbs=%d",
          io_tid_.load(std::memory_order_relaxed), active_target_out, active_target_out * urb_ms, active_count - active_target_out);

    int consecutive_errors = 0;
    bool have_first_out_reap = false;
    const auto loop_start_tp = std::chrono::steady_clock::now();
    auto last_out_reap = loop_start_tp;
    auto last_diag_log = loop_start_tp - std::chrono::seconds(2);
    auto last_1s_log = loop_start_tp;
    uint64_t prev_1s_ur = 0;
    uint64_t prev_1s_sur = 0;
    uint64_t prev_1s_xe = 0;
    uint64_t prev_1s_iod = 0;
    uint32_t win_max_gap_ms = 0;
    uint32_t win_min_inflight = static_cast<uint32_t>(active_target_out);

    // Fixed stack batch array for zero-allocation reaping so we observe true remaining in_flight_out!
    constexpr int kBatchCap = kTargetOutUrbs + kFeedbackUrbs + 8;
    struct ReapedItem {
        IsoUrbHolder* holder;
        int status;
        int error_count;
        int first_pkt_err;
    };
    ReapedItem batch[kBatchCap];

    const char* exit_reason = "STOP";
    while (!stop_req_.load(std::memory_order_acquire) && !io_error_.load(std::memory_order_acquire) && active_count > 0) {
        pollfd pfd{};
        pfd.fd = fd_;
        pfd.events = POLLOUT;
        const int pr = ::poll(&pfd, 1, 50);
        if (pr < 0) {
            if (errno == EINTR) continue;
            exit_reason = "POLL_ERR";
            io_error_.store(true, std::memory_order_release);
            break;
        }
        if (pr == 0) {
            if (in_flight_out > 0 &&
                (std::chrono::steady_clock::now() - last_out_reap) >= std::chrono::milliseconds(4500)) {
                ULOGE("ISO OUT stall watchdog triggered (poll timeout)! No OUT URB reaped for >= 4500ms (inFlight=%d)", in_flight_out);
                exit_reason = "STALL_4.5S";
                io_error_.store(true, std::memory_order_release);
                break;
            }
            continue;
        }

        int batch_n = 0;
        int batch_out_n = 0;
        usbdevfs_urb* reaped = nullptr;
        while (batch_n < kBatchCap && ::ioctl(fd_, USBDEVFS_REAPURBNDELAY, &reaped) == 0 && reaped != nullptr) {
            auto* h = reinterpret_cast<IsoUrbHolder*>(reaped->usercontext);
            h->in_flight = false;
            --active_count;
            int first_pkt_err = 0;
            if (!h->is_feedback) {
                --in_flight_out;
                ++batch_out_n;
                if (reaped->error_count > 0) {
                    for (int p = 0; p < reaped->number_of_packets; ++p) {
                        if (reaped->iso_frame_desc[p].status != 0) {
                            first_pkt_err = reaped->iso_frame_desc[p].status;
                            break;
                        }
                    }
                }
            }
            batch[batch_n++] = {h, reaped->status, reaped->error_count, first_pkt_err};
        }

        const auto now_tick = std::chrono::steady_clock::now();
        if (batch_out_n > 0) {
            const uint32_t rem_out = static_cast<uint32_t>(std::max(0, in_flight_out));
            atomic_update_min(min_inflight_out_, rem_out);
            if (rem_out < win_min_inflight) win_min_inflight = rem_out;

            double gap_ms = 0.0;
            if (have_first_out_reap) {
                gap_ms = std::chrono::duration<double, std::milli>(now_tick - last_out_reap).count();
                const uint32_t gap_u32 = static_cast<uint32_t>(std::lround(gap_ms));
                atomic_update_max(max_io_gap_ms_, gap_u32);
                if (gap_u32 > win_max_gap_ms) win_max_gap_ms = gap_u32;
            }
            have_first_out_reap = true;
            last_out_reap = now_tick;

            if (in_flight_out <= 0) {
                io_drains_.fetch_add(1, std::memory_order_relaxed);
                if (params_.is_dop || params_.is_native_dsd) {
                    need_fade_in_.store(true, std::memory_order_release);
                }
                if (now_tick - last_diag_log >= std::chrono::milliseconds(500)) {
                    last_diag_log = now_tick;
                    ULOGE("xHCI ISO OUT ring drained to 0! gap=%.1fms reaped=%d targetQ=%d", gap_ms, batch_out_n, active_target_out);
                }
            } else if (gap_ms > std::max(24.0, urb_ms * 5.0)) {
                if (now_tick - last_diag_log >= std::chrono::milliseconds(500)) {
                    last_diag_log = now_tick;
                    ULOGI("USB IO jitter survived: gap=%.1fms left=%d/%d URBs (%.0fms headroom left)",
                          gap_ms, in_flight_out, active_target_out, in_flight_out * urb_ms);
                }
            }
        }

        const bool is_bg = background_mode_.load(std::memory_order_relaxed);

        // ISO OUT stall watchdog: if xHCI stops reaping OUT URBs for > 4.5 seconds, abort cleanly instead of deadlocking!
        if (batch_out_n == 0 && in_flight_out > 0 &&
            (now_tick - last_out_reap) >= std::chrono::milliseconds(4500)) {
            ULOGE("ISO OUT stall watchdog triggered! No OUT URB reaped for >= 4500ms (inFlight=%d)", in_flight_out);
            exit_reason = "STALL_4.5S";
            io_error_.store(true, std::memory_order_release);
            break;
        }

        for (int i = 0; i < batch_n; ++i) {
            auto* h = batch[i].holder;
            const int status = batch[i].status;

            if (status == -ENODEV || status == -ESHUTDOWN) {
                exit_reason = "DISCONNECT";
                io_error_.store(true, std::memory_order_release);
                break;
            }

            if (h->is_feedback) {
                auto* u = h->urb();
                if (u->iso_frame_desc[0].status == 0) {
                    const unsigned alen = u->iso_frame_desc[0].actual_length;
                    double fb_fpp = 0.0;
                    if (alen >= 4) {
                        const uint32_t raw_q16 = rd32(h->data_buf.data());
                        const double raw_val = double(raw_q16) / 65536.0;
                        if (std::abs(raw_val - frames_per_pkt_nominal_) < frames_per_pkt_nominal_ * 0.02) {
                            fb_fpp = raw_val;
                        } else if (std::abs(raw_val / 8.0 - frames_per_pkt_nominal_) < frames_per_pkt_nominal_ * 0.02) {
                            fb_fpp = raw_val / 8.0;
                        }
                    } else if (alen == 3) {
                        // Supports both UAC1 and 3-byte Q10.14 UAC2 feedback devices
                        const uint32_t raw_q14 = rd24(h->data_buf.data());
                        const double raw_val = double(raw_q14) / 16384.0;
                        if (std::abs(raw_val - frames_per_pkt_nominal_) < frames_per_pkt_nominal_ * 0.02) {
                            fb_fpp = raw_val;
                        } else if (std::abs(raw_val / 8.0 - frames_per_pkt_nominal_) < frames_per_pkt_nominal_ * 0.02) {
                            fb_fpp = raw_val / 8.0;
                        }
                    }
                    if (fb_fpp > 0.0) {
                        frames_per_pkt_current_ = 0.85 * frames_per_pkt_current_ + 0.15 * fb_fpp;
                        last_fb_hz_.store(frames_per_pkt_current_ * double(pkts_per_sec_), std::memory_order_relaxed);
                        ++win_fb_updates_;
                    }
                }
                if (!stop_req_.load(std::memory_order_acquire) && !io_error_.load(std::memory_order_acquire)) {
                    if (submit_urb(*h, true)) ++active_count;
                }
            } else {
                if (status != 0 || batch[i].error_count > 0) {
                    iso_pkt_errors_.fetch_add(1, std::memory_order_relaxed);
                    if (now_tick - last_diag_log >= std::chrono::milliseconds(500)) {
                        last_diag_log = now_tick;
                        ULOGE("ISO OUT URB error: status=%d errCnt=%d firstPkt=%d",
                              status, batch[i].error_count, batch[i].first_pkt_err);
                    }
                }
                if (status != 0) {
                    if (++consecutive_errors > 32) {
                        exit_reason = "CONSEC_ERR";
                        io_error_.store(true, std::memory_order_release);
                        break;
                    }
                } else {
                    consecutive_errors = 0;
                }
                if (!stop_req_.load(std::memory_order_acquire) && !io_error_.load(std::memory_order_acquire)) {
                    if (submit_urb(*h)) {
                        ++active_count;
                        ++in_flight_out;
                    } else {
                        exit_reason = "SUBMIT_ERR";
                        io_error_.store(true, std::memory_order_release);
                        break;
                    }
                }
            }
        }

        // Periodic 1-second live telemetry log + persistent 60-second history for diagnostics!
        if (now_tick - last_1s_log >= std::chrono::seconds(1)) {
            last_1s_log = now_tick;
            const uint64_t cur_ur = underruns_.load(std::memory_order_relaxed);
            const uint64_t cur_sur = shallow_underruns_.load(std::memory_order_relaxed);
            const uint64_t cur_xe = iso_pkt_errors_.load(std::memory_order_relaxed);
            const uint64_t cur_iod = io_drains_.load(std::memory_order_relaxed);
            const uint32_t d_ur = static_cast<uint32_t>(cur_ur - prev_1s_ur);
            const uint32_t d_sur = static_cast<uint32_t>(cur_sur - prev_1s_sur);
            const uint32_t d_xe = static_cast<uint32_t>(cur_xe - prev_1s_xe);
            const uint32_t d_iod = static_cast<uint32_t>(cur_iod - prev_1s_iod);
            prev_1s_ur = cur_ur;
            prev_1s_sur = cur_sur;
            prev_1s_xe = cur_xe;
            prev_1s_iod = cur_iod;

            const uint32_t fill_min = (win_fill_samples_ > 0 && win_fill_min_ms_ < 99999u) ? win_fill_min_ms_ : 0u;
            const uint32_t fill_avg = (win_fill_samples_ > 0) ? static_cast<uint32_t>(win_fill_sum_ms_ / win_fill_samples_) : 0u;
            ring_fill_min_ms_.store(fill_min, std::memory_order_relaxed);

            const double fb_hz = last_fb_hz_.load(std::memory_order_relaxed);
            const int elapsed_s = static_cast<int>(std::chrono::duration_cast<std::chrono::seconds>(now_tick - loop_start_tp).count());
            char tline[256];
            std::snprintf(tline, sizeof(tline),
                          "[+%03ds][%s] UR:+%u(%llu) sUR:+%u(%llu) XE:+%u(%llu) IOd:+%u(%llu) gap:%u/%ums Q:%u/%d fill:%u/%ums fb:%.1fHz(%u)",
                          elapsed_s, is_bg ? "BG" : "FG",
                          d_ur, static_cast<unsigned long long>(cur_ur),
                          d_sur, static_cast<unsigned long long>(cur_sur),
                          d_xe, static_cast<unsigned long long>(cur_xe),
                          d_iod, static_cast<unsigned long long>(cur_iod),
                          win_max_gap_ms, max_io_gap_ms_.load(std::memory_order_relaxed),
                          win_min_inflight, active_target_out,
                          fill_min, fill_avg, fb_hz, win_fb_updates_);
            ULOGI("[1s] %s", tline);
            push_telem_line(tline);

            win_max_gap_ms = 0;
            win_min_inflight = static_cast<uint32_t>(active_target_out);
            win_fill_min_ms_ = 99999u;
            win_fill_sum_ms_ = 0;
            win_fill_samples_ = 0;
            win_fb_updates_ = 0;
        }
    }

    // Cancel and drain any remaining in-flight URBs cleanly
    for (auto& h : out_urbs) {
        if (h.in_flight) ::ioctl(fd_, USBDEVFS_DISCARDURB, h.urb());
    }
    for (auto& h : fb_urbs) {
        if (h.in_flight) ::ioctl(fd_, USBDEVFS_DISCARDURB, h.urb());
    }
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(200);
    while (active_count > 0 && std::chrono::steady_clock::now() < deadline) {
        usbdevfs_urb* reaped = nullptr;
        if (::ioctl(fd_, USBDEVFS_REAPURBNDELAY, &reaped) == 0 && reaped != nullptr) {
            auto* h = reinterpret_cast<IsoUrbHolder*>(reaped->usercontext);
            h->in_flight = false;
            --active_count;
        } else {
            usleep(2000);
        }
    }
    char exit_line[240];
    std::snprintf(exit_line, sizeof(exit_line),
                  "EXIT(%s): io_err=%d UR=%llu sUR=%llu IO_drain=%llu XE=%llu maxGap=%ums minQ=%u/%u fb=%.1fHz",
                  exit_reason,
                  io_error_.load(std::memory_order_relaxed) ? 1 : 0,
                  static_cast<unsigned long long>(underruns_.load(std::memory_order_relaxed)),
                  static_cast<unsigned long long>(shallow_underruns_.load(std::memory_order_relaxed)),
                  static_cast<unsigned long long>(io_drains_.load(std::memory_order_relaxed)),
                  static_cast<unsigned long long>(iso_pkt_errors_.load(std::memory_order_relaxed)),
                  max_io_gap_ms_.load(std::memory_order_relaxed),
                  min_inflight_out_.load(std::memory_order_relaxed),
                  primed_out_urbs_.load(std::memory_order_relaxed),
                  last_fb_hz_.load(std::memory_order_relaxed));
    ULOGI("UAC2 io_loop exited: %s", exit_line);
    push_telem_line(exit_line);
}

} // namespace dsd

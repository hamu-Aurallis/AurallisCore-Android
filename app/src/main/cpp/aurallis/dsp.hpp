#pragma once

#include "amp_model.hpp"

#include <array>
#include <cstdint>
#include <functional>
#include <memory>
#include <span>
#include <string>
#include <vector>

namespace dsd {
struct Frame { double l, r; };
struct BytePair { uint8_t l, r; };
struct PcmFrame32 { int32_t l, r; };
enum class Phase { linear, intermediate, minimum };
enum class Window { gaussian, kaiser };
enum class Band { standard, hires, apodizing, halfband };
enum class ReferenceDesign { none, apod, dpss_medium, dpss_long, dpss_xl, hires, analog_asym, analog_nonring, analog_adaptive };
enum class PcmShaper { none, tpdf, shaped_tpdf, shaper5, shaper9, shaper15 };
struct Filter {
    bool long_kernel;
    Phase phase;
    unsigned half=0;
    Window window=Window::gaussian;
    Band band=Band::standard;
    double shape=8;
    unsigned stage=8;
    unsigned fft_taps=0;
    ReferenceDesign reference=ReferenceDesign::none;
    bool nonuniform=false;
    bool precision_grid=false;
};
struct NoiseShaper {
    unsigned order=7;
    double peak=0, dither=2e-7, drive=.45, zero_band=0;
    double clamp_limit=.48;
    bool high_rate=false;
    unsigned beam=0,traceback=0;
    double oob_weight=0.,isi_weight=0.;
    double trellis_state_weight=.10;
    double isi_target=.56;
    bool avx2_hybrid=false;
};
struct DspOptions {
    unsigned input_rate, base_rate, multiplier;
    Filter filter;
    double drive = 0.4; // 0.4 is the unity internal trim; profile drive sets the DSD reference.
    bool adaptive_clock = false;
    const wchar_t* cuda_module = nullptr;
    NoiseShaper noise{};
    double volume_db=-3.;
    bool safe_headroom=true;
    bool parallel_modulation=true;
    bool pcm_output=false;
    unsigned pcm_output_rate=0;
    unsigned pcm_bits=32;
    PcmShaper pcm_shaper=PcmShaper::tpdf;
    const wchar_t* gpu_device=nullptr;
    unsigned trellis_segment_threads=0; // 0 = sequential (default), >=2 = segment-parallel worker threads
    unsigned trellis_segment_ms=250;    // segment length S (ms)
    unsigned trellis_warmup_ms=25;      // warmup length W (ms)
    bool trellis_force_ecores=false;    // optional E-core affinity for testing
    AmpOptions amp{};
};

struct StageTimings {
    double fir_seconds=0.;
    double amp_seconds=0.;
    double pre_dsp_seconds=0.;
    double mod_wait_seconds=0.;
    double trellis_l_seconds=0.;
    double trellis_r_seconds=0.;
};

class Converter {
public:
    explicit Converter(DspOptions options);
    ~Converter();
    Converter(const Converter&) = delete;
    Converter& operator=(const Converter&) = delete;
    std::span<const BytePair> process(std::span<const Frame> input, double ppm = 0);
    std::span<const BytePair> finish(const std::function<void()>& on_block={});
    std::span<const PcmFrame32> process_pcm(std::span<const Frame> input, double ppm = 0);
    std::span<const PcmFrame32> finish_pcm(const std::function<void()>& on_block={});
    void set_volume(double volume_db, bool muted = false);
    void set_amp(const AmpOptions& options);
    void begin_fade_in(double duration_seconds = 0.015);
    void begin_fade_out(double duration_seconds = 0.015);
    bool gpu_active() const;
    bool gpu_fdl_active() const;
    bool gpu_polyphase_active() const;
    std::string gpu_backend() const;
    uint64_t gpu_fdl_blocks() const;
    unsigned fir_taps() const;
    double fir_delay_seconds() const;
    uint64_t overloads() const;
    uint64_t resets() const;
    double peak_linear() const;
    double peak_gain_reduction_db() const;
    void take_live_meters(double& peak_dbtp, double& gr_db);
    double fir_busy_seconds() const;
    double mod_busy_seconds() const;
    StageTimings stage_timings() const;
    bool parallel_modulation() const;
    bool segment_parallel_modulation() const;
    double modulation_buffered_seconds() const;
    int32_t modulation_worker_tid() const;
    unsigned pcm_active_shaper_order() const;
private:
    friend std::vector<double> reference_cascade_impulse(DspOptions);
    struct Impl;
    std::unique_ptr<Impl> impl;
};

uint8_t reverse_bits(uint8_t b);
void pack_dop(std::span<const BytePair> dsd, uint8_t* dst, unsigned sample_bytes,
              bool& marker_high);
std::vector<double> halfband_pairs(unsigned pairs,double beta=20.);
constexpr unsigned reference_grid_pairs(unsigned ratio) {
    if (ratio<=2) return 48;
    if (ratio<=4) return 32;
    if (ratio<=8) return 24;
    return ratio<=16?20:16;
}
constexpr unsigned analog_grid_pairs(unsigned ratio) {
    if (ratio<=2) return 24;
    if (ratio<=4) return 16;
    if (ratio<=8) return 12;
    return ratio<=16?10:8;
}
std::vector<double> interpolation_impulse(Filter filter,unsigned input_rate,unsigned output_rate);
std::vector<double> reference_cascade_impulse(DspOptions);
std::vector<double> adaptive_grid_tone_error(size_t length,double tone,double ppm);
}

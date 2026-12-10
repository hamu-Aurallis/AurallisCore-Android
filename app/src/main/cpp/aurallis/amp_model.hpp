#pragma once

#include <array>
#include <span>
#include <string>
#include <string_view>

namespace dsd {
struct Frame;

enum class TubeMode : unsigned {
    warm = 0, // aura-tube-warm: SET Class-A triode warmth (H2 rich, silky vocals, organic body)
    rich = 1, // aura-tube-rich: Class-A power stage + heavy iron core (3D density & punch)
    pure = 2  // aura-classa-pure: Discrete pure Class-A solid-state stage (JFET square-law, ultra-low IMD, crystalline air)
};

struct AmpOptions {
    static constexpr unsigned minimum_pcm_rate = 176400;
    bool enabled = false;
    TubeMode mode = TubeMode::warm;
    unsigned drive = 45;    // 0..100: Triode Class-A drive & harmonic warmth
    unsigned iron = 40;     // 0..100: Output transformer iron-core body & low-mid density
    unsigned harmonic = 50; // 0..100: Harmonic balance (0=pure liquid H2, 50=balanced, 100=3D H3 presence)
    bool voicing = true;    // Subtle analog output-impedance / transformer voicing (false = 0.00 dB flat linear FR)
};

bool valid_amp_options(const AmpOptions& options) noexcept;
const char* tube_mode_name(TubeMode mode) noexcept;
bool parse_tube_mode(std::string_view text, TubeMode& mode) noexcept;
std::string format_amp_options(const AmpOptions& options);
bool parse_amp_options(std::string_view text, AmpOptions& options) noexcept;

class AmpRamp {
public:
    void set(double value, unsigned frames) noexcept;
    double next() noexcept;
    double current() const noexcept { return value_; }
    bool ramping() const noexcept { return left_ != 0; }
    bool active() const noexcept { return value_ != 0.0 || target_ != 0.0; }

private:
    double value_ = 0.0;
    double target_ = 0.0;
    double step_ = 0.0;
    unsigned left_ = 0;
};

class TubeAmpStage {
public:
    TubeAmpStage(unsigned rate, const AmpOptions& options);
    void set_options(const AmpOptions& options);
    bool active() const noexcept { return wet_mix_.active(); }
    void process(std::span<Frame> frames) noexcept;

private:
    struct Biquad {
        double b0 = 1.0, b1 = 0.0, b2 = 0.0, a1 = 0.0, a2 = 0.0;
        double z1 = 0.0, z2 = 0.0;
        double run(double x) noexcept {
            const double y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }
        void reset() noexcept { z1 = z2 = 0.0; }
    };

    struct Channel {
        double energy_fast = 0.0;
        double energy = 0.0;
        double cathode = 0.0;
        double miller_lp1 = 0.0;
        double miller_lp2 = 0.0;
        double triode_dc = 0.0;
        double core_flux = 0.0;
        double core_mag = 0.0;
        double out_dc = 0.0;
        Biquad voice_lo{};
        Biquad voice_hi{};
    };

    struct ModeProfile {
        double triode_drive_gain;
        double even_gain;
        double odd_gain;
        double beta_even;
        double beta_odd;
        double miller_hz;
        double hf_bleed;
        double core_hz;
        double core_leak_hz;
        double core_drive;
        double core_dc_bias;
        double core_eddy_hz;
        double core_mix;
        double cathode_depth;
        double sag_depth;
        double voice_lo_hz;
        double voice_lo_db;
        double voice_lo_q;
        double voice_hi_hz;
        double voice_hi_db;
    };

    static ModeProfile profile_for(TubeMode mode) noexcept;
    void configure_targets(const AmpOptions& options, unsigned ramp) noexcept;
    void update_voicing_filters(const ModeProfile& p) noexcept;
    double detect_energy(Channel& ch, double x) const noexcept;

    unsigned rate_;
    unsigned ramp_frames_;
    TubeMode mode_ = TubeMode::warm;

    // Smoothed live parameters for clickless transitions
    AmpRamp wet_mix_;
    AmpRamp drive_amt_;
    AmpRamp iron_amt_;
    AmpRamp even_weight_;
    AmpRamp odd_weight_;
    AmpRamp voicing_mix_;
    AmpRamp miller_alpha_;
    AmpRamp hf_bleed_;
    AmpRamp core_step_;
    AmpRamp core_leak_;
    AmpRamp core_drive_;
    AmpRamp core_bias_;
    AmpRamp core_eddy_;
    AmpRamp core_mix_;
    AmpRamp triode_gain_;
    AmpRamp beta_even_;
    AmpRamp beta_odd_;
    AmpRamp cathode_depth_;
    AmpRamp sag_depth_;

    double dc_alpha_;
    double detector_alpha_;
    double cathode_atk_, cathode_rel_;
    double sag_atk_, sag_rel_;
    double sag_ = 0.0;
    std::array<Channel, 2> channels_{};
};

} // namespace dsd

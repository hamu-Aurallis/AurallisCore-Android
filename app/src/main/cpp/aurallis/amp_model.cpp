#include "amp_model.hpp"
#include "dsp.hpp"

#include <algorithm>
#include <charconv>
#include <cmath>
#include <numbers>
#include <sstream>

namespace dsd {
namespace {
constexpr double pi = std::numbers::pi_v<double>;

double finite_or_zero(double sample) noexcept {
    return std::isfinite(sample) ? sample : 0.0;
}

double smooth_factor(double seconds, unsigned rate) noexcept {
    return -std::expm1(-1.0 / (seconds * static_cast<double>(rate)));
}

double lp_alpha(double hz, unsigned rate) noexcept {
    return -std::expm1(-2.0 * pi * hz / static_cast<double>(rate));
}

// Smooth C4 excitation guard: exact identity for |x| <= onset, smooth ceiling beyond.
double soft_limit(double input, double onset, double ceiling) noexcept {
    const double magnitude = std::abs(input);
    if (magnitude <= onset) return input;
    const double width = 2.0 * (ceiling - onset);
    if (magnitude >= onset + width) return std::copysign(ceiling, input);
    const double t = (magnitude - onset) / width;
    const double bend = t * t * t * t * (2.5 + t * (-3.0 + t));
    return std::copysign(onset + width * (t - bend), input);
}

// C-infinity smooth attack/release envelope follower (zero piecewise switching).
double smooth_envelope(double previous, double drive, double attack, double release) noexcept {
    const double d = drive - previous;
    const double w = 0.5 + 0.5 * d / std::sqrt(d * d + 0.0025);
    return previous + d * (release + w * (attack - release));
}

// Cytomic TPT SVF state for unconditional FP64 numerical precision at 768 kHz - 3 MHz.
struct TptBellCoeffs {
    double a1 = 0.0, a2 = 0.0, a3 = 0.0, k = 1.0, gain_m = 0.0;
};

struct TptHighShelfCoeffs {
    double a1 = 0.0, a2 = 0.0, a3 = 0.0, m0 = 1.0, m1 = 0.0, m2 = 0.0;
};

TptBellCoeffs design_tpt_bell(double rate, double fc, double db_gain, double q) noexcept {
    const double a = std::pow(10.0, db_gain / 40.0);
    const double g = std::tan(pi * std::min(fc, 0.45 * rate) / rate);
    const double k = 1.0 / (q * a);
    const double a1 = 1.0 / (1.0 + g * (g + k));
    const double a2 = g * a1;
    const double a3 = g * a2;
    return {a1, a2, a3, k, k * (a * a - 1.0)};
}

TptHighShelfCoeffs design_tpt_high_shelf(double rate, double fc, double db_gain) noexcept {
    const double a = std::pow(10.0, db_gain / 40.0);
    const double g = std::tan(pi * std::min(fc, 0.45 * rate) / rate) * std::sqrt(a);
    constexpr double k = std::numbers::sqrt2_v<double>;
    const double a1 = 1.0 / (1.0 + g * (g + k));
    const double a2 = g * a1;
    const double a3 = g * a2;
    return {a1, a2, a3, a * a, k * a * (1.0 - a), 1.0 - a * a};
}

double run_tpt_bell(const TptBellCoeffs& c, double x, double& ic1, double& ic2) noexcept {
    const double v3 = x - ic2;
    const double v1 = c.a1 * ic1 + c.a2 * v3;
    const double v2 = ic2 + c.a2 * ic1 + c.a3 * v3;
    ic1 = 2.0 * v1 - ic1;
    ic2 = 2.0 * v2 - ic2;
    return x + c.gain_m * v1;
}

double run_tpt_high_shelf(const TptHighShelfCoeffs& c, double x, double& ic1, double& ic2) noexcept {
    const double v3 = x - ic2;
    const double v1 = c.a1 * ic1 + c.a2 * v3;
    const double v2 = ic2 + c.a2 * ic1 + c.a3 * v3;
    ic1 = 2.0 * v1 - ic1;
    ic2 = 2.0 * v2 - ic2;
    return c.m0 * x + c.m1 * v1 + c.m2 * v2;
}

bool parse_uint_range(std::string_view token, unsigned lo, unsigned hi, unsigned& out) noexcept {
    if (token.empty()) return false;
    unsigned v = 0;
    const auto* begin = token.data();
    const auto* end = begin + token.size();
    const auto res = std::from_chars(begin, end, v);
    if (res.ec != std::errc{} || res.ptr != end || v < lo || v > hi) return false;
    out = v;
    return true;
}

} // namespace

bool valid_amp_options(const AmpOptions& options) noexcept {
    const auto m = static_cast<unsigned>(options.mode);
    return m <= static_cast<unsigned>(TubeMode::pure) &&
           options.drive <= 100u &&
           options.iron <= 100u &&
           options.harmonic <= 100u;
}

const char* tube_mode_name(TubeMode mode) noexcept {
    switch (mode) {
    case TubeMode::warm: return "aura-tube-warm";
    case TubeMode::rich: return "aura-tube-rich";
    case TubeMode::pure: return "aura-classa-pure";
    }
    return "aura-tube-warm";
}

bool parse_tube_mode(std::string_view text, TubeMode& mode) noexcept {
    if (text == "aura-tube-warm" || text == "warm") { mode = TubeMode::warm; return true; }
    if (text == "aura-tube-rich" || text == "rich") { mode = TubeMode::rich; return true; }
    if (text == "aura-classa-pure" || text == "aura-tube-pure" || text == "pure") { mode = TubeMode::pure; return true; }
    return false;
}

std::string format_amp_options(const AmpOptions& options) {
    std::ostringstream os;
    os << (options.enabled ? 1 : 0) << ' '
       << tube_mode_name(options.mode) << ' '
       << options.drive << ' '
       << options.iron << ' '
       << options.harmonic << ' '
       << (options.voicing ? 1 : 0);
    return os.str();
}

bool parse_amp_options(std::string_view text, AmpOptions& options) noexcept {
    // Format: "<0|1> <aura-tube-warm|aura-tube-rich|aura-tube-pure> <drive 0..100> <iron 0..100> <harmonic 0..100> <voicing 0|1>"
    std::array<std::string_view, 6> tokens{};
    size_t count = 0;
    size_t pos = 0;
    while (pos < text.size()) {
        while (pos < text.size() && (text[pos] == ' ' || text[pos] == '\t' || text[pos] == '\r' || text[pos] == '\n'))
            ++pos;
        if (pos >= text.size()) break;
        const size_t start = pos;
        while (pos < text.size() && text[pos] != ' ' && text[pos] != '\t' && text[pos] != '\r' && text[pos] != '\n')
            ++pos;
        if (count >= tokens.size()) return false;
        tokens[count++] = text.substr(start, pos - start);
    }
    if (count != 6) return false;
    unsigned en = 0, drv = 0, irn = 0, harm = 0, voi = 0;
    TubeMode m = TubeMode::warm;
    if (!parse_uint_range(tokens[0], 0, 1, en)) return false;
    if (!parse_tube_mode(tokens[1], m)) return false;
    if (!parse_uint_range(tokens[2], 0, 100, drv)) return false;
    if (!parse_uint_range(tokens[3], 0, 100, irn)) return false;
    if (!parse_uint_range(tokens[4], 0, 100, harm)) return false;
    if (!parse_uint_range(tokens[5], 0, 1, voi)) return false;
    options.enabled = (en != 0);
    options.mode = m;
    options.drive = drv;
    options.iron = irn;
    options.harmonic = harm;
    options.voicing = (voi != 0);
    return true;
}

void AmpRamp::set(double value, unsigned frames) noexcept {
    if (value == target_ && frames != 0) return;
    target_ = value;
    left_ = frames;
    if (!frames) value_ = value;
    else step_ = (value - value_) / static_cast<double>(frames);
}

double AmpRamp::next() noexcept {
    if (left_) {
        value_ += step_;
        if (!--left_) value_ = target_;
    }
    return value_;
}

TubeAmpStage::ModeProfile TubeAmpStage::profile_for(TubeMode mode) noexcept {
    switch (mode) {
    case TubeMode::warm:
        // aura-tube-warm: 300B SET-inspired — lush H2 warmth, silky vocals, warm SET iron core
        return {
            /*triode_drive_gain*/ 1.60,
            /*even_gain*/         0.044,
            /*odd_gain*/          0.028,
            /*beta_even*/         0.48,
            /*beta_odd*/          0.65,
            /*miller_hz*/         3200.0,
            /*hf_bleed*/          0.025,
            /*core_hz*/           115.0,
            /*core_leak_hz*/      22.0,
            /*core_drive*/        0.72,
            /*core_dc_bias*/      0.34,
            /*core_eddy_hz*/      2200.0,
            /*core_mix*/          0.16,
            /*cathode_depth*/     0.18,
            /*sag_depth*/         0.16,
            /*voice_lo_hz*/       118.0,
            /*voice_lo_db*/       +0.52,
            /*voice_lo_q*/        0.62,
            /*voice_hi_hz*/       10500.0,
            /*voice_hi_db*/       -0.22
        };
    case TubeMode::rich:
        // aura-tube-rich: Class-A power stage + heavy iron core — 3D punch, dense body, rich H2+H3
        return {
            /*triode_drive_gain*/ 1.75,
            /*even_gain*/         0.038,
            /*odd_gain*/          0.044,
            /*beta_even*/         0.45,
            /*beta_odd*/          0.78,
            /*miller_hz*/         3600.0,
            /*hf_bleed*/          0.030,
            /*core_hz*/           130.0,
            /*core_leak_hz*/      24.0,
            /*core_drive*/        0.90,
            /*core_dc_bias*/      0.22,
            /*core_eddy_hz*/      2600.0,
            /*core_mix*/          0.20,
            /*cathode_depth*/     0.22,
            /*sag_depth*/         0.20,
            /*voice_lo_hz*/       92.0,
            /*voice_lo_db*/       +0.62,
            /*voice_lo_q*/        0.65,
            /*voice_hi_hz*/       11500.0,
            /*voice_hi_db*/       -0.14
        };
    case TubeMode::pure:
        // aura-classa-pure: Discrete pure Class-A semiconductor stage (JFET square-law warmth, ultra-low IMD, airy clarity)
        return {
            /*triode_drive_gain*/ 1.35,
            /*even_gain*/         0.028,
            /*odd_gain*/          0.016,
            /*beta_even*/         0.40,
            /*beta_odd*/          0.50,
            /*miller_hz*/         4200.0,
            /*hf_bleed*/          0.030,
            /*core_hz*/           98.0,
            /*core_leak_hz*/      20.0,
            /*core_drive*/        0.55,
            /*core_dc_bias*/      0.24,
            /*core_eddy_hz*/      3000.0,
            /*core_mix*/          0.10,
            /*cathode_depth*/     0.12,
            /*sag_depth*/         0.10,
            /*voice_lo_hz*/       110.0,
            /*voice_lo_db*/       +0.26,
            /*voice_lo_q*/        0.65,
            /*voice_hi_hz*/       13500.0,
            /*voice_hi_db*/       +0.14
        };
    }
    return profile_for(TubeMode::warm);
}

TubeAmpStage::TubeAmpStage(unsigned rate, const AmpOptions& options)
    : rate_(std::max(1u, rate)),
      ramp_frames_(std::max(1u, rate_ / 50u)),
      dc_alpha_(lp_alpha(2.0, rate_)),
      detector_alpha_(lp_alpha(600.0, rate_)),
      cathode_atk_(smooth_factor(0.018, rate_)),
      cathode_rel_(smooth_factor(0.120, rate_)),
      sag_atk_(smooth_factor(0.012, rate_)),
      sag_rel_(smooth_factor(0.180, rate_)) {
    configure_targets(options, 0);
}

void TubeAmpStage::set_options(const AmpOptions& options) {
    configure_targets(options, ramp_frames_);
}

void TubeAmpStage::update_voicing_filters(const ModeProfile& p) noexcept {
    // Store TPT SVF coefficients in Biquad struct fields (b0=a1, b1=a2, b2=a3, a1=k/m0, a2=gain_m/m1, unused)
    // We recompute compact TPT structs in process() or cache directly cleanly via mode_.
    (void)p;
}

void TubeAmpStage::configure_targets(const AmpOptions& options, unsigned ramp) noexcept {
    mode_ = options.mode;
    const auto p = profile_for(options.mode);
    const bool any_effect = options.enabled && (options.drive > 0 || options.iron > 0 || options.voicing);
    const double d = static_cast<double>(options.drive) * 0.01;
    const double ir = static_cast<double>(options.iron) * 0.01;
    // Harmonic knob: 0 = pure even H2 (1.35x even, 0.15x odd), 50 = balanced (1.0x, 1.0x), 100 = 3D H3 punch (0.75x even, 1.75x odd)
    const double h_pos = static_cast<double>(options.harmonic) * 0.01;
    const double e_bal = 1.35 - 0.60 * h_pos;
    const double o_bal = 0.15 + 1.60 * h_pos;

    wet_mix_.set(any_effect ? 1.0 : 0.0, ramp);
    drive_amt_.set(d, ramp);
    iron_amt_.set(ir, ramp);
    even_weight_.set(p.even_gain * e_bal, ramp);
    odd_weight_.set(p.odd_gain * o_bal, ramp);
    voicing_mix_.set(options.voicing ? 1.0 : 0.0, ramp);
    miller_alpha_.set(lp_alpha(p.miller_hz, rate_), ramp);
    hf_bleed_.set(p.hf_bleed, ramp);
    core_step_.set(2.0 * pi * p.core_hz / static_cast<double>(rate_), ramp);
    core_leak_.set(lp_alpha(p.core_leak_hz, rate_), ramp);
    core_drive_.set(p.core_drive, ramp);
    core_bias_.set(p.core_dc_bias, ramp);
    core_eddy_.set(lp_alpha(p.core_eddy_hz, rate_), ramp);
    core_mix_.set(p.core_mix, ramp);
    triode_gain_.set(p.triode_drive_gain, ramp);
    beta_even_.set(p.beta_even, ramp);
    beta_odd_.set(p.beta_odd, ramp);
    cathode_depth_.set(p.cathode_depth, ramp);
    sag_depth_.set(p.sag_depth, ramp);
}

double TubeAmpStage::detect_energy(Channel& ch, double x) const noexcept {
    ch.energy_fast += detector_alpha_ * (x * x - ch.energy_fast);
    ch.energy += detector_alpha_ * (ch.energy_fast - ch.energy);
    return ch.energy;
}

void TubeAmpStage::process(std::span<Frame> frames) noexcept {
    if (!active() || frames.empty()) return;

    const auto p = profile_for(mode_);
    const auto bell_c = design_tpt_bell(static_cast<double>(rate_), p.voice_lo_hz, p.voice_lo_db, p.voice_lo_q);
    const auto shelf_c = design_tpt_high_shelf(static_cast<double>(rate_), p.voice_hi_hz, p.voice_hi_db);

    const bool any_ramp = wet_mix_.ramping() || drive_amt_.ramping() || iron_amt_.ramping() ||
                          even_weight_.ramping() || odd_weight_.ramping() || voicing_mix_.ramping() ||
                          miller_alpha_.ramping() || hf_bleed_.ramping() || core_step_.ramping() ||
                          core_leak_.ramping() || core_drive_.ramping() || core_bias_.ramping() ||
                          core_eddy_.ramping() || core_mix_.ramping() || triode_gain_.ramping() ||
                          beta_even_.ramping() || beta_odd_.ramping() || cathode_depth_.ramping() ||
                          sag_depth_.ramping();

    // Steady-state cached parameters (used directly in fast path when not ramping)
    double wet_m = wet_mix_.current();
    double d_amt = drive_amt_.current();
    double i_amt = iron_amt_.current();
    double e_wt = even_weight_.current();
    double o_wt = odd_weight_.current();
    double v_mix = voicing_mix_.current();
    double m_alpha = miller_alpha_.current();
    double bleed = hf_bleed_.current();
    double c_step = core_step_.current();
    double c_leak = core_leak_.current();
    double c_drv = core_drive_.current();
    double c_bias = core_bias_.current();
    double c_eddy = core_eddy_.current();
    double c_mix = core_mix_.current();
    double t_gain = triode_gain_.current();
    double b_even = beta_even_.current();
    double b_odd = beta_odd_.current();
    double cath_d = cathode_depth_.current();
    double sag_d = sag_depth_.current();

    double sb0 = c_drv * c_bias;
    double inv_r0 = 1.0 / std::sqrt(1.0 + sb0 * sb0);
    double b0 = c_bias * inv_r0;
    double inv_slope0 = (1.0 + sb0 * sb0) / inv_r0;
    double inv_c_step = 1.0 / c_step;
    double d_scale = t_gain * (0.70 + 0.65 * d_amt);
    double e_gain = d_amt * e_wt;
    double o_gain = d_amt * o_wt;
    double odd_makeup = 1.0 + 0.08 * o_gain * b_odd;
    double i_gain = i_amt * c_mix;
    const bool use_voicing = any_ramp || v_mix > 0.0;

    for (auto& frame : frames) {
        if (any_ramp) {
            wet_m = wet_mix_.next();
            d_amt = drive_amt_.next();
            i_amt = iron_amt_.next();
            e_wt = even_weight_.next();
            o_wt = odd_weight_.next();
            v_mix = voicing_mix_.next();
            m_alpha = miller_alpha_.next();
            bleed = hf_bleed_.next();
            c_step = core_step_.next();
            c_leak = core_leak_.next();
            c_drv = core_drive_.next();
            c_bias = core_bias_.next();
            c_eddy = core_eddy_.next();
            c_mix = core_mix_.next();
            t_gain = triode_gain_.next();
            b_even = beta_even_.next();
            b_odd = beta_odd_.next();
            cath_d = cathode_depth_.next();
            sag_d = sag_depth_.next();

            sb0 = c_drv * c_bias;
            inv_r0 = 1.0 / std::sqrt(1.0 + sb0 * sb0);
            b0 = c_bias * inv_r0;
            inv_slope0 = (1.0 + sb0 * sb0) / inv_r0;
            inv_c_step = 1.0 / c_step;
            d_scale = t_gain * (0.70 + 0.65 * d_amt);
            e_gain = d_amt * e_wt;
            o_gain = d_amt * o_wt;
            odd_makeup = 1.0 + 0.08 * o_gain * b_odd;
            i_gain = i_amt * c_mix;
        }

        const double dry_l = finite_or_zero(frame.l);
        const double dry_r = finite_or_zero(frame.r);

        const double lim_l = soft_limit(dry_l, 1.4, 2.2);
        const double lim_r = soft_limit(dry_r, 1.4, 2.2);

        const double e_l = detect_energy(channels_[0], lim_l);
        const double e_r = detect_energy(channels_[1], lim_r);
        sag_ = smooth_envelope(sag_, soft_limit(0.5 * (e_l + e_r), 0.9, 1.4), sag_atk_, sag_rel_);

        const double sag_gain = odd_makeup * (1.0 - 0.022 * d_amt * sag_d * (sag_ - 0.10));

        const auto process_ch = [&](Channel& ch, double dry, double lim) noexcept -> double {
            ch.cathode = smooth_envelope(ch.cathode, soft_limit(ch.energy, 1.2, 1.8), cathode_atk_, cathode_rel_);

            // Stage A: Optional subtle analog voicing (exact 0.00 dB flat when v_mix == 0)
            double voiced = dry;
            if (use_voicing) {
                const double lo_y = run_tpt_bell(bell_c, dry, ch.voice_lo.z1, ch.voice_lo.z2);
                const double hi_y = run_tpt_high_shelf(shelf_c, lo_y, ch.voice_hi.z1, ch.voice_hi.z2);
                voiced = dry + v_mix * (hi_y - dry);
            }

            // Stage B: Series Class-A Triode with 2-pole Miller HF-protection (slashes SMPTE & CCIF IMD)
            ch.miller_lp1 += m_alpha * (lim - ch.miller_lp1);
            ch.miller_lp2 += m_alpha * (ch.miller_lp1 - ch.miller_lp2);
            const double x_nl = ch.miller_lp2 + bleed * (lim - ch.miller_lp2);

            // Dynamic bias breathing (gentle harmonic bloom on musical swells)
            const double dyn_mod = 1.0 + cath_d * ch.cathode + sag_d * sag_;
            const double u = d_scale * dyn_mod * x_nl;
            const double u2 = u * u;

            // Smooth C-infinity even asymmetry (H2 rich, low H4, peak self-limiting)
            const double even_raw = u2 / std::sqrt(1.0 + b_even * u2);
            ch.triode_dc += dc_alpha_ * (even_raw - ch.triode_dc);
            const double even_term = e_gain * (even_raw - ch.triode_dc);

            // Smooth C-infinity odd soft-saturation (negative cubic = organic peak rounding)
            const double odd_raw = (u / std::sqrt(1.0 + b_odd * u2)) - u;
            const double odd_term = o_gain * odd_raw;

            const double after_triode = voiced * sag_gain + even_term + odd_term;

            // Stage C: Permalloy / Oriented-Core Output Transformer (30-400 Hz magnetic saturation + SET bias)
            const double flux_in = soft_limit(after_triode, 1.4, 2.2);
            ch.core_flux = ch.core_flux + c_step * flux_in - c_leak * ch.core_flux;

            const double h_tot = ch.core_flux + c_bias;
            const double sh = c_drv * h_tot;
            const double m_an = (h_tot / std::sqrt(1.0 + sh * sh) - b0) * inv_slope0;
            const double nl_target = m_an - ch.core_flux;
            const double old_nl = ch.core_mag;
            ch.core_mag += c_eddy * (nl_target - old_nl);
            // Negative sign aligns core inductance compression in phase with triode soft saturation
            const double core_resid = -(ch.core_mag - old_nl) * inv_c_step;

            // Smooth DC guard on total wet residual
            const double wet_delta = (after_triode - dry) + i_gain * core_resid;
            ch.out_dc += dc_alpha_ * (wet_delta - ch.out_dc);
            return dry + wet_m * (wet_delta - ch.out_dc);
        };

        frame.l = process_ch(channels_[0], dry_l, lim_l);
        frame.r = process_ch(channels_[1], dry_r, lim_r);
    }

    if (!active()) {
        channels_ = {};
        sag_ = 0.0;
    }
}

} // namespace dsd

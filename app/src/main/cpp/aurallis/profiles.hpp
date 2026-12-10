#pragma once
#include "dsp.hpp"
#include <stdexcept>
#include <string_view>

namespace dsd {
struct FilterPreset {
    std::string_view name;
    Filter settings;
};

inline constexpr Filter fir(unsigned half, Phase phase=Phase::linear, Window window=Window::kaiser,
                            Band band=Band::standard, double shape=19, unsigned stage=16) {
    return {false,phase,half,window,band,shape,stage,0};
}
inline constexpr Filter fft_fir(unsigned taps,double beta,Band band=Band::standard) {
    return {false,Phase::linear,0,Window::kaiser,band,beta,16,taps};
}
inline constexpr Filter reference_fir(ReferenceDesign design,Phase phase=Phase::linear) {
    Filter f{false,phase};
    f.stage=64;
    f.reference=design;
    return f;
}
inline constexpr Filter nonuniform_long() {
    auto f=fft_fir(4194305,27);
    f.nonuniform=true;
    f.stage=64;
    return f;
}

inline constexpr FilterPreset filter_presets[]={
    // Newly developed Aurallis Core signature filters (aura-*)
    {"aura-apod-minimax-Linear",reference_fir(ReferenceDesign::apod)},
    {"aura-apod-minimax-Inter",reference_fir(ReferenceDesign::apod,Phase::intermediate)},
    {"aura-apod-minimax-Min",reference_fir(ReferenceDesign::apod,Phase::minimum)},
    {"aura-dpss-gauss-medium",reference_fir(ReferenceDesign::dpss_medium)},
    {"aura-dpss-gauss-long",reference_fir(ReferenceDesign::dpss_long)},
    {"aura-dpss-gauss-xl",reference_fir(ReferenceDesign::dpss_xl)},
    {"aura-hires-clean-Inter",reference_fir(ReferenceDesign::hires,Phase::intermediate)},
    {"aura-hires-clean-Min",reference_fir(ReferenceDesign::hires,Phase::minimum)},
    {"aura-analog-asym-transient",reference_fir(ReferenceDesign::analog_asym,Phase::intermediate)},
    {"aura-analog-nonring-gauss",reference_fir(ReferenceDesign::analog_nonring,Phase::linear)},
    {"aura-analog-adaptive-transient",reference_fir(ReferenceDesign::analog_adaptive,Phase::linear)},
    {"aura-sinc-4m-nupols",nonuniform_long()},
    // Ultra-long single-stage FFT FIR filters (with tap length)
    {"sinc-64k",fft_fir(65537,11)},
    {"sinc-256k",fft_fir(262145,13)},
    {"sinc-256k-deep",fft_fir(262145,21)},
    {"sinc-1m",fft_fir(1048577,15)},
    {"sinc-2m",fft_fir(2097121,15)},
    {"sinc-4m",fft_fir(4194305,21)},
    // Cascaded polyphase sinc filters
    {"casc-sinc-Linear",fir(256,Phase::linear,Window::kaiser,Band::standard,16)},
    {"casc-sinc-Min",fir(256,Phase::minimum,Window::kaiser,Band::standard,16)},
    {"casc-sinc-short-Linear",{false,Phase::linear}},
    {"casc-sinc-short-Inter",{false,Phase::intermediate}},
    {"casc-sinc-short-Min",{false,Phase::minimum}},
    {"casc-sinc-long-Linear",{true,Phase::linear}},
    {"casc-sinc-long-Inter",{true,Phase::intermediate}},
    {"casc-sinc-long-Min",{true,Phase::minimum}},
    {"casc-sinc-hb",fir(384,Phase::linear,Window::kaiser,Band::halfband,17)},
    {"casc-sinc-hb-xs-2s",fir(32,Phase::linear,Window::kaiser,Band::halfband,6)},
    {"casc-sinc-hb-s-2s",fir(64,Phase::linear,Window::kaiser,Band::halfband,9)},
    {"casc-sinc-hb-m-2s",fir(128,Phase::linear,Window::kaiser,Band::halfband,12)},
    {"casc-sinc-hb-l-2s",fir(640,Phase::linear,Window::kaiser,Band::halfband,19)},
    {"casc-sinc-sharp-light",fir(320,Phase::linear,Window::kaiser,Band::standard,13)},
    {"casc-sinc-sharp",fir(640)},
    {"casc-sinc-sharp-short",fir(192,Phase::linear,Window::kaiser,Band::standard,15)},
    {"casc-sinc-sharp-medium",fir(448)},
    {"casc-sinc-sharp-long",fir(1024,Phase::linear,Window::kaiser,Band::standard,21)},
    {"casc-sinc-sharp-xl-apod",fft_fir(262145,22,Band::apodizing)},
    {"casc-sinc-sharp-xl",fft_fir(262145,22)},
    {"casc-sinc-sharp-hires-Linear",fir(448,Phase::linear,Window::kaiser,Band::hires,21)},
    {"casc-sinc-sharp-hires-Inter",fir(448,Phase::intermediate,Window::kaiser,Band::hires,21)},
    {"casc-sinc-sharp-hires-Min",fir(448,Phase::minimum,Window::kaiser,Band::hires,21)},
    {"casc-sinc-steep-Linear",fir(1280,Phase::linear,Window::kaiser,Band::standard,23)},
    {"casc-sinc-steep-Min",fir(1280,Phase::minimum,Window::kaiser,Band::standard,23)},
    {"casc-sinc-steep-short-Linear",fir(288,Phase::linear,Window::kaiser,Band::standard,20)},
    {"casc-sinc-steep-short-Min",fir(288,Phase::minimum,Window::kaiser,Band::standard,20)},
    {"casc-sinc-Linear-2s",fir(320,Phase::linear,Window::kaiser,Band::standard,17)},
    {"casc-sinc-Min-2s",fir(320,Phase::minimum,Window::kaiser,Band::standard,17)},
    {"casc-sinc-short-Linear-2s",fir(144,Phase::linear,Window::kaiser,Band::standard,14)},
    {"casc-sinc-short-Min-2s",fir(144,Phase::minimum,Window::kaiser,Band::standard,14)},
    {"casc-sinc-long-Linear-2s",fir(768,Phase::linear,Window::kaiser,Band::standard,19)},
    {"casc-sinc-long-Inter-2s",fir(768,Phase::intermediate,Window::kaiser,Band::standard,19)},
    {"casc-sinc-long-Min-2s",fir(768,Phase::minimum,Window::kaiser,Band::standard,19)},
    {"casc-sinc-hb-2s",fir(256,Phase::linear,Window::kaiser,Band::halfband,18)},
    {"casc-sinc-steep-Linear-2s",fir(1152,Phase::linear,Window::kaiser,Band::standard,25)},
    {"casc-sinc-steep-Min-2s",fir(1152,Phase::minimum,Window::kaiser,Band::standard,25)},
    {"casc-sinc-steep-short-Linear-2s",fir(320,Phase::linear,Window::kaiser,Band::standard,22)},
    {"casc-sinc-steep-short-Min-2s",fir(320,Phase::minimum,Window::kaiser,Band::standard,22)},
    {"casc-sinc-gauss-short",fir(160,Phase::linear,Window::gaussian,Band::standard,6.2)},
    {"casc-sinc-gauss-medium",fir(320,Phase::linear,Window::gaussian,Band::standard,8)},
    {"casc-sinc-gauss-long",fir(640,Phase::linear,Window::gaussian,Band::standard,8.5)},
    {"casc-sinc-gauss-xl-apod",fir(2304,Phase::linear,Window::gaussian,Band::apodizing,9)},
    {"casc-sinc-gauss-xl",fir(2304,Phase::linear,Window::gaussian,Band::standard,9)},
    {"casc-sinc-gauss-hires-Linear",fir(320,Phase::linear,Window::gaussian,Band::hires,8.5)},
    {"casc-sinc-gauss-hires-Inter",fir(320,Phase::intermediate,Window::gaussian,Band::hires,8.5)},
    {"casc-sinc-gauss-hires-Min",fir(320,Phase::minimum,Window::gaussian,Band::hires,8.5)},
    {"casc-sinc-gauss-halfband",fir(320,Phase::linear,Window::gaussian,Band::halfband,8.5)},
    {"casc-sinc-gauss-halfband-short",fir(96,Phase::linear,Window::gaussian,Band::halfband,8)}
};

inline Filter filter_from(std::string_view name) {
    for (const auto& preset:filter_presets) if (preset.name==name) return preset.settings;
    throw std::invalid_argument("Unknown filter. See --profiles.");
}

struct ModulatorPreset {
    std::string_view name;
    std::string_view label;
    NoiseShaper settings;
    std::array<unsigned,2> playback_limit{512,512}; // AVX2, AVX-512
};
inline constexpr ModulatorPreset modulator_presets[]={
    {"aurallis7-256-optimized","Aurallis7-256-optimized",{7,1.52,.035,.47,22000,.68,false,8,64,.65,3.0,.10,.60},{256,256}},
    {"aurallis7-256-avx2","Aurallis7-256-AVX2",{7,1.52,.035,.47,22000,.64,false,8,64,.65,3.0,.10,.60,true},{256,256}},
    {"aurallis7-256-fast","Aurallis7-256-fast",{7,1.52,.014,.50,18000,.60,false,4,48,.20,0.},{256,256}},
    {"aurallis7-256-super","Aurallis7-256-super",{7,1.52,.014,.50,22000,.68,false,8,64,.32,0.},{256,256}},
    {"aurallis7-512-avx2","Aurallis7-512-AVX2",{7,1.50,.04,.50,70000,.68,true,8,48,.32,0.,.10,.56,true},{512,512}},
    {"aurallis7-512-fast","Aurallis7-512-fast",{7,1.50,.04,.50,70000,.60,true,4,48,.20,0.},{0,512}},
    {"aurallis7-512-super","Aurallis7-512-super",{7,1.50,.04,.50,70000,.72,true,8,64,.32,0.},{0,0}},
    {"aurallis7-512-isi","Aurallis7-512-isi",{7,1.50,.04,.50,70000,.72,true,8,64,.45,5.},{0,0}},
    {"sdm7-classic","SDM7 Classic (Low Load)",{}},
    {"sdm7-std","SDM7 Standard",{7,1.37,.12,.50,0,.54}},
    {"sdm7-wide16","SDM7 Wide-16k",{7,1.40,.12,.50,16000,.54}},
    {"sdm7-wide20","SDM7 Wide-20k",{7,1.43,.13,.50,20000,.54}},
    {"sdm7-ultra-light","SDM7 Ultra-Light",{7,1.34,0,.50,0,.54}},
    {"sdm7-light","SDM7 Light",{7,1.38,.11,.50,12000,.54}},
    {"sdm7-balanced","SDM7 Balanced",{7,1.41,.16,.50,18000,.54}},
    {"sdm7-precision","SDM7 High Precision",{7,1.46,.15,.45,22000,.52}},
    {"sdm7-ultra-light-512","SDM7 Ultra-Light 512x",{7,1.35,0,.50,34000,.54,true}},
    {"sdm7-light-512","SDM7 Light 512x",{7,1.38,.11,.50,42000,.54,true}},
    {"sdm7-balanced-512","SDM7 Balanced 512x",{7,1.42,.14,.50,56000,.54,true}},
    {"sdm7-precision-512","SDM7 High Precision 512x",{7,1.46,.15,.45,70000,.52,true}},
    {"sdm5-std","SDM5 Standard",{5,1.39,.12,.50,0,.54}},
    {"sdm5-wide16","SDM5 Wide-16k",{5,1.42,.12,.50,16000,.54}},
    {"sdm5-wide20","SDM5 Wide-20k",{5,1.45,.13,.50,20000,.54}},
    {"sdm5-ultra-light","SDM5 Ultra-Light",{5,1.35,0,.50,0,.54}},
    {"sdm5-light","SDM5 Light",{5,1.39,.11,.50,12000,.54}},
    {"sdm5-balanced","SDM5 Balanced",{5,1.43,.14,.50,18000,.54}},
    {"sdm5-precision","SDM5 High Precision",{5,1.48,.15,.45,22000,.52}},
    {"sdm5-ultra-light-512","SDM5 Ultra-Light 512x",{5,1.36,0,.50,34000,.54,true}},
    {"sdm5-light-512","SDM5 Light 512x",{5,1.40,.11,.50,42000,.54,true}},
    {"sdm5-balanced-512","SDM5 Balanced 512x",{5,1.44,.14,.50,56000,.54,true}},
    {"sdm5-precision-512","SDM5 High Precision 512x",{5,1.48,.15,.45,70000,.52,true}}
};
inline const ModulatorPreset& modulator_preset(std::string_view name) {
    for (const auto& preset:modulator_presets) if (preset.name==name) return preset;
    throw std::invalid_argument("Unknown modulator. See --profiles.");
}
inline NoiseShaper modulator_from(std::string_view name) { return modulator_preset(name).settings; }

struct PcmShaperPreset {
    std::string_view name;
    std::string_view label;
    PcmShaper shaper;
    unsigned min_rate;
};
inline constexpr PcmShaperPreset pcm_shaper_presets[]={
    {"shaper-15","15th-Order Ultra Shaper (352.8k+)",PcmShaper::shaper15,352800},
    {"shaper-9","9th-Order High Shaper (176.4k+)",PcmShaper::shaper9,176400},
    {"shaper-5","5th-Order Audio-Band Shaper",PcmShaper::shaper5,44100},
    {"shaped-tpdf","Shaped TPDF (High-Pass)",PcmShaper::shaped_tpdf,44100},
    {"tpdf","TPDF Dither (Flat)",PcmShaper::tpdf,44100},
    {"none","None (Rounding)",PcmShaper::none,44100}
};
inline const PcmShaperPreset& pcm_shaper_preset(std::string_view name) {
    for (const auto& preset:pcm_shaper_presets) if (preset.name==name) return preset;
    throw std::invalid_argument("Unknown PCM shaper. See --profiles.");
}
inline PcmShaper pcm_shaper_from(std::string_view name) { return pcm_shaper_preset(name).shaper; }
}

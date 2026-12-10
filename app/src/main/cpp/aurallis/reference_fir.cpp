#include "reference_fir.hpp"
#include <stdexcept>

namespace dsd {
namespace {
struct ReferenceEntry {
    ReferenceDesign design;
    Phase phase;
    unsigned rate;
    std::span<const double> taps;
    unsigned anchor;
};
#include "reference_coefficients.inc"
}

ReferenceKernel reference_kernel(ReferenceDesign design,Phase phase,unsigned input_rate) {
    const unsigned family=input_rate%44100==0?44100:48000;
    if (design==ReferenceDesign::analog_adaptive)
        return reference_kernel(ReferenceDesign::dpss_long,Phase::linear,input_rate);
    // Apodizing & analog_asym are defined at 44.1/48 kHz; other rates use the same normalized
    // responses. Hi-res uses rate-specific designs at the standard hi-res rates.
    const auto rate=(design==ReferenceDesign::apod || design==ReferenceDesign::analog_asym)?family:input_rate;
    for (const auto& entry:entries) {
        if (entry.design==design && entry.phase==phase && (!entry.rate || entry.rate==rate))
            return {entry.taps,entry.anchor};
    }
    if (design==ReferenceDesign::hires) return reference_kernel(ReferenceDesign::apod,phase,input_rate);
    throw std::invalid_argument("Unknown reference filter design");
}
}

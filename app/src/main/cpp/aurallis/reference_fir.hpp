#pragma once
#include "dsp.hpp"
namespace dsd {
struct ReferenceKernel {
    std::span<const double> taps;
    unsigned anchor;
};
ReferenceKernel reference_kernel(ReferenceDesign design,Phase phase,unsigned input_rate);
}

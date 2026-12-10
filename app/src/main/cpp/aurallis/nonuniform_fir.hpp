#pragma once
#include "dsp.hpp"
#include <filesystem>
#include <string>

namespace dsd {
// Nonuniform partitioned overlap-add. A tier's output is written ahead of the
// head block as its input arrives, using the known delay to that tier's taps.
class NonuniformFir {
public:
    NonuniformFir(std::span<const double> kernel,unsigned stride,unsigned anchor,unsigned head);
    NonuniformFir(unsigned taps,unsigned stride,double beta,Band band,unsigned head,
                  const std::filesystem::path& fdl_module={},const wchar_t* gpu_selector=nullptr);
    ~NonuniformFir();
    const std::vector<Frame>& run(std::span<const Frame> input);
    bool cached_coefficients() const;
    bool gpu_active() const;
    std::string gpu_backend() const;
    uint64_t gpu_blocks() const;
    void use_cpu();
private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
}

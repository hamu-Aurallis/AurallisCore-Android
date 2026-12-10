#pragma once

#include "dsp.hpp"
#include <complex>
#include <filesystem>
#include <string>
#include <vector>

namespace dsd {
struct FirJob { uint32_t input, phase; };

struct GpuDeviceInfo {
    std::string id;          // e.g. "cuda:0", "opencl:0"
    std::string backend;     // "CUDA" or "OpenCL"
    std::string name;        // e.g. "AMD Radeon RX 6800 XT", "Intel(R) Arc(TM) B580 Graphics"
    std::string vendor;
    bool discrete = true;
    unsigned compute_units = 0;
    uint64_t memory_mb = 0;
    std::string label() const;
};

std::vector<GpuDeviceInfo> list_gpu_devices();

class CudaFir {
public:
    CudaFir(const wchar_t* module, std::span<const double> coefficients, unsigned taps,
            const wchar_t* selector = nullptr);
    ~CudaFir();
    CudaFir(const CudaFir&) = delete;
    CudaFir& operator=(const CudaFir&) = delete;
    bool active() const;
    std::string backend_name() const;
    bool run(std::span<const Frame>, std::span<const FirJob>, std::span<Frame>);
private:
    struct Impl;
    std::unique_ptr<Impl> p_;
};

class CudaFdl {
public:
    using Complex = std::complex<double>;
    CudaFdl(const std::filesystem::path&, std::span<const Complex> weights, unsigned bins, unsigned period,
            const wchar_t* selector = nullptr);
    ~CudaFdl();
    CudaFdl(const CudaFdl&) = delete;
    CudaFdl& operator=(const CudaFdl&) = delete;
    bool active() const;
    std::string backend_name() const;
    bool run(std::span<const Complex> newest, unsigned slot, unsigned active, std::span<Complex> output);
private:
    struct Impl;
    std::unique_ptr<Impl> p_;
};
}

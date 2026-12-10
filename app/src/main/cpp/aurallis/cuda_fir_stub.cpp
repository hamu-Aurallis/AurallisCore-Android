#include "cuda_fir.hpp"

namespace dsd {

std::string GpuDeviceInfo::label() const { return name; }
std::vector<GpuDeviceInfo> list_gpu_devices() { return {}; }

struct CudaFir::Impl {};
CudaFir::CudaFir(const wchar_t*, std::span<const double>, unsigned, const wchar_t*) {}
CudaFir::~CudaFir() = default;
bool CudaFir::active() const { return false; }
std::string CudaFir::backend_name() const { return {}; }
bool CudaFir::run(std::span<const Frame>, std::span<const FirJob>, std::span<Frame>) { return false; }

struct CudaFdl::Impl {};
CudaFdl::CudaFdl(const std::filesystem::path&, std::span<const Complex>, unsigned, unsigned, const wchar_t*) {}
CudaFdl::~CudaFdl() = default;
bool CudaFdl::active() const { return false; }
std::string CudaFdl::backend_name() const { return {}; }
bool CudaFdl::run(std::span<const Complex>, unsigned, unsigned, std::span<Complex>) { return false; }

} // namespace dsd

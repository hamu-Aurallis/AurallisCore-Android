#pragma once
#include "dsp.hpp"

namespace dsd {
struct ModulationStats {
    uint64_t overloads=0,resets=0;
    double peak=0.;
};

// At most one block is in flight. The next FIR block can run concurrently
// while the quantizer owns the previous block and its continuous state.
class ModulationPipeline {
public:
    ModulationPipeline(NoiseShaper,unsigned bit_rate,double gain,unsigned discard,bool parallel,
                       unsigned segment_threads=0,unsigned segment_ms=250,unsigned warmup_ms=25,bool force_ecores=false);
    ~ModulationPipeline();
    void submit(std::vector<Frame>&);
    void collect(std::vector<BytePair>&);
    void flush(std::vector<BytePair>&);
    const ModulationStats& stats() const;
    bool parallel() const;
    bool segment_parallel() const;
    double buffered_seconds() const;
    double busy_seconds() const;
    double trellis_seconds(unsigned ch) const;
    int32_t worker_tid() const;
private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
}

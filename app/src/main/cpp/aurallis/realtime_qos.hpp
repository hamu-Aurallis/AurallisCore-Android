#pragma once

#if defined(__ANDROID__) || defined(__linux__)
#include <pthread.h>
#include <sched.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif

#include <cstdint>

namespace dsd {

inline int32_t current_thread_tid() {
#if defined(__ANDROID__) || defined(__linux__)
    return static_cast<int32_t>(::syscall(SYS_gettid));
#else
    return 0;
#endif
}

inline void set_current_thread_name(const char* name) {
#if defined(__ANDROID__) || defined(__linux__)
    if (name) {
        ::pthread_setname_np(::pthread_self(), name);
    }
#else
    (void)name;
#endif
}

inline void boost_realtime_thread(int nice_prio, bool try_fifo, const char* name = nullptr) {
#if defined(__ANDROID__) || defined(__linux__)
    if (name) set_current_thread_name(name);
    if (try_fifo) {
        sched_param sp{};
        sp.sched_priority = 1;
        // Best-effort SCHED_FIFO (usually permitted on DAPs/custom kernels; safely ignored if EPERM)
        ::sched_setscheduler(0, SCHED_FIFO, &sp);
    }
    // Request THREAD_PRIORITY_URGENT_AUDIO (-19) or fallback (-16)
    if (::setpriority(PRIO_PROCESS, 0, nice_prio) != 0 && nice_prio < -16) {
        ::setpriority(PRIO_PROCESS, 0, -16);
    }
#else
    (void)nice_prio;
    (void)try_fifo;
    (void)name;
#endif
}

struct RealtimeDspThread {
    explicit RealtimeDspThread(const char* name = nullptr, bool urgent_io = false) {
        boost_realtime_thread(urgent_io ? -19 : -18, urgent_io, name);
    }
    ~RealtimeDspThread() = default;
    RealtimeDspThread(const RealtimeDspThread&) = delete;
    RealtimeDspThread& operator=(const RealtimeDspThread&) = delete;
};

struct RealtimeComputeWorker {
    explicit RealtimeComputeWorker(bool = false) {
        boost_realtime_thread(-14, false, "AurallisWorker");
    }
    ~RealtimeComputeWorker() = default;
    RealtimeComputeWorker(const RealtimeComputeWorker&) = delete;
    RealtimeComputeWorker& operator=(const RealtimeComputeWorker&) = delete;
};

} // namespace dsd

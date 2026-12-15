#pragma once

#if defined(__ANDROID__) || defined(__linux__)
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <unistd.h>
#endif
#if defined(__ANDROID__)
#include <android/log.h>
#endif

#include <cstdint>
#include <cstdio>
#include <mutex>
#include <string>

namespace dsd {

inline std::string& qos_status_storage() {
    static std::string s;
    return s;
}

inline std::mutex& qos_status_mutex() {
    static std::mutex m;
    return m;
}

inline std::string last_qos_status() {
    std::lock_guard<std::mutex> g(qos_status_mutex());
    return qos_status_storage();
}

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
    const char* tname = name ? name : "unnamed";
    int fifo_ret = -2;
    int fifo_err = 0;
    if (try_fifo) {
        sched_param sp{};
        sp.sched_priority = 1;
        errno = 0;
        // Best-effort SCHED_FIFO (usually permitted on DAPs/custom kernels; safely logged if EPERM)
        fifo_ret = ::sched_setscheduler(0, SCHED_FIFO, &sp);
        fifo_err = (fifo_ret != 0) ? errno : 0;
    }
    // Request THREAD_PRIORITY_URGENT_AUDIO (-19) or fallback (-16)
    errno = 0;
    int applied_nice = nice_prio;
    int nice_ret = ::setpriority(PRIO_PROCESS, 0, nice_prio);
    int nice_err = (nice_ret != 0) ? errno : 0;
    if (nice_ret != 0 && nice_prio < -16) {
        errno = 0;
        applied_nice = -16;
        nice_ret = ::setpriority(PRIO_PROCESS, 0, -16);
        nice_err = (nice_ret != 0) ? errno : 0;
    }
    char line[192];
    if (try_fifo) {
        std::snprintf(line, sizeof(line),
                      "thread=%s tid=%d SCHED_FIFO=%s(ret=%d,errno=%d) nice=%d(ret=%d,errno=%d)",
                      tname, current_thread_tid(),
                      fifo_ret == 0 ? "OK" : "DENIED", fifo_ret, fifo_err,
                      applied_nice, nice_ret, nice_err);
    } else {
        std::snprintf(line, sizeof(line),
                      "thread=%s tid=%d nice=%d(ret=%d,errno=%d)",
                      tname, current_thread_tid(), applied_nice, nice_ret, nice_err);
    }
#if defined(__ANDROID__)
    __android_log_print(ANDROID_LOG_INFO, "AurallisQoS", "%s", line);
#endif
    if (try_fifo) {
        std::lock_guard<std::mutex> g(qos_status_mutex());
        qos_status_storage() = line;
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

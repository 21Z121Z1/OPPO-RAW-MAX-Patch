// Minimal re-entrant parallel_for for non-Apple (and optional portable) platforms.
// ScopedParallelScope creates a short-lived thread team on the caller's stack (joined on scope exit),
// so no background threads survive encoding (dlclose / JNI unload safe) and repeated small parallel_for
// dispatches reuse threads instead of spawning std::thread on every call.
//
// SPDX-License-Identifier: Apache-2.0
#pragma once

#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <exception>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace rawjxl_detail {

inline std::atomic<int>& global_thread_limit_slot() {
    static std::atomic<int> s_threads{0};  // 0 = auto
    return s_threads;
}

inline int effective_thread_count() {
    int cfg = global_thread_limit_slot().load(std::memory_order_relaxed);
    if (cfg == 1) return 1;
    if (cfg >= 2) return cfg > 64 ? 64 : cfg;
    unsigned hw = std::thread::hardware_concurrency();
    if (hw == 0) hw = 4;
    return static_cast<int>(std::min(8u, hw));
}

inline void set_thread_limit(int n) {
    if (n < 0) n = 0;
    if (n > 64) n = 64;
    global_thread_limit_slot().store(n, std::memory_order_relaxed);
}

inline bool& tls_in_parallel_flag() {
    static thread_local bool s_flag = false;
    return s_flag;
}

class ScopedTeam {
public:
    explicit ScopedTeam(int total_threads) : nworkers_(std::max(2, std::min(total_threads, 16))) {
        threads_.reserve(static_cast<size_t>(nworkers_ - 1));
        try {
            for (int k = 1; k < nworkers_; ++k) {
                threads_.emplace_back([this]() { worker_loop(); });
            }
        } catch (...) {
            stop_.store(true, std::memory_order_relaxed);
            cv_.notify_all();
            for (auto& t : threads_) if (t.joinable()) t.join();
            throw;
        }
    }

    ~ScopedTeam() {
        {
            std::lock_guard<std::mutex> lk(mtx_);
            stop_.store(true, std::memory_order_relaxed);
        }
        cv_.notify_all();
        for (auto& t : threads_) {
            if (t.joinable()) t.join();
        }
    }

    template <typename F>
    void run(int n, F& fn) {
        fn_obj_ = &fn;
        trampoline_ = [](void* p, int i) { (*static_cast<F*>(p))(i); };
        job_n_ = n;
        next_idx_.store(0, std::memory_order_relaxed);
        done_workers_.store(0, std::memory_order_relaxed);
        {
            std::lock_guard<std::mutex> lk(mtx_);
            gen_.fetch_add(1, std::memory_order_release);
        }
        cv_.notify_all();

        bool& flag = tls_in_parallel_flag();
        const bool old_flag = flag;
        flag = true;
        run_range();
        flag = old_flag;

        int spins = 0;
        const int expected_workers = static_cast<int>(threads_.size());
        while (done_workers_.load(std::memory_order_acquire) < expected_workers) {
            if (++spins > 2000) {
                std::this_thread::yield();
            }
        }
        if (eptr_) {
            std::exception_ptr e = eptr_;
            eptr_ = nullptr;
            std::rethrow_exception(e);
        }
    }

private:
    void run_range() {
        const int n = job_n_;
        for (;;) {
            int i = next_idx_.fetch_add(1, std::memory_order_relaxed);
            if (i >= n) break;
            try {
                trampoline_(fn_obj_, i);
            } catch (...) {
                std::lock_guard<std::mutex> lk(ep_mtx_);
                if (!eptr_) eptr_ = std::current_exception();
                // Stop remaining work; job_n_ stays but we bail out via next_idx bump
                next_idx_.store(n + 1, std::memory_order_relaxed);
                break;
            }
        }
    }

    void worker_loop() {
        uint64_t my_gen = 1;
        bool& flag = tls_in_parallel_flag();
        flag = true;
        for (;;) {
            int spin = 0;
            bool advanced = false;
            while (spin < 3000) {
                uint64_t g = gen_.load(std::memory_order_acquire);
                if (g != my_gen) { my_gen = g; advanced = true; break; }
                if (stop_.load(std::memory_order_relaxed)) { flag = false; return; }
                ++spin;
                if ((spin & 255) == 0) std::this_thread::yield();
            }
            if (!advanced) {
                std::unique_lock<std::mutex> lk(mtx_);
                cv_.wait(lk, [&]() {
                    return stop_.load(std::memory_order_relaxed) ||
                           gen_.load(std::memory_order_acquire) != my_gen;
                });
                if (stop_.load(std::memory_order_relaxed)) { flag = false; return; }
                my_gen = gen_.load(std::memory_order_acquire);
            }
            run_range();
            done_workers_.fetch_add(1, std::memory_order_release);
        }
    }

    const int nworkers_;
    std::vector<std::thread> threads_;
    std::mutex mtx_;
    std::condition_variable cv_;
    std::atomic<uint64_t> gen_{1};
    std::atomic<bool> stop_{false};
    std::atomic<int> next_idx_{0};
    std::atomic<int> done_workers_{0};
    std::mutex ep_mtx_;
    std::exception_ptr eptr_;

    int job_n_ = 0;
    void* fn_obj_ = nullptr;
    void (*trampoline_)(void*, int) = nullptr;
};

inline ScopedTeam*& tls_team_ptr() {
    static thread_local ScopedTeam* s_team = nullptr;
    return s_team;
}

class ScopedParallelScope {
public:
    ScopedParallelScope() : prev_(tls_team_ptr()) {
        if (prev_ == nullptr && !tls_in_parallel_flag() && effective_thread_count() > 1) {
            try {
                team_ = std::unique_ptr<ScopedTeam>(new ScopedTeam(effective_thread_count()));
                tls_team_ptr() = team_.get();
            } catch (...) {
                team_.reset();
                tls_team_ptr() = nullptr;
            }
        }
    }
    ~ScopedParallelScope() {
        tls_team_ptr() = prev_;
        team_.reset();
    }
    ScopedParallelScope(const ScopedParallelScope&) = delete;
    ScopedParallelScope& operator=(const ScopedParallelScope&) = delete;
private:
    ScopedTeam* prev_ = nullptr;
    std::unique_ptr<ScopedTeam> team_;
};

template <typename F>
inline void parallel_for(int n, F&& fn) {
    if (n <= 0) return;
    bool& tls_flag = tls_in_parallel_flag();
    if (effective_thread_count() <= 1 || n < 2 || tls_flag) {
        for (int i = 0; i < n; ++i) fn(i);
        return;
    }
    const bool old_flag = tls_flag;
    tls_flag = true;
    struct Guard {
        bool& f; bool o;
        ~Guard() { f = o; }
    } guard{tls_flag, old_flag};

    if (ScopedTeam* team = tls_team_ptr()) {
        team->run(n, fn);
        return;
    }

    // Standalone fallback (no active scope): spawn temporary threads.
    const int threads = effective_thread_count();
    const int workers = std::min(threads, n);
    std::atomic<int> next_index{0};
    std::atomic<bool> failed{false};
    std::exception_ptr eptr = nullptr;
    std::mutex mtx;
    std::vector<std::thread> pool;
    pool.reserve(static_cast<size_t>(workers - 1));

    auto worker_body = [&]() {
        bool& wf = tls_in_parallel_flag();
        const bool wo = wf;
        wf = true;
        try {
            while (!failed.load(std::memory_order_relaxed)) {
                int i = next_index.fetch_add(1, std::memory_order_relaxed);
                if (i >= n) break;
                fn(i);
            }
        } catch (...) {
            failed.store(true, std::memory_order_relaxed);
            std::lock_guard<std::mutex> lk(mtx);
            if (!eptr) eptr = std::current_exception();
        }
        wf = wo;
    };

    int spawned = 0;
    try {
        for (int k = 1; k < workers; ++k) {
            pool.emplace_back(worker_body);
            ++spawned;
        }
    } catch (...) {
    }

    worker_body();
    for (int k = 0; k < spawned; ++k) pool[static_cast<size_t>(k)].join();

    if (eptr) std::rethrow_exception(eptr);
}

}  // namespace rawjxl_detail

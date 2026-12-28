#pragma once

#if defined(SK_BUILD_FOR_WIN)

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <Windows.h>

#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

namespace skiko::win32cache {

inline bool readEnvVar(const wchar_t* name, std::wstring& out) {
    out.clear();
    DWORD required = GetEnvironmentVariableW(name, nullptr, 0);
    if (required == 0) {
        return false;
    }
    std::wstring buf(required, L'\0');
    DWORD written = GetEnvironmentVariableW(name, buf.data(), required);
    if (written == 0 || written >= required) {
        return false;
    }
    buf.resize(written);
    out = std::move(buf);
    return true;
}

inline bool equalsIgnoreCaseAscii(const std::wstring& a, const wchar_t* b) {
    size_t i = 0;
    for (; b[i] != L'\0'; ++i) {
        if (i >= a.size()) {
            return false;
        }
        wchar_t ca = a[i];
        wchar_t cb = b[i];
        if (ca >= L'A' && ca <= L'Z') ca = static_cast<wchar_t>(ca - L'A' + L'a');
        if (cb >= L'A' && cb <= L'Z') cb = static_cast<wchar_t>(cb - L'A' + L'a');
        if (ca != cb) {
            return false;
        }
    }
    return i == a.size();
}

inline bool isShaderCacheDisabled() {
    std::wstring val;
    if (readEnvVar(L"SKIKO_DISABLE_SHADER_CACHE", val) &&
        (equalsIgnoreCaseAscii(val, L"1") || equalsIgnoreCaseAscii(val, L"true"))) {
        return true;
    }
    if (!readEnvVar(L"SKIKO_SHADER_CACHE", val)) {
        return false;
    }
    return equalsIgnoreCaseAscii(val, L"0") || equalsIgnoreCaseAscii(val, L"false");
}

inline bool isStatsEnabled() {
    std::wstring val;
    if (!readEnvVar(L"SKIKO_SHADER_CACHE_STATS", val)) {
        return false;
    }
    return equalsIgnoreCaseAscii(val, L"1") || equalsIgnoreCaseAscii(val, L"true");
}

inline std::string wideToUtf8(const std::wstring& wstr) {
    if (wstr.empty()) {
        return std::string();
    }
    int required = WideCharToMultiByte(
        CP_UTF8, 0, wstr.data(), static_cast<int>(wstr.size()), nullptr, 0, nullptr, nullptr
    );
    if (required <= 0) {
        return std::string();
    }
    std::string utf8(static_cast<size_t>(required), '\0');
    WideCharToMultiByte(
        CP_UTF8, 0, wstr.data(), static_cast<int>(wstr.size()), utf8.data(), required, nullptr, nullptr
    );
    return utf8;
}

inline bool isDirectoryExisting(const std::wstring& path) {
    DWORD attrs = GetFileAttributesW(path.c_str());
    return attrs != INVALID_FILE_ATTRIBUTES && (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
}

inline std::wstring normalizeDirPath(std::wstring path) {
    for (wchar_t& ch : path) {
        if (ch == L'/') {
            ch = L'\\';
        }
    }
    std::wstring cleaned;
    cleaned.reserve(path.size());
    for (size_t i = 0; i < path.size(); ++i) {
        if (path[i] == L'\\' && !cleaned.empty() && cleaned.back() == L'\\' && cleaned.size() > 1) {
            continue;
        }
        cleaned.push_back(path[i]);
    }
    while (cleaned.size() > 1 && cleaned.back() == L'\\') {
        if (cleaned.size() == 3 && cleaned[1] == L':') {
            break;
        }
        if (cleaned.size() == 7 && cleaned.rfind(L"\\\\?\\", 0) == 0 && cleaned[5] == L':') {
            break;
        }
        cleaned.pop_back();
    }
    return cleaned;
}

inline std::wstring joinPath(const std::wstring& base, const std::wstring& child) {
    if (base.empty()) return child;
    if (child.empty()) return base;
    if (base.back() == L'\\' || base.back() == L'/') {
        return base + child;
    }
    return base + L"\\" + child;
}

inline bool ensureDirectoryTree(const std::wstring& dir) {
    if (dir.empty()) {
        return false;
    }
    std::wstring path = normalizeDirPath(dir);
    if (path.empty()) {
        return false;
    }
    if (isDirectoryExisting(path)) {
        return true;
    }

    size_t pos = 0;
    if (path.rfind(L"\\\\?\\", 0) == 0) {
        if (path.size() >= 7 && path[5] == L':' && path[6] == L'\\') {
            pos = 7;
        } else {
            pos = 4;
        }
    } else if (path.rfind(L"\\\\", 0) == 0) {
        size_t serverEnd = path.find(L'\\', 2);
        if (serverEnd == std::wstring::npos) {
            return false;
        }
        size_t shareEnd = path.find(L'\\', serverEnd + 1);
        if (shareEnd == std::wstring::npos) {
            return isDirectoryExisting(path);
        }
        pos = shareEnd + 1;
    } else if (path.size() >= 2 && path[1] == L':') {
        if (path.size() == 2) {
            return isDirectoryExisting(path + L"\\");
        }
        pos = (path[2] == L'\\') ? 3 : 2;
    } else if (path[0] == L'\\') {
        pos = 1;
    }

    while (pos <= path.size()) {
        size_t next = path.find(L'\\', pos);
        size_t end = (next == std::wstring::npos) ? path.size() : next;
        if (end > pos) {
            std::wstring sub = path.substr(0, end);
            if (!isDirectoryExisting(sub)) {
                if (!CreateDirectoryW(sub.c_str(), nullptr)) {
                    DWORD err = GetLastError();
                    if ((err != ERROR_ALREADY_EXISTS && !isDirectoryExisting(sub)) || !isDirectoryExisting(sub)) {
                        return false;
                    }
                }
            }
        }
        if (next == std::wstring::npos) {
            break;
        }
        pos = next + 1;
    }
    return isDirectoryExisting(path);
}

inline std::wstring resolveCacheRootDir() {
    std::wstring customDir;
    if (readEnvVar(L"SKIKO_SHADER_CACHE_DIR", customDir) && !customDir.empty()) {
        return normalizeDirPath(std::move(customDir));
    }
    std::wstring localAppData;
    if (readEnvVar(L"LOCALAPPDATA", localAppData) && !localAppData.empty()) {
        return joinPath(normalizeDirPath(std::move(localAppData)), L"Skiko\\ShaderCache\\v1");
    }
    std::wstring tempDir;
    if (readEnvVar(L"TEMP", tempDir) && !tempDir.empty()) {
        return joinPath(normalizeDirPath(std::move(tempDir)), L"Skiko\\ShaderCache\\v1");
    }
    wchar_t winTemp[MAX_PATH + 1] = {};
    DWORD len = GetTempPathW(MAX_PATH + 1, winTemp);
    if (len > 0 && len <= MAX_PATH) {
        return joinPath(normalizeDirPath(std::wstring(winTemp, len)), L"Skiko\\ShaderCache\\v1");
    }
    return std::wstring();
}

struct Fnv1a128Hasher {
    static constexpr uint64_t kOffset1 = 14695981039346656037ULL;
    static constexpr uint64_t kPrime1 = 1099511628211ULL;
    static constexpr uint64_t kOffset2 = 0x517cc1b727220a95ULL;
    static constexpr uint64_t kPrime2 = 1099511628569ULL;

    uint64_t h1 = kOffset1;
    uint64_t h2 = kOffset2;

    void update(const void* data, size_t size) {
        if (data == nullptr || size == 0) {
            return;
        }
        const auto* bytes = static_cast<const uint8_t*>(data);
        for (size_t i = 0; i < size; ++i) {
            const uint64_t b = bytes[i];
            h1 ^= b;
            h1 *= kPrime1;
            h2 ^= b;
            h2 *= kPrime2;
        }
    }

    void updateU32(uint32_t value) {
        update(&value, sizeof(value));
    }

    void updateU64(uint64_t value) {
        update(&value, sizeof(value));
    }

    void updatePart(const void* data, size_t size) {
        updateU64(static_cast<uint64_t>(size));
        update(data, size);
    }

    void updateCString(const char* str) {
        if (str == nullptr) {
            updateU64(0);
            return;
        }
        updatePart(str, std::strlen(str));
    }

    std::wstring hexW() const {
        static constexpr wchar_t kHex[] = L"0123456789abcdef";
        std::wstring result(32, L'0');
        for (int i = 0; i < 16; ++i) {
            result[i] = kHex[(h1 >> ((15 - i) * 4)) & 0xFu];
            result[16 + i] = kHex[(h2 >> ((15 - i) * 4)) & 0xFu];
        }
        return result;
    }
};

inline std::wstring hashKeyHex(const void* data, size_t size) {
    Fnv1a128Hasher hasher;
    hasher.update(data, size);
    return hasher.hexW();
}

inline uint64_t computeFnv1a64(const void* data, size_t size) {
    uint64_t h = 14695981039346656037ULL;
    if (data == nullptr || size == 0) {
        return h;
    }
    const auto* bytes = static_cast<const uint8_t*>(data);
    for (size_t i = 0; i < size; ++i) {
        h ^= static_cast<uint64_t>(bytes[i]);
        h *= 1099511628211ULL;
    }
    return h;
}

struct ScopedWinHandle {
    HANDLE handle = INVALID_HANDLE_VALUE;
    explicit ScopedWinHandle(HANDLE h) : handle(h) {}
    ~ScopedWinHandle() { reset(); }
    ScopedWinHandle(const ScopedWinHandle&) = delete;
    ScopedWinHandle& operator=(const ScopedWinHandle&) = delete;
    void reset(HANDLE h = INVALID_HANDLE_VALUE) {
        if (handle != INVALID_HANDLE_VALUE && handle != nullptr) {
            CloseHandle(handle);
        }
        handle = h;
    }
    bool valid() const {
        return handle != INVALID_HANDLE_VALUE && handle != nullptr;
    }
};

inline bool readAll(HANDLE h, void* dst, size_t size) {
    auto* out = static_cast<uint8_t*>(dst);
    size_t offset = 0;
    while (offset < size) {
        DWORD chunk = static_cast<DWORD>(size - offset);
        DWORD bytesRead = 0;
        if (!ReadFile(h, out + offset, chunk, &bytesRead, nullptr) || bytesRead == 0) {
            return false;
        }
        offset += bytesRead;
    }
    return true;
}

inline bool writeAll(HANDLE h, const void* src, size_t size) {
    const auto* in = static_cast<const uint8_t*>(src);
    size_t offset = 0;
    while (offset < size) {
        DWORD chunk = static_cast<DWORD>(size - offset);
        DWORD bytesWritten = 0;
        if (!WriteFile(h, in + offset, chunk, &bytesWritten, nullptr) || bytesWritten == 0) {
            return false;
        }
        offset += bytesWritten;
    }
    return true;
}

inline bool writeAtomicFileChunks(
    const std::wstring& dir,
    const std::wstring& baseName,
    const std::wstring& finalExt,
    uint64_t seq,
    const void* const* chunks,
    const size_t* sizes,
    size_t chunkCount
) {
    if (!ensureDirectoryTree(dir)) {
        return false;
    }

    const DWORD pid = GetCurrentProcessId();
    const DWORD tid = GetCurrentThreadId();
    char suffixBuf[64] = {};
    int suffixLen = std::snprintf(
        suffixBuf,
        sizeof(suffixBuf),
        ".%lu.%lu.%llu.tmp",
        static_cast<unsigned long>(pid),
        static_cast<unsigned long>(tid),
        static_cast<unsigned long long>(seq)
    );
    if (suffixLen <= 0) {
        return false;
    }

    const std::wstring tmpPath = joinPath(dir, baseName + std::wstring(suffixBuf, suffixBuf + suffixLen));
    const std::wstring dstPath = joinPath(dir, baseName + finalExt);

    ScopedWinHandle file(CreateFileW(
        tmpPath.c_str(),
        GENERIC_WRITE,
        0,
        nullptr,
        CREATE_ALWAYS,
        FILE_ATTRIBUTE_NORMAL,
        nullptr
    ));
    if (!file.valid()) {
        return false;
    }

    bool wroteOk = true;
    for (size_t i = 0; i < chunkCount; ++i) {
        if (sizes[i] > 0 && !writeAll(file.handle, chunks[i], sizes[i])) {
            wroteOk = false;
            break;
        }
    }
    file.reset();

    if (!wroteOk || !MoveFileExW(tmpPath.c_str(), dstPath.c_str(), MOVEFILE_REPLACE_EXISTING)) {
        DeleteFileW(tmpPath.c_str());
        return false;
    }
    return true;
}

class Win32AsyncDiskWriter final {
public:
    static constexpr size_t kMaxQueuedJobs = 512;
    static constexpr size_t kMaxQueuedBytes = 64u * 1024u * 1024u;

    Win32AsyncDiskWriter() = default;
    Win32AsyncDiskWriter(const Win32AsyncDiskWriter&) = delete;
    Win32AsyncDiskWriter& operator=(const Win32AsyncDiskWriter&) = delete;

    bool enqueueFileWrite(
        std::wstring dir,
        std::wstring baseName,
        std::wstring finalExt,
        uint64_t seq,
        std::shared_ptr<const std::vector<uint8_t>> data,
        bool critical = false
    ) {
        if (!data || data->empty()) {
            return false;
        }
        {
            std::lock_guard<std::mutex> lock(mu_);
            if (!critical &&
                (jobs_.size() >= kMaxQueuedJobs || queuedBytes_ + data->size() > kMaxQueuedBytes)) {
                ++droppedJobs_;
                return false;
            }
            ensureStartedLocked();
            queuedBytes_ += data->size();
            jobs_.push_back(FileWriteJob{
                std::move(dir),
                std::move(baseName),
                std::move(finalExt),
                seq,
                std::move(data)
            });
        }
        cv_.notify_one();
        return true;
    }

    void scheduleDebounced(
        const void* token,
        uint64_t delayMs,
        std::function<void()> callback
    ) {
        if (token == nullptr || !callback) {
            return;
        }
        {
            std::lock_guard<std::mutex> lock(mu_);
            ensureStartedLocked();
            const uint64_t due = GetTickCount64() + delayMs;
            for (DelayedTask& task : delayedTasks_) {
                if (task.token == token) {
                    task.dueTickMs = due;
                    task.callback = std::move(callback);
                    cv_.notify_one();
                    return;
                }
            }
            delayedTasks_.push_back(DelayedTask{ token, due, std::move(callback) });
        }
        cv_.notify_one();
    }

    void cancelDebounced(const void* token) {
        if (token == nullptr) {
            return;
        }
        std::lock_guard<std::mutex> lock(mu_);
        for (auto it = delayedTasks_.begin(); it != delayedTasks_.end(); ) {
            if (it->token == token) {
                it = delayedTasks_.erase(it);
            } else {
                ++it;
            }
        }
    }

    // Waits until all currently queued file writes and any actively executing disk task complete.
    void drain() {
        std::unique_lock<std::mutex> lock(mu_);
        if (!started_) {
            return;
        }
        drainCv_.wait(lock, [this]() {
            return jobs_.empty() && !working_;
        });
    }

private:
    struct FileWriteJob {
        std::wstring dir;
        std::wstring baseName;
        std::wstring finalExt;
        uint64_t seq = 0;
        std::shared_ptr<const std::vector<uint8_t>> data;
    };

    struct DelayedTask {
        const void* token = nullptr;
        uint64_t dueTickMs = 0;
        std::function<void()> callback;
    };

    void ensureStartedLocked() {
        if (started_) {
            return;
        }
        started_ = true;
        // Detached worker owned by an immortal singleton avoids DllMain loader-lock deadlocks on process exit.
        std::thread([this]() { workerLoop(); }).detach();
    }

    void workerLoop() {
        for (;;) {
            FileWriteJob job;
            bool hasJob = false;
            std::function<void()> delayedCb;

            {
                std::unique_lock<std::mutex> lock(mu_);
                for (;;) {
                    if (!jobs_.empty()) {
                        job = std::move(jobs_.front());
                        jobs_.pop_front();
                        const size_t sz = job.data ? job.data->size() : 0;
                        queuedBytes_ = (queuedBytes_ >= sz) ? (queuedBytes_ - sz) : 0;
                        hasJob = true;
                        working_ = true;
                        break;
                    }

                    if (!delayedTasks_.empty()) {
                        const uint64_t now = GetTickCount64();
                        size_t readyIdx = delayedTasks_.size();
                        uint64_t minDue = UINT64_MAX;
                        for (size_t i = 0; i < delayedTasks_.size(); ++i) {
                            if (delayedTasks_[i].dueTickMs <= now) {
                                readyIdx = i;
                                break;
                            }
                            if (delayedTasks_[i].dueTickMs < minDue) {
                                minDue = delayedTasks_[i].dueTickMs;
                            }
                        }
                        if (readyIdx < delayedTasks_.size()) {
                            delayedCb = std::move(delayedTasks_[readyIdx].callback);
                            delayedTasks_.erase(delayedTasks_.begin() + static_cast<ptrdiff_t>(readyIdx));
                            working_ = true;
                            break;
                        }
                        const uint64_t waitMs = (minDue > now) ? (minDue - now) : 1;
                        cv_.wait_for(lock, std::chrono::milliseconds(waitMs));
                    } else {
                        cv_.wait(lock, [this]() {
                            return !jobs_.empty() || !delayedTasks_.empty();
                        });
                    }
                }
            }

            if (hasJob && job.data && !job.data->empty()) {
                const void* chunks[1] = { job.data->data() };
                const size_t sizes[1] = { job.data->size() };
                writeAtomicFileChunks(job.dir, job.baseName, job.finalExt, job.seq, chunks, sizes, 1);
            } else if (delayedCb) {
                delayedCb();
            }

            {
                std::lock_guard<std::mutex> lock(mu_);
                working_ = false;
                if (jobs_.empty()) {
                    drainCv_.notify_all();
                }
            }
        }
    }

    std::mutex mu_;
    std::condition_variable cv_;
    std::condition_variable drainCv_;
    std::deque<FileWriteJob> jobs_;
    std::vector<DelayedTask> delayedTasks_;
    size_t queuedBytes_ = 0;
    uint64_t droppedJobs_ = 0;
    bool started_ = false;
    bool working_ = false;
};

inline Win32AsyncDiskWriter& getAsyncDiskWriter() {
    static Win32AsyncDiskWriter* gWriter = new Win32AsyncDiskWriter();
    return *gWriter;
}

} // namespace skiko::win32cache

#endif // defined(SK_BUILD_FOR_WIN)

#if defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

#include "Win32ShaderCacheCommon.hh"

#include <Windows.h>
#include <d3dcompiler.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <list>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace {

using namespace skiko::win32cache;

class SkikoMemoryBlob final : public ID3DBlob {
public:
    explicit SkikoMemoryBlob(std::shared_ptr<const std::vector<uint8_t>> data)
        : data_(std::move(data)) {}

    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppvObject) override {
        if (ppvObject == nullptr) {
            return E_POINTER;
        }
        if (riid == __uuidof(IUnknown) || riid == __uuidof(ID3D10Blob)) {
            *ppvObject = static_cast<ID3DBlob*>(this);
            AddRef();
            return S_OK;
        }
        *ppvObject = nullptr;
        return E_NOINTERFACE;
    }

    ULONG STDMETHODCALLTYPE AddRef() override {
        return refCount_.fetch_add(1, std::memory_order_relaxed) + 1;
    }

    ULONG STDMETHODCALLTYPE Release() override {
        const ULONG remaining = refCount_.fetch_sub(1, std::memory_order_acq_rel) - 1;
        if (remaining == 0) {
            delete this;
        }
        return remaining;
    }

    LPVOID STDMETHODCALLTYPE GetBufferPointer() override {
        return data_ && !data_->empty()
            ? const_cast<uint8_t*>(data_->data())
            : nullptr;
    }

    SIZE_T STDMETHODCALLTYPE GetBufferSize() override {
        return data_ ? data_->size() : 0;
    }

private:
    ~SkikoMemoryBlob() = default;

    std::atomic<ULONG> refCount_{1};
    std::shared_ptr<const std::vector<uint8_t>> data_;
};

using PFN_D3DCompile = HRESULT(WINAPI*)(
    LPCVOID pSrcData,
    SIZE_T SrcDataSize,
    LPCSTR pSourceName,
    const D3D_SHADER_MACRO* pDefines,
    ID3DInclude* pInclude,
    LPCSTR pEntrypoint,
    LPCSTR pTarget,
    UINT Flags1,
    UINT Flags2,
    ID3DBlob** ppCode,
    ID3DBlob** ppErrorMsgs
);

static PFN_D3DCompile resolveRealD3DCompile() {
    static std::once_flag onceFlag;
    static PFN_D3DCompile fn = nullptr;
    std::call_once(onceFlag, []() {
        HMODULE mod = LoadLibraryW(L"d3dcompiler_47.dll");
        if (mod != nullptr) {
            fn = reinterpret_cast<PFN_D3DCompile>(GetProcAddress(mod, "D3DCompile"));
        }
    });
    return fn;
}

class DxbcShaderCache final {
public:
    static constexpr size_t kMaxRamEntries = 2048;
    static constexpr size_t kMaxRamBytes = 64u * 1024u * 1024u;
    static constexpr size_t kMaxDxbcBytes = 16u * 1024u * 1024u;

    explicit DxbcShaderCache(std::wstring dir) : dir_(std::move(dir)) {}

    std::shared_ptr<const std::vector<uint8_t>> lookupRam(
        const std::wstring& hashHex,
        uint64_t& outHits,
        uint64_t& outMisses,
        uint64_t& outStores
    ) {
        std::lock_guard<std::mutex> lock(mu_);
        auto it = ramMap_.find(hashHex);
        if (it == ramMap_.end()) {
            return nullptr;
        }
        lruList_.splice(lruList_.begin(), lruList_, it->second.lruIt);
        ++hits_;
        outHits = hits_;
        outMisses = misses_;
        outStores = stores_;
        return it->second.data;
    }

    std::shared_ptr<const std::vector<uint8_t>> lookupDisk(
        const std::wstring& hashHex,
        uint64_t& outHits,
        uint64_t& outMisses,
        uint64_t& outStores
    ) {
        const std::wstring filePath = joinPath(dir_, hashHex + L".dxbc");
        ScopedWinHandle file(CreateFileW(
            filePath.c_str(),
            GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            nullptr,
            OPEN_EXISTING,
            FILE_ATTRIBUTE_NORMAL,
            nullptr
        ));
        if (!file.valid()) {
            return nullptr;
        }

        LARGE_INTEGER fileSize = {};
        if (!GetFileSizeEx(file.handle, &fileSize) ||
            fileSize.QuadPart <= 0 ||
            fileSize.QuadPart > static_cast<LONGLONG>(kMaxDxbcBytes)) {
            return nullptr;
        }

        const size_t byteSize = static_cast<size_t>(fileSize.QuadPart);
        auto vec = std::make_shared<std::vector<uint8_t>>(byteSize);
        if (!readAll(file.handle, vec->data(), byteSize)) {
            return nullptr;
        }
        file.reset();

        std::lock_guard<std::mutex> lock(mu_);
        insertRamLocked(hashHex, vec);
        ++hits_;
        outHits = hits_;
        outMisses = misses_;
        outStores = stores_;
        return vec;
    }

    void recordMissAndStore(
        const std::wstring& hashHex,
        const std::shared_ptr<const std::vector<uint8_t>>& blob,
        uint64_t& outHits,
        uint64_t& outMisses,
        uint64_t& outStores
    ) {
        if (blob && !blob->empty() && blob->size() <= kMaxDxbcBytes) {
            {
                std::lock_guard<std::mutex> lock(mu_);
                insertRamLocked(hashHex, blob);
                ++misses_;
                ++stores_;
                outHits = hits_;
                outMisses = misses_;
                outStores = stores_;
            }

            const uint64_t seq = tmpSeq_.fetch_add(1, std::memory_order_relaxed);
            getAsyncDiskWriter().enqueueFileWrite(dir_, hashHex, L".dxbc", seq, blob);
            return;
        }

        std::lock_guard<std::mutex> lock(mu_);
        ++misses_;
        outHits = hits_;
        outMisses = misses_;
        outStores = stores_;
    }

    void recordCompileFailure(uint64_t& outHits, uint64_t& outMisses, uint64_t& outStores) {
        std::lock_guard<std::mutex> lock(mu_);
        ++misses_;
        outHits = hits_;
        outMisses = misses_;
        outStores = stores_;
    }

private:
    struct RamEntry {
        std::shared_ptr<const std::vector<uint8_t>> data;
        std::list<std::wstring>::iterator lruIt;
    };

    void insertRamLocked(
        const std::wstring& hashHex,
        const std::shared_ptr<const std::vector<uint8_t>>& data
    ) {
        if (!data || data->size() > kMaxRamBytes) {
            return;
        }

        const size_t newBytes = data->size();
        auto existing = ramMap_.find(hashHex);
        if (existing != ramMap_.end()) {
            const size_t oldBytes = existing->second.data ? existing->second.data->size() : 0;
            lruList_.splice(lruList_.begin(), lruList_, existing->second.lruIt);
            if (newBytes > oldBytes) {
                const size_t delta = newBytes - oldBytes;
                while (ramTotalBytes_ + delta > kMaxRamBytes && lruList_.size() > 1) {
                    evictTailLocked();
                }
            }
            ramTotalBytes_ = ramTotalBytes_ - oldBytes + newBytes;
            existing->second.data = data;
            return;
        }

        while (!lruList_.empty() &&
               (ramMap_.size() >= kMaxRamEntries || ramTotalBytes_ + newBytes > kMaxRamBytes)) {
            evictTailLocked();
        }

        lruList_.push_front(hashHex);
        ramMap_.emplace(hashHex, RamEntry{ data, lruList_.begin() });
        ramTotalBytes_ += newBytes;
    }

    void evictTailLocked() {
        if (lruList_.empty()) {
            return;
        }
        const std::wstring& tailKey = lruList_.back();
        auto it = ramMap_.find(tailKey);
        if (it != ramMap_.end()) {
            if (it->second.data) {
                ramTotalBytes_ -= it->second.data->size();
            }
            ramMap_.erase(it);
        }
        lruList_.pop_back();
    }

    std::wstring dir_;
    std::mutex mu_;
    std::list<std::wstring> lruList_;
    std::unordered_map<std::wstring, RamEntry> ramMap_;
    size_t ramTotalBytes_ = 0;
    uint64_t hits_ = 0;
    uint64_t misses_ = 0;
    uint64_t stores_ = 0;
    std::atomic<uint64_t> tmpSeq_{0};
};

static DxbcShaderCache* getDxbcShaderCache() {
    const std::wstring rootDir = resolveCacheRootDir();
    if (rootDir.empty()) {
        return nullptr;
    }

    static std::mutex* gCacheMutex = new std::mutex();
    static auto* gCaches = new std::unordered_map<std::wstring, DxbcShaderCache*>();

    std::lock_guard<std::mutex> lock(*gCacheMutex);
    auto it = gCaches->find(rootDir);
    if (it != gCaches->end()) {
        return it->second;
    }

    auto* cache = new DxbcShaderCache(joinPath(rootDir, L"dxbc"));
    gCaches->emplace(rootDir, cache);
    return cache;
}

static std::wstring computeDxbcCacheHash(
    LPCVOID pSrcData,
    SIZE_T SrcDataSize,
    LPCSTR pEntrypoint,
    LPCSTR pTarget,
    UINT Flags1,
    UINT Flags2
) {
    Fnv1a128Hasher hasher;
    static constexpr char kTag[] = "skiko-dxbc-v1";
    hasher.updatePart(kTag, sizeof(kTag) - 1);
    hasher.updateCString(pEntrypoint != nullptr ? pEntrypoint : "");
    hasher.updateCString(pTarget != nullptr ? pTarget : "");
    hasher.updateU32(static_cast<uint32_t>(Flags1));
    hasher.updateU32(static_cast<uint32_t>(Flags2));
    hasher.updateU64(static_cast<uint64_t>(SrcDataSize));
    hasher.update(pSrcData, SrcDataSize);
    return hasher.hexW();
}

static double elapsedMs(LARGE_INTEGER t0, LARGE_INTEGER t1, LARGE_INTEGER freq) {
    if (freq.QuadPart <= 0) {
        return 0.0;
    }
    return static_cast<double>(t1.QuadPart - t0.QuadPart) * 1000.0 / static_cast<double>(freq.QuadPart);
}

static void logDxbcStats(
    const char* event,
    LPCSTR pTarget,
    LPCSTR pEntrypoint,
    size_t bytes,
    double ms,
    uint64_t hits,
    uint64_t misses,
    uint64_t stores
) {
    if (!isStatsEnabled()) {
        return;
    }
    std::printf(
        "[SKIKO_DXBC_CACHE] %s target=%s entry=%s bytes=%zu ms=%.3f hits=%llu misses=%llu stores=%llu\n",
        event,
        pTarget != nullptr ? pTarget : "",
        pEntrypoint != nullptr ? pEntrypoint : "",
        bytes,
        ms,
        static_cast<unsigned long long>(hits),
        static_cast<unsigned long long>(misses),
        static_cast<unsigned long long>(stores)
    );
    std::fflush(stdout);
}

} // namespace

extern "C" HRESULT WINAPI D3DCompile(
    LPCVOID pSrcData,
    SIZE_T SrcDataSize,
    LPCSTR pSourceName,
    const D3D_SHADER_MACRO* pDefines,
    ID3DInclude* pInclude,
    LPCSTR pEntrypoint,
    LPCSTR pTarget,
    UINT Flags1,
    UINT Flags2,
    ID3DBlob** ppCode,
    ID3DBlob** ppErrorMsgs
) {
    PFN_D3DCompile realD3DCompile = resolveRealD3DCompile();
    if (realD3DCompile == nullptr) {
        if (ppCode != nullptr) {
            *ppCode = nullptr;
        }
        if (ppErrorMsgs != nullptr) {
            *ppErrorMsgs = nullptr;
        }
        return E_FAIL;
    }

    if (isShaderCacheDisabled() ||
        pSrcData == nullptr ||
        SrcDataSize == 0 ||
        ppCode == nullptr ||
        pDefines != nullptr ||
        pInclude != nullptr) {
        return realD3DCompile(
            pSrcData, SrcDataSize, pSourceName, pDefines, pInclude,
            pEntrypoint, pTarget, Flags1, Flags2, ppCode, ppErrorMsgs
        );
    }

    DxbcShaderCache* cache = getDxbcShaderCache();
    if (cache == nullptr) {
        return realD3DCompile(
            pSrcData, SrcDataSize, pSourceName, pDefines, pInclude,
            pEntrypoint, pTarget, Flags1, Flags2, ppCode, ppErrorMsgs
        );
    }

    LARGE_INTEGER freq = {};
    LARGE_INTEGER t0 = {};
    LARGE_INTEGER t1 = {};
    const bool stats = isStatsEnabled();
    if (stats) {
        QueryPerformanceFrequency(&freq);
        QueryPerformanceCounter(&t0);
    }

    const std::wstring hashHex = computeDxbcCacheHash(
        pSrcData, SrcDataSize, pEntrypoint, pTarget, Flags1, Flags2
    );

    uint64_t hits = 0;
    uint64_t misses = 0;
    uint64_t stores = 0;

    if (auto ramBlob = cache->lookupRam(hashHex, hits, misses, stores)) {
        *ppCode = new SkikoMemoryBlob(ramBlob);
        if (ppErrorMsgs != nullptr) {
            *ppErrorMsgs = nullptr;
        }
        if (stats) {
            QueryPerformanceCounter(&t1);
            logDxbcStats("hit_mem", pTarget, pEntrypoint, ramBlob->size(), elapsedMs(t0, t1, freq), hits, misses, stores);
        }
        return S_OK;
    }

    if (auto diskBlob = cache->lookupDisk(hashHex, hits, misses, stores)) {
        *ppCode = new SkikoMemoryBlob(diskBlob);
        if (ppErrorMsgs != nullptr) {
            *ppErrorMsgs = nullptr;
        }
        if (stats) {
            QueryPerformanceCounter(&t1);
            logDxbcStats("hit_disk", pTarget, pEntrypoint, diskBlob->size(), elapsedMs(t0, t1, freq), hits, misses, stores);
        }
        return S_OK;
    }

    *ppCode = nullptr;
    const HRESULT hr = realD3DCompile(
        pSrcData, SrcDataSize, pSourceName, pDefines, pInclude,
        pEntrypoint, pTarget, Flags1, Flags2, ppCode, ppErrorMsgs
    );
    if (stats) {
        QueryPerformanceCounter(&t1);
    }

    if (SUCCEEDED(hr) && *ppCode != nullptr) {
        const void* codePtr = (*ppCode)->GetBufferPointer();
        const SIZE_T codeSize = (*ppCode)->GetBufferSize();
        std::shared_ptr<const std::vector<uint8_t>> blob;
        if (codePtr != nullptr && codeSize > 0 && codeSize <= DxbcShaderCache::kMaxDxbcBytes) {
            const auto* bytes = static_cast<const uint8_t*>(codePtr);
            blob = std::make_shared<std::vector<uint8_t>>(bytes, bytes + codeSize);
        }
        cache->recordMissAndStore(hashHex, blob, hits, misses, stores);
        if (stats) {
            logDxbcStats("miss_compile", pTarget, pEntrypoint, codeSize, elapsedMs(t0, t1, freq), hits, misses, stores);
        }
    } else {
        cache->recordCompileFailure(hits, misses, stores);
    }

    return hr;
}

#endif // defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

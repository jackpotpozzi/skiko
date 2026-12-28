#include "ganesh/GrDirectContext.h"
#include "ganesh/GrContextOptions.h"
#include "ganesh/gl/GrGLInterface.h"
#include "common.h"
#include "ganesh/gl/GrGLDirectContext.h" // TODO: skia update: check if it's correct

#ifdef SK_METAL
#include "ganesh/mtl/GrMtlBackendContext.h"
#include "ganesh/mtl/GrMtlDirectContext.h"
#endif

#if defined(SK_BUILD_FOR_WIN)
#include "Win32ShaderCacheCommon.hh"
#ifdef SK_DIRECT3D
#include "Win32D3DPsoCache.hh"
#endif
#include <dxgi1_4.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>
#endif // defined(SK_BUILD_FOR_WIN)

#ifdef SK_DIRECT3D
#include "ganesh/d3d/GrD3DBackendContext.h"
#include "ganesh/d3d/GrD3DDirectContext.h"
#endif

#ifdef SK_VULKAN
#include "include/gpu/ganesh/vk/GrVkDirectContext.h"
#include "include/gpu/ganesh/vk/GrVkTypes.h"
#include "include/gpu/vk/VulkanBackendContext.h"
#include "include/gpu/vk/VulkanExtensions.h"
#include "include/gpu/vk/VulkanMemoryAllocator.h"
#include "VulkanMemoryAllocators.hh"
#endif // SK_VULKAN

#if defined(SK_BUILD_FOR_WIN)
namespace {

using namespace skiko::win32cache;

static bool isReducedShaderVariationsDisabled() {
    std::wstring val;
    if (!readEnvVar(L"SKIKO_REDUCED_SHADER_VARIATIONS", val)) {
        return false;
    }
    return equalsIgnoreCaseAscii(val, L"0") || equalsIgnoreCaseAscii(val, L"false");
}

static std::wstring makeD3D12CacheTag(IDXGIAdapter1* adapter) {
    if (adapter != nullptr) {
        DXGI_ADAPTER_DESC1 desc = {};
        if (SUCCEEDED(adapter->GetDesc1(&desc))) {
            char buf[96] = {};
            int n = std::snprintf(
                buf,
                sizeof(buf),
                "d3d12_%04x_%04x_%08x_%x",
                static_cast<unsigned int>(desc.VendorId),
                static_cast<unsigned int>(desc.DeviceId),
                static_cast<unsigned int>(desc.SubSysId),
                static_cast<unsigned int>(desc.Revision)
            );
            if (n > 0) {
                return std::wstring(buf, buf + n);
            }
        }
    }
    return L"d3d12";
}

class Win32DiskPersistentCache final : public GrContextOptions::PersistentCache {
public:
    Win32DiskPersistentCache(std::wstring dir, std::wstring tag)
        : dir_(std::move(dir)), tagUtf8_(wideToUtf8(tag)) {}

    ~Win32DiskPersistentCache() override = default;

    sk_sp<SkData> load(const SkData& key) override {
        if (key.size() == 0 || key.size() > kMaxKeyBytes || key.data() == nullptr) {
            return nullptr;
        }

        std::string keyStr(static_cast<const char*>(key.data()), key.size());
        {
            std::lock_guard<std::mutex> lock(mu_);
            auto it = memCache_.find(keyStr);
            if (it != memCache_.end()) {
                ++hits_;
                maybePrintStatsLocked("mem-hit");
                return SkData::MakeWithCopy(it->second.data(), it->second.size());
            }
        }

        const std::wstring hex = hashKeyHex(key.data(), key.size());
        const std::wstring filePath = joinPath(dir_, hex + L".bin");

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
            recordMiss();
            return nullptr;
        }

        LARGE_INTEGER fileSize = {};
        if (!GetFileSizeEx(file.handle, &fileSize) ||
            fileSize.QuadPart < static_cast<LONGLONG>(sizeof(CacheFileHeader))) {
            recordMiss();
            return nullptr;
        }

        CacheFileHeader hdr = {};
        if (!readAll(file.handle, &hdr, sizeof(hdr))) {
            recordMiss();
            return nullptr;
        }

        if (hdr.magic != kCacheMagic ||
            hdr.keySize != key.size() ||
            hdr.keySize == 0 ||
            hdr.keySize > kMaxKeyBytes ||
            hdr.dataSize == 0 ||
            hdr.dataSize > kMaxDataBytes) {
            recordMiss();
            return nullptr;
        }

        const uint64_t expectedBytes =
            sizeof(CacheFileHeader) + static_cast<uint64_t>(hdr.keySize) + static_cast<uint64_t>(hdr.dataSize);
        if (static_cast<uint64_t>(fileSize.QuadPart) != expectedBytes) {
            recordMiss();
            return nullptr;
        }

        std::vector<uint8_t> storedKey(hdr.keySize);
        if (!readAll(file.handle, storedKey.data(), storedKey.size()) ||
            std::memcmp(storedKey.data(), key.data(), key.size()) != 0) {
            recordMiss();
            return nullptr;
        }

        std::vector<uint8_t> storedData(hdr.dataSize);
        if (!readAll(file.handle, storedData.data(), storedData.size())) {
            recordMiss();
            return nullptr;
        }
        file.reset();

        sk_sp<SkData> result = SkData::MakeWithCopy(storedData.data(), storedData.size());
        if (!result) {
            recordMiss();
            return nullptr;
        }

        {
            std::lock_guard<std::mutex> lock(mu_);
            insertMemoryEntryLocked(std::move(keyStr), std::move(storedData));
            ++hits_;
            maybePrintStatsLocked("disk-hit", true);
        }
        return result;
    }

    void store(const SkData& key, const SkData& data) override {
        storeImpl(key, data);
    }

    void store(const SkData& key, const SkData& data, const SkString& /*description*/) override {
        storeImpl(key, data);
    }

private:
    static constexpr uint32_t kCacheMagic = 0x31434B53u; // "SKC1"
    static constexpr uint32_t kMaxKeyBytes = 256u * 1024u;
    static constexpr uint32_t kMaxDataBytes = 8u * 1024u * 1024u;
    static constexpr size_t kMaxMemoryEntries = 512;
    static constexpr size_t kMaxMemoryBytes = 64u * 1024u * 1024u;
    static constexpr uint32_t kMaxDiskWrites = 2048u;

    struct CacheFileHeader {
        uint32_t magic;
        uint32_t keySize;
        uint32_t dataSize;
    };
    static_assert(sizeof(CacheFileHeader) == 12, "Unexpected CacheFileHeader padding");

    void storeImpl(const SkData& key, const SkData& data) {
        if (key.size() == 0 || key.size() > kMaxKeyBytes ||
            data.size() == 0 || data.size() > kMaxDataBytes ||
            key.data() == nullptr || data.data() == nullptr) {
            return;
        }

        std::string keyStr(static_cast<const char*>(key.data()), key.size());
        const auto* dataPtr = static_cast<const uint8_t*>(data.data());
        std::vector<uint8_t> dataVec(dataPtr, dataPtr + data.size());

        {
            std::lock_guard<std::mutex> lock(mu_);
            insertMemoryEntryLocked(std::move(keyStr), std::move(dataVec));
            ++stores_;
            maybePrintStatsLocked("store", true);
        }

        uint32_t currentWrites = diskWriteCount_.load(std::memory_order_relaxed);
        while (currentWrites < kMaxDiskWrites &&
               !diskWriteCount_.compare_exchange_weak(
                   currentWrites, currentWrites + 1, std::memory_order_relaxed)) {
        }
        if (currentWrites >= kMaxDiskWrites) {
            return;
        }

        const std::wstring hex = hashKeyHex(key.data(), key.size());
        const uint64_t seq = tmpSeq_.fetch_add(1, std::memory_order_relaxed);
        CacheFileHeader hdr = {
            kCacheMagic,
            static_cast<uint32_t>(key.size()),
            static_cast<uint32_t>(data.size())
        };
        auto payload = std::make_shared<std::vector<uint8_t>>(sizeof(hdr) + key.size() + data.size());
        uint8_t* dst = payload->data();
        std::memcpy(dst, &hdr, sizeof(hdr));
        std::memcpy(dst + sizeof(hdr), key.data(), key.size());
        std::memcpy(dst + sizeof(hdr) + key.size(), data.data(), data.size());
        getAsyncDiskWriter().enqueueFileWrite(dir_, hex, L".bin", seq, std::move(payload));
    }

    void insertMemoryEntryLocked(std::string&& keyStr, std::vector<uint8_t>&& dataVec) {
        const size_t entryTotalBytes = keyStr.size() + dataVec.size();
        if (entryTotalBytes > kMaxMemoryBytes) {
            return;
        }

        auto it = memCache_.find(keyStr);
        if (it != memCache_.end()) {
            const size_t oldDataBytes = it->second.size();
            const size_t newDataBytes = dataVec.size();
            if (newDataBytes > oldDataBytes) {
                const size_t delta = newDataBytes - oldDataBytes;
                while (!memOrder_.empty() && memTotalBytes_ + delta > kMaxMemoryBytes) {
                    const std::string& oldest = memOrder_.front();
                    if (oldest == keyStr) {
                        if (memOrder_.size() == 1) {
                            break;
                        }
                        memOrder_.pop_front();
                        memOrder_.push_back(keyStr);
                        continue;
                    }
                    auto oldIt = memCache_.find(oldest);
                    if (oldIt != memCache_.end()) {
                        memTotalBytes_ -= (oldIt->first.size() + oldIt->second.size());
                        memCache_.erase(oldIt);
                    }
                    memOrder_.pop_front();
                }
            }
            memTotalBytes_ = memTotalBytes_ - oldDataBytes + newDataBytes;
            it->second = std::move(dataVec);
            return;
        }

        while (!memOrder_.empty() &&
               (memCache_.size() >= kMaxMemoryEntries || memTotalBytes_ + entryTotalBytes > kMaxMemoryBytes)) {
            const std::string& oldest = memOrder_.front();
            auto oldIt = memCache_.find(oldest);
            if (oldIt != memCache_.end()) {
                memTotalBytes_ -= (oldIt->first.size() + oldIt->second.size());
                memCache_.erase(oldIt);
            }
            memOrder_.pop_front();
        }

        memOrder_.push_back(keyStr);
        memCache_.emplace(std::move(keyStr), std::move(dataVec));
        memTotalBytes_ += entryTotalBytes;
    }

    void recordMiss() {
        std::lock_guard<std::mutex> lock(mu_);
        ++misses_;
        maybePrintStatsLocked("miss");
    }

    void maybePrintStatsLocked(const char* event, bool force = false) {
        if (!isStatsEnabled()) {
            return;
        }
        const uint64_t total = hits_ + misses_ + stores_;
        if (!force && (total % 16) != 1) {
            return;
        }
        std::printf(
            "[SKIKO_SHADER_CACHE] %s tag=%s hits=%llu misses=%llu stores=%llu memEntries=%zu diskWrites=%u\n",
            event,
            tagUtf8_.c_str(),
            static_cast<unsigned long long>(hits_),
            static_cast<unsigned long long>(misses_),
            static_cast<unsigned long long>(stores_),
            memCache_.size(),
            static_cast<unsigned int>(diskWriteCount_.load(std::memory_order_relaxed))
        );
        std::fflush(stdout);
    }

    std::wstring dir_;
    std::string tagUtf8_;
    std::mutex mu_;
    std::unordered_map<std::string, std::vector<uint8_t>> memCache_;
    std::deque<std::string> memOrder_;
    size_t memTotalBytes_ = 0;
    uint64_t hits_ = 0;
    uint64_t misses_ = 0;
    uint64_t stores_ = 0;
    std::atomic<uint32_t> diskWriteCount_{0};
    std::atomic<uint64_t> tmpSeq_{0};
};

static Win32DiskPersistentCache* getWin32PersistentCache(const std::wstring& cacheTag) {
    if (isShaderCacheDisabled()) {
        return nullptr;
    }
    const std::wstring rootDir = resolveCacheRootDir();
    if (rootDir.empty()) {
        return nullptr;
    }
    const std::wstring cacheKey = rootDir + L"|" + cacheTag;

    static std::mutex* gCacheMutex = new std::mutex();
    static auto* gCaches = new std::unordered_map<std::wstring, Win32DiskPersistentCache*>();

    std::lock_guard<std::mutex> lock(*gCacheMutex);
    auto it = gCaches->find(cacheKey);
    if (it != gCaches->end()) {
        return it->second;
    }

    const std::wstring cacheDir = joinPath(rootDir, cacheTag);
    if (!ensureDirectoryTree(cacheDir)) {
        return nullptr;
    }

    auto* cache = new Win32DiskPersistentCache(cacheDir, cacheTag);
    gCaches->emplace(cacheKey, cache);
    if (isStatsEnabled()) {
        std::printf(
            "[SKIKO_SHADER_CACHE] init tag=%s dir=%s\n",
            wideToUtf8(cacheTag).c_str(),
            wideToUtf8(cacheDir).c_str()
        );
        std::fflush(stdout);
    }
    return cache;
}

static GrContextOptions makeWin32ContextOptions(const std::wstring& cacheTag) {
    GrContextOptions options;
    options.fRuntimeProgramCacheSize = 512;
    options.fReducedShaderVariations = !isReducedShaderVariationsDisabled();
    options.fPersistentCache = getWin32PersistentCache(cacheTag);
    return options;
}

} // namespace
#endif // defined(SK_BUILD_FOR_WIN)

SKIKO_EXPORT KNativePointer org_jetbrains_skia_DirectContext__1nMakeGL
  () {
#if defined(SK_BUILD_FOR_WIN)
    GrContextOptions options = makeWin32ContextOptions(L"gl");
    return static_cast<KNativePointer>(GrDirectContexts::MakeGL(options).release());
#else
    return static_cast<KNativePointer>(GrDirectContexts::MakeGL().release());
#endif
}

SKIKO_EXPORT KNativePointer org_jetbrains_skia_DirectContext__1nMakeGLWithInterface
  (KNativePointer ptr) {
    sk_sp<GrGLInterface> iface = sk_ref_sp(reinterpret_cast<GrGLInterface*>(ptr));
#if defined(SK_BUILD_FOR_WIN)
    GrContextOptions options = makeWin32ContextOptions(L"gl");
    return static_cast<KNativePointer>(GrDirectContexts::MakeGL(iface, options).release());
#else
    return static_cast<KNativePointer>(GrDirectContexts::MakeGL(iface).release());
#endif
}

SKIKO_EXPORT KNativePointer org_jetbrains_skia_DirectContext__1nMakeMetal
  (KNativePointer devicePtr, KNativePointer queuePtr) {
#ifdef SK_METAL
    GrMtlBackendContext backendContext = {};
    GrMTLHandle device = reinterpret_cast<GrMTLHandle>((devicePtr));
    GrMTLHandle queue = reinterpret_cast<GrMTLHandle>((queuePtr));
    backendContext.fDevice.retain(device);
    backendContext.fQueue.retain(queue);
    sk_sp<GrDirectContext> instance = GrDirectContexts::MakeMetal(backendContext);
    return static_cast<KNativePointer>(instance.release());
#else
    return nullptr;
#endif // SK_METAL
}

SKIKO_EXPORT KNativePointer org_jetbrains_skia_DirectContext__1nMakeDirect3D
  (KNativePointer adapterPtr, KNativePointer devicePtr, KNativePointer queuePtr) {
#ifdef SK_DIRECT3D
    GrD3DBackendContext backendContext = {};
    IDXGIAdapter1* adapter = reinterpret_cast<IDXGIAdapter1*>(adapterPtr);
    ID3D12Device* device = reinterpret_cast<ID3D12Device*>(devicePtr);
    ID3D12CommandQueue* queue = reinterpret_cast<ID3D12CommandQueue*>(queuePtr);
    backendContext.fAdapter.retain(adapter);
    backendContext.fQueue.retain(queue);
#if defined(SK_BUILD_FOR_WIN)
    const std::wstring cacheTag = makeD3D12CacheTag(adapter);
    ID3D12Device* wrappedDevice = wrapD3D12DeviceWithPsoCache(device, cacheTag);
    if (wrappedDevice != nullptr) {
        backendContext.fDevice.reset(wrappedDevice);
    } else {
        backendContext.fDevice.retain(device);
    }
    GrContextOptions options = makeWin32ContextOptions(cacheTag);
    sk_sp<GrDirectContext> instance = GrDirectContexts::MakeD3D(backendContext, options);
#else
    backendContext.fDevice.retain(device);
    sk_sp<GrDirectContext> instance = GrDirectContexts::MakeD3D(backendContext);
#endif
    return static_cast<KNativePointer>(instance.release());
#else // SK_DIRECT3D
    return nullptr;
#endif // SK_DIRECT3D
}

SKIKO_EXPORT KNativePointer org_jetbrains_skia_DirectContext__1nMakeVulkan
  (KNativePointer instancePtr, KNativePointer physicalDevicePtr, KNativePointer devicePtr,
   KNativePointer queuePtr, KInt graphicsQueueIndex,
   KNativePointer instanceProcAddr, KNativePointer deviceProcAddr, KInt apiVersion,
   KNativePointer /*allocatorPtr*/) {
#ifdef SK_VULKAN
    skgpu::VulkanBackendContext backendContext = {};
    backendContext.fInstance       = reinterpret_cast<VkInstance>      (instancePtr);
    backendContext.fPhysicalDevice = reinterpret_cast<VkPhysicalDevice>(physicalDevicePtr);
    backendContext.fDevice         = reinterpret_cast<VkDevice>        (devicePtr);
    backendContext.fQueue          = reinterpret_cast<VkQueue>         (queuePtr);
    backendContext.fGraphicsQueueIndex = static_cast<uint32_t>(graphicsQueueIndex);
    backendContext.fGetProc = [instanceProcAddr, deviceProcAddr](const char* name, VkInstance instance, VkDevice device) -> PFN_vkVoidFunction {
        if (device != VK_NULL_HANDLE)
            return reinterpret_cast<PFN_vkGetDeviceProcAddr>  (deviceProcAddr)  (device, name);
        return     reinterpret_cast<PFN_vkGetInstanceProcAddr>(instanceProcAddr)(instance, name);
    };
    backendContext.fMaxAPIVersion = static_cast<uint32_t>(apiVersion);

    skgpu::VulkanExtensions extensions;
    extensions.init(backendContext.fGetProc, backendContext.fInstance, backendContext.fPhysicalDevice,
                    0, nullptr, 0, nullptr);
    backendContext.fVkExtensions = &extensions;

    backendContext.fMemoryAllocator =
        skgpu::VulkanMemoryAllocators::Make(backendContext, skgpu::ThreadSafe::kYes);

    sk_sp<GrDirectContext> instance = GrDirectContexts::MakeVulkan(backendContext);
    return static_cast<KNativePointer>(instance.release());
#else
    return nullptr;
#endif // SK_VULKAN
}

SKIKO_EXPORT void org_jetbrains_skia_DirectContext__1nFlushDefault
  (KNativePointer ptr) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>((ptr));
    context->flush(GrFlushInfo());
}

SKIKO_EXPORT void org_jetbrains_skia_DirectContext__1nFlush
  (KNativePointer ptr, KNativePointer skSurfacePtr) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(ptr);
    SkSurface* skSurface = reinterpret_cast<SkSurface*>(skSurfacePtr);
    context->flush(skSurface);
}

SKIKO_EXPORT KLong org_jetbrains_skia_DirectContext__1nGetResourceCacheLimit
  (KNativePointer ptr) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(ptr);
    return (KLong) context->getResourceCacheLimit();
}

SKIKO_EXPORT void org_jetbrains_skia_DirectContext__1nSetResourceCacheLimit
  (KNativePointer ptr, KLong maxResourceBytes) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(ptr);
    context->setResourceCacheLimit((size_t) maxResourceBytes);
}

GrSyncCpu grSyncCpuFromBool(bool syncCpu) {
    if (syncCpu) return GrSyncCpu::kYes;
    return GrSyncCpu::kNo;
}

SKIKO_EXPORT void org_jetbrains_skia_DirectContext__1nFlushAndSubmit
  (KNativePointer ptr, KNativePointer skSurfacePtr, KBoolean syncCpu) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(ptr);
    SkSurface* skSurface = reinterpret_cast<SkSurface*>(skSurfacePtr);
    context->flushAndSubmit(skSurface, grSyncCpuFromBool(syncCpu));
}

SKIKO_EXPORT void org_jetbrains_skia_DirectContext__1nSubmit
  (KNativePointer ptr, KBoolean syncCpu) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>((ptr));
    context->submit(grSyncCpuFromBool(syncCpu));
}

SKIKO_EXPORT void org_jetbrains_skia_DirectContext__1nReset
  (KNativePointer ptr, KInt flags) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>((ptr));
    context->resetContext((uint32_t) flags);
}

SKIKO_EXPORT void org_jetbrains_skia_DirectContext__1nAbandon
  (KNativePointer ptr, KInt flags) {
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>((ptr));
    context->abandonContext();
}


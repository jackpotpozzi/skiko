#pragma once

#if defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

#include <d3d12.h>

#include <cstdint>
#include <string>

namespace skiko::win32cache {

struct PsoCacheTelemetry {
    uint64_t hits = 0;
    uint64_t misses = 0;
    uint64_t stores = 0;
    uint64_t saves = 0;
    uint64_t loadErrors = 0;
    uint64_t discards = 0;
};

// Returns a newly AddRef'd ID3D12Device wrapper (refCount = 1) that transparently caches
// graphics and compute PSOs via ID3D12PipelineLibrary, or nullptr if caching is disabled
// or unsupported on this device (caller should fall back to retaining rawDevice directly).
ID3D12Device* wrapD3D12DeviceWithPsoCache(ID3D12Device* rawDevice, const std::wstring& cacheTag);

void getPsoCacheTelemetry(PsoCacheTelemetry& out);
void resetPsoCacheTelemetry();

} // namespace skiko::win32cache

#endif // defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

#if defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

#include "Win32D3DPsoCache.hh"
#include "Win32ShaderCacheCommon.hh"

#include <Windows.h>
#include <d3d12.h>
#include <wrl/client.h>

#include <atomic>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace skiko::win32cache {
namespace {

using Microsoft::WRL::ComPtr;

constexpr uint32_t kPsoLibraryMagic = 0x4C504B53u; // "SKPL"
constexpr uint32_t kPsoLibraryVersion = 1u;
constexpr size_t kMaxPsoLibraryBytes = 64u * 1024u * 1024u;
constexpr uint64_t kDebounceSaveDelayMs = 500u;

// {A7F3C219-4E8B-4A6D-9C12-7E5B308F1D4A}
constexpr GUID kSkikoRootSigHashGuid = {
    0xa7f3c219, 0x4e8b, 0x4a6d, { 0x9c, 0x12, 0x7e, 0x5b, 0x30, 0x8f, 0x1d, 0x4a }
};

struct PsoLibraryFileHeader {
    uint32_t magic;
    uint32_t version;
    uint64_t payloadSize;
    uint64_t payloadHash;
    uint64_t reserved;
};
static_assert(sizeof(PsoLibraryFileHeader) == 32, "PsoLibraryFileHeader must be 32 bytes for alignment");

struct RootSigHash {
    uint64_t h1;
    uint64_t h2;
};
static_assert(sizeof(RootSigHash) == 16, "Unexpected RootSigHash size");

struct GlobalPsoTelemetry {
    std::atomic<uint64_t> hits{0};
    std::atomic<uint64_t> misses{0};
    std::atomic<uint64_t> stores{0};
    std::atomic<uint64_t> saves{0};
    std::atomic<uint64_t> loadErrors{0};
    std::atomic<uint64_t> discards{0};
};

GlobalPsoTelemetry& globalTelemetry() {
    static GlobalPsoTelemetry* g = new GlobalPsoTelemetry();
    return *g;
}

double elapsedMs(LARGE_INTEGER t0, LARGE_INTEGER t1, LARGE_INTEGER freq) {
    if (freq.QuadPart <= 0) {
        return 0.0;
    }
    return static_cast<double>(t1.QuadPart - t0.QuadPart) * 1000.0 / static_cast<double>(freq.QuadPart);
}

uint32_t canonicalFloatBits(float v) {
    if (v == 0.0f) {
        v = 0.0f; // Normalize -0.0f to +0.0f
    }
    uint32_t bits = 0;
    std::memcpy(&bits, &v, sizeof(bits));
    return bits;
}

void hashShaderBytecode(Fnv1a128Hasher& hasher, const D3D12_SHADER_BYTECODE& bc) {
    hasher.updateU64(static_cast<uint64_t>(bc.BytecodeLength));
    if (bc.pShaderBytecode != nullptr && bc.BytecodeLength > 0) {
        hasher.update(bc.pShaderBytecode, bc.BytecodeLength);
    }
}

RootSigHash computeRootSigHash(UINT nodeMask, const void* blob, SIZE_T blobLen) {
    Fnv1a128Hasher hasher;
    static constexpr char kTag[] = "skiko-d3d12-rs-v1";
    hasher.updatePart(kTag, sizeof(kTag) - 1);
    hasher.updateU32(static_cast<uint32_t>(nodeMask));
    hasher.updatePart(blob, blobLen);
    return RootSigHash{ hasher.h1, hasher.h2 };
}

bool appendRootSignatureHash(Fnv1a128Hasher& hasher, ID3D12RootSignature* rootSig) {
    if (rootSig == nullptr) {
        hasher.updateU32(0u);
        return true;
    }
    RootSigHash rsHash = {};
    UINT size = sizeof(rsHash);
    HRESULT hr = rootSig->GetPrivateData(kSkikoRootSigHashGuid, &size, &rsHash);
    if (FAILED(hr) || size != sizeof(rsHash)) {
        return false;
    }
    hasher.updateU32(1u);
    hasher.updateU64(rsHash.h1);
    hasher.updateU64(rsHash.h2);
    return true;
}

bool computeGraphicsPsoKey(const D3D12_GRAPHICS_PIPELINE_STATE_DESC& desc, std::wstring& outKey) {
    Fnv1a128Hasher hasher;
    static constexpr char kTag[] = "skiko-d3d12-gpso-v1";
    hasher.updatePart(kTag, sizeof(kTag) - 1);

    if (!appendRootSignatureHash(hasher, desc.pRootSignature)) {
        return false;
    }

    hashShaderBytecode(hasher, desc.VS);
    hashShaderBytecode(hasher, desc.PS);
    hashShaderBytecode(hasher, desc.DS);
    hashShaderBytecode(hasher, desc.HS);
    hashShaderBytecode(hasher, desc.GS);

    // StreamOutput
    hasher.updateU32(desc.StreamOutput.NumEntries);
    if (desc.StreamOutput.pSODeclaration != nullptr) {
        for (UINT i = 0; i < desc.StreamOutput.NumEntries; ++i) {
            const D3D12_SO_DECLARATION_ENTRY& e = desc.StreamOutput.pSODeclaration[i];
            hasher.updateU32(e.Stream);
            hasher.updateCString(e.SemanticName);
            hasher.updateU32(e.SemanticIndex);
            hasher.updateU32(e.StartComponent);
            hasher.updateU32(e.ComponentCount);
            hasher.updateU32(e.OutputSlot);
        }
    }
    hasher.updateU32(desc.StreamOutput.NumStrides);
    if (desc.StreamOutput.pBufferStrides != nullptr) {
        for (UINT i = 0; i < desc.StreamOutput.NumStrides; ++i) {
            hasher.updateU32(desc.StreamOutput.pBufferStrides[i]);
        }
    }
    hasher.updateU32(desc.StreamOutput.RasterizedStream);

    // BlendState (field-by-field to avoid uninitialized padding bytes)
    hasher.updateU32(desc.BlendState.AlphaToCoverageEnable != 0 ? 1u : 0u);
    hasher.updateU32(desc.BlendState.IndependentBlendEnable != 0 ? 1u : 0u);
    for (UINT i = 0; i < 8; ++i) {
        const D3D12_RENDER_TARGET_BLEND_DESC& rt = desc.BlendState.RenderTarget[i];
        hasher.updateU32(rt.BlendEnable != 0 ? 1u : 0u);
        hasher.updateU32(rt.LogicOpEnable != 0 ? 1u : 0u);
        hasher.updateU32(static_cast<uint32_t>(rt.SrcBlend));
        hasher.updateU32(static_cast<uint32_t>(rt.DestBlend));
        hasher.updateU32(static_cast<uint32_t>(rt.BlendOp));
        hasher.updateU32(static_cast<uint32_t>(rt.SrcBlendAlpha));
        hasher.updateU32(static_cast<uint32_t>(rt.DestBlendAlpha));
        hasher.updateU32(static_cast<uint32_t>(rt.BlendOpAlpha));
        hasher.updateU32(static_cast<uint32_t>(rt.LogicOp));
        hasher.updateU32(static_cast<uint32_t>(rt.RenderTargetWriteMask));
    }

    hasher.updateU32(desc.SampleMask);

    // RasterizerState
    const D3D12_RASTERIZER_DESC& rs = desc.RasterizerState;
    hasher.updateU32(static_cast<uint32_t>(rs.FillMode));
    hasher.updateU32(static_cast<uint32_t>(rs.CullMode));
    hasher.updateU32(rs.FrontCounterClockwise != 0 ? 1u : 0u);
    hasher.updateU32(static_cast<uint32_t>(rs.DepthBias));
    hasher.updateU32(canonicalFloatBits(rs.DepthBiasClamp));
    hasher.updateU32(canonicalFloatBits(rs.SlopeScaledDepthBias));
    hasher.updateU32(rs.DepthClipEnable != 0 ? 1u : 0u);
    hasher.updateU32(rs.MultisampleEnable != 0 ? 1u : 0u);
    hasher.updateU32(rs.AntialiasedLineEnable != 0 ? 1u : 0u);
    hasher.updateU32(rs.ForcedSampleCount);
    hasher.updateU32(static_cast<uint32_t>(rs.ConservativeRaster));

    // DepthStencilState
    const D3D12_DEPTH_STENCIL_DESC& ds = desc.DepthStencilState;
    hasher.updateU32(ds.DepthEnable != 0 ? 1u : 0u);
    hasher.updateU32(static_cast<uint32_t>(ds.DepthWriteMask));
    hasher.updateU32(static_cast<uint32_t>(ds.DepthFunc));
    hasher.updateU32(ds.StencilEnable != 0 ? 1u : 0u);
    hasher.updateU32(static_cast<uint32_t>(ds.StencilReadMask));
    hasher.updateU32(static_cast<uint32_t>(ds.StencilWriteMask));
    hasher.updateU32(static_cast<uint32_t>(ds.FrontFace.StencilFailOp));
    hasher.updateU32(static_cast<uint32_t>(ds.FrontFace.StencilDepthFailOp));
    hasher.updateU32(static_cast<uint32_t>(ds.FrontFace.StencilPassOp));
    hasher.updateU32(static_cast<uint32_t>(ds.FrontFace.StencilFunc));
    hasher.updateU32(static_cast<uint32_t>(ds.BackFace.StencilFailOp));
    hasher.updateU32(static_cast<uint32_t>(ds.BackFace.StencilDepthFailOp));
    hasher.updateU32(static_cast<uint32_t>(ds.BackFace.StencilPassOp));
    hasher.updateU32(static_cast<uint32_t>(ds.BackFace.StencilFunc));

    // InputLayout
    hasher.updateU32(desc.InputLayout.NumElements);
    if (desc.InputLayout.pInputElementDescs != nullptr) {
        for (UINT i = 0; i < desc.InputLayout.NumElements; ++i) {
            const D3D12_INPUT_ELEMENT_DESC& el = desc.InputLayout.pInputElementDescs[i];
            hasher.updateCString(el.SemanticName);
            hasher.updateU32(el.SemanticIndex);
            hasher.updateU32(static_cast<uint32_t>(el.Format));
            hasher.updateU32(el.InputSlot);
            hasher.updateU32(el.AlignedByteOffset);
            hasher.updateU32(static_cast<uint32_t>(el.InputSlotClass));
            hasher.updateU32(el.InstanceDataStepRate);
        }
    }

    hasher.updateU32(static_cast<uint32_t>(desc.IBStripCutValue));
    hasher.updateU32(static_cast<uint32_t>(desc.PrimitiveTopologyType));
    hasher.updateU32(desc.NumRenderTargets);
    for (UINT i = 0; i < 8; ++i) {
        hasher.updateU32(static_cast<uint32_t>(desc.RTVFormats[i]));
    }
    hasher.updateU32(static_cast<uint32_t>(desc.DSVFormat));
    hasher.updateU32(desc.SampleDesc.Count);
    hasher.updateU32(desc.SampleDesc.Quality);
    hasher.updateU32(desc.NodeMask);
    hasher.updateU32(static_cast<uint32_t>(desc.Flags));

    outKey = L"G_" + hasher.hexW();
    return true;
}

bool computeComputePsoKey(const D3D12_COMPUTE_PIPELINE_STATE_DESC& desc, std::wstring& outKey) {
    Fnv1a128Hasher hasher;
    static constexpr char kTag[] = "skiko-d3d12-cpso-v1";
    hasher.updatePart(kTag, sizeof(kTag) - 1);

    if (!appendRootSignatureHash(hasher, desc.pRootSignature)) {
        return false;
    }

    hashShaderBytecode(hasher, desc.CS);
    hasher.updateU32(desc.NodeMask);
    hasher.updateU32(static_cast<uint32_t>(desc.Flags));

    outKey = L"C_" + hasher.hexW();
    return true;
}

bool isStaleLibraryHResult(HRESULT hr) {
    return hr == D3D12_ERROR_DRIVER_VERSION_MISMATCH ||
           hr == D3D12_ERROR_ADAPTER_NOT_FOUND;
}

struct PsoLibraryState {
    std::wstring cacheDir;
    std::wstring filePath;
    std::string tagUtf8;

    std::mutex mu;
    // Declaration order matters: initialBlob MUST outlive library because
    // ID3D12Device1::CreatePipelineLibrary keeps a non-owning pointer into pLibraryBlob.
    std::vector<uint8_t> initialBlob;
    ComPtr<ID3D12Device1> device1;
    ComPtr<ID3D12PipelineLibrary> library;

    bool dirty = false;
    bool shuttingDown = false;
    uint64_t hits = 0;
    uint64_t misses = 0;
    uint64_t stores = 0;
    uint64_t saves = 0;
    std::atomic<uint64_t> saveSeq{0};

    ~PsoLibraryState() {
        // Guarantee library is always released before initialBlob is destroyed.
        library.Reset();
        device1.Reset();
        initialBlob.clear();
    }

    void resetToEmptyLibraryLocked(const char* reason, HRESULT hr) {
        library.Reset();
        initialBlob.clear();
        initialBlob.shrink_to_fit();
        dirty = false;
        DeleteFileW(filePath.c_str());
        globalTelemetry().discards.fetch_add(1, std::memory_order_relaxed);
        if (isStatsEnabled()) {
            std::printf(
                "[SKIKO_PSO_CACHE] %s tag=%s hr=0x%08lx file=%s\n",
                reason,
                tagUtf8.c_str(),
                static_cast<unsigned long>(hr),
                wideToUtf8(filePath).c_str()
            );
            std::fflush(stdout);
        }
        if (device1) {
            ComPtr<ID3D12PipelineLibrary> emptyLib;
            HRESULT createHr = device1->CreatePipelineLibrary(nullptr, 0, IID_PPV_ARGS(&emptyLib));
            if (SUCCEEDED(createHr) && emptyLib) {
                library = std::move(emptyLib);
            }
        }
    }

    std::shared_ptr<const std::vector<uint8_t>> serializeLocked() {
        if (!library) {
            return nullptr;
        }
        const SIZE_T payloadSize = library->GetSerializedSize();
        if (payloadSize == 0 || payloadSize > kMaxPsoLibraryBytes) {
            return nullptr;
        }
        auto out = std::make_shared<std::vector<uint8_t>>(sizeof(PsoLibraryFileHeader) + payloadSize);
        uint8_t* payloadDst = out->data() + sizeof(PsoLibraryFileHeader);
        const HRESULT hr = library->Serialize(payloadDst, payloadSize);
        if (FAILED(hr)) {
            return nullptr;
        }
        PsoLibraryFileHeader hdr = {};
        hdr.magic = kPsoLibraryMagic;
        hdr.version = kPsoLibraryVersion;
        hdr.payloadSize = static_cast<uint64_t>(payloadSize);
        hdr.payloadHash = computeFnv1a64(payloadDst, payloadSize);
        hdr.reserved = 0;
        std::memcpy(out->data(), &hdr, sizeof(hdr));
        dirty = false;
        ++saves;
        globalTelemetry().saves.fetch_add(1, std::memory_order_relaxed);
        return out;
    }

    bool initFromDisk() {
        if (!device1) {
            return false;
        }

        bool loadedFromDisk = false;
        size_t loadedPayloadBytes = 0;

        ScopedWinHandle file(CreateFileW(
            filePath.c_str(),
            GENERIC_READ,
            FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
            nullptr,
            OPEN_EXISTING,
            FILE_ATTRIBUTE_NORMAL,
            nullptr
        ));
        if (file.valid()) {
            LARGE_INTEGER fileSize = {};
            const bool sizeOk = GetFileSizeEx(file.handle, &fileSize) &&
                fileSize.QuadPart > static_cast<LONGLONG>(sizeof(PsoLibraryFileHeader)) &&
                fileSize.QuadPart <= static_cast<LONGLONG>(sizeof(PsoLibraryFileHeader) + kMaxPsoLibraryBytes);

            std::vector<uint8_t> raw;
            bool validBlob = false;
            if (sizeOk) {
                raw.resize(static_cast<size_t>(fileSize.QuadPart));
                if (readAll(file.handle, raw.data(), raw.size())) {
                    PsoLibraryFileHeader hdr = {};
                    std::memcpy(&hdr, raw.data(), sizeof(hdr));
                    const size_t payloadSize = raw.size() - sizeof(PsoLibraryFileHeader);
                    const uint8_t* payloadPtr = raw.data() + sizeof(PsoLibraryFileHeader);
                    if (hdr.magic == kPsoLibraryMagic &&
                        hdr.version == kPsoLibraryVersion &&
                        hdr.payloadSize == static_cast<uint64_t>(payloadSize) &&
                        computeFnv1a64(payloadPtr, payloadSize) == hdr.payloadHash) {
                        validBlob = true;
                    }
                }
            }
            file.reset();

            if (!validBlob) {
                DeleteFileW(filePath.c_str());
                globalTelemetry().discards.fetch_add(1, std::memory_order_relaxed);
                if (isStatsEnabled()) {
                    std::printf(
                        "[SKIKO_PSO_CACHE] discard_corrupt tag=%s file=%s\n",
                        tagUtf8.c_str(),
                        wideToUtf8(filePath).c_str()
                    );
                    std::fflush(stdout);
                }
            } else {
                // Keep raw stored in initialBlob BEFORE calling CreatePipelineLibrary so its
                // data pointer stays stable and valid for the entire lifetime of library.
                initialBlob = std::move(raw);
                const uint8_t* payloadPtr = initialBlob.data() + sizeof(PsoLibraryFileHeader);
                const SIZE_T payloadSize = initialBlob.size() - sizeof(PsoLibraryFileHeader);
                ComPtr<ID3D12PipelineLibrary> loadedLib;
                const HRESULT hr = device1->CreatePipelineLibrary(
                    payloadPtr,
                    payloadSize,
                    IID_PPV_ARGS(&loadedLib)
                );
                if (SUCCEEDED(hr) && loadedLib) {
                    library = std::move(loadedLib);
                    loadedFromDisk = true;
                    loadedPayloadBytes = payloadSize;
                } else {
                    initialBlob.clear();
                    initialBlob.shrink_to_fit();
                    DeleteFileW(filePath.c_str());
                    globalTelemetry().discards.fetch_add(1, std::memory_order_relaxed);
                    if (isStatsEnabled()) {
                        std::printf(
                            "[SKIKO_PSO_CACHE] discard_stale tag=%s hr=0x%08lx file=%s\n",
                            tagUtf8.c_str(),
                            static_cast<unsigned long>(hr),
                            wideToUtf8(filePath).c_str()
                        );
                        std::fflush(stdout);
                    }
                }
            }
        }

        if (!library) {
            ComPtr<ID3D12PipelineLibrary> emptyLib;
            const HRESULT hr = device1->CreatePipelineLibrary(nullptr, 0, IID_PPV_ARGS(&emptyLib));
            if (FAILED(hr) || !emptyLib) {
                return false;
            }
            library = std::move(emptyLib);
        }

        if (isStatsEnabled()) {
            std::printf(
                "[SKIKO_PSO_CACHE] init tag=%s status=%s bytes=%zu file=%s\n",
                tagUtf8.c_str(),
                loadedFromDisk ? "loaded" : "empty",
                loadedPayloadBytes,
                wideToUtf8(filePath).c_str()
            );
            std::fflush(stdout);
        }
        return true;
    }

    void shutdownAndFlush() {
        Win32AsyncDiskWriter& writer = getAsyncDiskWriter();
        writer.cancelDebounced(this);

        std::shared_ptr<const std::vector<uint8_t>> finalSnapshot;
        uint64_t finalSeq = 0;
        uint64_t hitsSnap = 0;
        uint64_t missesSnap = 0;
        uint64_t storesSnap = 0;
        uint64_t savesSnap = 0;
        {
            std::lock_guard<std::mutex> lock(mu);
            shuttingDown = true;
            if (dirty && library) {
                finalSnapshot = serializeLocked();
                finalSeq = saveSeq.fetch_add(1, std::memory_order_relaxed);
            }
            hitsSnap = hits;
            missesSnap = misses;
            storesSnap = stores;
            savesSnap = saves;
            // Release COM library BEFORE freeing initialBlob and before inner ID3D12Device releases.
            library.Reset();
            device1.Reset();
            initialBlob.clear();
            initialBlob.shrink_to_fit();
        }

        if (finalSnapshot && !finalSnapshot->empty()) {
            writer.enqueueFileWrite(
                cacheDir,
                L"pso_library",
                L".bin",
                finalSeq,
                finalSnapshot,
                /*critical=*/true
            );
            if (isStatsEnabled()) {
                std::printf(
                    "[SKIKO_PSO_CACHE] shutdown_save tag=%s bytes=%zu hits=%llu misses=%llu stores=%llu saves=%llu\n",
                    tagUtf8.c_str(),
                    finalSnapshot->size(),
                    static_cast<unsigned long long>(hitsSnap),
                    static_cast<unsigned long long>(missesSnap),
                    static_cast<unsigned long long>(storesSnap),
                    static_cast<unsigned long long>(savesSnap)
                );
                std::fflush(stdout);
            }
        }

        // Wait for all queued shader/DXBC/PSO disk writes so immediate context recreation sees them.
        writer.drain();
    }
};

void schedulePsoLibraryFlush(const std::shared_ptr<PsoLibraryState>& state) {
    std::weak_ptr<PsoLibraryState> weakState = state;
    getAsyncDiskWriter().scheduleDebounced(
        state.get(),
        kDebounceSaveDelayMs,
        [weakState]() {
            auto s = weakState.lock();
            if (!s) {
                return;
            }
            LARGE_INTEGER freq = {};
            LARGE_INTEGER t0 = {};
            LARGE_INTEGER t1 = {};
            const bool stats = isStatsEnabled();
            if (stats) {
                QueryPerformanceFrequency(&freq);
                QueryPerformanceCounter(&t0);
            }

            std::shared_ptr<const std::vector<uint8_t>> snapshot;
            uint64_t seq = 0;
            uint64_t hitsSnap = 0;
            uint64_t missesSnap = 0;
            uint64_t storesSnap = 0;
            uint64_t savesSnap = 0;
            {
                std::lock_guard<std::mutex> lock(s->mu);
                if (s->shuttingDown || !s->dirty || !s->library) {
                    return;
                }
                snapshot = s->serializeLocked();
                seq = s->saveSeq.fetch_add(1, std::memory_order_relaxed);
                hitsSnap = s->hits;
                missesSnap = s->misses;
                storesSnap = s->stores;
                savesSnap = s->saves;
            }

            if (snapshot && !snapshot->empty()) {
                const void* chunks[1] = { snapshot->data() };
                const size_t sizes[1] = { snapshot->size() };
                writeAtomicFileChunks(s->cacheDir, L"pso_library", L".bin", seq, chunks, sizes, 1);
                if (stats) {
                    QueryPerformanceCounter(&t1);
                    std::printf(
                        "[SKIKO_PSO_CACHE] save tag=%s bytes=%zu ms=%.3f hits=%llu misses=%llu stores=%llu saves=%llu\n",
                        s->tagUtf8.c_str(),
                        snapshot->size(),
                        elapsedMs(t0, t1, freq),
                        static_cast<unsigned long long>(hitsSnap),
                        static_cast<unsigned long long>(missesSnap),
                        static_cast<unsigned long long>(storesSnap),
                        static_cast<unsigned long long>(savesSnap)
                    );
                    std::fflush(stdout);
                }
            }
        }
    );
}

class SkikoPsoCachingD3D12Device final : public ID3D12Device {
public:
    SkikoPsoCachingD3D12Device(
        ComPtr<ID3D12Device> inner,
        std::shared_ptr<PsoLibraryState> state
    )
        : inner_(std::move(inner)), state_(std::move(state)) {}

    // IUnknown
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID riid, void** ppvObject) override {
        if (ppvObject == nullptr) {
            return E_POINTER;
        }
        if (riid == __uuidof(IUnknown) ||
            riid == __uuidof(ID3D12Object) ||
            riid == __uuidof(ID3D12Device)) {
            *ppvObject = static_cast<ID3D12Device*>(this);
            AddRef();
            return S_OK;
        }
        return inner_->QueryInterface(riid, ppvObject);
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

    // ID3D12Object
    HRESULT STDMETHODCALLTYPE GetPrivateData(REFGUID guid, UINT* pDataSize, void* pData) override {
        return inner_->GetPrivateData(guid, pDataSize, pData);
    }

    HRESULT STDMETHODCALLTYPE SetPrivateData(REFGUID guid, UINT DataSize, const void* pData) override {
        return inner_->SetPrivateData(guid, DataSize, pData);
    }

    HRESULT STDMETHODCALLTYPE SetPrivateDataInterface(REFGUID guid, const IUnknown* pData) override {
        return inner_->SetPrivateDataInterface(guid, pData);
    }

    HRESULT STDMETHODCALLTYPE SetName(LPCWSTR Name) override {
        return inner_->SetName(Name);
    }

    // ID3D12Device
    UINT STDMETHODCALLTYPE GetNodeCount() override {
        return inner_->GetNodeCount();
    }

    HRESULT STDMETHODCALLTYPE CreateCommandQueue(
        const D3D12_COMMAND_QUEUE_DESC* pDesc,
        REFIID riid,
        void** ppCommandQueue
    ) override {
        return inner_->CreateCommandQueue(pDesc, riid, ppCommandQueue);
    }

    HRESULT STDMETHODCALLTYPE CreateCommandAllocator(
        D3D12_COMMAND_LIST_TYPE type,
        REFIID riid,
        void** ppCommandAllocator
    ) override {
        return inner_->CreateCommandAllocator(type, riid, ppCommandAllocator);
    }

    HRESULT STDMETHODCALLTYPE CreateGraphicsPipelineState(
        const D3D12_GRAPHICS_PIPELINE_STATE_DESC* pDesc,
        REFIID riid,
        void** ppPipelineState
    ) override {
        if (pDesc == nullptr || ppPipelineState == nullptr || !state_ ||
            (pDesc->CachedPSO.pCachedBlob != nullptr && pDesc->CachedPSO.CachedBlobSizeInBytes > 0)) {
            return inner_->CreateGraphicsPipelineState(pDesc, riid, ppPipelineState);
        }

        std::wstring keyName;
        if (!computeGraphicsPsoKey(*pDesc, keyName)) {
            return inner_->CreateGraphicsPipelineState(pDesc, riid, ppPipelineState);
        }

        LARGE_INTEGER freq = {};
        LARGE_INTEGER t0 = {};
        LARGE_INTEGER t1 = {};
        const bool stats = isStatsEnabled();
        if (stats) {
            QueryPerformanceFrequency(&freq);
            QueryPerformanceCounter(&t0);
        }

        bool hit = false;
        HRESULT hitHr = S_OK;
        uint64_t hitH = 0;
        uint64_t hitM = 0;
        uint64_t hitS = 0;
        {
            std::lock_guard<std::mutex> lock(state_->mu);
            if (!state_->shuttingDown && state_->library) {
                *ppPipelineState = nullptr;
                const HRESULT loadHr = state_->library->LoadGraphicsPipeline(
                    keyName.c_str(), pDesc, riid, ppPipelineState
                );
                if (SUCCEEDED(loadHr) && *ppPipelineState != nullptr) {
                    ++state_->hits;
                    globalTelemetry().hits.fetch_add(1, std::memory_order_relaxed);
                    hit = true;
                    hitHr = loadHr;
                    hitH = state_->hits;
                    hitM = state_->misses;
                    hitS = state_->stores;
                } else if (isStaleLibraryHResult(loadHr)) {
                    state_->resetToEmptyLibraryLocked("discard_runtime_stale", loadHr);
                } else if (loadHr != E_INVALIDARG) {
                    globalTelemetry().loadErrors.fetch_add(1, std::memory_order_relaxed);
                }
            }
        }
        if (hit) {
            if (stats) {
                QueryPerformanceCounter(&t1);
                std::printf(
                    "[SKIKO_PSO_CACHE] hit_graphics tag=%s key=%s ms=%.3f hits=%llu misses=%llu stores=%llu\n",
                    state_->tagUtf8.c_str(),
                    wideToUtf8(keyName).c_str(),
                    elapsedMs(t0, t1, freq),
                    static_cast<unsigned long long>(hitH),
                    static_cast<unsigned long long>(hitM),
                    static_cast<unsigned long long>(hitS)
                );
                std::fflush(stdout);
            }
            return hitHr;
        }

        // Cache miss: create PSO on the real device WITHOUT holding state_->mu.
        *ppPipelineState = nullptr;
        const HRESULT createHr = inner_->CreateGraphicsPipelineState(pDesc, riid, ppPipelineState);
        if (stats) {
            QueryPerformanceCounter(&t1);
        }

        bool scheduleSave = false;
        uint64_t h = 0;
        uint64_t m = 0;
        uint64_t s = 0;

        if (SUCCEEDED(createHr) && *ppPipelineState != nullptr) {
            ComPtr<ID3D12PipelineState> pso;
            if (riid == __uuidof(ID3D12PipelineState)) {
                pso = static_cast<ID3D12PipelineState*>(*ppPipelineState);
            } else {
                static_cast<IUnknown*>(*ppPipelineState)->QueryInterface(IID_PPV_ARGS(&pso));
            }
            {
                std::lock_guard<std::mutex> lock(state_->mu);
                ++state_->misses;
                globalTelemetry().misses.fetch_add(1, std::memory_order_relaxed);
                if (pso && !state_->shuttingDown && state_->library) {
                    const HRESULT storeHr = state_->library->StorePipeline(keyName.c_str(), pso.Get());
                    if (SUCCEEDED(storeHr)) {
                        ++state_->stores;
                        globalTelemetry().stores.fetch_add(1, std::memory_order_relaxed);
                        state_->dirty = true;
                        scheduleSave = true;
                    }
                }
                h = state_->hits;
                m = state_->misses;
                s = state_->stores;
            }
            if (scheduleSave) {
                schedulePsoLibraryFlush(state_);
            }
            if (stats) {
                std::printf(
                    "[SKIKO_PSO_CACHE] miss_graphics tag=%s key=%s ms=%.3f hits=%llu misses=%llu stores=%llu\n",
                    state_->tagUtf8.c_str(),
                    wideToUtf8(keyName).c_str(),
                    elapsedMs(t0, t1, freq),
                    static_cast<unsigned long long>(h),
                    static_cast<unsigned long long>(m),
                    static_cast<unsigned long long>(s)
                );
                std::fflush(stdout);
            }
        } else {
            std::lock_guard<std::mutex> lock(state_->mu);
            ++state_->misses;
            globalTelemetry().misses.fetch_add(1, std::memory_order_relaxed);
        }

        return createHr;
    }

    HRESULT STDMETHODCALLTYPE CreateComputePipelineState(
        const D3D12_COMPUTE_PIPELINE_STATE_DESC* pDesc,
        REFIID riid,
        void** ppPipelineState
    ) override {
        if (pDesc == nullptr || ppPipelineState == nullptr || !state_ ||
            (pDesc->CachedPSO.pCachedBlob != nullptr && pDesc->CachedPSO.CachedBlobSizeInBytes > 0)) {
            return inner_->CreateComputePipelineState(pDesc, riid, ppPipelineState);
        }

        std::wstring keyName;
        if (!computeComputePsoKey(*pDesc, keyName)) {
            return inner_->CreateComputePipelineState(pDesc, riid, ppPipelineState);
        }

        LARGE_INTEGER freq = {};
        LARGE_INTEGER t0 = {};
        LARGE_INTEGER t1 = {};
        const bool stats = isStatsEnabled();
        if (stats) {
            QueryPerformanceFrequency(&freq);
            QueryPerformanceCounter(&t0);
        }

        bool hit = false;
        HRESULT hitHr = S_OK;
        uint64_t hitH = 0;
        uint64_t hitM = 0;
        uint64_t hitS = 0;
        {
            std::lock_guard<std::mutex> lock(state_->mu);
            if (!state_->shuttingDown && state_->library) {
                *ppPipelineState = nullptr;
                const HRESULT loadHr = state_->library->LoadComputePipeline(
                    keyName.c_str(), pDesc, riid, ppPipelineState
                );
                if (SUCCEEDED(loadHr) && *ppPipelineState != nullptr) {
                    ++state_->hits;
                    globalTelemetry().hits.fetch_add(1, std::memory_order_relaxed);
                    hit = true;
                    hitHr = loadHr;
                    hitH = state_->hits;
                    hitM = state_->misses;
                    hitS = state_->stores;
                } else if (isStaleLibraryHResult(loadHr)) {
                    state_->resetToEmptyLibraryLocked("discard_runtime_stale", loadHr);
                } else if (loadHr != E_INVALIDARG) {
                    globalTelemetry().loadErrors.fetch_add(1, std::memory_order_relaxed);
                }
            }
        }
        if (hit) {
            if (stats) {
                QueryPerformanceCounter(&t1);
                std::printf(
                    "[SKIKO_PSO_CACHE] hit_compute tag=%s key=%s ms=%.3f hits=%llu misses=%llu stores=%llu\n",
                    state_->tagUtf8.c_str(),
                    wideToUtf8(keyName).c_str(),
                    elapsedMs(t0, t1, freq),
                    static_cast<unsigned long long>(hitH),
                    static_cast<unsigned long long>(hitM),
                    static_cast<unsigned long long>(hitS)
                );
                std::fflush(stdout);
            }
            return hitHr;
        }

        *ppPipelineState = nullptr;
        const HRESULT createHr = inner_->CreateComputePipelineState(pDesc, riid, ppPipelineState);
        if (stats) {
            QueryPerformanceCounter(&t1);
        }

        bool scheduleSave = false;
        uint64_t h = 0;
        uint64_t m = 0;
        uint64_t s = 0;

        if (SUCCEEDED(createHr) && *ppPipelineState != nullptr) {
            ComPtr<ID3D12PipelineState> pso;
            if (riid == __uuidof(ID3D12PipelineState)) {
                pso = static_cast<ID3D12PipelineState*>(*ppPipelineState);
            } else {
                static_cast<IUnknown*>(*ppPipelineState)->QueryInterface(IID_PPV_ARGS(&pso));
            }
            {
                std::lock_guard<std::mutex> lock(state_->mu);
                ++state_->misses;
                globalTelemetry().misses.fetch_add(1, std::memory_order_relaxed);
                if (pso && !state_->shuttingDown && state_->library) {
                    const HRESULT storeHr = state_->library->StorePipeline(keyName.c_str(), pso.Get());
                    if (SUCCEEDED(storeHr)) {
                        ++state_->stores;
                        globalTelemetry().stores.fetch_add(1, std::memory_order_relaxed);
                        state_->dirty = true;
                        scheduleSave = true;
                    }
                }
                h = state_->hits;
                m = state_->misses;
                s = state_->stores;
            }
            if (scheduleSave) {
                schedulePsoLibraryFlush(state_);
            }
            if (stats) {
                std::printf(
                    "[SKIKO_PSO_CACHE] miss_compute tag=%s key=%s ms=%.3f hits=%llu misses=%llu stores=%llu\n",
                    state_->tagUtf8.c_str(),
                    wideToUtf8(keyName).c_str(),
                    elapsedMs(t0, t1, freq),
                    static_cast<unsigned long long>(h),
                    static_cast<unsigned long long>(m),
                    static_cast<unsigned long long>(s)
                );
                std::fflush(stdout);
            }
        } else {
            std::lock_guard<std::mutex> lock(state_->mu);
            ++state_->misses;
            globalTelemetry().misses.fetch_add(1, std::memory_order_relaxed);
        }

        return createHr;
    }

    HRESULT STDMETHODCALLTYPE CreateCommandList(
        UINT nodeMask,
        D3D12_COMMAND_LIST_TYPE type,
        ID3D12CommandAllocator* pCommandAllocator,
        ID3D12PipelineState* pInitialState,
        REFIID riid,
        void** ppCommandList
    ) override {
        return inner_->CreateCommandList(nodeMask, type, pCommandAllocator, pInitialState, riid, ppCommandList);
    }

    HRESULT STDMETHODCALLTYPE CheckFeatureSupport(
        D3D12_FEATURE Feature,
        void* pFeatureSupportData,
        UINT FeatureSupportDataSize
    ) override {
        return inner_->CheckFeatureSupport(Feature, pFeatureSupportData, FeatureSupportDataSize);
    }

    HRESULT STDMETHODCALLTYPE CreateDescriptorHeap(
        const D3D12_DESCRIPTOR_HEAP_DESC* pDescriptorHeapDesc,
        REFIID riid,
        void** ppvHeap
    ) override {
        return inner_->CreateDescriptorHeap(pDescriptorHeapDesc, riid, ppvHeap);
    }

    UINT STDMETHODCALLTYPE GetDescriptorHandleIncrementSize(
        D3D12_DESCRIPTOR_HEAP_TYPE DescriptorHeapType
    ) override {
        return inner_->GetDescriptorHandleIncrementSize(DescriptorHeapType);
    }

    HRESULT STDMETHODCALLTYPE CreateRootSignature(
        UINT nodeMask,
        const void* pBlobWithRootSignature,
        SIZE_T blobLengthInBytes,
        REFIID riid,
        void** ppvRootSignature
    ) override {
        const HRESULT hr = inner_->CreateRootSignature(
            nodeMask, pBlobWithRootSignature, blobLengthInBytes, riid, ppvRootSignature
        );
        if (SUCCEEDED(hr) &&
            ppvRootSignature != nullptr &&
            *ppvRootSignature != nullptr &&
            pBlobWithRootSignature != nullptr &&
            blobLengthInBytes > 0) {
            ComPtr<ID3D12Object> obj;
            if (riid == __uuidof(ID3D12RootSignature) ||
                riid == __uuidof(ID3D12DeviceChild) ||
                riid == __uuidof(ID3D12Object)) {
                obj = static_cast<ID3D12Object*>(*ppvRootSignature);
            } else {
                static_cast<IUnknown*>(*ppvRootSignature)->QueryInterface(IID_PPV_ARGS(&obj));
            }
            if (obj) {
                const RootSigHash rsHash = computeRootSigHash(nodeMask, pBlobWithRootSignature, blobLengthInBytes);
                obj->SetPrivateData(kSkikoRootSigHashGuid, sizeof(rsHash), &rsHash);
            }
        }
        return hr;
    }

    void STDMETHODCALLTYPE CreateConstantBufferView(
        const D3D12_CONSTANT_BUFFER_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateConstantBufferView(pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateShaderResourceView(
        ID3D12Resource* pResource,
        const D3D12_SHADER_RESOURCE_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateShaderResourceView(pResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateUnorderedAccessView(
        ID3D12Resource* pResource,
        ID3D12Resource* pCounterResource,
        const D3D12_UNORDERED_ACCESS_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateUnorderedAccessView(pResource, pCounterResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateRenderTargetView(
        ID3D12Resource* pResource,
        const D3D12_RENDER_TARGET_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateRenderTargetView(pResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateDepthStencilView(
        ID3D12Resource* pResource,
        const D3D12_DEPTH_STENCIL_VIEW_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateDepthStencilView(pResource, pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CreateSampler(
        const D3D12_SAMPLER_DESC* pDesc,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptor
    ) override {
        inner_->CreateSampler(pDesc, DestDescriptor);
    }

    void STDMETHODCALLTYPE CopyDescriptors(
        UINT NumDestDescriptorRanges,
        const D3D12_CPU_DESCRIPTOR_HANDLE* pDestDescriptorRangeStarts,
        const UINT* pDestDescriptorRangeSizes,
        UINT NumSrcDescriptorRanges,
        const D3D12_CPU_DESCRIPTOR_HANDLE* pSrcDescriptorRangeStarts,
        const UINT* pSrcDescriptorRangeSizes,
        D3D12_DESCRIPTOR_HEAP_TYPE DescriptorHeapsType
    ) override {
        inner_->CopyDescriptors(
            NumDestDescriptorRanges,
            pDestDescriptorRangeStarts,
            pDestDescriptorRangeSizes,
            NumSrcDescriptorRanges,
            pSrcDescriptorRangeStarts,
            pSrcDescriptorRangeSizes,
            DescriptorHeapsType
        );
    }

    void STDMETHODCALLTYPE CopyDescriptorsSimple(
        UINT NumDescriptors,
        D3D12_CPU_DESCRIPTOR_HANDLE DestDescriptorRangeStart,
        D3D12_CPU_DESCRIPTOR_HANDLE SrcDescriptorRangeStart,
        D3D12_DESCRIPTOR_HEAP_TYPE DescriptorHeapsType
    ) override {
        inner_->CopyDescriptorsSimple(
            NumDescriptors,
            DestDescriptorRangeStart,
            SrcDescriptorRangeStart,
            DescriptorHeapsType
        );
    }

#if defined(_MSC_VER) || !defined(_WIN32)
    D3D12_RESOURCE_ALLOCATION_INFO STDMETHODCALLTYPE GetResourceAllocationInfo(
        UINT visibleMask,
        UINT numResourceDescs,
        const D3D12_RESOURCE_DESC* pResourceDescs
    ) override {
        return inner_->GetResourceAllocationInfo(visibleMask, numResourceDescs, pResourceDescs);
    }
#else
    D3D12_RESOURCE_ALLOCATION_INFO* STDMETHODCALLTYPE GetResourceAllocationInfo(
        D3D12_RESOURCE_ALLOCATION_INFO* RetVal,
        UINT visibleMask,
        UINT numResourceDescs,
        const D3D12_RESOURCE_DESC* pResourceDescs
    ) override {
        return inner_->GetResourceAllocationInfo(RetVal, visibleMask, numResourceDescs, pResourceDescs);
    }
#endif

#if defined(_MSC_VER) || !defined(_WIN32)
    D3D12_HEAP_PROPERTIES STDMETHODCALLTYPE GetCustomHeapProperties(
        UINT nodeMask,
        D3D12_HEAP_TYPE heapType
    ) override {
        return inner_->GetCustomHeapProperties(nodeMask, heapType);
    }
#else
    D3D12_HEAP_PROPERTIES* STDMETHODCALLTYPE GetCustomHeapProperties(
        D3D12_HEAP_PROPERTIES* RetVal,
        UINT nodeMask,
        D3D12_HEAP_TYPE heapType
    ) override {
        return inner_->GetCustomHeapProperties(RetVal, nodeMask, heapType);
    }
#endif

    HRESULT STDMETHODCALLTYPE CreateCommittedResource(
        const D3D12_HEAP_PROPERTIES* pHeapProperties,
        D3D12_HEAP_FLAGS HeapFlags,
        const D3D12_RESOURCE_DESC* pDesc,
        D3D12_RESOURCE_STATES InitialResourceState,
        const D3D12_CLEAR_VALUE* pOptimizedClearValue,
        REFIID riidResource,
        void** ppvResource
    ) override {
        return inner_->CreateCommittedResource(
            pHeapProperties,
            HeapFlags,
            pDesc,
            InitialResourceState,
            pOptimizedClearValue,
            riidResource,
            ppvResource
        );
    }

    HRESULT STDMETHODCALLTYPE CreateHeap(
        const D3D12_HEAP_DESC* pDesc,
        REFIID riid,
        void** ppvHeap
    ) override {
        return inner_->CreateHeap(pDesc, riid, ppvHeap);
    }

    HRESULT STDMETHODCALLTYPE CreatePlacedResource(
        ID3D12Heap* pHeap,
        UINT64 HeapOffset,
        const D3D12_RESOURCE_DESC* pDesc,
        D3D12_RESOURCE_STATES InitialState,
        const D3D12_CLEAR_VALUE* pOptimizedClearValue,
        REFIID riid,
        void** ppvResource
    ) override {
        return inner_->CreatePlacedResource(
            pHeap,
            HeapOffset,
            pDesc,
            InitialState,
            pOptimizedClearValue,
            riid,
            ppvResource
        );
    }

    HRESULT STDMETHODCALLTYPE CreateReservedResource(
        const D3D12_RESOURCE_DESC* pDesc,
        D3D12_RESOURCE_STATES InitialState,
        const D3D12_CLEAR_VALUE* pOptimizedClearValue,
        REFIID riid,
        void** ppvResource
    ) override {
        return inner_->CreateReservedResource(
            pDesc,
            InitialState,
            pOptimizedClearValue,
            riid,
            ppvResource
        );
    }

    HRESULT STDMETHODCALLTYPE CreateSharedHandle(
        ID3D12DeviceChild* pObject,
        const SECURITY_ATTRIBUTES* pAttributes,
        DWORD Access,
        LPCWSTR Name,
        HANDLE* pHandle
    ) override {
        return inner_->CreateSharedHandle(pObject, pAttributes, Access, Name, pHandle);
    }

    HRESULT STDMETHODCALLTYPE OpenSharedHandle(
        HANDLE NTHandle,
        REFIID riid,
        void** ppvObj
    ) override {
        return inner_->OpenSharedHandle(NTHandle, riid, ppvObj);
    }

    HRESULT STDMETHODCALLTYPE OpenSharedHandleByName(
        LPCWSTR Name,
        DWORD Access,
        HANDLE* pNTHandle
    ) override {
        return inner_->OpenSharedHandleByName(Name, Access, pNTHandle);
    }

    HRESULT STDMETHODCALLTYPE MakeResident(
        UINT NumObjects,
        ID3D12Pageable* const* ppObjects
    ) override {
        return inner_->MakeResident(NumObjects, ppObjects);
    }

    HRESULT STDMETHODCALLTYPE Evict(
        UINT NumObjects,
        ID3D12Pageable* const* ppObjects
    ) override {
        return inner_->Evict(NumObjects, ppObjects);
    }

    HRESULT STDMETHODCALLTYPE CreateFence(
        UINT64 InitialValue,
        D3D12_FENCE_FLAGS Flags,
        REFIID riid,
        void** ppFence
    ) override {
        return inner_->CreateFence(InitialValue, Flags, riid, ppFence);
    }

    HRESULT STDMETHODCALLTYPE GetDeviceRemovedReason() override {
        return inner_->GetDeviceRemovedReason();
    }

    void STDMETHODCALLTYPE GetCopyableFootprints(
        const D3D12_RESOURCE_DESC* pResourceDesc,
        UINT FirstSubresource,
        UINT NumSubresources,
        UINT64 BaseOffset,
        D3D12_PLACED_SUBRESOURCE_FOOTPRINT* pLayouts,
        UINT* pNumRows,
        UINT64* pRowSizeInBytes,
        UINT64* pTotalBytes
    ) override {
        inner_->GetCopyableFootprints(
            pResourceDesc,
            FirstSubresource,
            NumSubresources,
            BaseOffset,
            pLayouts,
            pNumRows,
            pRowSizeInBytes,
            pTotalBytes
        );
    }

    HRESULT STDMETHODCALLTYPE CreateQueryHeap(
        const D3D12_QUERY_HEAP_DESC* pDesc,
        REFIID riid,
        void** ppvHeap
    ) override {
        return inner_->CreateQueryHeap(pDesc, riid, ppvHeap);
    }

    HRESULT STDMETHODCALLTYPE SetStablePowerState(BOOL Enable) override {
        return inner_->SetStablePowerState(Enable);
    }

    HRESULT STDMETHODCALLTYPE CreateCommandSignature(
        const D3D12_COMMAND_SIGNATURE_DESC* pDesc,
        ID3D12RootSignature* pRootSignature,
        REFIID riid,
        void** ppvCommandSignature
    ) override {
        return inner_->CreateCommandSignature(pDesc, pRootSignature, riid, ppvCommandSignature);
    }

    void STDMETHODCALLTYPE GetResourceTiling(
        ID3D12Resource* pTiledResource,
        UINT* pNumTilesForEntireResource,
        D3D12_PACKED_MIP_INFO* pPackedMipDesc,
        D3D12_TILE_SHAPE* pStandardTileShapeForNonPackedMips,
        UINT* pNumSubresourceTilings,
        UINT FirstSubresourceTilingToGet,
        D3D12_SUBRESOURCE_TILING* pSubresourceTilingsForNonPackedMips
    ) override {
        inner_->GetResourceTiling(
            pTiledResource,
            pNumTilesForEntireResource,
            pPackedMipDesc,
            pStandardTileShapeForNonPackedMips,
            pNumSubresourceTilings,
            FirstSubresourceTilingToGet,
            pSubresourceTilingsForNonPackedMips
        );
    }

#if defined(_MSC_VER) || !defined(_WIN32)
    LUID STDMETHODCALLTYPE GetAdapterLuid() override {
        return inner_->GetAdapterLuid();
    }
#else
    LUID* STDMETHODCALLTYPE GetAdapterLuid(LUID* RetVal) override {
        return inner_->GetAdapterLuid(RetVal);
    }
#endif

private:
    ~SkikoPsoCachingD3D12Device() {
        if (state_) {
            state_->shutdownAndFlush();
        }
    }

    std::atomic<ULONG> refCount_{1};
    ComPtr<ID3D12Device> inner_;
    std::shared_ptr<PsoLibraryState> state_;
};

} // namespace

ID3D12Device* wrapD3D12DeviceWithPsoCache(ID3D12Device* rawDevice, const std::wstring& cacheTag) {
    if (rawDevice == nullptr || isShaderCacheDisabled()) {
        return nullptr;
    }

    const std::wstring rootDir = resolveCacheRootDir();
    if (rootDir.empty()) {
        return nullptr;
    }

    const std::wstring cacheDir = joinPath(rootDir, cacheTag.empty() ? L"d3d12" : cacheTag);
    if (!ensureDirectoryTree(cacheDir)) {
        return nullptr;
    }

    ComPtr<ID3D12Device1> device1;
    if (FAILED(rawDevice->QueryInterface(IID_PPV_ARGS(&device1))) || !device1) {
        return nullptr;
    }

    auto state = std::make_shared<PsoLibraryState>();
    state->cacheDir = cacheDir;
    state->filePath = joinPath(cacheDir, L"pso_library.bin");
    state->tagUtf8 = wideToUtf8(cacheTag.empty() ? L"d3d12" : cacheTag);
    state->device1 = std::move(device1);

    if (!state->initFromDisk()) {
        return nullptr;
    }

    ComPtr<ID3D12Device> innerRef(rawDevice);
    return new SkikoPsoCachingD3D12Device(std::move(innerRef), std::move(state));
}

void getPsoCacheTelemetry(PsoCacheTelemetry& out) {
    GlobalPsoTelemetry& g = globalTelemetry();
    out.hits = g.hits.load(std::memory_order_relaxed);
    out.misses = g.misses.load(std::memory_order_relaxed);
    out.stores = g.stores.load(std::memory_order_relaxed);
    out.saves = g.saves.load(std::memory_order_relaxed);
    out.loadErrors = g.loadErrors.load(std::memory_order_relaxed);
    out.discards = g.discards.load(std::memory_order_relaxed);
}

void resetPsoCacheTelemetry() {
    GlobalPsoTelemetry& g = globalTelemetry();
    g.hits.store(0, std::memory_order_relaxed);
    g.misses.store(0, std::memory_order_relaxed);
    g.stores.store(0, std::memory_order_relaxed);
    g.saves.store(0, std::memory_order_relaxed);
    g.loadErrors.store(0, std::memory_order_relaxed);
    g.discards.store(0, std::memory_order_relaxed);
}

} // namespace skiko::win32cache

#endif // defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

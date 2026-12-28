#include "common.h"

#if defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

#include "Win32D3DPsoCache.hh"
#include "Win32ShaderCacheCommon.hh"
#include "ganesh/GrDirectContext.h"
#include "SkSurface.h"
#include "include/gpu/ganesh/SkSurfaceGanesh.h"

#include <Windows.h>
#include <wrl/client.h>
#include <d3d12.h>
#include <d3d12sdklayers.h>
#include <dxgi1_4.h>
#include <dxgi1_5.h>
#include <dxgi1_6.h>
#include <dcomp.h>

#include <algorithm>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

namespace {

using Microsoft::WRL::ComPtr;

constexpr uint32_t kBufferCount = 3;
constexpr DXGI_FORMAT kSwapChainFormat = DXGI_FORMAT_B8G8R8A8_UNORM;
constexpr D3D_FEATURE_LEVEL kMinFeatureLevel = D3D_FEATURE_LEVEL_12_0;
constexpr D3D_FEATURE_LEVEL kFeatureLevels[] = {
    D3D_FEATURE_LEVEL_12_1,
    D3D_FEATURE_LEVEL_12_0,
};

using PFN_DCompositionCreateDevice = HRESULT(WINAPI*)(
    IDXGIDevice* dxgiDevice,
    REFIID iid,
    void** dcompositionDevice
);

static PFN_DCompositionCreateDevice resolveDCompositionCreateDevice() {
    static std::once_flag onceFlag;
    static PFN_DCompositionCreateDevice fn = nullptr;
    std::call_once(onceFlag, []() {
        HMODULE dcomp = LoadLibraryW(L"dcomp.dll");
        if (dcomp != nullptr) {
            fn = reinterpret_cast<PFN_DCompositionCreateDevice>(
                GetProcAddress(dcomp, "DCompositionCreateDevice")
            );
        }
    });
    return fn;
}

static bool isD3D12DebugEnvEnabled() {
    wchar_t buf[8] = {};
    DWORD len = GetEnvironmentVariableW(L"SKIKO_D3D12_DEBUG", buf, static_cast<DWORD>(std::size(buf)));
    return len > 0 && (buf[0] == L'1' || buf[0] == L't' || buf[0] == L'T');
}

static void maybeEnableD3D12DebugLayer() {
    static std::once_flag onceFlag;
    std::call_once(onceFlag, []() {
        if (!isD3D12DebugEnvEnabled()) return;
        ComPtr<ID3D12Debug> debugController;
        if (SUCCEEDED(D3D12GetDebugInterface(IID_PPV_ARGS(&debugController))) && debugController) {
            debugController->EnableDebugLayer();
        }
    });
}

static bool isDeviceLostHResult(HRESULT hr) {
    return hr == DXGI_ERROR_DEVICE_REMOVED ||
           hr == DXGI_ERROR_DEVICE_RESET ||
           hr == DXGI_ERROR_DEVICE_HUNG ||
           hr == DXGI_ERROR_DRIVER_INTERNAL_ERROR;
}

static bool isSoftwareAdapterDesc(const DXGI_ADAPTER_DESC1& desc) {
    if ((desc.Flags & DXGI_ADAPTER_FLAG_SOFTWARE) != 0) {
        return true;
    }
    // Microsoft Basic Render Driver (WARP) vendor/device IDs.
    if (desc.VendorId == 0x1414 && desc.DeviceId == 0x008C) {
        return true;
    }
    return false;
}

static std::string wideToUtf8(const wchar_t* wstr) {
    if (!wstr || !wstr[0]) {
        return std::string();
    }
    int required = WideCharToMultiByte(CP_UTF8, 0, wstr, -1, nullptr, 0, nullptr, nullptr);
    if (required <= 1) {
        return std::string();
    }
    std::string utf8(static_cast<size_t>(required - 1), '\0');
    WideCharToMultiByte(CP_UTF8, 0, wstr, -1, utf8.data(), required, nullptr, nullptr);
    return utf8;
}

static DXGI_GPU_PREFERENCE toDxgiGpuPreference(KInt pref) {
    switch (pref) {
        case 0:
            return DXGI_GPU_PREFERENCE_UNSPECIFIED;
        case 1:
            return DXGI_GPU_PREFERENCE_MINIMUM_POWER;
        case 2:
        default:
            return DXGI_GPU_PREFERENCE_HIGH_PERFORMANCE;
    }
}

struct Win32Direct3DDevice {
    HWND hwnd = nullptr;
    ComPtr<IDXGIFactory4> factory;
    ComPtr<IDXGIAdapter1> adapter;
    ComPtr<ID3D12Device> device;
    ComPtr<ID3D12CommandQueue> queue;
    ComPtr<IDXGISwapChain3> swapChain;
    ComPtr<ID3D12Resource> buffers[kBufferCount];
    ComPtr<ID3D12Fence> fence;
    ComPtr<IDCompositionDevice> dcDevice;
    ComPtr<IDCompositionTarget> dcTarget;
    ComPtr<IDCompositionVisual> dcVisual;

    HANDLE fenceEvent = nullptr;
    uint64_t nextFenceValue = 1;
    uint64_t bufferFenceValues[kBufferCount] = {0, 0, 0};
    uint32_t currentBufferIndex = 0;

    uint32_t width = 1;
    uint32_t height = 1;
    UINT swapChainFlags = 0;
    bool transparentRequested = false;
    bool directCompositionActive = false;
    bool tearingSupported = false;
    bool tearingEnabled = false;
    bool deviceLost = false;
    HRESULT lastHResult = S_OK;

    std::string adapterName;
    uint64_t dedicatedVideoMemory = 0;
    uint32_t vendorId = 0;
    uint32_t deviceId = 0;
    D3D_FEATURE_LEVEL featureLevel = kMinFeatureLevel;

    ~Win32Direct3DDevice() {
        if (!deviceLost && queue && fence && fenceEvent) {
            waitForGpu();
        }
        for (uint32_t i = 0; i < kBufferCount; ++i) {
            buffers[i].Reset();
        }
        if (dcVisual) {
            dcVisual->SetContent(nullptr);
        }
        if (dcTarget) {
            dcTarget->SetRoot(nullptr);
        }
        if (dcDevice) {
            dcDevice->Commit();
        }
        dcVisual.Reset();
        dcTarget.Reset();
        dcDevice.Reset();
        swapChain.Reset();
        fence.Reset();
        if (fenceEvent != nullptr) {
            CloseHandle(fenceEvent);
            fenceEvent = nullptr;
        }
        queue.Reset();
        device.Reset();
        adapter.Reset();
        factory.Reset();
        skiko::win32cache::getAsyncDiskWriter().drain();
    }

    HRESULT recordFailure(HRESULT hr) {
        lastHResult = hr;
        if (isDeviceLostHResult(hr)) {
            deviceLost = true;
        }
        if (device) {
            HRESULT removedReason = device->GetDeviceRemovedReason();
            if (FAILED(removedReason)) {
                deviceLost = true;
                lastHResult = removedReason;
            }
        }
        return lastHResult;
    }

    bool checkDeviceLost() {
        if (deviceLost) {
            return true;
        }
        if (device) {
            HRESULT removedReason = device->GetDeviceRemovedReason();
            if (FAILED(removedReason)) {
                deviceLost = true;
                lastHResult = removedReason;
                return true;
            }
        }
        return false;
    }

    HRESULT waitForFenceValue(uint64_t targetValue) {
        if (targetValue == 0) {
            return S_OK;
        }
        if (deviceLost) {
            return FAILED(lastHResult) ? lastHResult : DXGI_ERROR_DEVICE_REMOVED;
        }
        if (!fence || !fenceEvent) {
            lastHResult = E_UNEXPECTED;
            return lastHResult;
        }

        UINT64 completed = fence->GetCompletedValue();
        if (completed == UINT64_MAX) {
            return recordFailure(DXGI_ERROR_DEVICE_REMOVED);
        }
        if (completed >= targetValue) {
            return S_OK;
        }
        if (checkDeviceLost()) {
            return FAILED(lastHResult) ? lastHResult : DXGI_ERROR_DEVICE_REMOVED;
        }

        HRESULT hr = fence->SetEventOnCompletion(targetValue, fenceEvent);
        if (FAILED(hr)) {
            return recordFailure(hr);
        }
        DWORD waitResult = WaitForSingleObjectEx(fenceEvent, INFINITE, FALSE);
        if (waitResult != WAIT_OBJECT_0) {
            HRESULT winErr = HRESULT_FROM_WIN32(GetLastError());
            lastHResult = FAILED(winErr) ? winErr : E_FAIL;
            return lastHResult;
        }
        if (fence->GetCompletedValue() == UINT64_MAX) {
            return recordFailure(DXGI_ERROR_DEVICE_REMOVED);
        }
        return S_OK;
    }

    HRESULT waitForGpu() {
        if (checkDeviceLost()) {
            return FAILED(lastHResult) ? lastHResult : DXGI_ERROR_DEVICE_REMOVED;
        }
        if (!queue || !fence || !fenceEvent) {
            return S_OK;
        }
        const uint64_t signalValue = nextFenceValue++;
        HRESULT hr = queue->Signal(fence.Get(), signalValue);
        if (FAILED(hr)) {
            return recordFailure(hr);
        }
        return waitForFenceValue(signalValue);
    }

    HRESULT initDirectCompositionSwapChain(uint32_t w, uint32_t h, ComPtr<IDXGISwapChain1>& outSwapChain) {
        PFN_DCompositionCreateDevice dcompCreate = resolveDCompositionCreateDevice();
        if (!dcompCreate) {
            return E_NOTIMPL;
        }

        DXGI_SWAP_CHAIN_DESC1 desc = {};
        desc.Width = w;
        desc.Height = h;
        desc.Format = kSwapChainFormat;
        desc.Stereo = FALSE;
        desc.SampleDesc.Count = 1;
        desc.SampleDesc.Quality = 0;
        desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
        desc.BufferCount = kBufferCount;
        desc.Scaling = DXGI_SCALING_STRETCH;
        desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
        desc.AlphaMode = DXGI_ALPHA_MODE_PREMULTIPLIED;
        // DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING is disallowed with CreateSwapChainForComposition.
        desc.Flags = 0;

        ComPtr<IDXGISwapChain1> sc1;
        HRESULT hr = factory->CreateSwapChainForComposition(queue.Get(), &desc, nullptr, &sc1);
        if (FAILED(hr)) {
            return hr;
        }

        ComPtr<IDCompositionDevice> newDcDevice;
        hr = dcompCreate(nullptr, IID_PPV_ARGS(&newDcDevice));
        if (FAILED(hr)) {
            return hr;
        }

        ComPtr<IDCompositionTarget> newDcTarget;
        hr = newDcDevice->CreateTargetForHwnd(hwnd, TRUE, &newDcTarget);
        if (FAILED(hr)) {
            return hr;
        }

        ComPtr<IDCompositionVisual> newDcVisual;
        hr = newDcDevice->CreateVisual(&newDcVisual);
        if (FAILED(hr)) {
            return hr;
        }

        hr = newDcVisual->SetContent(sc1.Get());
        if (FAILED(hr)) {
            return hr;
        }

        hr = newDcTarget->SetRoot(newDcVisual.Get());
        if (FAILED(hr)) {
            return hr;
        }

        hr = newDcDevice->Commit();
        if (FAILED(hr)) {
            return hr;
        }

        dcDevice = std::move(newDcDevice);
        dcTarget = std::move(newDcTarget);
        dcVisual = std::move(newDcVisual);
        outSwapChain = std::move(sc1);
        directCompositionActive = true;
        swapChainFlags = 0;
        tearingEnabled = false;
        return S_OK;
    }

    HRESULT initHwndSwapChain(uint32_t w, uint32_t h, ComPtr<IDXGISwapChain1>& outSwapChain) {
        UINT flags = tearingSupported ? DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING : 0;

        DXGI_SWAP_CHAIN_DESC1 desc = {};
        desc.Width = w;
        desc.Height = h;
        desc.Format = kSwapChainFormat;
        desc.Stereo = FALSE;
        desc.SampleDesc.Count = 1;
        desc.SampleDesc.Quality = 0;
        desc.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
        desc.BufferCount = kBufferCount;
        desc.Scaling = DXGI_SCALING_STRETCH;
        desc.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
        desc.AlphaMode = DXGI_ALPHA_MODE_IGNORE;
        desc.Flags = flags;

        ComPtr<IDXGISwapChain1> sc1;
        HRESULT hr = factory->CreateSwapChainForHwnd(queue.Get(), hwnd, &desc, nullptr, nullptr, &sc1);
        if (FAILED(hr) && flags != 0) {
            flags = 0;
            desc.Flags = 0;
            hr = factory->CreateSwapChainForHwnd(queue.Get(), hwnd, &desc, nullptr, nullptr, &sc1);
        }
        if (FAILED(hr)) {
            return hr;
        }

        outSwapChain = std::move(sc1);
        directCompositionActive = false;
        swapChainFlags = flags;
        tearingEnabled = (flags & DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING) != 0;
        return S_OK;
    }

    HRESULT acquireSwapChainBuffers() {
        for (uint32_t i = 0; i < kBufferCount; ++i) {
            buffers[i].Reset();
            HRESULT hr = swapChain->GetBuffer(i, IID_PPV_ARGS(&buffers[i]));
            if (FAILED(hr)) {
                return recordFailure(hr);
            }
        }
        currentBufferIndex = swapChain->GetCurrentBackBufferIndex();
        return S_OK;
    }

    int32_t acquireBackBufferIndex() {
        if (checkDeviceLost() || !swapChain) {
            return -1;
        }
        uint32_t idx = swapChain->GetCurrentBackBufferIndex();
        if (idx >= kBufferCount) {
            lastHResult = E_UNEXPECTED;
            return -1;
        }
        HRESULT hr = waitForFenceValue(bufferFenceValues[idx]);
        if (FAILED(hr)) {
            return -1;
        }
        currentBufferIndex = idx;
        return static_cast<int32_t>(idx);
    }

    HRESULT present(int32_t syncInterval) {
        if (checkDeviceLost()) {
            return FAILED(lastHResult) ? lastHResult : DXGI_ERROR_DEVICE_REMOVED;
        }
        if (!swapChain || !queue || !fence) {
            lastHResult = E_UNEXPECTED;
            return lastHResult;
        }

        UINT interval = static_cast<UINT>(std::clamp(syncInterval, 0, 4));
        UINT flags = (interval == 0 && tearingEnabled) ? DXGI_PRESENT_ALLOW_TEARING : 0;

        HRESULT hr = swapChain->Present(interval, flags);
        if (hr == DXGI_ERROR_INVALID_CALL && (flags & DXGI_PRESENT_ALLOW_TEARING) != 0) {
            hr = swapChain->Present(interval, 0);
        }
        if (FAILED(hr)) {
            return recordFailure(hr);
        }

        lastHResult = hr;
        const uint64_t signalValue = nextFenceValue++;
        HRESULT signalHr = queue->Signal(fence.Get(), signalValue);
        if (FAILED(signalHr)) {
            return recordFailure(signalHr);
        }
        if (currentBufferIndex < kBufferCount) {
            bufferFenceValues[currentBufferIndex] = signalValue;
        }
        return hr;
    }

    HRESULT resize(int32_t reqWidth, int32_t reqHeight) {
        if (checkDeviceLost()) {
            return FAILED(lastHResult) ? lastHResult : DXGI_ERROR_DEVICE_REMOVED;
        }
        if (!swapChain) {
            lastHResult = E_UNEXPECTED;
            return lastHResult;
        }

        const uint32_t safeW = static_cast<uint32_t>(std::max(1, reqWidth));
        const uint32_t safeH = static_cast<uint32_t>(std::max(1, reqHeight));

        if (safeW == width && safeH == height) {
            bool allBuffersValid = true;
            for (uint32_t i = 0; i < kBufferCount; ++i) {
                if (!buffers[i]) {
                    allBuffersValid = false;
                    break;
                }
            }
            if (allBuffersValid) {
                lastHResult = S_OK;
                return S_OK;
            }
        }

        uint64_t maxFence = 0;
        for (uint32_t i = 0; i < kBufferCount; ++i) {
            if (bufferFenceValues[i] > maxFence) {
                maxFence = bufferFenceValues[i];
            }
        }
        if (maxFence > 0) {
            HRESULT waitHr = waitForFenceValue(maxFence);
            if (FAILED(waitHr)) {
                return waitHr;
            }
        }

        for (uint32_t i = 0; i < kBufferCount; ++i) {
            buffers[i].Reset();
        }

        HRESULT hr = swapChain->ResizeBuffers(
            kBufferCount,
            safeW,
            safeH,
            kSwapChainFormat,
            swapChainFlags
        );
        if (FAILED(hr)) {
            return recordFailure(hr);
        }

        for (uint32_t i = 0; i < kBufferCount; ++i) {
            bufferFenceValues[i] = 0;
        }

        hr = acquireSwapChainBuffers();
        if (FAILED(hr)) {
            return hr;
        }

        width = safeW;
        height = safeH;
        lastHResult = S_OK;
        return S_OK;
    }

    static std::unique_ptr<Win32Direct3DDevice> create(
        HWND targetHwnd,
        int32_t reqWidth,
        int32_t reqHeight,
        bool transparent,
        KInt gpuPreference,
        HRESULT* outHResult
    ) {
        auto setError = [&](HRESULT hr) -> std::unique_ptr<Win32Direct3DDevice> {
            if (outHResult) {
                *outHResult = hr;
            }
            return nullptr;
        };

        if (!targetHwnd || !IsWindow(targetHwnd)) {
            return setError(E_INVALIDARG);
        }

        maybeEnableD3D12DebugLayer();

        auto dev = std::make_unique<Win32Direct3DDevice>();
        dev->hwnd = targetHwnd;
        dev->width = static_cast<uint32_t>(std::max(1, reqWidth));
        dev->height = static_cast<uint32_t>(std::max(1, reqHeight));
        dev->transparentRequested = transparent;

        UINT factoryFlags = isD3D12DebugEnvEnabled() ? DXGI_CREATE_FACTORY_DEBUG : 0;
        HRESULT hr = CreateDXGIFactory2(factoryFlags, IID_PPV_ARGS(&dev->factory));
        if (FAILED(hr) && factoryFlags != 0) {
            hr = CreateDXGIFactory2(0, IID_PPV_ARGS(&dev->factory));
        }
        if (FAILED(hr)) {
            hr = CreateDXGIFactory1(IID_PPV_ARGS(&dev->factory));
        }
        if (FAILED(hr) || !dev->factory) {
            return setError(FAILED(hr) ? hr : E_FAIL);
        }

        ComPtr<IDXGIFactory5> factory5;
        if (SUCCEEDED(dev->factory.As(&factory5)) && factory5) {
            BOOL allowTearing = FALSE;
            if (SUCCEEDED(factory5->CheckFeatureSupport(
                    DXGI_FEATURE_PRESENT_ALLOW_TEARING,
                    &allowTearing,
                    sizeof(allowTearing)))) {
                dev->tearingSupported = (allowTearing == TRUE);
            }
        }

        ComPtr<IDXGIFactory6> factory6;
        const bool hasFactory6 = SUCCEEDED(dev->factory.As(&factory6)) && factory6 != nullptr;
        const DXGI_GPU_PREFERENCE dxgiPref = toDxgiGpuPreference(gpuPreference);

        HRESULT lastDeviceHr = DXGI_ERROR_UNSUPPORTED;
        for (UINT index = 0;; ++index) {
            ComPtr<IDXGIAdapter1> candidate;
            HRESULT enumHr = hasFactory6
                ? factory6->EnumAdapterByGpuPreference(index, dxgiPref, IID_PPV_ARGS(&candidate))
                : dev->factory->EnumAdapters1(index, &candidate);
            if (enumHr == DXGI_ERROR_NOT_FOUND || FAILED(enumHr) || !candidate) {
                break;
            }

            DXGI_ADAPTER_DESC1 desc = {};
            if (FAILED(candidate->GetDesc1(&desc))) {
                continue;
            }
            if (isSoftwareAdapterDesc(desc)) {
                continue;
            }

            ComPtr<ID3D12Device> candidateDevice;
            D3D_FEATURE_LEVEL chosenLevel = kMinFeatureLevel;
            for (D3D_FEATURE_LEVEL level : kFeatureLevels) {
                HRESULT devHr = D3D12CreateDevice(candidate.Get(), level, IID_PPV_ARGS(&candidateDevice));
                if (SUCCEEDED(devHr) && candidateDevice) {
                    chosenLevel = level;
                    break;
                }
                lastDeviceHr = devHr;
            }

            if (candidateDevice) {
                dev->adapter = std::move(candidate);
                dev->device = std::move(candidateDevice);
                dev->featureLevel = chosenLevel;
                dev->adapterName = wideToUtf8(desc.Description);
                dev->dedicatedVideoMemory = static_cast<uint64_t>(desc.DedicatedVideoMemory);
                dev->vendorId = desc.VendorId;
                dev->deviceId = desc.DeviceId;
                break;
            }
        }

        if (!dev->device) {
            return setError(FAILED(lastDeviceHr) ? lastDeviceHr : DXGI_ERROR_UNSUPPORTED);
        }

        D3D12_COMMAND_QUEUE_DESC queueDesc = {};
        queueDesc.Type = D3D12_COMMAND_LIST_TYPE_DIRECT;
        queueDesc.Priority = D3D12_COMMAND_QUEUE_PRIORITY_NORMAL;
        queueDesc.Flags = D3D12_COMMAND_QUEUE_FLAG_NONE;
        queueDesc.NodeMask = 0;

        hr = dev->device->CreateCommandQueue(&queueDesc, IID_PPV_ARGS(&dev->queue));
        if (FAILED(hr) || !dev->queue) {
            return setError(FAILED(hr) ? hr : E_FAIL);
        }

        hr = dev->device->CreateFence(0, D3D12_FENCE_FLAG_NONE, IID_PPV_ARGS(&dev->fence));
        if (FAILED(hr) || !dev->fence) {
            return setError(FAILED(hr) ? hr : E_FAIL);
        }

        dev->fenceEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
        if (!dev->fenceEvent) {
            HRESULT err = HRESULT_FROM_WIN32(GetLastError());
            return setError(FAILED(err) ? err : E_FAIL);
        }

        ComPtr<IDXGISwapChain1> swapChain1;
        hr = E_FAIL;
        if (transparent) {
            hr = dev->initDirectCompositionSwapChain(dev->width, dev->height, swapChain1);
        }
        if (!transparent || FAILED(hr)) {
            swapChain1.Reset();
            hr = dev->initHwndSwapChain(dev->width, dev->height, swapChain1);
        }
        if (FAILED(hr) || !swapChain1) {
            return setError(FAILED(hr) ? hr : E_FAIL);
        }

        dev->factory->MakeWindowAssociation(dev->hwnd, DXGI_MWA_NO_ALT_ENTER);

        hr = swapChain1.As(&dev->swapChain);
        if (FAILED(hr) || !dev->swapChain) {
            return setError(FAILED(hr) ? hr : E_FAIL);
        }

        hr = dev->acquireSwapChainBuffers();
        if (FAILED(hr)) {
            return setError(hr);
        }

        dev->lastHResult = S_OK;
        if (outHResult) {
            *outHResult = S_OK;
        }
        return dev;
    }
};

} // namespace

SKIKO_EXPORT KNativePointer org_jetbrains_skiko_Win32Direct3D__1nCreate(
    KNativePointer hwndPtr,
    KInt width,
    KInt height,
    KBoolean transparent,
    KInt gpuPreference,
    KInteropPointer outHResultPtr
) {
    HRESULT hr = S_OK;
    HWND hwnd = reinterpret_cast<HWND>(hwndPtr);
    auto dev = Win32Direct3DDevice::create(
        hwnd,
        width,
        height,
        transparent != 0,
        gpuPreference,
        &hr
    );
    if (outHResultPtr != nullptr) {
        *reinterpret_cast<KInt*>(outHResultPtr) = static_cast<KInt>(hr);
    }
    return reinterpret_cast<KNativePointer>(dev.release());
}

SKIKO_EXPORT void org_jetbrains_skiko_Win32Direct3D__1nDispose(KNativePointer devicePtr) {
    if (!devicePtr) return;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    delete dev;
}

SKIKO_EXPORT KNativePointer org_jetbrains_skiko_Win32Direct3D__1nGetAdapterPtr(KNativePointer devicePtr) {
    if (!devicePtr) return nullptr;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return reinterpret_cast<KNativePointer>(dev->adapter.Get());
}

SKIKO_EXPORT KNativePointer org_jetbrains_skiko_Win32Direct3D__1nGetDevicePtr(KNativePointer devicePtr) {
    if (!devicePtr) return nullptr;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return reinterpret_cast<KNativePointer>(dev->device.Get());
}

SKIKO_EXPORT KNativePointer org_jetbrains_skiko_Win32Direct3D__1nGetQueuePtr(KNativePointer devicePtr) {
    if (!devicePtr) return nullptr;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return reinterpret_cast<KNativePointer>(dev->queue.Get());
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nGetBufferCount(KNativePointer devicePtr) {
    if (!devicePtr) return 0;
    return static_cast<KInt>(kBufferCount);
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nGetBackBufferFormat(KNativePointer devicePtr) {
    if (!devicePtr) return 0;
    return static_cast<KInt>(kSwapChainFormat);
}

SKIKO_EXPORT KNativePointer org_jetbrains_skiko_Win32Direct3D__1nGetBackBufferPtr(
    KNativePointer devicePtr,
    KInt index
) {
    if (!devicePtr || index < 0 || static_cast<uint32_t>(index) >= kBufferCount) {
        return nullptr;
    }
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return reinterpret_cast<KNativePointer>(dev->buffers[index].Get());
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nAcquireBackBufferIndex(KNativePointer devicePtr) {
    if (!devicePtr) return -1;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return static_cast<KInt>(dev->acquireBackBufferIndex());
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nPresent(
    KNativePointer devicePtr,
    KInt syncInterval
) {
    if (!devicePtr) return static_cast<KInt>(E_INVALIDARG);
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return static_cast<KInt>(dev->present(syncInterval));
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nResize(
    KNativePointer devicePtr,
    KInt width,
    KInt height
) {
    if (!devicePtr) return static_cast<KInt>(E_INVALIDARG);
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return static_cast<KInt>(dev->resize(width, height));
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nWaitForGpu(KNativePointer devicePtr) {
    if (!devicePtr) return static_cast<KInt>(E_INVALIDARG);
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return static_cast<KInt>(dev->waitForGpu());
}

SKIKO_EXPORT KBoolean org_jetbrains_skiko_Win32Direct3D__1nIsDeviceLost(KNativePointer devicePtr) {
    if (!devicePtr) return 1;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return dev->checkDeviceLost() ? 1 : 0;
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nGetLastHResult(KNativePointer devicePtr) {
    if (!devicePtr) return static_cast<KInt>(E_INVALIDARG);
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return static_cast<KInt>(dev->lastHResult);
}

SKIKO_EXPORT KBoolean org_jetbrains_skiko_Win32Direct3D__1nIsDirectCompositionActive(KNativePointer devicePtr) {
    if (!devicePtr) return 0;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return dev->directCompositionActive ? 1 : 0;
}

SKIKO_EXPORT KBoolean org_jetbrains_skiko_Win32Direct3D__1nIsAllowTearingEnabled(KNativePointer devicePtr) {
    if (!devicePtr) return 0;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return dev->tearingEnabled ? 1 : 0;
}

SKIKO_EXPORT KInt org_jetbrains_skiko_Win32Direct3D__1nGetAdapterNameUtf8(
    KNativePointer devicePtr,
    KInteropPointer bufferPtr,
    KInt bufferSize
) {
    if (!devicePtr) return 0;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    const size_t nameLen = dev->adapterName.size();
    if (!bufferPtr || bufferSize <= 0) {
        return static_cast<KInt>(nameLen);
    }
    const size_t toCopy = std::min(nameLen, static_cast<size_t>(bufferSize));
    if (toCopy > 0) {
        std::memcpy(bufferPtr, dev->adapterName.data(), toCopy);
    }
    return static_cast<KInt>(toCopy);
}

SKIKO_EXPORT KLong org_jetbrains_skiko_Win32Direct3D__1nGetAdapterMemoryBytes(KNativePointer devicePtr) {
    if (!devicePtr) return 0;
    auto* dev = reinterpret_cast<Win32Direct3DDevice*>(devicePtr);
    return static_cast<KLong>(dev->dedicatedVideoMemory);
}

SKIKO_EXPORT KBoolean org_jetbrains_skiko_Win32Direct3D__1nFlushSurfaceForPresent(
    KNativePointer directContextPtr,
    KNativePointer skSurfacePtr,
    KBoolean syncCpu
) {
    if (!directContextPtr || !skSurfacePtr) return 0;
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(directContextPtr);
    SkSurface* surface = reinterpret_cast<SkSurface*>(skSurfacePtr);
    GrDirectContext::FlushResult flushResult = context->flush(
        surface,
        SkSurfaces::BackendSurfaceAccess::kPresent,
        GrFlushInfo()
    );
    bool submitted = context->submit(syncCpu ? GrSyncCpu::kYes : GrSyncCpu::kNo);
    return (flushResult.fSuccess && submitted) ? 1 : 0;
}

SKIKO_EXPORT void org_jetbrains_skiko_Win32Direct3D__1nReleaseResourcesAndAbandonContext(
    KNativePointer directContextPtr
) {
    if (!directContextPtr) return;
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(directContextPtr);
    context->releaseResourcesAndAbandonContext();
    skiko::win32cache::getAsyncDiskWriter().drain();
}

SKIKO_EXPORT KBoolean org_jetbrains_skiko_Win32Direct3D__1nIsContextDeviceLost(
    KNativePointer directContextPtr
) {
    if (!directContextPtr) return 1;
    GrDirectContext* context = reinterpret_cast<GrDirectContext*>(directContextPtr);
    return context->isDeviceLost() ? 1 : 0;
}

SKIKO_EXPORT void org_jetbrains_skiko_Win32Direct3D__1nGetPsoCacheStats(
    KInteropPointer outCountsPtr
) {
    if (!outCountsPtr) return;
    skiko::win32cache::PsoCacheTelemetry t = {};
    skiko::win32cache::getPsoCacheTelemetry(t);
    auto* out = reinterpret_cast<KInt*>(outCountsPtr);
    out[0] = static_cast<KInt>(t.hits);
    out[1] = static_cast<KInt>(t.misses);
    out[2] = static_cast<KInt>(t.stores);
    out[3] = static_cast<KInt>(t.saves);
    out[4] = static_cast<KInt>(t.loadErrors);
    out[5] = static_cast<KInt>(t.discards);
}

SKIKO_EXPORT void org_jetbrains_skiko_Win32Direct3D__1nResetPsoCacheStats() {
    skiko::win32cache::resetPsoCacheTelemetry();
}

SKIKO_EXPORT void org_jetbrains_skiko_Win32Direct3D__1nDrainShaderCacheWrites() {
    skiko::win32cache::getAsyncDiskWriter().drain();
}

#endif // defined(SK_BUILD_FOR_WIN) && defined(SK_DIRECT3D)

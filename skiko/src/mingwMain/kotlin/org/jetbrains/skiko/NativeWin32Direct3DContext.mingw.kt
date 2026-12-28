package org.jetbrains.skiko

import kotlin.native.internal.NativePtr
import org.jetbrains.skia.BackendRenderTarget
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.DirectContext
import org.jetbrains.skia.ExternalSymbolName
import org.jetbrains.skia.ForceNativeThreadState
import org.jetbrains.skia.PixelGeometry
import org.jetbrains.skia.Surface
import org.jetbrains.skia.SurfaceColorFormat
import org.jetbrains.skia.SurfaceOrigin
import org.jetbrains.skia.SurfaceProps
import org.jetbrains.skia.impl.InteropPointer
import org.jetbrains.skia.impl.Library
import org.jetbrains.skia.impl.Native.Companion.NullPointer
import org.jetbrains.skia.impl.NativePointer
import org.jetbrains.skia.impl.interopScope
import org.jetbrains.skia.impl.reachabilityBarrier
import platform.windows.HWND

enum class Win32Direct3DGpuPreference(val nativeValue: Int) {
    UNSPECIFIED(0),
    MINIMUM_POWER(1),
    HIGH_PERFORMANCE(2),
}

data class Win32Direct3DPresentResult(
    val hresult: Int,
    val isDeviceLost: Boolean,
) {
    val isSuccess: Boolean
        get() = hresult >= 0 && !isDeviceLost

    val isOccluded: Boolean
        get() = hresult == DXGI_STATUS_OCCLUDED

    companion object {
        const val S_OK: Int = 0
        const val DXGI_STATUS_OCCLUDED: Int = 0x087A0001
        const val DXGI_ERROR_DEVICE_REMOVED: Int = 0x887A0005.toInt()
        const val DXGI_ERROR_DEVICE_HUNG: Int = 0x887A0006.toInt()
        const val DXGI_ERROR_DEVICE_RESET: Int = 0x887A0007.toInt()
        const val DXGI_ERROR_DRIVER_INTERNAL_ERROR: Int = 0x887A0020.toInt()

        fun isDeviceLostHResult(hr: Int): Boolean =
            hr == DXGI_ERROR_DEVICE_REMOVED ||
                hr == DXGI_ERROR_DEVICE_RESET ||
                hr == DXGI_ERROR_DEVICE_HUNG ||
                hr == DXGI_ERROR_DRIVER_INTERNAL_ERROR
    }
}

/**
 * Windows-native Direct3D 12 + DXGI Flip-Model hardware rendering surface for Kotlin/Native (`mingwX64`).
 *
 * Wraps a hardware `ID3D12Device`, `ID3D12CommandQueue`, `ID3D12Fence`, DXGI flip-discard swapchain
 * (`DXGI_FORMAT_B8G8R8A8_UNORM`, double-buffered, optional DirectComposition for transparency and
 * optional `DXGI_SWAP_CHAIN_FLAG_ALLOW_TEARING`), and Skia [DirectContext] + back-buffer [Surface]s.
 */
class NativeWin32Direct3DContext private constructor(
    private var devicePtr: NativePointer,
    val directContext: DirectContext,
    val bufferCount: Int,
    val backBufferFormat: Int,
    val adapterName: String,
    val adapterMemoryBytes: Long,
    val isDirectCompositionActive: Boolean,
    val isAllowTearingEnabled: Boolean,
    private val surfaceProps: SurfaceProps,
    initialWidth: Int,
    initialHeight: Int,
) : AutoCloseable {

    private val renderTargets: Array<BackendRenderTarget?> = arrayOfNulls(bufferCount)
    private val surfaces: Array<Surface?> = arrayOfNulls(bufferCount)

    var width: Int = initialWidth
        private set

    var height: Int = initialHeight
        private set

    var isDisposed: Boolean = false
        private set

    val lastHResult: Int
        get() = if (isDisposed || devicePtr == NullPointer) {
            E_HANDLE
        } else {
            _nGetLastHResult(devicePtr)
        }

    val isDeviceLost: Boolean
        get() {
            if (isDisposed || devicePtr == NullPointer) return true
            if (_nIsDeviceLost(devicePtr)) return true
            return try {
                _nIsContextDeviceLost(directContext._ptr)
            } finally {
                reachabilityBarrier(directContext)
            }
        }

    init {
        if (!buildSwapChainSurfaces(initialWidth, initialHeight)) {
            dispose()
            throw RenderException("Failed to wrap Direct3D 12 swapchain back buffers into Skia Surface")
        }
    }

    /**
     * Resizes the swapchain and recreates Skia back-buffer surfaces after waiting for GPU completion.
     *
     * Returns `true` if the swapchain and Skia surfaces are ready at the requested dimensions,
     * or `false` if resizing failed (check [isDeviceLost] and [lastHResult]).
     */
    fun resize(newWidth: Int, newHeight: Int): Boolean {
        if (isDisposed || devicePtr == NullPointer || isDeviceLost) return false
        val safeW = newWidth.coerceAtLeast(1)
        val safeH = newHeight.coerceAtLeast(1)
        if (safeW == width && safeH == height && hasAllSurfaces()) {
            return true
        }

        disposeSurfaces()
        directContext.flush()
        directContext.submit(syncCpu = true)

        val hr = _nResize(devicePtr, safeW, safeH)
        if (hr < 0) {
            return false
        }

        width = safeW
        height = safeH
        return buildSwapChainSurfaces(safeW, safeH)
    }

    /**
     * Acquires the current swapchain back-buffer [Surface], resizing first if dimensions changed,
     * and waiting on the per-back-buffer GPU fence so the buffer is safe to render into.
     *
     * Returns `null` if disposed, device is lost, or back-buffer acquisition failed.
     */
    fun acquireCurrentSurface(width: Int = this.width, height: Int = this.height): Surface? {
        if (isDisposed || devicePtr == NullPointer || isDeviceLost) return null
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        if (safeW != this.width || safeH != this.height || !hasAllSurfaces()) {
            if (!resize(safeW, safeH)) {
                return null
            }
        }
        val bufferIndex = _nAcquireBackBufferIndex(devicePtr)
        if (bufferIndex < 0 || bufferIndex >= bufferCount) {
            return null
        }
        return surfaces[bufferIndex]
    }

    /**
     * Flushes [surface] with `SkSurfaces::BackendSurfaceAccess::kPresent` so Skia transitions the
     * D3D12 back-buffer resource state to `D3D12_RESOURCE_STATE_PRESENT` and submits to the queue.
     */
    fun flushForPresent(surface: Surface, syncCpu: Boolean = false): Boolean {
        if (isDisposed || devicePtr == NullPointer || isDeviceLost) return false
        return try {
            _nFlushSurfaceForPresent(directContext._ptr, surface._ptr, syncCpu)
        } finally {
            reachabilityBarrier(directContext)
            reachabilityBarrier(surface)
        }
    }

    /**
     * Presents the current swapchain back buffer and signals the GPU fence.
     *
     * When [syncInterval] is `0` and [isAllowTearingEnabled] is `true`, uses
     * `DXGI_PRESENT_ALLOW_TEARING` for non-blocking windowed presentation.
     */
    fun present(syncInterval: Int = 1): Win32Direct3DPresentResult {
        if (isDisposed || devicePtr == NullPointer) {
            return Win32Direct3DPresentResult(E_HANDLE, isDeviceLost = true)
        }
        val hr = _nPresent(devicePtr, syncInterval)
        val lost = Win32Direct3DPresentResult.isDeviceLostHResult(hr) || _nIsDeviceLost(devicePtr)
        return Win32Direct3DPresentResult(hresult = hr, isDeviceLost = lost)
    }

    /**
     * Flushes [surface] into `D3D12_RESOURCE_STATE_PRESENT`, submits Skia work, and presents.
     */
    fun flushAndPresent(
        surface: Surface,
        syncInterval: Int = 1,
        syncCpu: Boolean = false,
    ): Win32Direct3DPresentResult {
        if (isDisposed || devicePtr == NullPointer) {
            return Win32Direct3DPresentResult(E_HANDLE, isDeviceLost = true)
        }
        val flushed = flushForPresent(surface, syncCpu)
        if (!flushed) {
            val lost = isDeviceLost
            val hr = lastHResult.let { if (it < 0) it else E_FAIL }
            return Win32Direct3DPresentResult(hresult = hr, isDeviceLost = lost)
        }
        return present(syncInterval)
    }

    /**
     * Convenience single-frame entry point: ensures size, acquires back-buffer [Surface], invokes
     * [draw], optionally invokes [onSnapshot] after GPU flush (before present discard), transitions
     * to `D3D12_RESOURCE_STATE_PRESENT`, and presents.
     */
    fun renderFrame(
        width: Int,
        height: Int,
        syncInterval: Int = 1,
        onSnapshot: ((Surface) -> Unit)? = null,
        draw: (Canvas, Int, Int) -> Unit,
    ): Win32Direct3DPresentResult {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val surface = acquireCurrentSurface(safeW, safeH)
            ?: return Win32Direct3DPresentResult(
                hresult = lastHResult.let { if (it < 0) it else E_FAIL },
                isDeviceLost = isDeviceLost,
            )

        val canvas = surface.canvas
        val saveCount = canvas.save()
        try {
            draw(canvas, safeW, safeH)
        } finally {
            canvas.restoreToCount(saveCount)
        }

        if (onSnapshot != null) {
            directContext.flushAndSubmit(surface, syncCpu = true)
            onSnapshot(surface)
        }

        return flushAndPresent(surface, syncInterval = syncInterval)
    }

    /**
     * Flushes Skia work and waits until all commands submitted to the D3D12 command queue complete.
     */
    fun waitForGpu(): Boolean {
        if (isDisposed || devicePtr == NullPointer || isDeviceLost) return false
        directContext.flush()
        directContext.submit(syncCpu = true)
        return _nWaitForGpu(devicePtr) >= 0
    }

    fun dispose() {
        if (isDisposed) return
        isDisposed = true

        val ptr = devicePtr
        val lost = ptr == NullPointer || _nIsDeviceLost(ptr)

        disposeSurfaces()

        try {
            if (!lost) {
                directContext.flush()
                directContext.submit(syncCpu = true)
                _nWaitForGpu(ptr)
                try {
                    _nReleaseResourcesAndAbandonContext(directContext._ptr)
                } finally {
                    reachabilityBarrier(directContext)
                }
            } else {
                directContext.abandon()
            }
        } catch (_: Throwable) {
            try {
                directContext.abandon()
            } catch (_: Throwable) {
            }
        }

        try {
            directContext.close()
        } catch (_: Throwable) {
        }

        if (ptr != NullPointer) {
            devicePtr = NullPointer
            _nDispose(ptr)
        }
    }

    override fun close() {
        dispose()
    }

    private fun hasAllSurfaces(): Boolean {
        for (i in 0 until bufferCount) {
            if (surfaces[i] == null || renderTargets[i] == null) {
                return false
            }
        }
        return true
    }

    private fun disposeSurfaces() {
        for (i in 0 until bufferCount) {
            try {
                surfaces[i]?.close()
            } catch (_: Throwable) {
            }
            surfaces[i] = null
            try {
                renderTargets[i]?.close()
            } catch (_: Throwable) {
            }
            renderTargets[i] = null
        }
    }

    private fun buildSwapChainSurfaces(targetWidth: Int, targetHeight: Int): Boolean {
        for (i in 0 until bufferCount) {
            val backBufferPtr = _nGetBackBufferPtr(devicePtr, i)
            if (backBufferPtr == NullPointer) {
                disposeSurfaces()
                return false
            }
            val rt = BackendRenderTarget.makeDirect3D(
                width = targetWidth,
                height = targetHeight,
                texturePtr = backBufferPtr,
                format = backBufferFormat,
                sampleCnt = 1,
                levelCnt = 1,
            )
            val surface = Surface.makeFromBackendRenderTarget(
                context = directContext,
                rt = rt,
                origin = SurfaceOrigin.TOP_LEFT,
                colorFormat = SurfaceColorFormat.BGRA_8888,
                colorSpace = ColorSpace.sRGB,
                surfaceProps = surfaceProps,
            )
            if (surface == null) {
                rt.close()
                disposeSurfaces()
                return false
            }
            renderTargets[i] = rt
            surfaces[i] = surface
        }
        return true
    }

    companion object {
        private const val E_FAIL: Int = 0x80004005.toInt()
        private const val E_HANDLE: Int = 0x80070006.toInt()

        init {
            Library.staticLoad()
        }

        /**
         * Creates a hardware Direct3D 12 + DXGI flip-model rendering context bound to [hwnd].
         *
         * @throws RenderException if no hardware D3D12 adapter is available or initialization fails.
         */
        fun create(
            hwnd: HWND,
            width: Int,
            height: Int,
            transparent: Boolean = false,
            gpuPreference: Win32Direct3DGpuPreference = Win32Direct3DGpuPreference.HIGH_PERFORMANCE,
            surfaceProps: SurfaceProps = SurfaceProps(pixelGeometry = PixelGeometry.UNKNOWN),
        ): NativeWin32Direct3DContext = createFromNativePointer(
            hwndPtr = hwnd.rawValue,
            width = width,
            height = height,
            transparent = transparent,
            gpuPreference = gpuPreference,
            surfaceProps = surfaceProps,
        )

        /**
         * Creates a hardware Direct3D 12 + DXGI flip-model rendering context bound to raw HWND handle [hwndPtr].
         *
         * @throws RenderException if [hwndPtr] is zero/invalid or D3D12 initialization fails.
         */
        fun create(
            hwndPtr: Long,
            width: Int,
            height: Int,
            transparent: Boolean = false,
            gpuPreference: Win32Direct3DGpuPreference = Win32Direct3DGpuPreference.HIGH_PERFORMANCE,
            surfaceProps: SurfaceProps = SurfaceProps(pixelGeometry = PixelGeometry.UNKNOWN),
        ): NativeWin32Direct3DContext = createFromNativePointer(
            hwndPtr = if (hwndPtr == 0L) NullPointer else NativePtr.NULL + hwndPtr,
            width = width,
            height = height,
            transparent = transparent,
            gpuPreference = gpuPreference,
            surfaceProps = surfaceProps,
        )

        /**
         * Attempts to create a hardware Direct3D 12 + DXGI flip-model context bound to [hwnd],
         * returning `null` if unavailable so callers can fall back to OpenGL or software rendering.
         */
        fun createOrNull(
            hwnd: HWND,
            width: Int,
            height: Int,
            transparent: Boolean = false,
            gpuPreference: Win32Direct3DGpuPreference = Win32Direct3DGpuPreference.HIGH_PERFORMANCE,
            surfaceProps: SurfaceProps = SurfaceProps(pixelGeometry = PixelGeometry.UNKNOWN),
        ): NativeWin32Direct3DContext? = try {
            create(hwnd, width, height, transparent, gpuPreference, surfaceProps)
        } catch (_: Throwable) {
            null
        }

        /**
         * Attempts to create a hardware Direct3D 12 + DXGI flip-model context bound to raw [hwndPtr],
         * returning `null` if unavailable.
         */
        fun createOrNull(
            hwndPtr: Long,
            width: Int,
            height: Int,
            transparent: Boolean = false,
            gpuPreference: Win32Direct3DGpuPreference = Win32Direct3DGpuPreference.HIGH_PERFORMANCE,
            surfaceProps: SurfaceProps = SurfaceProps(pixelGeometry = PixelGeometry.UNKNOWN),
        ): NativeWin32Direct3DContext? = try {
            create(hwndPtr, width, height, transparent, gpuPreference, surfaceProps)
        } catch (_: Throwable) {
            null
        }

        private fun createFromNativePointer(
            hwndPtr: NativePointer,
            width: Int,
            height: Int,
            transparent: Boolean,
            gpuPreference: Win32Direct3DGpuPreference,
            surfaceProps: SurfaceProps,
        ): NativeWin32Direct3DContext {
            val safeW = width.coerceAtLeast(1)
            val safeH = height.coerceAtLeast(1)

            val hrOut = IntArray(1)
            val devicePtr = interopScope {
                _nCreate(
                    hwndPtr = hwndPtr,
                    width = safeW,
                    height = safeH,
                    transparent = transparent,
                    gpuPreference = gpuPreference.nativeValue,
                    outHResultPtr = toInteropForResult(hrOut),
                )
            }
            if (devicePtr == NullPointer) {
                throw RenderException(
                    "Failed to initialize Win32 Direct3D 12 device/swapchain (HRESULT=0x${hrOut[0].toUInt().toString(16)})"
                )
            }

            val adapterPtr = _nGetAdapterPtr(devicePtr)
            val d3dDevicePtr = _nGetDevicePtr(devicePtr)
            val queuePtr = _nGetQueuePtr(devicePtr)
            val bufferCount = _nGetBufferCount(devicePtr)
            val format = _nGetBackBufferFormat(devicePtr)

            if (adapterPtr == NullPointer || d3dDevicePtr == NullPointer || queuePtr == NullPointer || bufferCount <= 0) {
                _nDispose(devicePtr)
                throw RenderException("Invalid Direct3D 12 native handles returned during initialization")
            }

            val directContext = try {
                DirectContext.makeDirect3D(adapterPtr, d3dDevicePtr, queuePtr)
            } catch (t: Throwable) {
                _nDispose(devicePtr)
                throw RenderException("Failed to create Skia Direct3D DirectContext: ${t.message}", t)
            }

            val adapterName = readAdapterName(devicePtr)
            val adapterMemoryBytes = _nGetAdapterMemoryBytes(devicePtr)
            val dcompActive = _nIsDirectCompositionActive(devicePtr)
            val tearingEnabled = _nIsAllowTearingEnabled(devicePtr)

            return NativeWin32Direct3DContext(
                devicePtr = devicePtr,
                directContext = directContext,
                bufferCount = bufferCount,
                backBufferFormat = format,
                adapterName = adapterName,
                adapterMemoryBytes = adapterMemoryBytes,
                isDirectCompositionActive = dcompActive,
                isAllowTearingEnabled = tearingEnabled,
                surfaceProps = surfaceProps,
                initialWidth = safeW,
                initialHeight = safeH,
            )
        }

        private fun readAdapterName(devicePtr: NativePointer): String {
            val required = _nGetAdapterNameUtf8(devicePtr, NullPointer, 0)
            if (required <= 0) return ""
            val bytes = ByteArray(required)
            val written = interopScope {
                _nGetAdapterNameUtf8(devicePtr, toInteropForResult(bytes), bytes.size)
            }
            return if (written > 0) bytes.decodeToString(0, written.coerceAtMost(bytes.size)) else ""
        }
    }
}

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nCreate")
// Needs ForceNativeThreadState: enumerates DXGI adapters, creates ID3D12Device/Queue/Fence/SwapChain and optional DirectComposition objects.
@ForceNativeThreadState
private external fun _nCreate(
    hwndPtr: NativePointer,
    width: Int,
    height: Int,
    transparent: Boolean,
    gpuPreference: Int,
    outHResultPtr: InteropPointer,
): NativePointer

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nDispose")
// Needs ForceNativeThreadState: waits for outstanding GPU commands and releases D3D12/DXGI/DirectComposition COM objects.
@ForceNativeThreadState
private external fun _nDispose(devicePtr: NativePointer)

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetAdapterPtr")
// No ForceNativeThreadState: returns stored IDXGIAdapter1* pointer without blocking.
private external fun _nGetAdapterPtr(devicePtr: NativePointer): NativePointer

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetDevicePtr")
// No ForceNativeThreadState: returns stored ID3D12Device* pointer without blocking.
private external fun _nGetDevicePtr(devicePtr: NativePointer): NativePointer

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetQueuePtr")
// No ForceNativeThreadState: returns stored ID3D12CommandQueue* pointer without blocking.
private external fun _nGetQueuePtr(devicePtr: NativePointer): NativePointer

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetBufferCount")
// No ForceNativeThreadState: returns constant buffer count without blocking.
private external fun _nGetBufferCount(devicePtr: NativePointer): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetBackBufferFormat")
// No ForceNativeThreadState: returns constant DXGI_FORMAT value without blocking.
private external fun _nGetBackBufferFormat(devicePtr: NativePointer): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetBackBufferPtr")
// No ForceNativeThreadState: returns stored back-buffer ID3D12Resource* pointer without blocking.
private external fun _nGetBackBufferPtr(devicePtr: NativePointer, index: Int): NativePointer

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nAcquireBackBufferIndex")
// Needs ForceNativeThreadState: may block on ID3D12Fence event waiting for prior frame on this back buffer.
@ForceNativeThreadState
private external fun _nAcquireBackBufferIndex(devicePtr: NativePointer): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nPresent")
// Needs ForceNativeThreadState: IDXGISwapChain3::Present can block waiting on VBlank/DWM.
@ForceNativeThreadState
private external fun _nPresent(devicePtr: NativePointer, syncInterval: Int): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nResize")
// Needs ForceNativeThreadState: waits on GPU fence and calls IDXGISwapChain3::ResizeBuffers.
@ForceNativeThreadState
private external fun _nResize(devicePtr: NativePointer, width: Int, height: Int): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nWaitForGpu")
// Needs ForceNativeThreadState: signals D3D12 fence and waits for GPU queue completion.
@ForceNativeThreadState
private external fun _nWaitForGpu(devicePtr: NativePointer): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nIsDeviceLost")
// No ForceNativeThreadState: checks cached flag and ID3D12Device::GetDeviceRemovedReason without blocking.
private external fun _nIsDeviceLost(devicePtr: NativePointer): Boolean

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetLastHResult")
// No ForceNativeThreadState: reads stored HRESULT field without blocking.
private external fun _nGetLastHResult(devicePtr: NativePointer): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nIsDirectCompositionActive")
// No ForceNativeThreadState: reads stored boolean flag without blocking.
private external fun _nIsDirectCompositionActive(devicePtr: NativePointer): Boolean

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nIsAllowTearingEnabled")
// No ForceNativeThreadState: reads stored boolean flag without blocking.
private external fun _nIsAllowTearingEnabled(devicePtr: NativePointer): Boolean

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetAdapterNameUtf8")
// No ForceNativeThreadState: copies cached UTF-8 adapter description into caller buffer without blocking.
private external fun _nGetAdapterNameUtf8(
    devicePtr: NativePointer,
    bufferPtr: InteropPointer,
    bufferSize: Int,
): Int

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetAdapterMemoryBytes")
// No ForceNativeThreadState: reads cached VRAM size field without blocking.
private external fun _nGetAdapterMemoryBytes(devicePtr: NativePointer): Long

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nFlushSurfaceForPresent")
// Needs ForceNativeThreadState: flushes Skia commands with BackendSurfaceAccess::kPresent and submits to D3D12 queue.
@ForceNativeThreadState
private external fun _nFlushSurfaceForPresent(
    directContextPtr: NativePointer,
    skSurfacePtr: NativePointer,
    syncCpu: Boolean,
): Boolean

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nReleaseResourcesAndAbandonContext")
// Needs ForceNativeThreadState: releases all Skia D3D12 GPU resources synchronously before device teardown.
@ForceNativeThreadState
private external fun _nReleaseResourcesAndAbandonContext(directContextPtr: NativePointer)

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nIsContextDeviceLost")
// No ForceNativeThreadState: checks GrDirectContext::isDeviceLost status without blocking.
private external fun _nIsContextDeviceLost(directContextPtr: NativePointer): Boolean

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nGetPsoCacheStats")
// No ForceNativeThreadState: reads atomic PSO cache telemetry counters without blocking.
private external fun _nGetPsoCacheStats(outCountsPtr: InteropPointer)

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nResetPsoCacheStats")
// No ForceNativeThreadState: resets atomic PSO cache telemetry counters without blocking.
private external fun _nResetPsoCacheStats()

@ExternalSymbolName("org_jetbrains_skiko_Win32Direct3D__1nDrainShaderCacheWrites")
// Needs ForceNativeThreadState: blocks until background shader/PSO cache disk writes finish.
@ForceNativeThreadState
private external fun _nDrainShaderCacheWrites()

internal data class Win32D3DPsoCacheStats(
    val hits: Long,
    val misses: Long,
    val stores: Long,
    val saves: Long,
    val loadErrors: Long,
    val discards: Long,
)

internal fun getWin32D3DPsoCacheStats(): Win32D3DPsoCacheStats {
    Library.staticLoad()
    val counts = IntArray(6)
    interopScope {
        _nGetPsoCacheStats(toInteropForResult(counts))
    }
    return Win32D3DPsoCacheStats(
        hits = counts[0].toLong(),
        misses = counts[1].toLong(),
        stores = counts[2].toLong(),
        saves = counts[3].toLong(),
        loadErrors = counts[4].toLong(),
        discards = counts[5].toLong(),
    )
}

internal fun resetWin32D3DPsoCacheStats() {
    Library.staticLoad()
    _nResetPsoCacheStats()
}

internal fun drainWin32ShaderCacheWrites() {
    Library.staticLoad()
    _nDrainShaderCacheWrites()
}

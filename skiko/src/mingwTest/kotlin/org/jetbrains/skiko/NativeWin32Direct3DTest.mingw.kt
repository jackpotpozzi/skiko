@file:OptIn(ExperimentalForeignApi::class)

package org.jetbrains.skiko

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.toKString
import kotlinx.cinterop.wcstr
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Color
import org.jetbrains.skia.Color4f
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Gradient
import org.jetbrains.skia.ImageFilter
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Shader
import org.jetbrains.skia.Surface
import org.jetbrains.skia.impl.use
import org.jetbrains.skiko.node.RenderNode
import org.jetbrains.skiko.node.RenderNodeContext
import platform.windows.CREATE_ALWAYS
import platform.windows.CreateDirectoryW
import platform.windows.CreateFileW
import platform.windows.CreateWindowExW
import platform.windows.CloseHandle
import platform.windows.DefWindowProcW
import platform.windows.DeleteFileW
import platform.windows.DestroyWindow
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_ATTRIBUTE_NORMAL
import platform.windows.FindClose
import platform.windows.FindFirstFileW
import platform.windows.FindNextFileW
import platform.windows.GENERIC_WRITE
import platform.windows.GetCurrentProcessId
import platform.windows.GetEnvironmentVariableW
import platform.windows.GetModuleHandleW
import platform.windows.GetTempPathW
import platform.windows.HWND
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.MAX_PATH
import platform.windows.RegisterClassExW
import platform.windows.RemoveDirectoryW
import platform.windows.SetEnvironmentVariableW
import platform.windows.Sleep
import platform.windows.UINT
import platform.windows.WCHARVar
import platform.windows.WIN32_FIND_DATAW
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import platform.windows.WS_OVERLAPPEDWINDOW
import platform.windows.WriteFile
import kotlinx.cinterop.UIntVar
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val TEST_D3D_WND_CLASS = "SkikoNativeWin32D3DTestWindow"
private var testD3dClassRegistered = false

private fun testD3dWndProc(
    hwnd: HWND?,
    msg: UINT,
    wParam: WPARAM,
    lParam: LPARAM,
): LRESULT = DefWindowProcW(hwnd, msg, wParam, lParam)

private fun <T> withHiddenTestWindow(width: Int, height: Int, block: (HWND) -> T): T {
    val hwnd = memScoped {
        val hInstance = GetModuleHandleW(null)
        if (!testD3dClassRegistered) {
            val wc = alloc<WNDCLASSEXW>()
            wc.cbSize = sizeOf<WNDCLASSEXW>().toUInt()
            wc.lpfnWndProc = staticCFunction(::testD3dWndProc)
            wc.hInstance = hInstance
            wc.lpszClassName = TEST_D3D_WND_CLASS.wcstr.ptr
            RegisterClassExW(wc.ptr)
            testD3dClassRegistered = true
        }
        CreateWindowExW(
            0u,
            TEST_D3D_WND_CLASS.wcstr.ptr,
            "Skiko D3D12 Test".wcstr.ptr,
            WS_OVERLAPPEDWINDOW.toUInt(),
            -32000,
            -32000,
            width,
            height,
            null,
            null,
            hInstance,
            null,
        ) ?: error("Failed to create hidden Win32 test window")
    }
    return try {
        block(hwnd)
    } finally {
        DestroyWindow(hwnd)
    }
}

private fun readPixelArgb(surface: org.jetbrains.skia.Surface, x: Int, y: Int): Int {
    val info = ImageInfo(
        width = surface.width,
        height = surface.height,
        colorType = ColorType.BGRA_8888,
        alphaType = ColorAlphaType.PREMUL,
    )
    val bitmap = Bitmap()
    try {
        assertTrue(bitmap.allocPixels(info), "Failed to allocate readback Bitmap")
        assertTrue(surface.readPixels(bitmap, 0, 0), "Surface.readPixels failed on D3D12 back buffer")
        return bitmap.getColor(x, y)
    } finally {
        bitmap.close()
    }
}

private fun getWinEnvVarOrNull(name: String): String? = memScoped {
    val required = GetEnvironmentVariableW(name.wcstr.ptr, null, 0u)
    if (required == 0u) {
        return null
    }
    val buf = allocArray<WCHARVar>(required.toInt())
    val written = GetEnvironmentVariableW(name.wcstr.ptr, buf, required)
    if (written == 0u || written >= required) {
        return null
    }
    buf.toKString()
}

private fun setWinEnvVar(name: String, value: String?) {
    memScoped {
        val ok = SetEnvironmentVariableW(name.wcstr.ptr, value?.wcstr?.ptr)
        assertTrue(ok != 0, "SetEnvironmentVariableW failed for $name")
    }
}

private fun createTempCacheDir(prefix: String): String = memScoped {
    val buf = allocArray<WCHARVar>(MAX_PATH + 1)
    val len = GetTempPathW((MAX_PATH + 1).toUInt(), buf)
    assertTrue(len > 0u && len <= MAX_PATH.toUInt(), "GetTempPathW failed")
    val baseTemp = buf.toKString().trimEnd('\\', '/')
    val pid = GetCurrentProcessId()
    for (attempt in 0 until 100) {
        val candidate = "$baseTemp\\${prefix}_${pid}_$attempt"
        if (CreateDirectoryW(candidate.wcstr.ptr, null) != 0) {
            return candidate
        }
    }
    error("Failed to create unique temp directory under $baseTemp")
}

private fun collectFilesWithExtensionRecursive(
    dir: String,
    extension: String,
    out: MutableList<Pair<String, Long>> = mutableListOf(),
): List<Pair<String, Long>> {
    memScoped {
        val findData = alloc<WIN32_FIND_DATAW>()
        val pattern = "$dir\\*"
        val handle = FindFirstFileW(pattern.wcstr.ptr, findData.ptr)
        if (handle == INVALID_HANDLE_VALUE || handle == null) {
            return out
        }
        try {
            do {
                val name = findData.cFileName.toKString()
                if (name != "." && name != "..") {
                    val fullPath = "$dir\\$name"
                    val isDir = (findData.dwFileAttributes and FILE_ATTRIBUTE_DIRECTORY.toUInt()) != 0u
                    if (isDir) {
                        collectFilesWithExtensionRecursive(fullPath, extension, out)
                    } else if (name.endsWith(extension, ignoreCase = true)) {
                        val size = (findData.nFileSizeHigh.toLong() shl 32) or
                            (findData.nFileSizeLow.toLong() and 0xFFFF_FFFFL)
                        out.add(fullPath to size)
                    }
                }
            } while (FindNextFileW(handle, findData.ptr) != 0)
        } finally {
            FindClose(handle)
        }
    }
    return out
}

private fun deleteDirRecursive(dir: String) {
    memScoped {
        val findData = alloc<WIN32_FIND_DATAW>()
        val handle = FindFirstFileW("$dir\\*".wcstr.ptr, findData.ptr)
        if (handle != INVALID_HANDLE_VALUE && handle != null) {
            try {
                do {
                    val name = findData.cFileName.toKString()
                    if (name != "." && name != "..") {
                        val fullPath = "$dir\\$name"
                        val isDir = (findData.dwFileAttributes and FILE_ATTRIBUTE_DIRECTORY.toUInt()) != 0u
                        if (isDir) {
                            deleteDirRecursive(fullPath)
                        } else {
                            DeleteFileW(fullPath.wcstr.ptr)
                        }
                    }
                } while (FindNextFileW(handle, findData.ptr) != 0)
            } finally {
                FindClose(handle)
            }
        }
        RemoveDirectoryW(dir.wcstr.ptr)
    }
}

private fun overwriteFileBytes(path: String, bytes: ByteArray) {
    memScoped {
        val handle = CreateFileW(
            path.wcstr.ptr,
            GENERIC_WRITE.toUInt(),
            0u,
            null,
            CREATE_ALWAYS.toUInt(),
            FILE_ATTRIBUTE_NORMAL.toUInt(),
            null,
        )
        assertTrue(handle != INVALID_HANDLE_VALUE && handle != null, "CreateFileW failed for $path")
        try {
            val written = alloc<UIntVar>()
            bytes.usePinned { pinned ->
                val ok = WriteFile(handle, pinned.addressOf(0), bytes.size.toUInt(), written.ptr, null)
                assertTrue(ok != 0 && written.value == bytes.size.toUInt(), "WriteFile failed for $path")
            }
        } finally {
            CloseHandle(handle)
        }
    }
}

private fun drawShaderCacheTestScene(canvas: Canvas) {
    canvas.clear(Color.makeARGB(0xFF, 0x12, 0x24, 0x36))
    val gradient = Gradient(
        Gradient.Colors(
            colors = arrayOf(Color4f(Color.RED), Color4f(Color.BLUE), Color4f(Color.GREEN)),
            positions = floatArrayOf(0.0f, 0.5f, 1.0f),
            tileMode = FilterTileMode.CLAMP,
            colorSpace = ColorSpace.sRGB,
        )
    )
    Shader.makeLinearGradient(16f, 16f, 240f, 240f, gradient).use { shader ->
        ImageFilter.makeBlur(6f, 6f, FilterTileMode.CLAMP).use { blur ->
            Paint().use { paint ->
                paint.shader = shader
                paint.imageFilter = blur
                canvas.drawRRect(RRect.makeLTRB(24f, 24f, 232f, 232f, 20f), paint)
            }
        }
    }
}

class NativeWin32Direct3DTest {

    @Test
    fun rejectsInvalidHwndCleanly() {
        assertNull(NativeWin32Direct3DContext.createOrNull(0L, 128, 128))
        assertFailsWith<RenderException> {
            NativeWin32Direct3DContext.create(0L, 128, 128)
        }
    }

    @Test
    fun opaqueSwapChainRenderReadPixelsResizeAndPresent() = withHiddenTestWindow(256, 256) { hwnd ->
        val ctx = NativeWin32Direct3DContext.createOrNull(
            hwnd = hwnd,
            width = 256,
            height = 256,
            transparent = false,
        )
        if (ctx == null) {
            println("Skipping NativeWin32Direct3DTest.opaqueSwapChainRenderReadPixelsResizeAndPresent: no hardware D3D12 adapter available")
            return@withHiddenTestWindow
        }

        try {
            println(
                "D3D12 Opaque Test Adapter='${ctx.adapterName}', VRAM=${ctx.adapterMemoryBytes / (1024 * 1024)}MB, " +
                    "tearing=${ctx.isAllowTearingEnabled}, dcomp=${ctx.isDirectCompositionActive}"
            )
            assertTrue(ctx.adapterName.isNotBlank(), "Expected non-blank D3D12 hardware adapter name")
            assertEquals(3, ctx.bufferCount)
            assertEquals(87, ctx.backBufferFormat) // DXGI_FORMAT_B8G8R8A8_UNORM
            assertFalse(ctx.isDirectCompositionActive)
            assertFalse(ctx.isDeviceLost)
            assertFalse(ctx.isDisposed)

            var bgPixel = 0
            var rectPixel = 0
            val bgColor = Color.makeARGB(0xFF, 0x10, 0x20, 0x30)
            val rectColor = Color.makeARGB(0xFF, 0xE0, 0x30, 0x20)

            val frame1 = ctx.renderFrame(
                width = 256,
                height = 256,
                syncInterval = 0,
                onSnapshot = { surface ->
                    assertEquals(256, surface.width)
                    assertEquals(256, surface.height)
                    bgPixel = readPixelArgb(surface, 10, 10)
                    rectPixel = readPixelArgb(surface, 80, 80)
                },
            ) { canvas, _, _ ->
                canvas.clear(bgColor)
                Paint().use { paint ->
                    paint.color = rectColor
                    canvas.drawRect(Rect.makeLTRB(32f, 32f, 160f, 160f), paint)
                }
            }
            assertTrue(frame1.isSuccess, "Frame 1 Present failed: HRESULT=0x${frame1.hresult.toUInt().toString(16)}")
            assertFalse(frame1.isDeviceLost)
            assertEquals(bgColor, bgPixel, "Expected background pixel 0x${bgColor.toUInt().toString(16)}, got 0x${bgPixel.toUInt().toString(16)}")
            assertEquals(rectColor, rectPixel, "Expected rect pixel 0x${rectColor.toUInt().toString(16)}, got 0x${rectPixel.toUInt().toString(16)}")

            // Second frame with VSync interval = 1
            val frame2 = ctx.renderFrame(width = 256, height = 256, syncInterval = 1) { canvas, _, _ ->
                canvas.clear(Color.makeARGB(0xFF, 0x40, 0x50, 0x60))
            }
            assertTrue(frame2.isSuccess, "Frame 2 (vsync=1) Present failed: HRESULT=0x${frame2.hresult.toUInt().toString(16)}")

            // Explicit resize and verify new back-buffer dimensions & pixels
            assertTrue(ctx.resize(384, 192), "Resize to 384x192 failed: HRESULT=0x${ctx.lastHResult.toUInt().toString(16)}")
            assertEquals(384, ctx.width)
            assertEquals(192, ctx.height)

            val greenColor = Color.makeARGB(0xFF, 0x20, 0xC0, 0x40)
            var resizedPixel = 0
            val frame3 = ctx.renderFrame(
                width = 384,
                height = 192,
                syncInterval = 0,
                onSnapshot = { surface ->
                    assertEquals(384, surface.width)
                    assertEquals(192, surface.height)
                    resizedPixel = readPixelArgb(surface, 350, 150)
                },
            ) { canvas, _, _ ->
                canvas.clear(greenColor)
            }
            assertTrue(frame3.isSuccess, "Frame 3 after resize Present failed: HRESULT=0x${frame3.hresult.toUInt().toString(16)}")
            assertEquals(greenColor, resizedPixel, "Expected green pixel after resize")

            // Implicit resize via acquireCurrentSurface + explicit flushAndPresent
            val shrunkSurface = ctx.acquireCurrentSurface(128, 96)
            assertTrue(shrunkSurface != null, "acquireCurrentSurface(128, 96) returned null")
            assertEquals(128, ctx.width)
            assertEquals(96, ctx.height)
            shrunkSurface.canvas.clear(Color.makeARGB(0xFF, 0x80, 0x40, 0xC0))
            val frame4 = ctx.flushAndPresent(shrunkSurface, syncInterval = 0)
            assertTrue(frame4.isSuccess, "Frame 4 Present failed: HRESULT=0x${frame4.hresult.toUInt().toString(16)}")

            assertTrue(ctx.waitForGpu(), "waitForGpu failed")
            assertFalse(ctx.isDeviceLost)
        } finally {
            ctx.dispose()
            // Verify idempotent dispose
            ctx.dispose()
            assertTrue(ctx.isDisposed)
        }
    }

    @Test
    fun transparentDirectCompositionSwapChainRenderAndResize() = withHiddenTestWindow(160, 160) { hwnd ->
        val ctx = NativeWin32Direct3DContext.createOrNull(
            hwnd = hwnd,
            width = 160,
            height = 160,
            transparent = true,
        )
        if (ctx == null) {
            println("Skipping NativeWin32Direct3DTest.transparentDirectCompositionSwapChainRenderAndResize: no hardware D3D12 adapter available")
            return@withHiddenTestWindow
        }

        try {
            println(
                "D3D12 Transparent Test Adapter='${ctx.adapterName}', dcomp=${ctx.isDirectCompositionActive}, " +
                    "tearing=${ctx.isAllowTearingEnabled}"
            )
            if (ctx.isDirectCompositionActive) {
                assertFalse(ctx.isAllowTearingEnabled, "Allow tearing must be disabled on DirectComposition swapchains")
            }

            var cornerPixel = -1
            var centerPixel = 0
            val translucentColor = Color.makeARGB(0x80, 0x40, 0x80, 0xC0)

            val res1 = ctx.renderFrame(
                width = 160,
                height = 160,
                syncInterval = 0,
                onSnapshot = { surface ->
                    cornerPixel = readPixelArgb(surface, 4, 4)
                    centerPixel = readPixelArgb(surface, 80, 80)
                },
            ) { canvas, _, _ ->
                canvas.clear(Color.TRANSPARENT)
                Paint().use { paint ->
                    paint.color = translucentColor
                    canvas.drawRect(Rect.makeLTRB(40f, 40f, 120f, 120f), paint)
                }
            }
            assertTrue(res1.isSuccess, "Transparent frame 1 Present failed: HRESULT=0x${res1.hresult.toUInt().toString(16)}")
            assertEquals(0, Color.getA(cornerPixel), "Expected transparent corner alpha=0, got ${Color.getA(cornerPixel)}")
            val centerAlpha = Color.getA(centerPixel)
            assertTrue(centerAlpha in 0x7E..0x82, "Expected semi-transparent alpha ~0x80, got 0x${centerAlpha.toString(16)}")

            assertTrue(ctx.resize(240, 180), "Transparent resize to 240x180 failed")
            val res2 = ctx.renderFrame(width = 240, height = 180, syncInterval = 0) { canvas, _, _ ->
                canvas.clear(Color.TRANSPARENT)
                Paint().use { paint ->
                    paint.color = Color.makeARGB(0xC0, 0x20, 0x90, 0xF0)
                    canvas.drawRect(Rect.makeLTRB(10f, 10f, 230f, 170f), paint)
                }
            }
            assertTrue(res2.isSuccess, "Transparent frame 2 Present failed: HRESULT=0x${res2.hresult.toUInt().toString(16)}")
            assertFalse(ctx.isDeviceLost)
        } finally {
            ctx.dispose()
            assertTrue(ctx.isDisposed)
        }
    }

    @Test
    fun multiFrameFenceCyclingAndRecreateOnSameHwnd() = withHiddenTestWindow(200, 150) { hwnd ->
        val ctx1 = NativeWin32Direct3DContext.createOrNull(hwnd, 200, 150, transparent = false)
            ?: return@withHiddenTestWindow
        try {
            for (frame in 0 until 10) {
                val r = (frame * 25) and 0xFF
                val g = (255 - frame * 20) and 0xFF
                val b = ((frame * 40) + 30) and 0xFF
                val res = ctx1.renderFrame(200, 150, syncInterval = 0) { canvas, w, h ->
                    canvas.clear(Color.makeARGB(0xFF, r, g, b))
                    Paint().use { paint ->
                        paint.color = Color.WHITE
                        canvas.drawRect(Rect.makeXYWH(frame * 8f, 10f, 40f, (h - 20).toFloat()), paint)
                    }
                }
                assertTrue(res.isSuccess, "Frame $frame Present failed: HRESULT=0x${res.hresult.toUInt().toString(16)}")
            }
            assertTrue(ctx1.waitForGpu())
        } finally {
            ctx1.dispose()
        }

        // Recreate a fresh D3D12 context on the same HWND to verify clean COM/swapchain teardown
        val ctx2 = NativeWin32Direct3DContext.create(hwnd, 200, 150, transparent = false)
        try {
            val res = ctx2.renderFrame(200, 150, syncInterval = 0) { canvas, _, _ ->
                canvas.clear(Color.makeARGB(0xFF, 0x33, 0x66, 0x99))
            }
            assertTrue(res.isSuccess, "Recreated context Present failed: HRESULT=0x${res.hresult.toUInt().toString(16)}")
            assertFalse(ctx2.isDeviceLost)
        } finally {
            ctx2.dispose()
        }
    }

    @Test
    fun persistsCompiledShadersToDiskCacheAcrossContexts() = withHiddenTestWindow(256, 256) { hwnd ->
        val prevEnabled = getWinEnvVarOrNull("SKIKO_SHADER_CACHE")
        val prevDir = getWinEnvVarOrNull("SKIKO_SHADER_CACHE_DIR")
        val tempCacheDir = createTempCacheDir("skiko_shader_cache_test")
        try {
            setWinEnvVar("SKIKO_SHADER_CACHE", null)
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", tempCacheDir)

            val ctx1 = NativeWin32Direct3DContext.createOrNull(hwnd, 256, 256, transparent = false)
            if (ctx1 == null) {
                println("Skipping NativeWin32Direct3DTest.persistsCompiledShadersToDiskCacheAcrossContexts: no hardware D3D12 adapter available")
                return@withHiddenTestWindow
            }

            var cornerPixel1 = 0
            var centerPixel1 = 0
            try {
                val res1 = ctx1.renderFrame(
                    width = 256,
                    height = 256,
                    syncInterval = 0,
                    onSnapshot = { surface ->
                        cornerPixel1 = readPixelArgb(surface, 4, 4)
                        centerPixel1 = readPixelArgb(surface, 128, 128)
                    },
                ) { canvas, _, _ ->
                    drawShaderCacheTestScene(canvas)
                }
                assertTrue(res1.isSuccess, "First context Present failed: HRESULT=0x${res1.hresult.toUInt().toString(16)}")
            } finally {
                ctx1.close()
            }

            val binFiles = collectFilesWithExtensionRecursive(tempCacheDir, ".bin")
            val dxbcFiles = collectFilesWithExtensionRecursive(tempCacheDir, ".dxbc")
            println(
                "Win32 Shader Cache test dir=$tempCacheDir " +
                    "binFileCount=${binFiles.size} binSizes=${binFiles.map { it.second }} " +
                    "dxbcFileCount=${dxbcFiles.size} dxbcSizes=${dxbcFiles.map { it.second }}"
            )
            assertTrue(
                binFiles.isNotEmpty(),
                "Expected at least one .bin shader cache file under $tempCacheDir, found 0"
            )
            assertTrue(
                dxbcFiles.isNotEmpty(),
                "Expected at least one .dxbc shader cache file under $tempCacheDir, found 0"
            )

            val ctx2 = NativeWin32Direct3DContext.createOrNull(hwnd, 256, 256, transparent = false)
            if (ctx2 == null) {
                println("Skipping second context check in persistsCompiledShadersToDiskCacheAcrossContexts: no hardware D3D12 adapter available")
                return@withHiddenTestWindow
            }

            var cornerPixel2 = 0
            var centerPixel2 = 0
            try {
                val res2 = ctx2.renderFrame(
                    width = 256,
                    height = 256,
                    syncInterval = 0,
                    onSnapshot = { surface ->
                        cornerPixel2 = readPixelArgb(surface, 4, 4)
                        centerPixel2 = readPixelArgb(surface, 128, 128)
                    },
                ) { canvas, _, _ ->
                    drawShaderCacheTestScene(canvas)
                }
                assertTrue(res2.isSuccess, "Second context Present failed: HRESULT=0x${res2.hresult.toUInt().toString(16)}")
            } finally {
                ctx2.close()
            }

            assertEquals(cornerPixel1, cornerPixel2, "Corner pixel mismatch between first and cached D3D12 context")
            assertEquals(centerPixel1, centerPixel2, "Center pixel mismatch between first and cached D3D12 context")
        } finally {
            setWinEnvVar("SKIKO_SHADER_CACHE", prevEnabled)
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", prevDir)
            deleteDirRecursive(tempCacheDir)
        }
    }

    @Test
    fun persistsD3D12PsoLibraryAcrossContextsWithDiskHitsAndCorruptRecovery() = withHiddenTestWindow(256, 256) { hwnd ->
        val prevEnabled = getWinEnvVarOrNull("SKIKO_SHADER_CACHE")
        val prevDisable = getWinEnvVarOrNull("SKIKO_DISABLE_SHADER_CACHE")
        val prevDir = getWinEnvVarOrNull("SKIKO_SHADER_CACHE_DIR")
        val prevStats = getWinEnvVarOrNull("SKIKO_SHADER_CACHE_STATS")
        val tempCacheDir = createTempCacheDir("skiko_pso_cache_test")
        try {
            setWinEnvVar("SKIKO_SHADER_CACHE", null)
            setWinEnvVar("SKIKO_DISABLE_SHADER_CACHE", null)
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", tempCacheDir)
            setWinEnvVar("SKIKO_SHADER_CACHE_STATS", "1")

            fun renderAndSnapshot(): Pair<Int, Int>? {
                val ctx = NativeWin32Direct3DContext.createOrNull(hwnd, 256, 256, transparent = false)
                    ?: return null
                var corner = 0
                var center = 0
                try {
                    val res = ctx.renderFrame(
                        width = 256,
                        height = 256,
                        syncInterval = 0,
                        onSnapshot = { surface ->
                            corner = readPixelArgb(surface, 4, 4)
                            center = readPixelArgb(surface, 128, 128)
                        },
                    ) { canvas, _, _ ->
                        drawShaderCacheTestScene(canvas)
                    }
                    assertTrue(res.isSuccess, "Present failed: HRESULT=0x${res.hresult.toUInt().toString(16)}")
                } finally {
                    ctx.close()
                }
                return corner to center
            }

            // Pass 1: Cold cache -> must compile PSOs, store them, and flush pso_library.bin + async .bin/.dxbc
            resetWin32D3DPsoCacheStats()
            val pixels1 = renderAndSnapshot()
            if (pixels1 == null) {
                println("Skipping persistsD3D12PsoLibraryAcrossContextsWithDiskHitsAndCorruptRecovery: no hardware D3D12 adapter")
                return@withHiddenTestWindow
            }
            val stats1 = getWin32D3DPsoCacheStats()
            val psoFiles1 = collectFilesWithExtensionRecursive(tempCacheDir, "pso_library.bin")
            val allBinFiles1 = collectFilesWithExtensionRecursive(tempCacheDir, ".bin")
            val skiaBinFiles1 = allBinFiles1.filterNot { it.first.endsWith("pso_library.bin", ignoreCase = true) }
            val dxbcFiles1 = collectFilesWithExtensionRecursive(tempCacheDir, ".dxbc")
            println("PSO Pass 1 (cold): $stats1 psoFiles=$psoFiles1 skiaBins=${skiaBinFiles1.size} dxbc=${dxbcFiles1.size}")
            assertTrue(stats1.misses > 0, "Expected cold PSO misses > 0, got $stats1")
            assertTrue(stats1.stores > 0, "Expected cold PSO stores > 0, got $stats1")
            assertTrue(stats1.saves >= 1, "Expected cold PSO saves >= 1, got $stats1")
            assertEquals(0L, stats1.loadErrors, "Expected zero PSO load errors on cold pass, got $stats1")
            assertEquals(1, psoFiles1.size, "Expected exactly one pso_library.bin under $tempCacheDir")
            assertTrue(psoFiles1[0].second > 32L, "Expected non-empty pso_library.bin payload, got ${psoFiles1[0].second} bytes")
            assertTrue(skiaBinFiles1.isNotEmpty(), "Expected async Skia .bin files flushed on context close")
            assertTrue(dxbcFiles1.isNotEmpty(), "Expected async .dxbc files flushed on context close")

            // Pass 2: Warm cache on a brand-new ID3D12Device + GrDirectContext -> 100% PSO hits from disk!
            resetWin32D3DPsoCacheStats()
            val pixels2 = renderAndSnapshot()!!
            val stats2 = getWin32D3DPsoCacheStats()
            println("PSO Pass 2 (warm disk reload): $stats2")
            assertTrue(stats2.hits > 0, "Expected warm PSO disk hits > 0, got $stats2")
            assertEquals(0L, stats2.misses, "Expected warm PSO misses == 0 on identical scene, got $stats2")
            assertEquals(0L, stats2.loadErrors, "Expected zero PSO load errors on warm reload, got $stats2")
            assertEquals(pixels1, pixels2, "Pixel mismatch between cold and PSO-cached D3D12 context")

            // Pass 3: Corrupt pso_library.bin on disk -> must fail-open, discard corrupt blob, rebuild cleanly
            overwriteFileBytes(psoFiles1[0].first, ByteArray(128) { (it * 37 + 0x5A).toByte() })
            resetWin32D3DPsoCacheStats()
            val pixels3 = renderAndSnapshot()!!
            val stats3 = getWin32D3DPsoCacheStats()
            println("PSO Pass 3 (corrupt recovery): $stats3")
            assertTrue(stats3.discards >= 1, "Expected corrupt pso_library.bin discard >= 1, got $stats3")
            assertTrue(stats3.stores > 0, "Expected PSO rebuild stores > 0 after corrupt discard, got $stats3")
            assertTrue(stats3.saves >= 1, "Expected PSO rebuild saves >= 1 after corrupt discard, got $stats3")
            assertEquals(pixels1, pixels3, "Pixel mismatch after corrupt pso_library.bin recovery")

            // Pass 4: Warm reload after recovery -> back to 100% disk hits
            resetWin32D3DPsoCacheStats()
            val pixels4 = renderAndSnapshot()!!
            val stats4 = getWin32D3DPsoCacheStats()
            println("PSO Pass 4 (post-recovery warm reload): $stats4")
            assertTrue(stats4.hits > 0, "Expected post-recovery PSO hits > 0, got $stats4")
            assertEquals(0L, stats4.misses, "Expected post-recovery PSO misses == 0, got $stats4")
            assertEquals(pixels1, pixels4, "Pixel mismatch after post-recovery warm reload")
        } finally {
            setWinEnvVar("SKIKO_SHADER_CACHE", prevEnabled)
            setWinEnvVar("SKIKO_DISABLE_SHADER_CACHE", prevDisable)
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", prevDir)
            setWinEnvVar("SKIKO_SHADER_CACHE_STATS", prevStats)
            deleteDirRecursive(tempCacheDir)
        }
    }

    @Test
    fun honorsDisableShaderCacheEnvVar() = withHiddenTestWindow(192, 192) { hwnd ->
        val prevEnabled = getWinEnvVarOrNull("SKIKO_SHADER_CACHE")
        val prevDisable = getWinEnvVarOrNull("SKIKO_DISABLE_SHADER_CACHE")
        val prevDir = getWinEnvVarOrNull("SKIKO_SHADER_CACHE_DIR")
        val tempCacheDir = createTempCacheDir("skiko_disable_cache_test")
        try {
            setWinEnvVar("SKIKO_SHADER_CACHE", null)
            setWinEnvVar("SKIKO_DISABLE_SHADER_CACHE", "1")
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", tempCacheDir)

            val ctx = NativeWin32Direct3DContext.createOrNull(hwnd, 192, 192, transparent = false)
            if (ctx == null) {
                println("Skipping honorsDisableShaderCacheEnvVar: no hardware D3D12 adapter")
                return@withHiddenTestWindow
            }
            try {
                val res = ctx.renderFrame(192, 192, syncInterval = 0) { canvas, _, _ ->
                    drawShaderCacheTestScene(canvas)
                }
                assertTrue(res.isSuccess, "Render with SKIKO_DISABLE_SHADER_CACHE=1 failed")
            } finally {
                ctx.close()
            }

            val binFiles = collectFilesWithExtensionRecursive(tempCacheDir, ".bin")
            val dxbcFiles = collectFilesWithExtensionRecursive(tempCacheDir, ".dxbc")
            assertTrue(binFiles.isEmpty(), "Expected no .bin files when SKIKO_DISABLE_SHADER_CACHE=1, found $binFiles")
            assertTrue(dxbcFiles.isEmpty(), "Expected no .dxbc files when SKIKO_DISABLE_SHADER_CACHE=1, found $dxbcFiles")
        } finally {
            setWinEnvVar("SKIKO_SHADER_CACHE", prevEnabled)
            setWinEnvVar("SKIKO_DISABLE_SHADER_CACHE", prevDisable)
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", prevDir)
            deleteDirRecursive(tempCacheDir)
        }
    }

    @Test
    fun resizeNoOpAndRapidSequentialResizesRenderCleanly() = withHiddenTestWindow(256, 256) { hwnd ->
        val ctx = NativeWin32Direct3DContext.createOrNull(hwnd, 256, 256, transparent = false)
            ?: return@withHiddenTestWindow
        try {
            // Warm up fence values on all 3 swapchain buffers
            for (i in 0 until 4) {
                val res = ctx.renderFrame(256, 256, syncInterval = 0) { canvas, _, _ ->
                    canvas.clear(Color.makeARGB(0xFF, 0x20 + i * 10, 0x40, 0x60))
                }
                assertTrue(res.isSuccess, "Warmup frame $i failed")
            }

            // No-op resize with identical dimensions must succeed cleanly
            assertTrue(ctx.resize(256, 256), "No-op resize(256, 256) failed")
            assertEquals(256, ctx.width)
            assertEquals(256, ctx.height)

            // Rapid sequential resizes across multiple dimensions
            val steps = listOf(
                Triple(384, 192, Color.makeARGB(0xFF, 0xC0, 0x20, 0x40)),
                Triple(192, 320, Color.makeARGB(0xFF, 0x20, 0xC0, 0x60)),
                Triple(320, 240, Color.makeARGB(0xFF, 0x30, 0x50, 0xD0)),
                Triple(256, 256, Color.makeARGB(0xFF, 0xE0, 0xA0, 0x20)),
            )
            for ((w, h, color) in steps) {
                var sampled = 0
                val res = ctx.renderFrame(
                    width = w,
                    height = h,
                    syncInterval = 0,
                    onSnapshot = { surface ->
                        assertEquals(w, surface.width)
                        assertEquals(h, surface.height)
                        sampled = readPixelArgb(surface, w - 12, h - 12)
                    },
                ) { canvas, _, _ ->
                    canvas.clear(color)
                }
                assertTrue(res.isSuccess, "Resize step ${w}x${h} failed: HRESULT=0x${res.hresult.toUInt().toString(16)}")
                assertEquals(w, ctx.width)
                assertEquals(h, ctx.height)
                assertEquals(color, sampled, "Pixel mismatch after resize to ${w}x${h}")
                assertFalse(ctx.isDeviceLost)
            }
        } finally {
            ctx.dispose()
        }
    }

    @Test
    fun asyncBackgroundWriterFlushesShadersAndDebouncedPsoLibraryWhileContextAlive() = withHiddenTestWindow(256, 256) { hwnd ->
        val prevEnabled = getWinEnvVarOrNull("SKIKO_SHADER_CACHE")
        val prevDisable = getWinEnvVarOrNull("SKIKO_DISABLE_SHADER_CACHE")
        val prevDir = getWinEnvVarOrNull("SKIKO_SHADER_CACHE_DIR")
        val tempCacheDir = createTempCacheDir("skiko_async_bg_flush_test")
        try {
            setWinEnvVar("SKIKO_SHADER_CACHE", null)
            setWinEnvVar("SKIKO_DISABLE_SHADER_CACHE", null)
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", tempCacheDir)
            resetWin32D3DPsoCacheStats()

            val ctx = NativeWin32Direct3DContext.createOrNull(hwnd, 256, 256, transparent = false)
            if (ctx == null) {
                println("Skipping asyncBackgroundWriterFlushesShadersAndDebouncedPsoLibraryWhileContextAlive: no hardware D3D12 adapter")
                return@withHiddenTestWindow
            }
            try {
                val res = ctx.renderFrame(256, 256, syncInterval = 0) { canvas, _, _ ->
                    drawShaderCacheTestScene(canvas)
                }
                assertTrue(res.isSuccess, "Present failed")

                // Without closing ctx, wait up to 2.5s for the 500ms debounced background worker to persist everything.
                var psoPersisted = false
                var skiaBinsPersisted = false
                var dxbcPersisted = false
                for (attempt in 0 until 50) {
                    val psoFiles = collectFilesWithExtensionRecursive(tempCacheDir, "pso_library.bin")
                    val allBins = collectFilesWithExtensionRecursive(tempCacheDir, ".bin")
                    val skiaBins = allBins.filterNot { it.first.endsWith("pso_library.bin", ignoreCase = true) }
                    val dxbcFiles = collectFilesWithExtensionRecursive(tempCacheDir, ".dxbc")
                    psoPersisted = psoFiles.isNotEmpty() && psoFiles[0].second > 32L
                    skiaBinsPersisted = skiaBins.isNotEmpty()
                    dxbcPersisted = dxbcFiles.isNotEmpty()
                    if (psoPersisted && skiaBinsPersisted && dxbcPersisted) {
                        break
                    }
                    Sleep(50u)
                }
                assertTrue(skiaBinsPersisted, "Expected background worker to persist Skia .bin files while context is alive")
                assertTrue(dxbcPersisted, "Expected background worker to persist .dxbc files while context is alive")
                assertTrue(psoPersisted, "Expected debounced background worker to persist pso_library.bin while context is alive")
                val stats = getWin32D3DPsoCacheStats()
                assertTrue(stats.saves >= 1, "Expected background debounced save >= 1 before close, got $stats")
            } finally {
                ctx.close()
            }
        } finally {
            setWinEnvVar("SKIKO_SHADER_CACHE", prevEnabled)
            setWinEnvVar("SKIKO_DISABLE_SHADER_CACHE", prevDisable)
            setWinEnvVar("SKIKO_SHADER_CACHE_DIR", prevDir)
            deleteDirRecursive(tempCacheDir)
        }
    }

    @Test
    fun renderNodeSkipsDrawingWhenAlphaZeroAndDrawsWhenAlphaOne() {
        val bgColor = Color.makeARGB(0xFF, 0x10, 0x20, 0x30)
        val rectColor = Color.makeARGB(0xFF, 0xE0, 0x30, 0x20)
        val surface = Surface.makeRasterN32Premul(64, 64)
        val context = RenderNodeContext(snapshotCache = true)
        val node = RenderNode(context)
        try {
            node.bounds = Rect.makeLTRB(0f, 0f, 64f, 64f)
            val recordCanvas = node.beginRecording()
            Paint().use { paint ->
                paint.color = rectColor
                recordCanvas.drawRect(Rect.makeLTRB(8f, 8f, 56f, 56f), paint)
            }
            node.endRecording()

            surface.canvas.clear(bgColor)
            node.alpha = 0f
            node.drawInto(surface.canvas)
            assertEquals(
                bgColor,
                readPixelArgb(surface, 32, 32),
                "RenderNode with alpha=0f must skip drawing and leave background pixel unchanged"
            )

            surface.canvas.clear(bgColor)
            node.alpha = 1f
            node.drawInto(surface.canvas)
            assertEquals(
                rectColor,
                readPixelArgb(surface, 32, 32),
                "RenderNode with alpha=1f should draw expected pixel"
            )
            assertEquals(bgColor, readPixelArgb(surface, 2, 2))
        } finally {
            node.close()
            context.close()
            surface.close()
        }
    }
}

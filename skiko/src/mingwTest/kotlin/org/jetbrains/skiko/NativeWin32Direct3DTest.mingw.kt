@file:OptIn(ExperimentalForeignApi::class)

package org.jetbrains.skiko

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.staticCFunction
import kotlinx.cinterop.wcstr
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Color
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.impl.use
import platform.windows.CreateWindowExW
import platform.windows.DefWindowProcW
import platform.windows.DestroyWindow
import platform.windows.GetModuleHandleW
import platform.windows.HWND
import platform.windows.LPARAM
import platform.windows.LRESULT
import platform.windows.RegisterClassExW
import platform.windows.UINT
import platform.windows.WNDCLASSEXW
import platform.windows.WPARAM
import platform.windows.WS_OVERLAPPEDWINDOW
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
            assertEquals(2, ctx.bufferCount)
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
}

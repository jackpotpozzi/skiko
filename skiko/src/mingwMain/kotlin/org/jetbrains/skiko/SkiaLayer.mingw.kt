package org.jetbrains.skiko

import org.jetbrains.skia.Canvas
import org.jetbrains.skia.PixelGeometry

actual open class SkiaLayer {
    actual var renderApi: GraphicsApi = GraphicsApi.OPENGL
    actual val contentScale: Float = 1f
    actual val pixelGeometry: PixelGeometry = PixelGeometry.UNKNOWN
    actual var fullscreen: Boolean = false
    actual val component: Any? = null
    actual var renderDelegate: SkikoRenderDelegate? = null

    actual fun attachTo(container: Any) {
    }

    actual fun detach() {
    }

    actual fun needRender(throttledToVsync: Boolean) {
    }

    @Deprecated(
        message = "Use needRender() instead",
        replaceWith = ReplaceWith("needRender()")
    )
    actual fun needRedraw() = needRender()

    internal actual fun draw(canvas: Canvas) {
        renderDelegate?.onRender(canvas, 0, 0, currentNanoTime())
    }
}

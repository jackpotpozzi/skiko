package org.jetbrains.skiko

import org.jetbrains.skia.GLAssembledInterface
import org.jetbrains.skia.defaultLanguageTag
import org.jetbrains.skia.impl.Native.Companion.NullPointer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MingwNativeTest {
    @Test
    fun defaultLanguageTagWorks() {
        val tag = defaultLanguageTag()
        assertTrue(tag.isNotBlank(), "Expected non-blank defaultLanguageTag()")
    }

    @Test
    fun systemThemeAndSkiaLayerDoNotCrash() {
        val theme = currentSystemTheme
        assertTrue(theme in SystemTheme.entries)

        val layer = SkiaLayer()
        assertEquals(GraphicsApi.OPENGL, layer.renderApi)
        assertEquals(1f, layer.contentScale)
        layer.needRender()
        layer.attachTo(Unit)
        layer.detach()
    }

    @Test
    fun glAssembledInterfaceRejectsNullProc() {
        assertFailsWith<RenderException> {
            GLAssembledInterface.createFromNativePointers(NullPointer, NullPointer)
        }
    }
}

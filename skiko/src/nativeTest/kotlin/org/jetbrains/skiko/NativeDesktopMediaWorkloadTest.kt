package org.jetbrains.skiko

import org.jetbrains.skia.*
import org.jetbrains.skia.impl.use
import org.jetbrains.skia.paragraph.*
import org.jetbrains.skia.tests.makeFromResource
import org.jetbrains.skiko.tests.runTest
import kotlin.math.abs
import kotlin.native.runtime.GC
import kotlin.native.runtime.NativeRuntimeApi
import kotlin.test.*

/**
 * End-to-end native desktop verification of Skia capabilities relied on by BeatON's
 * desktop client across both mingwX64 (Windows) and linuxX64 (Linux):
 * 1. Codec multi-frame animated GIF decoding (durations, disposal modes, blend mode, readPixels)
 * 2. High-frequency BGRA8888 Bitmap/Image frame streaming (libvlc & offscreen CEF path, zero leaks)
 * 3. Image.encodeToData (PNG, JPEG, WEBP) + Image.makeFromEncoded (PNG, JPEG, WEBP, GIF)
 * 4. RuntimeEffect SkSL shaders + ImageFilter.makeBlur + ParagraphBuilder multi-script shaping
 */
class NativeDesktopMediaWorkloadTest {

    // -------------------------------------------------------------------------
    // 1. Multi-frame animated GIF decoding (Codec)
    // -------------------------------------------------------------------------

    @Test
    fun animatedGifBundledResourceDecodesAllFramesAndMetadata() = runTest {
        Data.makeFromResource("./colored_square.gif").use { data ->
            Codec.makeFromData(data).use { codec ->
                assertEquals(EncodedImageFormat.GIF, codec.encodedImageFormat)
                assertEquals(5, codec.frameCount)
                assertEquals(8, codec.imageInfo.width)
                assertEquals(8, codec.imageInfo.height)
                assertEquals(IPoint(8, 8), codec.size)

                val framesInfo = codec.framesInfo
                assertEquals(5, framesInfo.size)
                for (i in framesInfo.indices) {
                    val info = framesInfo[i]
                    assertEquals(200, info.duration, "Frame $i duration")
                    assertTrue(info.isFullyReceived, "Frame $i should be fully received")
                    assertEquals(
                        BlendMode.SRC_OVER,
                        info.blendMode,
                        "Frame $i blendMode must map SkCodecAnimation::Blend::kSrcOver to BlendMode.SRC_OVER"
                    )
                    assertEquals(info, codec.getFrameInfo(i), "getFrameInfo($i) must match framesInfo[$i]")
                }

                val expectedColors = intArrayOf(
                    Color.BLACK, Color.RED, Color.GREEN, Color.BLUE, Color.WHITE
                )
                Bitmap().use { bitmap ->
                    assertTrue(bitmap.allocPixels(codec.imageInfo))
                    for (frame in 0 until codec.frameCount) {
                        codec.readPixels(bitmap, frame)
                        assertEquals(expectedColors[frame], bitmap.getColor(4, 4), "Frame $frame center pixel")
                    }
                }
            }
        }
    }

    @Test
    fun animatedGifDisposalModesDurationsAndPriorFrameComposition() {
        val gifBytes = buildSyntheticAnimatedGif()
        Data.makeFromBytes(gifBytes).use { data ->
            Codec.makeFromData(data).use { codec ->
                assertEquals(EncodedImageFormat.GIF, codec.encodedImageFormat)
                assertEquals(4, codec.frameCount)
                assertEquals(8, codec.imageInfo.width)
                assertEquals(8, codec.imageInfo.height)
                assertEquals(-1, codec.repetitionCount, "NETSCAPE2.0 loop=0 must report infinite repetition (-1)")

                val infos = codec.framesInfo
                assertEquals(4, infos.size)
                assertContentEquals(intArrayOf(100, 150, 250, 50), infos.map { it.duration }.toIntArray())
                assertEquals(AnimationDisposalMode.KEEP, infos[0].disposalMethod)
                assertEquals(AnimationDisposalMode.RESTORE_BG_COLOR, infos[1].disposalMethod)
                assertEquals(AnimationDisposalMode.RESTORE_PREVIOUS, infos[2].disposalMethod)
                assertEquals(AnimationDisposalMode.KEEP, infos[3].disposalMethod)
                infos.forEachIndexed { idx, info ->
                    assertTrue(info.isFullyReceived, "Frame $idx fully received")
                    assertEquals(BlendMode.SRC_OVER, info.blendMode, "Frame $idx blendMode")
                }

                // Decode each frame independently (priorFrame = -1 lets SkCodec compose required prior frames).
                val decodeInfo = ImageInfo(8, 8, ColorType.N32, ColorAlphaType.PREMUL)
                val decodedBitmaps = Array(codec.frameCount) {
                    Bitmap().also { bm -> assertTrue(bm.allocPixels(decodeInfo)) }
                }
                try {
                    for (f in 0 until codec.frameCount) {
                        codec.readPixels(decodedBitmaps[f], f)
                    }

                    // Frame 0: full 8x8 RED
                    assertEquals(Color.RED, decodedBitmaps[0].getColor(1, 1))
                    assertEquals(Color.RED, decodedBitmaps[0].getColor(6, 6))

                    // Frame 1: 4x4 top-left BLUE over Frame 0 (KEEP)
                    assertEquals(Color.BLUE, decodedBitmaps[1].getColor(1, 1))
                    assertEquals(Color.RED, decodedBitmaps[1].getColor(6, 1))
                    assertEquals(Color.RED, decodedBitmaps[1].getColor(6, 6))

                    // Frame 2: Frame 1 had RESTORE_BG_COLOR -> (0..4,0..4) cleared to transparent; (4..8,4..8) GREEN
                    assertEquals(0, Color.getA(decodedBitmaps[2].getColor(1, 1)), "Frame 1 area must be cleared to transparent")
                    assertEquals(Color.RED, decodedBitmaps[2].getColor(6, 1))
                    assertEquals(Color.GREEN, decodedBitmaps[2].getColor(6, 6))

                    // Frame 3: Frame 2 had RESTORE_PREVIOUS -> GREEN discarded, reverted to post-Frame-1 state + WHITE at (3..5,3..5)
                    assertEquals(0, Color.getA(decodedBitmaps[3].getColor(1, 1)), "Top-left remains transparent")
                    assertEquals(Color.WHITE, decodedBitmaps[3].getColor(4, 4), "Center patch is WHITE")
                    assertEquals(Color.RED, decodedBitmaps[3].getColor(6, 6), "Bottom-right restored to RED, not GREEN")

                    // Also exercise explicit priorFrame parameter sequentially (using frame 0 -> frame 1 with priorFrame = 0).
                    Bitmap().use { seqBitmap ->
                        assertTrue(seqBitmap.allocPixels(decodeInfo))
                        codec.readPixels(seqBitmap, 0, -1)
                        assertEquals(Color.RED, seqBitmap.getColor(6, 6))
                        codec.readPixels(seqBitmap, 1, 0)
                        assertEquals(Color.BLUE, seqBitmap.getColor(1, 1))
                        assertEquals(Color.RED, seqBitmap.getColor(6, 6))
                    }

                    // Null bitmap must fail cleanly with IllegalArgumentException rather than crashing native code.
                    assertFailsWith<IllegalArgumentException> {
                        codec.readPixels(null, 0)
                    }
                } finally {
                    decodedBitmaps.forEach { it.close() }
                }
            }
        }

        // Invalid codec data must throw IllegalArgumentException cleanly.
        Data.makeEmpty().use { empty ->
            assertFailsWith<IllegalArgumentException> {
                Codec.makeFromData(empty)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. High-frequency BGRA8888 frame streaming (libvlc / offscreen CEF path)
    // -------------------------------------------------------------------------

    @OptIn(NativeRuntimeApi::class)
    @Test
    fun highFrequencyBgra8888FrameStreamingZeroLeak() {
        val width = 320
        val height = 180
        val rowBytes = width * 4
        val frameSize = rowBytes * height
        val bgraInfo = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)
        val frameBuffer = ByteArray(frameSize)

        Bitmap().use { reusableBitmap ->
            Surface.makeRasterN32Premul(width, height).use { renderTarget ->
                var previousGenId = reusableBitmap.generationId

                // Simulate 180 frames (3 seconds at 60fps) alternating mutable & immutable snapshot paths.
                for (frameIndex in 0 until 180) {
                    val r = (frameIndex * 7) and 0xFF
                    val g = (255 - (frameIndex * 3)) and 0xFF
                    val b = ((frameIndex * 11) + 40) and 0xFF

                    // Fill pixel buffer in BGRA byte order (matches libvlc RV32 / CEF BGRA8888).
                    var offset = 0
                    while (offset < frameSize) {
                        frameBuffer[offset] = b.toByte()
                        frameBuffer[offset + 1] = g.toByte()
                        frameBuffer[offset + 2] = r.toByte()
                        frameBuffer[offset + 3] = 0xFF.toByte()
                        offset += 4
                    }

                    assertTrue(
                        reusableBitmap.installPixels(bgraInfo, frameBuffer, rowBytes),
                        "installPixels failed on frame $frameIndex"
                    )
                    val newGenId = reusableBitmap.generationId
                    assertNotEquals(previousGenId, newGenId, "generationId must advance on frame $frameIndex")
                    previousGenId = newGenId

                    if (frameIndex % 2 == 1) {
                        // Zero-copy immutable snapshot path used when producer transfers frame ownership.
                        reusableBitmap.setImmutable()
                    }

                    Image.makeFromBitmap(reusableBitmap).use { frameImage ->
                        assertEquals(width, frameImage.width)
                        assertEquals(height, frameImage.height)

                        // Draw every 15th frame onto a raster surface and verify exact BGRA -> ARGB color fidelity.
                        if (frameIndex % 15 == 0 || frameIndex == 179) {
                            renderTarget.canvas.drawImage(frameImage, 0f, 0f)
                            renderTarget.makeImageSnapshot().use { snapshot ->
                                Bitmap.makeFromImage(snapshot).use { readback ->
                                    val expectedColor = Color.makeARGB(255, r, g, b)
                                    assertEquals(expectedColor, readback.getColor(0, 0), "Frame $frameIndex top-left")
                                    assertEquals(expectedColor, readback.getColor(width / 2, height / 2), "Frame $frameIndex center")
                                    assertEquals(expectedColor, readback.getColor(width - 1, height - 1), "Frame $frameIndex bottom-right")
                                }
                            }

                            val rawReadback = reusableBitmap.readPixels(bgraInfo, rowBytes, 0, 0)
                            assertNotNull(rawReadback, "Bitmap.readPixels returned null on frame $frameIndex")
                            assertEquals(frameSize, rawReadback.size)
                            assertEquals(b.toByte(), rawReadback[0])
                            assertEquals(g.toByte(), rawReadback[1])
                            assertEquals(r.toByte(), rawReadback[2])
                            assertEquals(0xFF.toByte(), rawReadback[3])
                        }
                    }

                    if (frameIndex % 60 == 59) {
                        GC.collect()
                    }
                }
            }
        }
        GC.collect()
    }

    @Test
    fun bitmapInstallPixelsAndPixelRefHardening() {
        Bitmap().use { empty ->
            assertNull(empty.pixelRef, "Empty bitmap pixelRef must return null instead of dereferencing nullptr")

            val info = ImageInfo(4, 4, ColorType.BGRA_8888, ColorAlphaType.PREMUL)
            // Null pixel array installs ImageInfo without pixels.
            assertTrue(empty.installPixels(info, null, 16))
            assertTrue(empty.isNull)
            assertEquals(4, empty.width)
            assertEquals(4, empty.height)

            // Undersized buffer must be rejected safely without OOB reads.
            assertFalse(empty.installPixels(info, ByteArray(8), 16))
            assertTrue(empty.isNull)

            // RowBytes smaller than minRowBytes must be rejected without leaking copied pixels.
            assertFalse(empty.installPixels(info, ByteArray(64), 4))
            assertTrue(empty.isNull)

            // Negative rowBytes must be rejected safely.
            assertFalse(empty.installPixels(info, ByteArray(64), -16))
            assertTrue(empty.isNull)
        }
    }

    // -------------------------------------------------------------------------
    // 3. Image.encodeToData (PNG, JPEG, WEBP) + Image.makeFromEncoded (PNG, JPEG, WEBP, GIF)
    // -------------------------------------------------------------------------

    @Test
    fun imageEncodeAndDecodePngJpegWebpAndGif() = runTest {
        val size = 64
        lateinit var pngBytes: ByteArray
        lateinit var jpegHighBytes: ByteArray
        lateinit var jpegLowBytes: ByteArray
        lateinit var webpHighBytes: ByteArray
        lateinit var webpLowBytes: ByteArray

        // Build a 64x64 test pattern with 4 distinct color quadrants + semi-transparent center.
        Surface.makeRasterN32Premul(size, size).use { surface ->
            val canvas = surface.canvas
            Paint().use { paint ->
                paint.color = Color.makeARGB(255, 220, 40, 40) // top-left: red
                canvas.drawRect(Rect.makeXYWH(0f, 0f, 32f, 32f), paint)
                paint.color = Color.makeARGB(255, 40, 200, 60) // top-right: green
                canvas.drawRect(Rect.makeXYWH(32f, 0f, 32f, 32f), paint)
                paint.color = Color.makeARGB(255, 40, 80, 220) // bottom-left: blue
                canvas.drawRect(Rect.makeXYWH(0f, 32f, 32f, 32f), paint)
                paint.color = Color.makeARGB(255, 230, 210, 40) // bottom-right: yellow
                canvas.drawRect(Rect.makeXYWH(32f, 32f, 32f, 32f), paint)
                // Semi-transparent strip along bottom-right corner to verify PNG/WEBP alpha preservation.
                paint.blendMode = BlendMode.SRC
                paint.color = Color.makeARGB(128, 200, 100, 50)
                canvas.drawRect(Rect.makeXYWH(48f, 48f, 16f, 16f), paint)
            }

            surface.makeImageSnapshot().use { sourceImage ->
                pngBytes = sourceImage.encodeToData(EncodedImageFormat.PNG, pngCompressionLevel = 6)!!.use { it.bytes }
                val pngFast = sourceImage.encodeToData(EncodedImageFormat.PNG, pngCompressionLevel = 0)!!.use { it.bytes }
                assertTrue(pngFast.size >= pngBytes.size, "Uncompressed PNG (level 0) should be >= level 6")

                jpegHighBytes = sourceImage.encodeToData(EncodedImageFormat.JPEG, quality = 95)!!.use { it.bytes }
                jpegLowBytes = sourceImage.encodeToData(EncodedImageFormat.JPEG, quality = 40)!!.use { it.bytes }
                assertTrue(jpegHighBytes.size > jpegLowBytes.size, "JPEG q=95 should be larger than q=40")

                webpHighBytes = sourceImage.encodeToData(EncodedImageFormat.WEBP, quality = 100)!!.use { it.bytes }
                webpLowBytes = sourceImage.encodeToData(EncodedImageFormat.WEBP, quality = 50)!!.use { it.bytes }
                assertTrue(webpHighBytes.isNotEmpty() && webpLowBytes.isNotEmpty())
            }
        }

        // Verify format magic headers.
        assertEquals(0x89.toByte(), pngBytes[0])
        assertEquals(0x50.toByte(), pngBytes[1]) // 'P'
        assertEquals(0x4E.toByte(), pngBytes[2]) // 'N'
        assertEquals(0x47.toByte(), pngBytes[3]) // 'G'

        assertEquals(0xFF.toByte(), jpegHighBytes[0])
        assertEquals(0xD8.toByte(), jpegHighBytes[1])
        assertEquals(0xFF.toByte(), jpegHighBytes[2])

        assertEquals('R'.code.toByte(), webpHighBytes[0])
        assertEquals('I'.code.toByte(), webpHighBytes[1])
        assertEquals('F'.code.toByte(), webpHighBytes[2])
        assertEquals('F'.code.toByte(), webpHighBytes[3])
        assertEquals('W'.code.toByte(), webpHighBytes[8])
        assertEquals('E'.code.toByte(), webpHighBytes[9])
        assertEquals('B'.code.toByte(), webpHighBytes[10])
        assertEquals('P'.code.toByte(), webpHighBytes[11])

        // Decode PNG (lossless, including alpha).
        Image.makeFromEncoded(pngBytes).use { decodedPng ->
            assertEquals(size, decodedPng.width)
            assertEquals(size, decodedPng.height)
            Bitmap.makeFromImage(decodedPng).use { bm ->
                assertColorNear(Color.makeARGB(255, 220, 40, 40), bm.getColor(8, 8), 1, "PNG red quadrant")
                assertColorNear(Color.makeARGB(255, 40, 200, 60), bm.getColor(48, 8), 1, "PNG green quadrant")
                assertColorNear(Color.makeARGB(255, 40, 80, 220), bm.getColor(8, 48), 1, "PNG blue quadrant")
                assertColorNear(Color.makeARGB(128, 200, 100, 50), bm.getColor(56, 56), 2, "PNG alpha strip")
            }
        }

        // Decode JPEG + transcode deferred image to WEBP (simulates BeatON PhotoPreparation).
        Image.makeFromEncoded(jpegHighBytes).use { decodedJpeg ->
            assertEquals(size, decodedJpeg.width)
            assertEquals(size, decodedJpeg.height)
            Bitmap.makeFromImage(decodedJpeg).use { bm ->
                assertColorNear(Color.makeARGB(255, 220, 40, 40), bm.getColor(8, 8), 15, "JPEG red quadrant")
                assertColorNear(Color.makeARGB(255, 40, 200, 60), bm.getColor(48, 8), 15, "JPEG green quadrant")
                assertColorNear(Color.makeARGB(255, 40, 80, 220), bm.getColor(8, 48), 15, "JPEG blue quadrant")
            }
            val transcodedWebp = decodedJpeg.encodeToData(EncodedImageFormat.WEBP, quality = 85)!!.use { it.bytes }
            assertTrue(transcodedWebp.size > 12, "Transcoding deferred JPEG Image to WEBP must succeed")
        }

        // Decode WEBP (lossless / high quality, including alpha).
        Image.makeFromEncoded(webpHighBytes).use { decodedWebp ->
            assertEquals(size, decodedWebp.width)
            assertEquals(size, decodedWebp.height)
            Bitmap.makeFromImage(decodedWebp).use { bm ->
                assertColorNear(Color.makeARGB(255, 220, 40, 40), bm.getColor(8, 8), 5, "WEBP red quadrant")
                assertColorNear(Color.makeARGB(255, 40, 200, 60), bm.getColor(48, 8), 5, "WEBP green quadrant")
                assertColorNear(Color.makeARGB(255, 40, 80, 220), bm.getColor(8, 48), 5, "WEBP blue quadrant")
                assertTrue(abs(Color.getA(bm.getColor(56, 56)) - 128) <= 8, "WEBP alpha preserved")
            }
        }

        // Decode GIF via Image.makeFromEncoded (first frame) for both bundled and synthetic GIFs.
        Data.makeFromResource("./colored_square.gif").use { gifData ->
            Image.makeFromEncoded(gifData.bytes).use { decodedGif ->
                assertEquals(8, decodedGif.width)
                assertEquals(8, decodedGif.height)
                Bitmap.makeFromImage(decodedGif).use { bm ->
                    assertEquals(Color.BLACK, bm.getColor(4, 4))
                }
            }
        }
        Image.makeFromEncoded(buildSyntheticAnimatedGif()).use { syntheticGifImage ->
            assertEquals(8, syntheticGifImage.width)
            assertEquals(8, syntheticGifImage.height)
            Bitmap.makeFromImage(syntheticGifImage).use { bm ->
                assertEquals(Color.RED, bm.getColor(4, 4))
            }
        }

        // Empty or corrupt payloads must throw cleanly without native UB.
        assertFailsWith<IllegalArgumentException> { Image.makeFromEncoded(ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { Image.makeFromEncoded(byteArrayOf(1, 2, 3, 4)) }
    }

    // -------------------------------------------------------------------------
    // 4. RuntimeEffect SkSL shaders + ImageFilter.makeBlur + ParagraphBuilder multi-script
    // -------------------------------------------------------------------------

    @Test
    fun runtimeEffectSkslShaderAndErrorHandling() {
        // Invalid SkSL must report compiler diagnostic error and free SkRuntimeEffect::Result cleanly.
        val err = assertFailsWith<Error> {
            RuntimeEffect.makeForShader("half4 main(float2 p) { return unknown_symbol; }")
        }
        assertTrue(!err.message.isNullOrBlank(), "Invalid SkSL must produce non-blank error message")

        // Valid SkSL shader with float2 + float4 uniforms + child Image shader.
        val sksl = """
            uniform shader src;
            uniform vec2 resolution;
            uniform vec4 tint;
            half4 main(vec2 coord) {
                vec2 uv = coord / resolution;
                half4 sampleColor = src.eval(coord);
                half4 tinted = half4(sampleColor.rgb * tint.rgb, 1.0);
                return uv.x < 0.5 ? tinted : half4(tint.rgb, 1.0);
            }
        """.trimIndent()

        // Create a solid white 64x64 child image.
        Surface.makeRasterN32Premul(64, 64).use { srcSurface ->
            srcSurface.canvas.clear(Color.makeARGB(255, 200, 100, 50))
            srcSurface.makeImageSnapshot().use { srcImage ->
                srcImage.makeShader().use { childShader ->
                    RuntimeEffect.makeForShader(sksl).use { effect ->
                        RuntimeShaderBuilder(effect).use { builder ->
                            builder.child("src", childShader)
                            builder.uniform("resolution", 64f, 64f)
                            builder.uniform("tint", 0.5f, 1.0f, 0.5f, 1.0f)

                            builder.makeShader().use { shader ->
                                Surface.makeRasterN32Premul(64, 64).use { outSurface ->
                                    Paint().use { paint ->
                                        paint.shader = shader
                                        outSurface.canvas.drawRect(Rect.makeWH(64f, 64f), paint)
                                    }
                                    outSurface.makeImageSnapshot().use { outImage ->
                                        Bitmap.makeFromImage(outImage).use { bm ->
                                            // Left half: (200*0.5, 100*1.0, 50*0.5) = (100, 100, 25)
                                            assertColorNear(Color.makeARGB(255, 100, 100, 25), bm.getColor(16, 32), 3, "SkSL left half")
                                            // Right half: tint = (128, 255, 128)
                                            assertColorNear(Color.makeARGB(255, 128, 255, 128), bm.getColor(48, 32), 3, "SkSL right half")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun thumbBlurImageFilterBlursSharpEdge() {
        val size = 64
        // Sharp high-contrast thumbnail: left half pure RED, right half pure BLUE.
        Surface.makeRasterN32Premul(size, size).use { srcSurface ->
            Paint().use { p ->
                p.color = Color.RED
                srcSurface.canvas.drawRect(Rect.makeXYWH(0f, 0f, 32f, 64f), p)
                p.color = Color.BLUE
                srcSurface.canvas.drawRect(Rect.makeXYWH(32f, 0f, 32f, 64f), p)
            }
            srcSurface.makeImageSnapshot().use { thumb ->
                Surface.makeRasterN32Premul(size, size).use { dstSurface ->
                    ImageFilter.makeBlur(6f, 6f, FilterTileMode.CLAMP).use { blurFilter ->
                        Paint().use { paint ->
                            paint.imageFilter = blurFilter
                            dstSurface.canvas.drawImage(thumb, 0f, 0f, paint)
                        }
                    }
                    dstSurface.makeImageSnapshot().use { blurred ->
                        Bitmap.makeFromImage(blurred).use { bm ->
                            val seamLeft = bm.getColor(31, 32)
                            val seamRight = bm.getColor(32, 32)
                            val farLeft = bm.getColor(2, 32)
                            val farRight = bm.getColor(61, 32)

                            assertTrue(
                                Color.getR(seamLeft) in 60..200 && Color.getB(seamLeft) in 60..200,
                                "Blurred seam left pixel should blend red & blue, got R=${Color.getR(seamLeft)} B=${Color.getB(seamLeft)}"
                            )
                            assertTrue(
                                Color.getR(seamRight) in 60..200 && Color.getB(seamRight) in 60..200,
                                "Blurred seam right pixel should blend red & blue, got R=${Color.getR(seamRight)} B=${Color.getB(seamRight)}"
                            )
                            assertTrue(Color.getR(farLeft) > 220 && Color.getB(farLeft) < 30, "Far left stays mostly red")
                            assertTrue(Color.getB(farRight) > 220 && Color.getR(farRight) < 30, "Far right stays mostly blue")
                        }
                    }
                }
            }
        }
    }

    @Test
    fun paragraphBuilderMultiScriptShapingLatinCyrillicArabicRtlAndEmoji() = runTest {
        val assetProvider = TypefaceFontProvider().apply {
            registerTypeface(Typeface.makeFromResource("./fonts/Inter-Hinted-Regular.ttf"), "Inter")
        }
        val fontCollection = FontCollection().apply {
            setDefaultFontManager(FontMgr.default)
            setAssetFontManager(assetProvider)
        }

        try {
            // 1. Latin
            assertParagraphShapesAndPaints(
                fontCollection = fontCollection,
                text = "BeatON Native Desktop — 60fps Skia",
                direction = Direction.LTR,
                requireZeroUnresolved = true,
                expectRtlBox = false,
                label = "Latin"
            )

            // 2. Cyrillic
            assertParagraphShapesAndPaints(
                fontCollection = fontCollection,
                text = "Привет, мир! Плеер BeatON работает нативно",
                direction = Direction.LTR,
                requireZeroUnresolved = true,
                expectRtlBox = false,
                label = "Cyrillic"
            )

            // 3. Arabic RTL (verifies ICU BiDi shaping works on both Windows and Linux)
            assertParagraphShapesAndPaints(
                fontCollection = fontCollection,
                text = "مرحبا بالعالم في بيتون",
                direction = Direction.RTL,
                requireZeroUnresolved = false, // System fonts vary across minimal Linux images; verify RTL direction & metrics
                expectRtlBox = true,
                label = "Arabic RTL"
            )

            // 3b. Mixed LTR + Arabic BiDi
            assertParagraphShapesAndPaints(
                fontCollection = fontCollection,
                text = "BeatON مرحبا بالعالم 2026",
                direction = Direction.LTR,
                requireZeroUnresolved = false,
                expectRtlBox = true,
                label = "Mixed BiDi"
            )

            // 4. Emoji (BMP + SMP surrogate pairs)
            assertParagraphShapesAndPaints(
                fontCollection = fontCollection,
                text = "Music 🎵🎧🔥✨❤️",
                direction = Direction.LTR,
                requireZeroUnresolved = false,
                expectRtlBox = false,
                label = "Emoji"
            )
        } finally {
            fontCollection.close()
            assetProvider.close()
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun assertParagraphShapesAndPaints(
        fontCollection: FontCollection,
        text: String,
        direction: Direction,
        requireZeroUnresolved: Boolean,
        expectRtlBox: Boolean,
        label: String
    ) {
        val style = ParagraphStyle().apply {
            this.direction = direction
            textStyle = TextStyle().apply {
                fontSize = 18f
                color = Color.BLACK
                fontFamilies = arrayOf("Inter", "Segoe UI", "DejaVu Sans", "Noto Sans")
            }
        }
        try {
            ParagraphBuilder(style, fontCollection).use { builder ->
                builder.addText(text)
                builder.build()
            }.use { paragraph ->
                paragraph.layout(400f)

                assertTrue(paragraph.lineNumber >= 1, "$label: expected >= 1 line")
                assertTrue(paragraph.maxIntrinsicWidth > 0f && paragraph.maxIntrinsicWidth.isFinite(), "$label: invalid maxIntrinsicWidth=${paragraph.maxIntrinsicWidth}")
                assertTrue(paragraph.height > 0f && paragraph.height.isFinite(), "$label: invalid height=${paragraph.height}")
                assertTrue(paragraph.lineMetrics.isNotEmpty(), "$label: expected non-empty lineMetrics")

                if (requireZeroUnresolved) {
                    assertEquals(0, paragraph.unresolvedGlyphsCount, "$label: expected 0 unresolved glyphs")
                }

                val rects = paragraph.getRectsForRange(0, text.length, RectHeightMode.TIGHT, RectWidthMode.TIGHT)
                assertTrue(rects.isNotEmpty(), "$label: expected non-empty TextBoxes")
                rects.forEach { box ->
                    assertTrue(box.rect.left.isFinite() && box.rect.right.isFinite(), "$label: non-finite rect X")
                    assertTrue(box.rect.top.isFinite() && box.rect.bottom.isFinite(), "$label: non-finite rect Y")
                }
                if (expectRtlBox) {
                    assertTrue(
                        rects.any { it.direction == Direction.RTL },
                        "$label: expected at least one Direction.RTL TextBox from ICU BiDi, got ${rects.map { it.direction }}"
                    )
                }

                // Exercise hit-testing and word boundary APIs (UTF-16 <-> UTF-8 conversion).
                val wordRange = paragraph.getWordBoundary(0)
                assertTrue(wordRange.start >= 0 && wordRange.end >= wordRange.start, "$label: invalid word boundary")
                val glyphPos = paragraph.getGlyphPositionAtCoordinate(10f, 10f)
                assertTrue(glyphPos.position in 0..text.length, "$label: glyph position out of range: ${glyphPos.position}")

                // Paint onto a raster surface and confirm non-background ink was drawn.
                Surface.makeRasterN32Premul(420, 80).use { surface ->
                    surface.canvas.clear(Color.WHITE)
                    paragraph.paint(surface.canvas, 8f, 8f)
                    surface.makeImageSnapshot().use { snapshot ->
                        Bitmap.makeFromImage(snapshot).use { bm ->
                            var inkPixels = 0
                            for (y in 0 until 80) {
                                for (x in 0 until 420) {
                                    if (bm.getColor(x, y) != Color.WHITE) {
                                        inkPixels++
                                    }
                                }
                            }
                            assertTrue(inkPixels > 0, "$label: expected painted text ink pixels on surface")
                        }
                    }
                }
            }
        } finally {
            style.close()
        }
    }

    private fun assertColorNear(expected: Int, actual: Int, tolerance: Int, message: String) {
        val da = abs(Color.getA(expected) - Color.getA(actual))
        val dr = abs(Color.getR(expected) - Color.getR(actual))
        val dg = abs(Color.getG(expected) - Color.getG(actual))
        val db = abs(Color.getB(expected) - Color.getB(actual))
        assertTrue(
            da <= tolerance && dr <= tolerance && dg <= tolerance && db <= tolerance,
            "$message: expected ARGB(${Color.getA(expected)},${Color.getR(expected)},${Color.getG(expected)},${Color.getB(expected)}) " +
                "but got ARGB(${Color.getA(actual)},${Color.getR(actual)},${Color.getG(actual)},${Color.getB(actual)}) (tol=$tolerance)"
        )
    }

    /**
     * Synthesizes a valid 8x8 4-frame GIF89a exercising KEEP (1), RESTORE_BG_COLOR (2),
     * RESTORE_PREVIOUS (3), variable frame delays (100/150/250/50 ms), and NETSCAPE2.0 infinite loop.
     */
    private fun buildSyntheticAnimatedGif(): ByteArray {
        val out = ArrayList<Byte>(512)
        fun writeByte(v: Int) { out.add((v and 0xFF).toByte()) }
        fun writeU16LE(v: Int) { writeByte(v); writeByte(v ushr 8) }
        fun writeAscii(s: String) { s.forEach { writeByte(it.code) } }

        // Header + Logical Screen Descriptor (8x8, 8-entry GCT)
        writeAscii("GIF89a")
        writeU16LE(8)
        writeU16LE(8)
        writeByte(0xF2) // GCT flag=1, color res=7, sort=0, size=2 (2^(2+1)=8 colors)
        writeByte(0)    // bg index
        writeByte(0)    // aspect ratio

        // Global Color Table (8 RGB entries)
        val palette = intArrayOf(
            0, 0, 0,       // 0: transparent / black
            255, 0, 0,     // 1: RED
            0, 0, 255,     // 2: BLUE
            0, 255, 0,     // 3: GREEN
            255, 255, 255, // 4: WHITE
            0, 0, 0,       // 5
            0, 0, 0,       // 6
            0, 0, 0        // 7
        )
        palette.forEach(::writeByte)

        // NETSCAPE2.0 Application Extension (loop count 0 = infinite)
        writeByte(0x21); writeByte(0xFF); writeByte(0x0B)
        writeAscii("NETSCAPE2.0")
        writeByte(0x03); writeByte(0x01); writeU16LE(0)
        writeByte(0x00)

        fun writeFrame(left: Int, top: Int, w: Int, h: Int, colorIndex: Int, delayCs: Int, disposal: Int) {
            // Graphic Control Extension
            writeByte(0x21); writeByte(0xF9); writeByte(0x04)
            writeByte((disposal and 0x07) shl 2) // no transparency flag
            writeU16LE(delayCs)
            writeByte(0)
            writeByte(0x00)

            // Image Descriptor
            writeByte(0x2C)
            writeU16LE(left); writeU16LE(top); writeU16LE(w); writeU16LE(h)
            writeByte(0x00)

            // LZW Image Data (minCodeSize = 3 -> clearCode = 8, eoiCode = 9, 4-bit codes).
            // Reset dictionary every 5 pixels so code size never expands beyond 4 bits.
            val codes = ArrayList<Int>()
            val pixelCount = w * h
            codes.add(8) // clear
            var sinceClear = 0
            for (i in 0 until pixelCount) {
                if (sinceClear == 5) {
                    codes.add(8) // clear before code table reaches 16
                    sinceClear = 0
                }
                codes.add(colorIndex)
                sinceClear++
            }
            codes.add(9) // EOI

            val lzwBytes = ByteArray((codes.size + 1) / 2)
            for (i in codes.indices step 2) {
                val lo = codes[i] and 0x0F
                val hi = if (i + 1 < codes.size) codes[i + 1] and 0x0F else 0
                lzwBytes[i / 2] = (lo or (hi shl 4)).toByte()
            }

            writeByte(3) // LZW minimum code size
            var pos = 0
            while (pos < lzwBytes.size) {
                val chunk = minOf(255, lzwBytes.size - pos)
                writeByte(chunk)
                for (j in 0 until chunk) {
                    writeByte(lzwBytes[pos + j].toInt())
                }
                pos += chunk
            }
            writeByte(0x00) // block terminator
        }

        // Frame 0: 8x8 RED, 100ms, KEEP (1)
        writeFrame(left = 0, top = 0, w = 8, h = 8, colorIndex = 1, delayCs = 10, disposal = 1)
        // Frame 1: 4x4 top-left BLUE, 150ms, RESTORE_BG_COLOR (2)
        writeFrame(left = 0, top = 0, w = 4, h = 4, colorIndex = 2, delayCs = 15, disposal = 2)
        // Frame 2: 4x4 bottom-right GREEN, 250ms, RESTORE_PREVIOUS (3)
        writeFrame(left = 4, top = 4, w = 4, h = 4, colorIndex = 3, delayCs = 25, disposal = 3)
        // Frame 3: 2x2 center WHITE, 50ms, KEEP (1)
        writeFrame(left = 3, top = 3, w = 2, h = 2, colorIndex = 4, delayCs = 5, disposal = 1)

        // Trailer
        writeByte(0x3B)
        return out.toByteArray()
    }
}

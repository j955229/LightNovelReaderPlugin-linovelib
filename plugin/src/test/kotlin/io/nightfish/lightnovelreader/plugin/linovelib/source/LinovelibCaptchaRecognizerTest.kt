package io.nightfish.lightnovelreader.plugin.linovelib.source

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class LinovelibCaptchaRecognizerTest {
    private val templatesByChar = LinovelibCaptchaRecognizer.templates.associateBy { it.char }

    @Test
    fun templatesCoverAll36AlphanumericCharsUniquelyAndTightlyCropped() {
        val templates = LinovelibCaptchaRecognizer.templates
        val expectedChars = (('a'..'z') + ('0'..'9')).toSet()
        assertEquals(36, templates.size)
        assertEquals(expectedChars, templates.map { it.char }.toSet())

        val signatures = HashSet<String>()
        for (template in templates) {
            assertTrue("width for ${template.char}", template.width in 4..8)
            assertTrue("height for ${template.char}", template.height in 7..12)
            assertTrue("pixelCount for ${template.char}", template.pixelCount in 21..42)

            assertEquals("minX for ${template.char}", 0, template.xs.min())
            assertEquals("maxX for ${template.char}", template.width - 1, template.xs.max())
            assertEquals("minY for ${template.char}", 0, template.ys.min())
            assertEquals("maxY for ${template.char}", template.height - 1, template.ys.max())

            val coords = (0 until template.pixelCount).map { template.xs[it] to template.ys[it] }.toSet()
            assertEquals("duplicate points for ${template.char}", template.pixelCount, coords.size)
            val signature = "${template.width}x${template.height}:" +
                coords.sortedWith(compareBy({ it.second }, { it.first })).joinToString(",")
            assertTrue("duplicate template shape for ${template.char}", signatures.add(signature))
        }
    }

    @Test
    fun templatesHaveNoStrictAmbiguityUnderAnyUnitTranslation() {
        val templates = LinovelibCaptchaRecognizer.templates
        val pointSets = templates.associateWith { t ->
            (0 until t.pixelCount).map { t.xs[it] to t.ys[it] }.toSet()
        }

        for (candidate in templates) {
            val candidatePoints = pointSets.getValue(candidate)
            for (target in templates) {
                if (candidate.char == target.char) continue
                for (dx in -1..1) {
                    for (dy in -1..1) {
                        var hits = 0
                        for (i in 0 until target.pixelCount) {
                            if ((target.xs[i] + dx to target.ys[i] + dy) in candidatePoints) {
                                hits++
                            }
                        }
                        val extra = candidate.pixelCount - hits
                        assertFalse(
                            "Strict ambiguity between ${candidate.char} and ${target.char} at ($dx,$dy)",
                            hits == target.pixelCount && extra <= 1
                        )
                    }
                }
            }
        }
    }

    @Test
    fun recognizesSynthetic61x22GradientImagesWithShadowsLinesNoiseAndBothAlphas() {
        val samples = listOf(
            "abcd", "efgh", "ijkl", "mnop", "qrst", "uvwx", "yz01", "2345", "6789",
            "g9qn", "huy0", "1ilj"
        )
        for ((index, code) in samples.withIndex()) {
            val alpha = if (index % 2 == 0) 0xFF000000.toInt() else 0x00000000
            val pixels = renderSyntheticCaptcha(
                code = code,
                alphaMask = alpha,
                includeShadows = true,
                includeLinesAndNoise = true
            )
            assertEquals("code=$code alpha=${alpha.toUInt().toString(16)}", code, LinovelibCaptchaRecognizer.recognize(61, 22, pixels))
        }
    }

    @Test
    fun toleratesOneExtraSameColorPixelAndRejectsTwo() {
        val code = "g9q7"
        val glyphColor = GLYPH_COLORS[1]
        val glyphX = 18
        val glyphY = 5

        // Adding 1 extra pixel at (glyphX - 1, glyphY) also shifts the candidate minX left by 1,
        // exercising (-1, 0, 1) translation alignment after bounding-box normalization.
        val withOneExtra = renderSyntheticCaptcha(code, includeShadows = true, includeLinesAndNoise = true)
        withOneExtra[glyphY * 61 + (glyphX - 1)] = 0xFF000000.toInt() or glyphColor
        assertEquals(code, LinovelibCaptchaRecognizer.recognize(61, 22, withOneExtra))

        // Adding a 2nd extra pixel of the same color must be rejected (extra == 2).
        val withTwoExtra = withOneExtra.copyOf()
        withTwoExtra[(glyphY + 1) * 61 + (glyphX - 1)] = 0xFF000000.toInt() or glyphColor
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 22, withTwoExtra))
    }

    @Test
    fun rejectsShadowOnlyImageWithoutMainGlyphs() {
        val width = 61
        val height = 22
        val pixels = createGradientBackground(width, height)
        val positions = listOf(5 to 5, 18 to 6, 31 to 4, 45 to 6)
        "ab89".forEachIndexed { idx, ch ->
            val template = templatesByChar.getValue(ch)
            val (ox, oy) = positions[idx]
            val mainSet = (0 until template.pixelCount).map { (ox + template.xs[it]) to (oy + template.ys[it]) }.toSet()
            val shadowColor = 0xFF000000.toInt() or SHADOW_COLORS[idx]
            var visibleShadowPixels = 0
            for (i in 0 until template.pixelCount) {
                val sx = ox + template.xs[i] + 1
                val sy = oy + template.ys[i] + 1
                if ((sx to sy) !in mainSet && sx in 0 until width && sy in 0 until height) {
                    pixels[sy * width + sx] = shadowColor
                    visibleShadowPixels++
                }
            }
            assertTrue(visibleShadowPixels < template.pixelCount)
        }
        assertNull(LinovelibCaptchaRecognizer.recognize(width, height, pixels))
    }

    @Test
    fun rejectsWrongGlyphCounts() {
        val threeGlyphs = renderSyntheticCaptcha("abc", width = 61, height = 22)
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 22, threeGlyphs))

        val fiveGlyphs = renderSyntheticCaptcha("abcde", width = 76, height = 22)
        assertNull(LinovelibCaptchaRecognizer.recognize(76, 22, fiveGlyphs))
    }

    @Test
    fun rejectsCorruptedGlyphMissingOnePixel() {
        val code = "k4m2"
        val pixels = renderSyntheticCaptcha(code, includeShadows = false, includeLinesAndNoise = false)
        val template = templatesByChar.getValue('4')
        val ox = 18
        val oy = 6
        val px = ox + template.xs[0]
        val py = oy + template.ys[0]
        // Erase one glyph pixel back to the column background color.
        pixels[py * 61 + px] = pixels[0 * 61 + px]
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 22, pixels))
    }

    @Test
    fun rejectsInsufficientReliableColumnsBlankImagesInvalidDimensionsAndShortBuffers() {
        // Blank gradient image
        val blank = createGradientBackground(61, 22)
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 22, blank))

        // Height < 12 makes reliableThreshold = 12 unreachable in every column
        val tooShort = createGradientBackground(61, 11)
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 11, tooShort))

        // Only 1 reliable column (every other column has unique colors per row)
        val oneReliableColumn = IntArray(61 * 22) { index ->
            val x = index % 61
            val y = index / 61
            if (x == 0) 0xFFCCCCCC.toInt() else (0xFF000000.toInt() or ((x * 3 + y * 9) shl 8) or (y * 11))
        }
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 22, oneReliableColumn))

        // Invalid dimensions
        assertNull(LinovelibCaptchaRecognizer.recognize(0, 22, IntArray(100)))
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 0, IntArray(100)))
        assertNull(LinovelibCaptchaRecognizer.recognize(-1, 22, IntArray(100)))
        assertNull(LinovelibCaptchaRecognizer.recognize(LinovelibCaptchaRecognizer.MAX_WIDTH + 1, 22, IntArray((LinovelibCaptchaRecognizer.MAX_WIDTH + 1) * 22)))
        assertNull(LinovelibCaptchaRecognizer.recognize(61, LinovelibCaptchaRecognizer.MAX_HEIGHT + 1, IntArray(61 * (LinovelibCaptchaRecognizer.MAX_HEIGHT + 1))))

        // Short pixel buffer
        val valid = renderSyntheticCaptcha("a1b2")
        assertNull(LinovelibCaptchaRecognizer.recognize(61, 22, valid.copyOf(61 * 22 - 1)))
    }

    private fun createGradientBackground(width: Int, height: Int, alphaMask: Int = 0xFF000000.toInt()): IntArray {
        val pixels = IntArray(width * height)
        for (x in 0 until width) {
            val t = if (width <= 1) 0.0 else x.toDouble() / (width - 1)
            val r = (242.0 - 28.0 * t).roundToInt().coerceIn(0, 255)
            val g = (236.0 - 18.0 * t).roundToInt().coerceIn(0, 255)
            val b = (224.0 + 20.0 * t).roundToInt().coerceIn(0, 255)
            val argb = alphaMask or (r shl 16) or (g shl 8) or b
            for (y in 0 until height) {
                pixels[y * width + x] = argb
            }
        }
        return pixels
    }

    private fun renderSyntheticCaptcha(
        code: String,
        width: Int = 61,
        height: Int = 22,
        alphaMask: Int = 0xFF000000.toInt(),
        includeShadows: Boolean = true,
        includeLinesAndNoise: Boolean = true
    ): IntArray {
        val pixels = createGradientBackground(width, height, alphaMask)

        if (includeLinesAndNoise) {
            val line1 = alphaMask or 0x7A90A8
            val line2 = alphaMask or 0xB88276
            for (x in 2 until width - 2) {
                val y1 = (3 + x * 14 / width).coerceIn(0, height - 1)
                val y2 = (18 - x * 12 / width).coerceIn(0, height - 1)
                pixels[y1 * width + x] = line1
                pixels[y2 * width + x] = line2
            }
            val noiseCoords = listOf(1 to 2, 14 to 19, 27 to 1, 41 to 20, 58 to 3, 55 to 17)
            noiseCoords.forEachIndexed { idx, (nx, ny) ->
                if (nx in 0 until width && ny in 0 until height) {
                    pixels[ny * width + nx] = alphaMask or (0x405060 + idx * 0x111111)
                }
            }
        }

        val yOffsets = listOf(5, 6, 4, 6, 5)
        code.forEachIndexed { idx, ch ->
            val template = templatesByChar.getValue(ch)
            val ox = 5 + idx * 13
            val oy = yOffsets[idx % yOffsets.size]
            if (includeShadows) {
                val shadowColor = alphaMask or SHADOW_COLORS[idx % SHADOW_COLORS.size]
                for (i in 0 until template.pixelCount) {
                    val sx = ox + template.xs[i] + 1
                    val sy = oy + template.ys[i] + 1
                    if (sx in 0 until width && sy in 0 until height) {
                        pixels[sy * width + sx] = shadowColor
                    }
                }
            }
            val glyphColor = alphaMask or GLYPH_COLORS[idx % GLYPH_COLORS.size]
            for (i in 0 until template.pixelCount) {
                val gx = ox + template.xs[i]
                val gy = oy + template.ys[i]
                if (gx in 0 until width && gy in 0 until height) {
                    pixels[gy * width + gx] = glyphColor
                }
            }
        }
        return pixels
    }

    private companion object {
        val GLYPH_COLORS = intArrayOf(0x1E3A8A, 0x991B1B, 0x065F46, 0x6B21A8, 0x92400E)
        val SHADOW_COLORS = intArrayOf(0x93C5FD, 0xFCA5A5, 0x6EE7B7, 0xD8B4FE, 0xFCD34D)
    }
}

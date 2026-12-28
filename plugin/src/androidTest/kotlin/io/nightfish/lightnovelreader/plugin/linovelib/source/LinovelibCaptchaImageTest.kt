package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

class LinovelibCaptchaImageTest {
    private val templatesByChar = LinovelibCaptchaRecognizer.templates.associateBy { it.char }

    @Test
    fun decodesAndRecognizesSyntheticPngThroughBitmapFactory() {
        val png = compressSyntheticPng(code = "g9q7", width = 61, height = 22)
        assertEquals("g9q7", recognizeLinovelibCaptcha(png))
    }

    @Test
    fun rejectsEmptyCorruptedAndOversizedImages() {
        assertNull(recognizeLinovelibCaptcha(ByteArray(0)))
        assertNull(recognizeLinovelibCaptcha("not-a-valid-png".toByteArray()))

        val tooWide = compressSyntheticPng(
            code = "a1b2",
            width = LinovelibCaptchaRecognizer.MAX_WIDTH + 1,
            height = 22
        )
        assertNull(recognizeLinovelibCaptcha(tooWide))

        val tooTall = compressSyntheticPng(
            code = "a1b2",
            width = 61,
            height = LinovelibCaptchaRecognizer.MAX_HEIGHT + 1
        )
        assertNull(recognizeLinovelibCaptcha(tooTall))
    }

    private fun compressSyntheticPng(code: String, width: Int, height: Int): ByteArray {
        val pixels = IntArray(width * height)
        for (x in 0 until width) {
            val t = if (width <= 1) 0.0 else x.toDouble() / (width - 1)
            val r = (240.0 - 24.0 * t).roundToInt().coerceIn(0, 255)
            val g = (234.0 - 16.0 * t).roundToInt().coerceIn(0, 255)
            val b = (222.0 + 18.0 * t).roundToInt().coerceIn(0, 255)
            val bg = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
            for (y in 0 until height) {
                pixels[y * width + x] = bg
            }
        }

        val lineColor = 0xFF7A90A8.toInt()
        for (x in 2 until width - 2) {
            val y = (3 + x * 14 / width).coerceIn(0, height - 1)
            pixels[y * width + x] = lineColor
        }

        val glyphColors = intArrayOf(0xFF1E3A8A.toInt(), 0xFF991B1B.toInt(), 0xFF065F46.toInt(), 0xFF6B21A8.toInt())
        val shadowColors = intArrayOf(0xFF93C5FD.toInt(), 0xFFFCA5A5.toInt(), 0xFF6EE7B7.toInt(), 0xFFD8B4FE.toInt())
        val yOffsets = intArrayOf(5, 6, 4, 6)

        code.forEachIndexed { idx, ch ->
            val template = templatesByChar.getValue(ch)
            val ox = 5 + idx * 13
            val oy = yOffsets[idx % yOffsets.size]
            for (i in 0 until template.pixelCount) {
                val sx = ox + template.xs[i] + 1
                val sy = oy + template.ys[i] + 1
                if (sx in 0 until width && sy in 0 until height) {
                    pixels[sy * width + sx] = shadowColors[idx % shadowColors.size]
                }
            }
            for (i in 0 until template.pixelCount) {
                val gx = ox + template.xs[i]
                val gy = oy + template.ys[i]
                if (gx in 0 until width && gy in 0 until height) {
                    pixels[gy * width + gx] = glyphColors[idx % glyphColors.size]
                }
            }
        }

        val bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}

package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.os.Build

/**
 * 搜索与阅读验证共用的本地识别入口：先解码原站图片，再交给纯 Kotlin 的模板匹配。
 * 两类验证码都是同一种点阵字体，识别只依赖图片字节，不区分来源。
 * 空数据、损坏图片或尺寸超限返回 null，由调用方用同一份图片转入手动验证。
 */
internal fun recognizeLinovelibCaptcha(image: ByteArray): String? {
    if (image.isEmpty()) return null
    val bounds = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
    if (bounds.outWidth !in 1..LinovelibCaptchaRecognizer.MAX_WIDTH ||
        bounds.outHeight !in 1..LinovelibCaptchaRecognizer.MAX_HEIGHT
    ) {
        return null
    }

    val options = BitmapFactory.Options().apply {
        inScaled = false
        inPreferredConfig = Bitmap.Config.ARGB_8888
        inPremultiplied = false
        if (Build.VERSION.SDK_INT >= 26) {
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }
    }
    val decoded = BitmapFactory.decodeByteArray(image, 0, image.size, options) ?: return null
    var converted: Bitmap? = null
    return try {
        val bitmap = if (decoded.config == Bitmap.Config.ARGB_8888) {
            decoded
        } else {
            decoded.copy(Bitmap.Config.ARGB_8888, false)?.also { converted = it } ?: return null
        }
        val width = bitmap.width
        val height = bitmap.height
        if (width !in 1..LinovelibCaptchaRecognizer.MAX_WIDTH ||
            height !in 1..LinovelibCaptchaRecognizer.MAX_HEIGHT
        ) {
            return null
        }
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        LinovelibCaptchaRecognizer.recognize(width, height, pixels)
    } finally {
        converted?.recycle()
        decoded.recycle()
    }
}

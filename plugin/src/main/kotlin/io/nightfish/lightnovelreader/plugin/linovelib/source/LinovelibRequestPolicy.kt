package io.nightfish.lightnovelreader.plugin.linovelib.source

import java.io.IOException
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

internal class LinovelibNonRetryableHttpException(
    message: String,
    cause: Throwable? = null
) : ProtocolException(message) {
    init {
        if (cause != null) initCause(cause)
    }
}

internal class LinovelibCooldownActiveException(
    val remainingMillis: Long,
    message: String = "Linovelib cooldown active (${remainingMillis}ms remaining)"
) : IOException(message)

internal object LinovelibRequestPolicy {
    const val maxPageAttempts = 3
    const val maxSearchAttempts = 2
    const val requestCapacity = 3
    const val refillIntervalMillis = 1_000L
    const val maxCooldownWaitMillis = 30_000L
    const val maxCooldownProtectionMillis = 3_600_000L
    private const val MILLIS_PER_SECOND = 1_000L
    private const val RFC_850_DATE = "EEEE, dd-MMM-yy HH:mm:ss 'GMT'"
    private val httpDateFormats = listOf(
        "EEE, dd MMM yyyy HH:mm:ss 'GMT'",
        RFC_850_DATE,
        "EEE MMM d HH:mm:ss yyyy"
    )
    private val gmt = TimeZone.getTimeZone("GMT")

    fun isSuccessfulHttpStatus(statusCode: Int): Boolean = statusCode in 200..399

    // 429 即使没有等待指令也可以保留章节进度，留给下次打开时续取。
    fun isTemporaryHttpFailure(statusCode: Int): Boolean =
        statusCode == 408 || statusCode == 425 || statusCode == 429 || statusCode in 500..599

    fun canRetryHttp(statusCode: Int, hasRetryAfter: Boolean): Boolean =
        isTemporaryHttpFailure(statusCode) && (statusCode != 429 || hasRetryAfter)

    // Android 直接抛出 UnknownHostException，JVM 的 HTTP 客户端可能将解析失败包在连接异常中。
    fun canRetryNetwork(failure: IOException): Boolean =
        generateSequence<Throwable>(failure) { it.cause }.none {
            it is UnknownHostException ||
                it is UnresolvedAddressException ||
                it is MalformedURLException ||
                it is LinovelibNonRetryableHttpException ||
                it is LinovelibCooldownActiveException
        }

    fun retryAfterDelayMillis(
        statusCode: Int,
        retryAfter: String?,
        nowMillis: Long = System.currentTimeMillis(),
        serverDate: String? = null
    ): Long? {
        if (statusCode != 429 && statusCode != 503) return null
        val value = retryAfter?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (value.all { it in '0'..'9' }) {
            val seconds = value.toLongOrNull() ?: return maxCooldownProtectionMillis
            val maxSeconds = maxCooldownProtectionMillis / MILLIS_PER_SECOND
            return if (seconds > maxSeconds) {
                maxCooldownProtectionMillis
            } else {
                (seconds * MILLIS_PER_SECOND).coerceAtMost(maxCooldownProtectionMillis)
            }
        }

        val referenceMillis = parseHttpDateMillis(serverDate, nowMillis) ?: nowMillis
        val retryAtMillis = parseHttpDateMillis(value, referenceMillis) ?: return null
        if (retryAtMillis <= referenceMillis) return 0L
        return if (referenceMillis <= Long.MAX_VALUE - maxCooldownProtectionMillis &&
            retryAtMillis >= referenceMillis + maxCooldownProtectionMillis
        ) {
            maxCooldownProtectionMillis
        } else {
            retryAtMillis - referenceMillis
        }
    }

    private fun parseHttpDateMillis(value: String?, referenceMillis: Long): Long? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        for (format in httpDateFormats) {
            val parser = SimpleDateFormat(format, Locale.US).apply {
                timeZone = gmt
                isLenient = false
                if (format == RFC_850_DATE) {
                    // Interpret a two-digit year within 50 years on either side of referenceMillis.
                    set2DigitYearStart(Calendar.getInstance(gmt, Locale.US).apply {
                        timeInMillis = referenceMillis
                        add(Calendar.YEAR, -50)
                    }.time)
                }
            }
            val position = ParsePosition(0)
            val parsed = parser.parse(trimmed, position) ?: continue
            if (position.index == trimmed.length) return parsed.time
        }
        return null
    }
}

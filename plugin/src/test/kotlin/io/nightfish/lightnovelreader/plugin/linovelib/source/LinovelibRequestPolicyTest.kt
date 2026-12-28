package io.nightfish.lightnovelreader.plugin.linovelib.source

import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.channels.UnresolvedAddressException
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinovelibRequestPolicyTest {
    @Test
    fun retryAfterSecondsApplyToRateLimitAndServiceUnavailable() {
        for (status in listOf(429, 503)) {
            assertEquals(0L, LinovelibRequestPolicy.retryAfterDelayMillis(status, "0"))
            assertEquals(7_000L, LinovelibRequestPolicy.retryAfterDelayMillis(status, "7"))
            assertEquals(120_000L, LinovelibRequestPolicy.retryAfterDelayMillis(status, "120"))
        }
    }

    @Test
    fun veryLargeRetryAfterSecondsDoNotOverflowAndAreCappedToOneHour() {
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(429, "3600")
        )
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(429, "3601")
        )
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(429, "999999999999")
        )
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(429, Long.MAX_VALUE.toString())
        )
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(503, "99999999999999999999")
        )
    }

    @Test
    fun retryAfterAcceptsHttpDatesIncludingLegacyFormats() {
        val now = Instant.parse("1994-11-06T08:47:37Z").toEpochMilli()
        val dates = listOf(
            "Sun, 06 Nov 1994 08:49:37 GMT",
            "Sunday, 06-Nov-94 08:49:37 GMT",
            "Sun Nov  6 08:49:37 1994"
        )
        for (date in dates) {
            assertEquals(120_000L, LinovelibRequestPolicy.retryAfterDelayMillis(429, date, now))
            assertEquals(0L, LinovelibRequestPolicy.retryAfterDelayMillis(503, date, now + 121_000L))
        }
    }

    @Test
    fun retryAfterHttpDateUsesServerDateEvenWhenDeviceClockIsSkewed() {
        val serverNow = Instant.parse("1994-11-06T08:47:37Z").toEpochMilli()
        val serverDate = "Sun, 06 Nov 1994 08:47:37 GMT"
        val tenHoursMillis = 10 * 3_600_000L
        val skewedClocks = listOf(
            serverNow - tenHoursMillis,
            serverNow + tenHoursMillis,
            Instant.parse("2060-01-01T00:00:00Z").toEpochMilli()
        )
        val dates = listOf(
            "Sun, 06 Nov 1994 08:49:37 GMT",
            "Sunday, 06-Nov-94 08:49:37 GMT",
            "Sun Nov  6 08:49:37 1994"
        )
        for (skewedNow in skewedClocks) {
            for (retryAfter in dates) {
                assertEquals(
                    120_000L,
                    LinovelibRequestPolicy.retryAfterDelayMillis(429, retryAfter, skewedNow, serverDate)
                )
            }
            assertEquals(
                0L,
                LinovelibRequestPolicy.retryAfterDelayMillis(
                    503,
                    "Sun, 06 Nov 1994 08:47:37 GMT",
                    skewedNow,
                    serverDate
                )
            )
            assertEquals(
                0L,
                LinovelibRequestPolicy.retryAfterDelayMillis(
                    429,
                    "Sun, 06 Nov 1994 08:45:00 GMT",
                    skewedNow,
                    serverDate
                )
            )
        }
    }

    @Test
    fun retryAfterHttpDateFallsBackToLocalClockWhenServerDateIsMissingOrInvalid() {
        val now = Instant.parse("1994-11-06T08:47:37Z").toEpochMilli()
        val retryAfter = "Sun, 06 Nov 1994 08:49:37 GMT"
        for (invalidServerDate in listOf(null, "", "   ", "not-a-date", "Sun, 31 Nov 1994 08:47:37 GMT")) {
            assertEquals(
                120_000L,
                LinovelibRequestPolicy.retryAfterDelayMillis(429, retryAfter, now, invalidServerDate)
            )
        }
    }

    @Test
    fun distantHttpDateRetryAfterIsClampedToOneHourWithoutOverflow() {
        val serverDate = "Sun, 06 Nov 1994 08:47:37 GMT"
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(
                statusCode = 429,
                retryAfter = "Sun, 06 Nov 1994 10:47:37 GMT",
                nowMillis = 0L,
                serverDate = serverDate
            )
        )
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(
                statusCode = 503,
                retryAfter = "Thu, 06 Nov 2994 08:49:37 GMT",
                nowMillis = 0L,
                serverDate = serverDate
            )
        )
        assertEquals(
            LinovelibRequestPolicy.maxCooldownProtectionMillis,
            LinovelibRequestPolicy.retryAfterDelayMillis(
                statusCode = 429,
                retryAfter = "Thu, 06 Nov 2994 08:49:37 GMT",
                nowMillis = Long.MIN_VALUE,
                serverDate = null
            )
        )
    }

    @Test
    fun missingOrUnusableRetryAfterDoesNotCreateACooldown() {
        assertNull(LinovelibRequestPolicy.retryAfterDelayMillis(429, null))
        assertNull(LinovelibRequestPolicy.retryAfterDelayMillis(429, "-1"))
        assertNull(LinovelibRequestPolicy.retryAfterDelayMillis(503, "Sun, 31 Nov 1994 08:49:37 GMT"))
        assertNull(LinovelibRequestPolicy.retryAfterDelayMillis(500, "120"))
    }

    @Test
    fun nameResolutionStopsImmediatelyButTimeoutsAndConnectionFailuresCanRecover() {
        assertFalse(LinovelibRequestPolicy.canRetryNetwork(UnknownHostException()))
        val unresolved = ConnectException().apply { initCause(UnresolvedAddressException()) }
        assertFalse(LinovelibRequestPolicy.canRetryNetwork(ConnectException().apply { initCause(unresolved) }))
        assertTrue(LinovelibRequestPolicy.canRetryNetwork(SocketTimeoutException()))
        assertTrue(LinovelibRequestPolicy.canRetryNetwork(ConnectException()))
        assertTrue(LinovelibRequestPolicy.canRetryNetwork(EOFException()))
        assertTrue(LinovelibRequestPolicy.canRetryNetwork(ProtocolException("broken chunk")))
    }

    @Test
    fun nonRetryableHttpExceptionsAndMalformedUrlsStopImmediately() {
        assertFalse(LinovelibRequestPolicy.canRetryNetwork(LinovelibNonRetryableHttpException("oversized")))
        assertFalse(
            LinovelibRequestPolicy.canRetryNetwork(
                IOException("wrapped", LinovelibNonRetryableHttpException("invalid redirect"))
            )
        )
        assertFalse(LinovelibRequestPolicy.canRetryNetwork(MalformedURLException("bad url")))
        assertFalse(
            LinovelibRequestPolicy.canRetryNetwork(
                IOException("wrapped", MalformedURLException("bad url"))
            )
        )
        val cooldownActive = LinovelibCooldownActiveException(60_000L)
        val error: Throwable = cooldownActive
        assertTrue(error is IOException)
        assertFalse(error is ProtocolException)
        assertFalse(LinovelibRequestPolicy.canRetryNetwork(cooldownActive))
        assertFalse(LinovelibRequestPolicy.canRetryNetwork(IOException("wrapped", cooldownActive)))
    }

    @Test
    fun rateLimitIsResumableButOnlyAnExplicitWaitAllowsAutomaticRetry() {
        assertTrue(LinovelibRequestPolicy.isTemporaryHttpFailure(429))
        assertTrue(LinovelibRequestPolicy.canRetryHttp(429, hasRetryAfter = true))
        assertFalse(LinovelibRequestPolicy.canRetryHttp(429, hasRetryAfter = false))
    }

    @Test
    fun transientServerErrorsCanRetryButClientErrorsCannot() {
        for (status in listOf(408, 425, 500, 503, 599)) {
            assertTrue(LinovelibRequestPolicy.canRetryHttp(status, hasRetryAfter = false))
        }
        assertFalse(LinovelibRequestPolicy.canRetryHttp(404, hasRetryAfter = false))
    }

    @Test
    fun successfulHttpStatusAcceptsOnlyTwoAndThreeHundreds() {
        assertTrue(LinovelibRequestPolicy.isSuccessfulHttpStatus(200))
        assertTrue(LinovelibRequestPolicy.isSuccessfulHttpStatus(302))
        assertFalse(LinovelibRequestPolicy.isSuccessfulHttpStatus(403))
        assertFalse(LinovelibRequestPolicy.isSuccessfulHttpStatus(500))
    }
}

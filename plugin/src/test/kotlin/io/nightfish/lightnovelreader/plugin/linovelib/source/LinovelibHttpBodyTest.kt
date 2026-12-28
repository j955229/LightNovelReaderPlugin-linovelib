package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.charset.Charset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

class LinovelibHttpBodyTest {
    @Test
    fun allPageEntryPointsRetryBrokenBodyWithoutPublishingCookies() = runBlocking {
        for (entry in Entry.entries) {
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                if (request.number == 1) brokenBody(output, mapOf("bodyBad" to "ignored"))
                else completeBody(output, "Complete page", cookies = mapOf("session" to "complete"))
            }.use { site ->
                val client = site.client(events)
                assertComplete(entry, client, site.host)

                assertEquals("$entry request count", 2, site.requests.size)
                assertEquals("$entry retry count", 1, retryCount(events))
                assertFalse(client.isOffLineFlow.value)
                assertFalse(site.requests[1].cookies.containsKey("bodyBad"))
                assertEquals(site.requests[0].target, site.requests[1].target)
                client.loadHtml("${site.host}/after")
                assertEquals(mapOf("session" to "complete"), site.requests.last().cookies)
            }
        }
    }

    @Test
    fun allPageEntryPointsExhaustTheirBudgetOnBrokenBodiesAndOnlyProbesMarkOffline() = runBlocking {
        for (entry in Entry.entries) {
            val events = CopyOnWriteArrayList<String>()
            RawSite { _, output -> brokenBody(output) }.use { site ->
                val client = site.client(events)
                if (entry == Entry.PROBE) {
                    assertTrue(client.checkOffline())
                } else {
                    val failure = runCatching { invokePage(entry, client, site.host) }.exceptionOrNull()
                    assertTrue("$entry must propagate IOException, got $failure", failure is IOException)
                }

                assertEquals("$entry request count", 3, site.requests.size)
                assertEquals("$entry retry count", 2, retryCount(events))
                assertEquals(entry == Entry.PROBE, client.isOffLineFlow.value)
                assertTrue(events.none { it.startsWith("HTTP_OK") })
            }
        }
    }

    @Test
    fun searchStopsAfterTwoBrokenBodiesWhileTheNextPageCanRecoverOnItsThirdTry() = runBlocking {
        val time = AtomicLong()
        val arrivals = CopyOnWriteArrayList<Long>()
        RawSite { request, output ->
            arrivals += time.get()
            if (request.number == 5) completeBody(output, "Recovered") else brokenBody(output)
        }.use { site ->
            val client = clientWithVirtualClock(site.host, time)
            val search = runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Book")) }
            assertTrue(search.exceptionOrNull() is IOException)
            assertEquals(2, site.requests.size)
            val chapter = client.loadChapterPage("${site.host}/chapter")
            assertEquals(3, chapter.attempts)
            assertEquals("Recovered", chapter.html)
            assertEquals(listOf(0L, 0L, 0L, 1_000L, 2_000L), arrivals.toList())
        }
    }

    @Test
    fun brokenErrorBodiesStillFollowTheReceivedStatusAndRetryAfter() = runBlocking {
        for ((status, header) in listOf(429 to null, 429 to "bad", 429 to "2", 503 to "2", 404 to null)) {
            val time = AtomicLong()
            val arrivals = CopyOnWriteArrayList<Long>()
            RawSite { request, output ->
                arrivals += time.get()
                if (request.number == 1) {
                    brokenBody(output, mapOf("bad" to "ignored"), status, header)
                } else completeBody(output, "Recovered")
            }.use { site ->
                val client = clientWithVirtualClock(site.host, time)
                val result = runCatching { client.loadHtml("${site.host}/limited") }
                if (header == "2") {
                    assertEquals("Recovered", result.getOrThrow())
                    assertEquals(listOf(0L, 2_000L), arrivals.toList())
                } else {
                    assertEquals(1, site.requests.size)
                    assertEquals(status, (result.exceptionOrNull() as? LinovelibHttpStatusException)?.statusCode)
                    assertEquals("Recovered", client.loadHtml("${site.host}/other"))
                    assertEquals(listOf(0L, 0L), arrivals.toList())
                }
                assertTrue(site.requests.last().cookies.isEmpty())
            }
        }
    }

    @Test
    fun previouslyOfflineSourceRecoversOnlyAfterCompleteSuccessfulBody() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        RawSite { request, output ->
            when (request.target) {
                "/" -> completeBody(output, "Unavailable", status = 404)
                "/broken" -> brokenBody(output, mapOf("bodyBad" to "ignored"))
                else -> completeBody(output, "Complete page")
            }
        }.use { site ->
            val client = site.client(events)
            assertTrue(client.checkOffline())
            assertTrue(client.isOffLineFlow.value)
            val failure = runCatching { client.loadHtml("${site.host}/broken") }.exceptionOrNull()
            assertTrue("Broken body must propagate IOException, got $failure", failure is IOException)
            assertTrue(client.isOffLineFlow.value)
            assertEquals(4, site.requests.size)
            assertEquals(2, retryCount(events))

            assertEquals("Complete page", client.loadHtml("${site.host}/complete"))
            assertFalse(client.isOffLineFlow.value)
            assertTrue(site.requests.last().cookies.isEmpty())
        }
    }

    @Test
    fun searchRetriesBrokenResponsesWithoutPublishingTheirCookies() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        RawSite { request, output ->
            if (request.number == 1) {
                brokenBody(output, mapOf("bodyBad" to "ignored", "jieqiSearchVerified_article" to "broken"))
            } else completeBody(output, "Complete results")
        }.use { site ->
            val client = site.client(events)
            val response = client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            assertEquals("Complete results", response.html)
            assertEquals("${site.host}/search.html?searchkey=Book", response.finalUrl)
            assertEquals(2, site.requests.size)
            assertEquals(site.requests[0].target, site.requests[1].target)
            assertEquals(1, retryCount(events))
            assertFalse(client.isOffLineFlow.value)
            client.loadSearchPage(LinovelibUrls.search(site.host, "Other"))
            client.loadHtml("${site.host}/after")
            assertTrue(site.requests.all { it.cookies.isEmpty() })
        }
    }

    @Test
    fun cancellingProbeWithUnfinishedBodyPreservesStateAndFreesNextRequest() = runBlocking {
        withTimeout(5_000) {
            val partialBodySent = CountDownLatch(1)
            val finishBody = CountDownLatch(1)
            val stalledHandlerFinished = CountDownLatch(1)
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                when (request.number) {
                    1 -> completeBody(output, "Unavailable", status = 404)
                    2 -> {
                        request.allowClientDisconnect()
                        try {
                            output.write(
                                (
                                    "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\n" +
                                        "Transfer-Encoding: chunked\r\nConnection: close\r\n" +
                                        "Set-Cookie: cancelled=ignored; Path=/\r\n\r\n10\r\npartial"
                                    ).toByteArray(Charsets.US_ASCII)
                            )
                            output.flush()
                            partialBodySent.countDown()
                            check(finishBody.await(5, TimeUnit.SECONDS)) { "Cancelled response was not released" }
                            runCatching {
                                output.write(" body end\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                                output.flush()
                            }
                        } finally {
                            stalledHandlerFinished.countDown()
                        }
                    }
                    else -> completeBody(output, "Complete page")
                }
            }.use { site ->
                val client = site.client(events)
                assertTrue(client.checkOffline())
                assertTrue(client.isOffLineFlow.value)
                val probe = async(Dispatchers.Default) { client.checkOffline() }
                try {
                    assertTrue("Probe must receive headers and a partial body", partialBodySent.await(5, TimeUnit.SECONDS))
                    // Cancel and join WHILE #1's server socket is still held open.
                    withTimeout(1_000) { probe.cancelAndJoin() }
                    assertTrue(probe.isCancelled)
                    assertTrue(client.isOffLineFlow.value)
                    assertEquals(2, site.requests.size)
                    assertEquals(0, retryCount(events))
                    assertTrue(events.none { it.startsWith("HTTP_OK") })

                    // Request #2 must succeed while #1's server socket is STILL held open.
                    assertEquals("Complete page", client.loadHtml("${site.host}/after"))
                    assertEquals(3, site.requests.size)
                    assertTrue(site.requests.last().cookies.isEmpty())
                    assertFalse(client.isOffLineFlow.value)

                    // Releasing #1 late must not corrupt cookies or offline state.
                    finishBody.countDown()
                    assertTrue(stalledHandlerFinished.await(5, TimeUnit.SECONDS))
                    assertEquals("Complete page", client.loadHtml("${site.host}/verify"))
                    assertTrue(site.requests.last().cookies.isEmpty())
                    assertFalse(client.isOffLineFlow.value)
                } finally {
                    finishBody.countDown()
                    probe.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun cancellingRequestStalledBeforeHeadersCompletesPromptlyAndFreesNextRequest() = runBlocking {
        withTimeout(5_000) {
            val requestReceived = CountDownLatch(1)
            val releaseStalled = CountDownLatch(1)
            val stalledFinished = CountDownLatch(1)
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                when (request.target) {
                    "/stalled-headers" -> {
                        request.allowClientDisconnect()
                        try {
                            requestReceived.countDown()
                            check(releaseStalled.await(5, TimeUnit.SECONDS))
                            runCatching {
                                completeBody(output, "Late response", cookies = mapOf("late" to "ignored"))
                            }
                        } finally {
                            stalledFinished.countDown()
                        }
                    }
                    else -> completeBody(output, "Fast response")
                }
            }.use { site ->
                val client = site.client(events)
                val first = async(Dispatchers.Default) { client.loadHtml("${site.host}/stalled-headers") }
                try {
                    assertTrue(requestReceived.await(5, TimeUnit.SECONDS))
                    withTimeout(1_000) { first.cancelAndJoin() }
                    assertTrue(first.isCancelled)
                    assertEquals(0, retryCount(events))
                    assertTrue(events.none { it.startsWith("HTTP_OK") })

                    // Second request succeeds while first server socket is STILL blocked before headers.
                    assertEquals("Fast response", client.loadHtml("${site.host}/next"))
                    assertTrue(site.requests.last().cookies.isEmpty())

                    releaseStalled.countDown()
                    assertTrue(stalledFinished.await(5, TimeUnit.SECONDS))
                    assertEquals("Fast response", client.loadHtml("${site.host}/after-late"))
                    assertTrue(site.requests.last().cookies.isEmpty())
                } finally {
                    releaseStalled.countDown()
                    first.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun slowTrickleBodyExceedsTotalWallClockBudgetAndThrowsSocketTimeout() = runBlocking {
        withTimeout(5_000) {
            val stopTrickle = AtomicBoolean(false)
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                request.allowClientDisconnect()
                output.write(
                    (
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\n" +
                            "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                )
                output.flush()
                val chunk = "1\r\na\r\n".toByteArray(Charsets.US_ASCII)
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!stopTrickle.get() && System.nanoTime() < deadline) {
                    output.write(chunk)
                    output.flush()
                    Thread.sleep(40)
                }
            }.use { site ->
                val client = site.client(events, requestTimeoutMillis = 250L)
                try {
                    val failure = runCatching { client.loadHtml("${site.host}/trickle") }.exceptionOrNull()
                    assertTrue("Expected SocketTimeoutException, got $failure", failure is SocketTimeoutException)
                    assertEquals(3, site.requests.size)
                    assertEquals(2, retryCount(events))
                } finally {
                    stopTrickle.set(true)
                }
            }
        }
    }

    @Test
    fun preHeaderStallTimesOutAtHalfRequestTimeoutBudget() = runBlocking {
        withTimeout(5_000) {
            val releaseStalled = CountDownLatch(1)
            val attempt1At = AtomicLong()
            val attempt2At = AtomicLong()
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                if (request.number == 1) {
                    request.allowClientDisconnect()
                    attempt1At.set(System.nanoTime())
                    releaseStalled.await(5, TimeUnit.SECONDS)
                } else {
                    attempt2At.set(System.nanoTime())
                    completeBody(output, "Recovered")
                }
            }.use { site ->
                val client = site.client(events, requestTimeoutMillis = 600L)
                try {
                    assertEquals("Recovered", client.loadHtml("${site.host}/stall-header"))
                    assertEquals(2, site.requests.size)
                    assertEquals(1, retryCount(events))
                    val retryElapsedMs = (attempt2At.get() - attempt1At.get()) / 1_000_000L
                    assertTrue(
                        "Pre-header stall should time out near requestTimeoutMillis / 2 (300ms), got ${retryElapsedMs}ms",
                        retryElapsedMs in 200L..550L
                    )
                } finally {
                    releaseStalled.countDown()
                }
            }
        }
    }

    @Test
    fun midBodyPauseLongerThanHeaderTimeoutSucceedsInSingleRequestWithinTotalBudget() = runBlocking {
        withTimeout(5_000) {
            val events = CopyOnWriteArrayList<String>()
            RawSite { _, output ->
                output.write(
                    (
                        "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\n" +
                            "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n9\r\nFirstHalf\r\n"
                        ).toByteArray(Charsets.US_ASCII)
                )
                output.flush()
                // Pause 700ms (> 500ms header timeout, < 1000ms total attempt budget).
                Thread.sleep(700)
                output.write("a\r\nSecondHalf\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                output.flush()
            }.use { site ->
                val client = site.client(events, requestTimeoutMillis = 1_000L)
                assertEquals("FirstHalfSecondHalf", client.loadHtml("${site.host}/mid-body-pause"))
                assertEquals(1, site.requests.size)
                assertEquals(0, retryCount(events))
            }
        }
    }

    @Test
    fun rateLimitCancelledDuringStalledErrorBodyStillAppliesCooldownWithoutCorruption() = runBlocking {
        withTimeout(5_000) {
            val cooldownRegistered = CountDownLatch(1)
            val releaseStalled = CountDownLatch(1)
            val stalledFinished = CountDownLatch(1)
            val clockCalls = AtomicInteger()
            val virtualTime = AtomicLong()
            val waits = CopyOnWriteArrayList<Long>()
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                if (request.target == "/limited") {
                    request.allowClientDisconnect()
                    try {
                        output.write(
                            (
                                "HTTP/1.1 429 Too Many Requests\r\nRetry-After: 2\r\n" +
                                    "Set-Cookie: cancelled429=ignored; Path=/\r\n" +
                                    "Content-Type: text/html; charset=UTF-8\r\n" +
                                    "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n4\r\npart"
                                ).toByteArray(Charsets.US_ASCII)
                        )
                        output.flush()
                        check(releaseStalled.await(5, TimeUnit.SECONDS))
                        runCatching {
                            output.write("rest\r\n0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                            output.flush()
                        }
                    } finally {
                        stalledFinished.countDown()
                    }
                } else {
                    completeBody(output, "Recovered")
                }
            }.use { site ->
                val coordinator = LinovelibRequestCoordinator(
                    refillIntervalMillis = 0,
                    waitForWindow = { delayMs ->
                        waits += delayMs
                        virtualTime.addAndGet(delayMs)
                    },
                    clock = {
                        // Call 1: awaitRequestWindow for request #1; Call 2: scheduleCooldown from 429 headers.
                        if (clockCalls.incrementAndGet() == 2) {
                            cooldownRegistered.countDown()
                        }
                        virtualTime.get()
                    }
                )
                val client = LinovelibHttpClient(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message },
                    requestCoordinator = coordinator
                )
                val first = async(Dispatchers.Default) { client.loadHtml("${site.host}/limited") }
                try {
                    assertTrue(
                        "Cooldown must be registered when 429 headers arrive",
                        cooldownRegistered.await(5, TimeUnit.SECONDS)
                    )
                    withTimeout(1_000) { first.cancelAndJoin() }
                    assertTrue(first.isCancelled)
                    assertEquals(0, retryCount(events))

                    // Next request succeeds while #1 is still held open and honors the 2s cooldown.
                    assertEquals("Recovered", client.loadHtml("${site.host}/next"))
                    assertEquals(listOf(2_000L), waits.toList())
                    assertTrue(site.requests.last().cookies.isEmpty())

                    releaseStalled.countDown()
                    assertTrue(stalledFinished.await(5, TimeUnit.SECONDS))
                    assertEquals("Recovered", client.loadHtml("${site.host}/after"))
                    assertTrue(site.requests.last().cookies.isEmpty())
                } finally {
                    releaseStalled.countDown()
                    first.cancelAndJoin()
                }
            }
        }
    }

    @Test
    fun rateLimitStalledErrorBodyTimingOutStillPreservesStatusAndCooldown() = runBlocking {
        withTimeout(5_000) {
            for (retryAfter in listOf("2", null)) {
                val releaseStalled = CountDownLatch(1)
                val time = AtomicLong()
                val arrivals = CopyOnWriteArrayList<Long>()
                RawSite { request, output ->
                    arrivals += time.get()
                    if (request.number == 1) {
                        request.allowClientDisconnect()
                        val header = retryAfter?.let { "Retry-After: $it\r\n" }.orEmpty()
                        output.write(
                            (
                                "HTTP/1.1 429 Too Many Requests\r\n${header}Set-Cookie: bad=ignored; Path=/\r\n" +
                                    "Content-Type: text/html; charset=UTF-8\r\n" +
                                    "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n4\r\npart"
                                ).toByteArray(Charsets.US_ASCII)
                        )
                        output.flush()
                        releaseStalled.await(5, TimeUnit.SECONDS)
                    } else {
                        completeBody(output, "Recovered")
                    }
                }.use { site ->
                    val client = LinovelibHttpClient(
                        host = site.host,
                        diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                        requestCoordinator = LinovelibRequestCoordinator(
                            refillIntervalMillis = 0,
                            waitForWindow = { time.addAndGet(it) },
                            clock = time::get
                        ),
                        requestTimeoutMillis = 250L
                    )
                    try {
                        val result = runCatching { client.loadHtml("${site.host}/limited") }
                        if (retryAfter == "2") {
                            assertEquals("Recovered", result.getOrThrow())
                            assertEquals(listOf(0L, 2_000L), arrivals.toList())
                            assertEquals(2, site.requests.size)
                        } else {
                            assertEquals(429, (result.exceptionOrNull() as? LinovelibHttpStatusException)?.statusCode)
                            assertEquals(1, site.requests.size)
                            assertEquals("Recovered", client.loadHtml("${site.host}/after"))
                            assertEquals(listOf(0L, 0L), arrivals.toList())
                        }
                        assertTrue(site.requests.last().cookies.isEmpty())
                    } finally {
                        releaseStalled.countDown()
                    }
                }
            }
        }
    }

    @Test
    fun postVerificationInterruptedMidStreamNeverReplays() = runBlocking {
        withTimeout(5_000) {
            for (mode in listOf("cancel", "reset", "timeout")) {
                val postReceived = CountDownLatch(1)
                val releasePost = CountDownLatch(1)
                val postCount = AtomicInteger()
                RawSite { request, output ->
                    when {
                        request.target.startsWith("/checkcode.php") ->
                            completeBody(output, "image-bytes", contentType = "image/png")
                        request.method == "POST" -> {
                            request.allowClientDisconnect()
                            postCount.incrementAndGet()
                            postReceived.countDown()
                            if (mode != "reset") {
                                releasePost.await(5, TimeUnit.SECONDS)
                            }
                        }
                        else -> completeBody(output, searchChallengeHtml())
                    }
                }.use { site ->
                    val client = site.client(
                        events = CopyOnWriteArrayList(),
                        searchPrompt = { _, _ -> SearchAnswer.Submit("a1B9") },
                        requestTimeoutMillis = 250L
                    )
                    try {
                        if (mode == "cancel") {
                            val job = async(Dispatchers.Default) {
                                client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
                            }
                            assertTrue(postReceived.await(5, TimeUnit.SECONDS))
                            withTimeout(1_000) { job.cancelAndJoin() }
                            assertTrue(job.isCancelled)
                            assertEquals("POST cancel must not replay", 1, postCount.get())
                        } else {
                            val failure = runCatching {
                                client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
                            }.exceptionOrNull()
                            if (mode == "timeout") {
                                assertTrue("Expected SocketTimeoutException, got $failure", failure is SocketTimeoutException)
                            } else {
                                assertTrue("Expected IOException on reset, got $failure", failure is IOException)
                            }
                            assertEquals("POST $mode must not replay", 1, postCount.get())
                        }
                    } finally {
                        releasePost.countDown()
                    }
                }
            }
        }
    }

    @Test
    fun outerCancellationRacingWithInnerTimeoutPropagatesCancellationWithoutRetry() = runBlocking {
        withTimeout(5_000) {
            val releaseStalled = CountDownLatch(1)
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, _ ->
                request.allowClientDisconnect()
                releaseStalled.await(5, TimeUnit.SECONDS)
            }.use { site ->
                val client = site.client(events, requestTimeoutMillis = 600L)
                try {
                    val failure = runCatching {
                        withTimeout(120L) {
                            client.loadHtml("${site.host}/slow")
                        }
                    }.exceptionOrNull()
                    assertTrue("Expected TimeoutCancellationException, got $failure", failure is TimeoutCancellationException)
                    assertTrue(failure is CancellationException)
                    assertEquals(1, site.requests.size)
                    assertEquals(0, retryCount(events))
                } finally {
                    releaseStalled.countDown()
                }
            }
        }
    }

    @Test
    fun gzipDecompressionSupportsHtmlAndCaptchaImagesAndRejectsGzipBombsWithoutRetry() = runBlocking {
        withTimeout(5_000) {
            val htmlText = "轻小说正文测试内容"
            val htmlGzip = gzipBytes(htmlText.toByteArray(Charsets.UTF_8))
            val imageRaw = "PNG-RAW-IMAGE-DATA".toByteArray(Charsets.UTF_8)
            val imageGzip = gzipBytes(imageRaw)
            val htmlBombGzip = gzipBytes(ByteArray(2 * 1024 * 1024 + 1) { 'a'.code.toByte() })
            val imageBombGzip = gzipBytes(ByteArray(256 * 1024 + 1) { 'b'.code.toByte() })

            val events = CopyOnWriteArrayList<String>()
            var bombCaptcha = false
            RawSite { request, output ->
                when {
                    request.target == "/gzip-html" -> {
                        assertTrue(request.headers["accept-encoding"].orEmpty().contains("gzip"))
                        completeRawBody(
                            output = output,
                            bytes = htmlGzip,
                            contentType = "text/html; charset=UTF-8",
                            extraHeaders = listOf("Content-Encoding" to "gzip")
                        )
                    }
                    request.target == "/gzip-bomb-html" -> {
                        request.allowClientDisconnect()
                        completeRawBody(
                            output = output,
                            bytes = htmlBombGzip,
                            contentType = "text/html; charset=UTF-8",
                            extraHeaders = listOf("Content-Encoding" to "gzip")
                        )
                    }
                    request.target.startsWith("/checkcode.php") -> {
                        if (bombCaptcha) request.allowClientDisconnect()
                        completeRawBody(
                            output = output,
                            bytes = if (bombCaptcha) imageBombGzip else imageGzip,
                            contentType = "image/png",
                            extraHeaders = listOf("Content-Encoding" to "gzip")
                        )
                    }
                    request.method == "POST" -> completeBody(output, "<div class=book-title>Done</div>")
                    else -> completeBody(output, searchChallengeHtml())
                }
            }.use { site ->
                var receivedImage: ByteArray? = null
                val client = site.client(
                    events = events,
                    searchPrompt = { bytes, _ ->
                        receivedImage = bytes
                        SearchAnswer.Cancel
                    }
                )
                assertEquals(htmlText, client.loadHtml("${site.host}/gzip-html"))

                // Valid gzipped captcha image decompresses cleanly.
                assertTrue(
                    runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Book")) }
                        .exceptionOrNull() is SearchVerificationCancelled
                )
                assertEquals(imageRaw.decodeToString(), receivedImage?.decodeToString())

                // Gzip bomb HTML (> 2 MiB decompressed) fails without retry.
                val beforeHtmlBomb = site.requests.size
                val htmlBombFailure = runCatching { client.loadHtml("${site.host}/gzip-bomb-html") }.exceptionOrNull()
                assertTrue(
                    "Expected LinovelibNonRetryableHttpException, got $htmlBombFailure",
                    htmlBombFailure is LinovelibNonRetryableHttpException
                )
                assertEquals(beforeHtmlBomb + 1, site.requests.size)

                // Gzip bomb captcha image (> 256 KiB decompressed) fails without retry.
                bombCaptcha = true
                val beforeImageBomb = site.requests.count { it.target.startsWith("/checkcode.php") }
                val imageBombFailure = runCatching {
                    client.loadSearchPage(LinovelibUrls.search(site.host, "Bomb"))
                }.exceptionOrNull()
                assertTrue(
                    "Expected LinovelibNonRetryableHttpException, got $imageBombFailure",
                    imageBombFailure is LinovelibNonRetryableHttpException
                )
                assertEquals(beforeImageBomb + 1, site.requests.count { it.target.startsWith("/checkcode.php") })
                assertEquals(0, retryCount(events))
            }
        }
    }

    @Test
    fun bodySizeLimitsAllowExactLimitAndRejectOverflowWithoutRetry() = runBlocking {
        withTimeout(10_000) {
            val htmlLimit = 2 * 1024 * 1024
            val imageLimit = 256 * 1024
            val events = CopyOnWriteArrayList<String>()
            var oversizedCaptcha = false
            RawSite { request, output ->
                when {
                    request.target == "/html-exact" ->
                        completeRawBody(output, ByteArray(htmlLimit) { 'x'.code.toByte() })
                    request.target == "/html-over-length" -> {
                        request.allowClientDisconnect()
                        output.write(
                            (
                                "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\n" +
                                    "Content-Length: ${htmlLimit + 1}\r\nConnection: close\r\n\r\n"
                                ).toByteArray(Charsets.US_ASCII)
                        )
                        output.flush()
                    }
                    request.target == "/html-over-chunked" -> {
                        request.allowClientDisconnect()
                        writeChunkedBytes(output, htmlLimit + 1, "text/html; charset=UTF-8")
                    }
                    request.target.startsWith("/checkcode.php") -> {
                        if (oversizedCaptcha) {
                            request.allowClientDisconnect()
                            writeChunkedBytes(output, imageLimit + 1, "image/png")
                        } else {
                            completeRawBody(output, ByteArray(imageLimit) { 'p'.code.toByte() }, contentType = "image/png")
                        }
                    }
                    else -> completeBody(output, searchChallengeHtml())
                }
            }.use { site ->
                var lastImageSize = -1
                val client = site.client(
                    events = events,
                    searchPrompt = { bytes, _ ->
                        lastImageSize = bytes.size
                        SearchAnswer.Cancel
                    }
                )
                assertEquals(htmlLimit, client.loadHtml("${site.host}/html-exact").length)

                for (path in listOf("/html-over-length", "/html-over-chunked")) {
                    val before = site.requests.size
                    val failure = runCatching { client.loadHtml("${site.host}$path") }.exceptionOrNull()
                    assertTrue("$path expected non-retryable failure, got $failure", failure is LinovelibNonRetryableHttpException)
                    assertEquals("$path must not retry", before + 1, site.requests.size)
                }

                // Exact 256 KiB captcha image succeeds.
                assertTrue(
                    runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Exact")) }
                        .exceptionOrNull() is SearchVerificationCancelled
                )
                assertEquals(imageLimit, lastImageSize)

                // 256 KiB + 1 byte chunked captcha image fails without retry.
                oversizedCaptcha = true
                val beforeImage = site.requests.count { it.target.startsWith("/checkcode.php") }
                val imageFailure = runCatching {
                    client.loadSearchPage(LinovelibUrls.search(site.host, "Big"))
                }.exceptionOrNull()
                assertTrue(
                    "Expected LinovelibNonRetryableHttpException, got $imageFailure",
                    imageFailure is LinovelibNonRetryableHttpException
                )
                assertEquals(beforeImage + 1, site.requests.count { it.target.startsWith("/checkcode.php") })
                assertEquals(0, retryCount(events))
            }
        }
    }

    @Test
    fun prematureContentLengthEofIsRetriedWithoutPublishingCookies() = runBlocking {
        withTimeout(5_000) {
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                if (request.number == 1) {
                    output.write(
                        (
                            "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=UTF-8\r\n" +
                                "Content-Length: 100\r\nConnection: close\r\n" +
                                "Set-Cookie: truncated=ignored; Path=/\r\n\r\n01234567890123456789"
                            ).toByteArray(Charsets.US_ASCII)
                    )
                    output.flush()
                } else {
                    completeBody(output, "Recovered chapter")
                }
            }.use { site ->
                val client = site.client(events)
                assertEquals("Recovered chapter", client.loadHtml("${site.host}/chapter"))
                assertEquals(2, site.requests.size)
                assertEquals(1, retryCount(events))
                assertTrue(site.requests[1].cookies.isEmpty())
            }
        }
    }

    @Test
    fun sameOriginRedirectsCarryIntermediateCookiesAndRejectInvalidRedirectsWithoutRetry() = runBlocking {
        withTimeout(5_000) {
            val events = CopyOnWriteArrayList<String>()
            RawSite { request, output ->
                when (request.target) {
                    "/seed" -> completeRawBody(
                        output = output,
                        bytes = "Seeded".toByteArray(Charsets.UTF_8),
                        extraHeaders = listOf(
                            "Set-Cookie" to "keep=1; Path=/",
                            "Set-Cookie" to "removeMe=old; Path=/",
                            "Set-Cookie" to "overrideMe=v1; Path=/"
                        )
                    )
                    "/start?init=1" -> completeRawBody(
                        output = output,
                        bytes = ByteArray(0),
                        status = 302,
                        extraHeaders = listOf(
                            "Location" to "/hop1",
                            "Set-Cookie" to "hop1=a; Path=/",
                            "Set-Cookie" to "removeMe=; Max-Age=0; Path=/",
                            "Set-Cookie" to "overrideMe=v2; Expires=Wed, 01 Jan 2099 00:00:00 GMT; Path=/"
                        )
                    )
                    "/hop1" -> completeRawBody(
                        output = output,
                        bytes = ByteArray(0),
                        status = 307,
                        extraHeaders = listOf(
                            "Location" to "?part=2",
                            "Set-Cookie" to "hop2=b; Path=/"
                        )
                    )
                    "/hop1?part=2" -> completeBody(output, "Final redirected body")
                    "/after" -> completeBody(output, "After")
                    "/five-0" -> redirectResponse(output, "/five-1")
                    "/five-1" -> redirectResponse(output, "/five-2")
                    "/five-2" -> redirectResponse(output, "/five-3")
                    "/five-3" -> redirectResponse(output, "/five-4")
                    "/five-4" -> redirectResponse(output, "/five-5")
                    "/five-5" -> completeBody(output, "Five hops ok")
                    "/six-0" -> redirectResponse(output, "/six-1")
                    "/six-1" -> redirectResponse(output, "/six-2")
                    "/six-2" -> redirectResponse(output, "/six-3")
                    "/six-3" -> redirectResponse(output, "/six-4")
                    "/six-4" -> redirectResponse(output, "/six-5")
                    "/six-5" -> redirectResponse(output, "/six-6")
                    "/loop-a" -> redirectResponse(output, "/loop-b")
                    "/loop-b" -> redirectResponse(output, "/loop-a")
                    "/cross-host" -> completeRawBody(
                        output = output,
                        bytes = ByteArray(0),
                        status = 302,
                        extraHeaders = listOf(
                            "Location" to "http://other.example/evil",
                            "Set-Cookie" to "leaked=bad; Path=/"
                        )
                    )
                    "/cross-port" -> redirectResponse(output, "http://127.0.0.1:1/evil")
                    "/cross-scheme" -> redirectResponse(output, "https://127.0.0.1:${request.headers["host"]?.substringAfter(':') ?: "443"}/evil")
                    "/userinfo" -> redirectResponse(output, "http://user:pass@${request.headers["host"]}/evil")
                    "/blank-location" -> completeRawBody(
                        output = output,
                        bytes = ByteArray(0),
                        status = 302,
                        extraHeaders = listOf(
                            "Location" to "",
                            "Set-Cookie" to "leakedBlank=bad; Path=/"
                        )
                    )
                    "/whitespace-location" -> redirectResponse(output, "   ")
                    else -> completeBody(output, "Unexpected", status = 404)
                }
            }.use { site ->
                val client = site.client(events)
                assertEquals("Seeded", client.loadHtml("${site.host}/seed"))
                assertEquals("Final redirected body", client.loadHtml("${site.host}/start?init=1"))

                val hop1Req = site.requests.single { it.target == "/hop1" }
                assertEquals(mapOf("keep" to "1", "hop1" to "a", "overrideMe" to "v2"), hop1Req.cookies)
                val hop2Req = site.requests.single { it.target == "/hop1?part=2" }
                assertEquals(
                    mapOf("keep" to "1", "hop1" to "a", "overrideMe" to "v2", "hop2" to "b"),
                    hop2Req.cookies
                )

                // Final completed redirect chain publishes updates and deletions to sessionCookies.
                assertEquals("After", client.loadHtml("${site.host}/after"))
                assertEquals(
                    mapOf("keep" to "1", "hop1" to "a", "overrideMe" to "v2", "hop2" to "b"),
                    site.requests.last().cookies
                )

                // Exact 5 redirect hops succeed.
                assertEquals("Five hops ok", client.loadHtml("${site.host}/five-0"))

                // > 5 hops, loops, cross-host, cross-port, scheme change, and userinfo fail without retry.
                val invalidPaths = listOf(
                    "/six-0" to 6,
                    "/loop-a" to 2,
                    "/cross-host" to 1,
                    "/cross-port" to 1,
                    "/cross-scheme" to 1,
                    "/userinfo" to 1,
                    "/blank-location" to 1,
                    "/whitespace-location" to 1
                )
                for ((path, expectedRequests) in invalidPaths) {
                    val before = site.requests.size
                    val failure = runCatching { client.loadHtml("${site.host}$path") }.exceptionOrNull()
                    assertTrue(
                        "$path expected LinovelibNonRetryableHttpException, got $failure",
                        failure is LinovelibNonRetryableHttpException
                    )
                    assertEquals("$path request count", before + expectedRequests, site.requests.size)
                }
                assertEquals(0, retryCount(events))

                // Failed cross-host and blank-location redirects must not publish intermediate cookies.
                assertEquals("After", client.loadHtml("${site.host}/after"))
                assertFalse(site.requests.last().cookies.containsKey("leaked"))
                assertFalse(site.requests.last().cookies.containsKey("leakedBlank"))
            }

            // Direct HTTPS origin validation: downgrade, explicit default port, non-default port, userinfo.
            val httpsBase = URI("https://www.bilinovel.net/novel/100/101.html")
            assertEquals(
                URI("https://www.bilinovel.net:443/novel/100/101_2.html"),
                resolveAndValidateRedirect(httpsBase, "https://www.bilinovel.net:443/novel/100/101_2.html")
            )
            assertEquals(
                URI("https://www.bilinovel.net/novel/100/101.html?part=2"),
                resolveAndValidateRedirect(httpsBase, "?part=2")
            )
            for (badLocation in listOf(
                "http://www.bilinovel.net/novel/100/101.html",
                "https://www.bilinovel.net:8443/novel/100/101.html",
                "https://user:pass@www.bilinovel.net/novel/100/101.html",
                "https://other.example/novel/100/101.html"
            )) {
                val failure = runCatching { resolveAndValidateRedirect(httpsBase, badLocation) }.exceptionOrNull()
                assertTrue(
                    "$badLocation expected LinovelibNonRetryableHttpException, got $failure",
                    failure is LinovelibNonRetryableHttpException
                )
            }
        }
    }

    @Test
    fun charsetDecodingAndRawResponseToStringRedaction() = runBlocking {
        val gbk = Charset.forName("GBK")
        RawSite { request, output ->
            when (request.target) {
                "/gbk" -> completeRawBody(output, "中文测试".toByteArray(gbk), contentType = "text/html; charset=GBK")
                else -> completeRawBody(
                    output,
                    "UTF8回退".toByteArray(Charsets.UTF_8),
                    contentType = "text/html; charset=\"unsupported-encoding\""
                )
            }
        }.use { site ->
            val client = site.client(CopyOnWriteArrayList())
            assertEquals("中文测试", client.loadHtml("${site.host}/gbk"))
            assertEquals("UTF8回退", client.loadHtml("${site.host}/fallback"))
        }

        val raw = LinovelibRawHttpResponse(
            statusCode = 200,
            method = LinovelibHttpMethod.POST,
            url = URI("https://www.bilinovel.net/search.html?searchkey=secret-query").toURL(),
            contentType = "text/html; charset=UTF-8",
            headers = listOf("Set-Cookie" to "jieqiSearchVerified_article=secret-cookie; Path=/"),
            cookies = mapOf("jieqiSearchVerified_article" to "secret-cookie"),
            bodyBytes = "secret-body-content".toByteArray(Charsets.UTF_8)
        )
        val rendered = raw.toString()
        assertFalse(rendered.contains("secret-query"))
        assertFalse(rendered.contains("secret-cookie"))
        assertFalse(rendered.contains("secret-body-content"))
        assertFalse(rendered.contains("bilinovel.net"))
        assertTrue(rendered.contains("200"))
        assertTrue(rendered.contains("POST"))
    }

    private enum class Entry { HTML, CHAPTER, PROBE }

    private suspend fun invokePage(entry: Entry, client: LinovelibHttpClient, host: String): String = when (entry) {
        Entry.HTML -> client.loadHtml("$host/page")
        Entry.CHAPTER -> client.loadChapterPage("$host/page").also { assertEquals("$host/page", it.finalUrl) }.html
        Entry.PROBE -> error("Probe has its own Boolean result")
    }

    private suspend fun assertComplete(entry: Entry, client: LinovelibHttpClient, host: String) {
        if (entry == Entry.PROBE) assertFalse(client.checkOffline())
        else assertEquals("Complete page", invokePage(entry, client, host))
    }

    private fun retryCount(events: List<String>): Int = events.count { it.startsWith("HTTP_RETRY") }

    private fun gzipBytes(data: ByteArray): ByteArray = ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(data) }
        out.toByteArray()
    }

    private fun searchChallengeHtml(id: String = "first"): String = """
        <main><h1>搜索验证</h1><form method="post" action="">
          <input type="hidden" name="searchkey" value="Book">
          <input type="hidden" name="searchtype" value="all">
          <input type="hidden" name="search_challenge" value="$id">
          <input name="search_code" maxlength="4">
          <img id="search-captcha" src="/checkcode.php?challenge=$id">
        </form></main>
    """.trimIndent()

    private fun redirectResponse(output: OutputStream, location: String, status: Int = 302) {
        completeRawBody(
            output = output,
            bytes = ByteArray(0),
            status = status,
            extraHeaders = listOf("Location" to location)
        )
    }

    private fun writeChunkedBytes(output: OutputStream, totalBytes: Int, contentType: String) {
        output.write(
            (
                "HTTP/1.1 200 OK\r\nContent-Type: $contentType\r\n" +
                    "Transfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII)
        )
        val chunkPayload = ByteArray(32 * 1024) { 'z'.code.toByte() }
        var remaining = totalBytes
        while (remaining > 0) {
            val size = minOf(remaining, chunkPayload.size)
            output.write("${size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII))
            output.write(chunkPayload, 0, size)
            output.write("\r\n".toByteArray(Charsets.US_ASCII))
            remaining -= size
        }
        output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun brokenBody(
        output: OutputStream,
        cookies: Map<String, String> = emptyMap(),
        status: Int = 200,
        retryAfter: String? = null
    ) {
        val headers = cookies.entries.joinToString("") { (name, value) -> "Set-Cookie: $name=$value; Path=/\r\n" }
        val cooldown = retryAfter?.let { "Retry-After: $it\r\n" }.orEmpty()
        output.write(
            (
                "HTTP/1.1 $status Response\r\n${cooldown}Content-Type: text/html; charset=UTF-8\r\n" +
                    "Transfer-Encoding: chunked\r\nConnection: close\r\n$headers\r\n3\r\nabc\r\nnot-hex\r\n"
                ).toByteArray(Charsets.US_ASCII)
        )
        output.flush()
    }

    private fun completeBody(
        output: OutputStream,
        body: String,
        status: Int = 200,
        cookies: Map<String, String> = emptyMap(),
        contentType: String = "text/html; charset=UTF-8"
    ) {
        val extra = cookies.entries.map { (name, value) -> "Set-Cookie" to "$name=$value; Path=/" }
        completeRawBody(output, body.toByteArray(Charsets.UTF_8), status, contentType, extra)
    }

    private fun completeRawBody(
        output: OutputStream,
        bytes: ByteArray,
        status: Int = 200,
        contentType: String = "text/html; charset=UTF-8",
        extraHeaders: List<Pair<String, String>> = emptyList()
    ) {
        val headers = extraHeaders.joinToString("") { (name, value) -> "$name: $value\r\n" }
        output.write(
            (
                "HTTP/1.1 $status Response\r\nContent-Type: $contentType\r\n" +
                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n$headers\r\n"
                ).toByteArray(Charsets.US_ASCII)
        )
        if (bytes.isNotEmpty()) {
            output.write(bytes)
        }
        output.flush()
    }

    private data class RecordedRequest(
        val number: Int,
        val target: String,
        val headers: Map<String, String>,
        val method: String = "GET",
        private val disconnectAllowed: AtomicBoolean = AtomicBoolean(false)
    ) {
        val cookies: Map<String, String> get() = headers["cookie"].orEmpty().split(';').mapNotNull { part ->
            val pair = part.trim().split('=', limit = 2)
            if (pair.size == 2) pair[0] to pair[1] else null
        }.toMap()

        fun allowClientDisconnect() {
            disconnectAllowed.set(true)
        }

        fun isClientDisconnectAllowed(): Boolean = disconnectAllowed.get()
    }

    private class RawSite(
        private val handler: (RecordedRequest, OutputStream) -> Unit
    ) : Closeable {
        val requests = CopyOnWriteArrayList<RecordedRequest>()
        private val failures = CopyOnWriteArrayList<Throwable>()
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val connections = CopyOnWriteArrayList<Socket>()
        private val workers = CopyOnWriteArrayList<Thread>()
        private val requestSequence = AtomicInteger()
        private val closed = AtomicBoolean(false)
        val host = "http://127.0.0.1:${server.localPort}"
        private val acceptWorker = Thread({
            try {
                while (!server.isClosed) {
                    val socket = server.accept()
                    connections += socket
                    val connectionThread = Thread({
                        var currentRequest: RecordedRequest? = null
                        try {
                            socket.soTimeout = 5_000
                            val input = socket.getInputStream()
                            val line = readAsciiLine(input) ?: return@Thread
                            val parts = line.split(' ')
                            check(parts.size >= 2) { "Invalid HTTP request line: $line" }
                            val headers = mutableMapOf<String, String>()
                            while (true) {
                                val header = readAsciiLine(input) ?: error("Incomplete HTTP request headers")
                                if (header.isEmpty()) break
                                val split = header.indexOf(':')
                                check(split > 0) { "Invalid HTTP request header" }
                                headers[header.substring(0, split).lowercase()] = header.substring(split + 1).trim()
                            }
                            val request = RecordedRequest(
                                number = requestSequence.incrementAndGet(),
                                target = parts[1],
                                headers = headers,
                                method = parts[0]
                            )
                            currentRequest = request
                            requests += request
                            handler(request, socket.getOutputStream())
                        } catch (failure: Throwable) {
                            val expectedDisconnect =
                                (currentRequest?.isClientDisconnectAllowed() == true && failure is IOException) ||
                                    (closed.get() && failure is IOException)
                            if (!expectedDisconnect) {
                                failures += failure
                            }
                        } finally {
                            connections -= socket
                            runCatching { socket.close() }
                        }
                    }, "LinovelibHttpBodyTest-conn").apply {
                        isDaemon = true
                        start()
                    }
                    workers += connectionThread
                }
            } catch (failure: Throwable) {
                if (!(closed.get() && failure is SocketException)) failures += failure
            }
        }, "LinovelibHttpBodyTest-server").apply { isDaemon = true; start() }

        fun client(
            events: MutableList<String>,
            searchPrompt: LinovelibSearchPrompt? = null,
            requestTimeoutMillis: Long = 12_000L
        ): LinovelibHttpClient {
            val clock = AtomicLong(1_000_000)
            return LinovelibHttpClient(
                host = host,
                diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message },
                requestCoordinator = LinovelibRequestCoordinator(0) { clock.addAndGet(60_001) },
                searchPrompt = searchPrompt,
                requestTimeoutMillis = requestTimeoutMillis
            )
        }

        override fun close() {
            closed.set(true)
            runCatching { server.close() }
            connections.forEach { runCatching { it.close() } }
            acceptWorker.join(2_000)
            workers.forEach { it.join(2_000) }
            assertFalse("HTTP test server did not stop", acceptWorker.isAlive)
            assertTrue("HTTP test handler did not stop", workers.none { it.isAlive })
            failures.firstOrNull()?.let { throw AssertionError("HTTP test server failed", it) }
        }

        private fun readAsciiLine(input: InputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val value = input.read()
                if (value == -1) return if (bytes.size() == 0) null else String(bytes.toByteArray(), Charsets.US_ASCII)
                if (value == '\n'.code) {
                    val raw = bytes.toByteArray()
                    val length = if (raw.isNotEmpty() && raw.last() == '\r'.code.toByte()) raw.size - 1 else raw.size
                    return String(raw, 0, length, Charsets.US_ASCII)
                }
                bytes.write(value)
            }
        }
    }
}

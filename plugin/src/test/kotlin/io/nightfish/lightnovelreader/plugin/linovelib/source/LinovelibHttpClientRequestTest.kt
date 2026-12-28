package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class LinovelibHttpClientRequestTest {
    @Test
    fun searchGetsTwoAttemptsAndOtherPagesGetThreeIncludingTheFirstRequest() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            exchange.responseHeaders.add("Retry-After", "0")
            exchange.respond(503)
        }.use { site ->
            val client = site.client()
            val search = runCatching { client.loadSearchPage("${site.host}/search/Book_2.html") }
            val details = runCatching { client.loadHtml("${site.host}/details") }
            val chapter = runCatching { client.loadChapterPage("${site.host}/chapter") }
            for (result in listOf(search, details, chapter)) {
                assertEquals(503, (result.exceptionOrNull() as? LinovelibHttpStatusException)?.statusCode)
            }
            assertEquals(
                mapOf("/search/Book_2.html" to 2, "/details" to 3, "/chapter" to 3),
                site.requests.groupingBy { it.path }.eachCount()
            )
        }
    }

    @Test
    fun rateLimitWithoutAValidWaitStopsOnceAndDoesNotBlockTheNextPage() = runBlocking {
        for (header in listOf(null, "-1", "invalid")) {
            val time = AtomicLong()
            LinovelibHttpTestSite { exchange ->
                if (exchange.requestURI.path == "/limited") {
                    if (header != null) exchange.responseHeaders.add("Retry-After", header)
                    exchange.respond(429)
                } else exchange.respond(200, "Next")
            }.use { site ->
                val client = clientWithVirtualClock(site.host, time)
                val failure = runCatching { client.loadHtml("${site.host}/limited") }.exceptionOrNull()
                assertEquals(429, (failure as? LinovelibHttpStatusException)?.statusCode)
                assertEquals("Next", client.loadHtml("${site.host}/next"))
                assertEquals(listOf("/limited", "/next"), site.requests.map { it.path })
                assertEquals(0L, time.get())
            }
        }
    }

    @Test
    fun retryableStatusesWithoutAServerWaitOnlyConsumeRegularRequestCredit() = runBlocking {
        val time = AtomicLong()
        val arrivals = CopyOnWriteArrayList<Long>()
        LinovelibHttpTestSite { exchange ->
            arrivals += time.get()
            when (arrivals.size) {
                1 -> exchange.respond(503)
                2 -> exchange.respond(408)
                4 -> exchange.respond(425)
                else -> exchange.respond(200, "Recovered")
            }
        }.use { site ->
            val client = clientWithVirtualClock(site.host, time)
            assertEquals("Recovered", client.loadHtml("${site.host}/details"))
            assertEquals("Recovered", client.loadSearchPage("${site.host}/search.html").html)
            assertEquals(listOf(0L, 0L, 0L, 1_000L, 2_000L), arrivals.toList())
        }
    }

    @Test
    fun searchChapterAndRetryShareOneBudgetAndServerCooldown() = runBlocking {
        for (status in listOf(429, 503)) {
            val time = AtomicLong()
            val arrivals = CopyOnWriteArrayList<Long>()
            LinovelibHttpTestSite { exchange ->
                arrivals += time.get()
                if (arrivals.size == 3) {
                    exchange.responseHeaders.add("Retry-After", "2")
                    exchange.respond(status)
                } else {
                    exchange.respond(200, searchPage(listOf("1")))
                }
            }.use { site ->
                val client = clientWithVirtualClock(site.host, time)
                client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
                client.loadHtml("${site.host}/details")
                client.loadChapterPage("${site.host}/chapter")
                client.loadSearchPage("${site.host}/search/page2")
                client.loadChapterPage("${site.host}/chapter2")
                assertEquals(listOf("/search.html", "/details", "/chapter", "/chapter", "/search/page2", "/chapter2"),
                    site.requests.map { it.path })
                assertEquals(listOf(0L, 0L, 0L, 2_000L, 2_000L, 3_000L), arrivals.toList())
            }
        }
    }

    @Test
    fun searchFollowsTheOriginalQueryAndPaginationWithoutTicketRequests() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            val html = when (exchange.requestURI.path) {
                "/search.html" -> searchPage(listOf("1"), "/search/Book_2.html")
                "/search/Book_2.html" -> searchPage(listOf("2"), "/search/Book_3.html")
                else -> searchPage(listOf("3"), "#")
            }
            exchange.respond(200, html)
        }.use { site ->
            val events = mutableListOf<String>()
            val load = site.client(LinovelibDiagnostics { _, _, message, _ -> events += message })::loadSearchPage
            val parser = LinovelibHtmlParser(site.host)
            var nextPage: String? = LinovelibUrls.search(site.host, "Book")
            val ids = buildList {
                repeat(3) {
                    val page = requireNotNull(parser.parseListPage(load(requireNotNull(nextPage)).html))
                    addAll(page.books.map { it.id })
                    nextPage = page.nextPageUrl
                }
            }

            assertEquals(listOf("1", "2", "3"), ids)
            assertNull(nextPage)
            assertEquals(listOf("/search.html", "/search/Book_2.html", "/search/Book_3.html"), site.requests.map { it.path })
            assertEquals("searchkey=Book", site.requests.first().query)
            assertEquals(3, events.count { it.startsWith("HTTP_OK") })
            assertTrue(events.filter { it.startsWith("HTTP_OK ") }.all {
                it.contains("waitMs=") && it.contains("netMs=")
            })
            assertTrue(events.none { "Book" in it || site.host in it })
        }
    }

    @Test
    fun retryGetsTheSamePageAndStopsOnARecognizedEmptyList() = runBlocking {
        val attempts = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            if (attempts.incrementAndGet() == 1) exchange.respond(500)
            else exchange.respond(200, searchPage(emptyList()))
        }.use { site ->
            val result = site.client().loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            assertTrue(requireNotNull(LinovelibHtmlParser(site.host).parseListPage(result.html)).books.isEmpty())
            assertEquals(listOf("searchkey=Book", "searchkey=Book"), site.requests.map { it.query })
        }
    }

    @Test
    fun successfulResponsesIgnoreRetryAfterWithoutDelayingTheNextRequest() = runBlocking {
        for (status in listOf(200, 302)) {
            LinovelibHttpTestSite { exchange ->
                exchange.responseHeaders.add("Retry-After", "60")
                exchange.respond(status, "Page")
            }.use { site ->
                val client = LinovelibHttpClient(
                    host = site.host, diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    requestCoordinator = LinovelibRequestCoordinator(0) { 1_000_000L }
                )
                withTimeout(3_000) {
                    assertEquals("Page", client.loadHtml("${site.host}/first"))
                    assertEquals("Page", client.loadHtml("${site.host}/next"))
                }
                assertEquals(listOf("/first", "/next"), site.requests.map { it.path })
                assertFalse(client.isOffLineFlow.value)
            }
        }
    }

    @Test
    fun `the final rate limit still delays the next resource without adding retries`() = runBlocking {
        val attempts = AtomicInteger()
        val finalRateLimitAt = AtomicLong()
        val nextRequestAt = AtomicLong()
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path == "/limited") {
                val attempt = attempts.incrementAndGet()
                if (attempt == 3) finalRateLimitAt.set(System.nanoTime())
                exchange.responseHeaders.add("Retry-After", if (attempt == 3) "1" else "0")
                exchange.respond(429)
            } else {
                nextRequestAt.set(System.nanoTime())
                exchange.respond(200, "Next resource")
            }
        }.use { site ->
            val client = LinovelibHttpClient(
                host = site.host, diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                requestCoordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
            )
            withTimeout(5_000) {
                val failure = runCatching { client.loadHtml("${site.host}/limited") }.exceptionOrNull()
                assertTrue(failure is LinovelibHttpStatusException)
                assertEquals("HTTP 429 for ${site.host}/limited", failure?.message)
                assertEquals(3, attempts.get())
                assertEquals("Next resource", client.loadHtml("${site.host}/next"))
            }
            val elapsedMillis = (nextRequestAt.get() - finalRateLimitAt.get()) / 1_000_000L
            assertTrue("Next resource started after only $elapsedMillis ms", elapsedMillis >= 950L)
            assertEquals(listOf("/limited", "/limited", "/limited", "/next"), site.requests.map { it.path })
            assertFalse(client.isOffLineFlow.value)
        }
    }

    @Test
    fun `429 and 503 use the same Retry After date delay for cooldown and retry`() = runBlocking {
        val httpDate = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC)
        for (status in listOf(429, 503)) {
            val retryAtMillis = AtomicLong()
            val retriedAtMillis = AtomicLong()
            val statusLoggedAtMillis = AtomicLong()
            val retryDelays = CopyOnWriteArrayList<Long>()
            LinovelibHttpTestSite { exchange ->
                if (retryAtMillis.get() == 0L) {
                    val retryAt = Instant.now().plusMillis(2_500L).truncatedTo(ChronoUnit.SECONDS)
                    retryAtMillis.set(retryAt.toEpochMilli())
                    exchange.responseHeaders.add("Retry-After", httpDate.format(retryAt))
                    exchange.respond(status)
                } else {
                    retriedAtMillis.set(System.currentTimeMillis())
                    exchange.respond(200, "Recovered")
                }
            }.use { site ->
                val client = LinovelibHttpClient(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, message, _ ->
                        when {
                            message.startsWith("HTTP_STATUS_ERROR ") -> {
                                statusLoggedAtMillis.set(System.currentTimeMillis())
                                // A slow status log must not shorten the delay already used for cooldown.
                                Thread.sleep(200)
                            }
                            message.startsWith("HTTP_RETRY ") ->
                                retryDelays += message.substringAfter("delayMs=").substringBefore(' ').toLong()
                        }
                    },
                    requestCoordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
                )
                withTimeout(5_000) {
                    assertEquals("Recovered", client.loadHtml("${site.host}/resource"))
                }
                assertEquals(listOf("/resource", "/resource"), site.requests.map { it.path })
                // Allow for granularity between the wall clock and the coordinator's monotonic clock.
                assertTrue(
                    "HTTP $status retry arrived at ${retriedAtMillis.get()} before ${retryAtMillis.get()}",
                    retriedAtMillis.get() >= retryAtMillis.get() - 20L
                )
                val retryDelay = retryDelays.single()
                assertTrue("HTTP $status used a delay of $retryDelay ms", retryDelay in 1_001L..3_000L)
                assertTrue(
                    "HTTP $status recalculated the date after the status log",
                    statusLoggedAtMillis.get() + retryDelay >= retryAtMillis.get() - 20L
                )
            }
        }
    }

    @Test
    fun `429 and 503 with long Retry After fast fail without marking offline then resume within wait cap`() = runBlocking {
        for (status in listOf(429, 503)) {
            val clock = AtomicLong(1_000_000L)
            val waits = CopyOnWriteArrayList<Long>()
            LinovelibHttpTestSite { exchange ->
                if (exchange.requestURI.path == "/limited") {
                    exchange.responseHeaders.set("Retry-After", "120")
                    exchange.respond(status)
                } else {
                    exchange.respond(200, "Next resource")
                }
            }.use { site ->
                val client = LinovelibHttpClient(
                    host = site.host,
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    requestCoordinator = LinovelibRequestCoordinator(
                        refillIntervalMillis = 0,
                        waitForWindow = {
                            waits += it
                            clock.addAndGet(it)
                        },
                        clock = clock::get
                    )
                )
                withTimeout(5_000) {
                    val firstFailure = runCatching { client.loadHtml("${site.host}/limited") }.exceptionOrNull()
                    assertTrue(firstFailure is LinovelibHttpStatusException)
                    assertEquals(status, (firstFailure as LinovelibHttpStatusException).statusCode)
                    assertEquals("HTTP $status for ${site.host}/limited", firstFailure.message)
                    assertEquals(1, site.requests.size)
                    assertTrue(waits.isEmpty())
                    assertFalse(client.isOffLineFlow.value)

                    clock.addAndGet(20_000L)
                    val cooldownFailure = runCatching { client.loadHtml("${site.host}/next") }.exceptionOrNull()
                    assertTrue(cooldownFailure is LinovelibCooldownActiveException)
                    assertEquals(100_000L, (cooldownFailure as LinovelibCooldownActiveException).remainingMillis)
                    assertEquals(1, site.requests.size)
                    assertTrue(waits.isEmpty())

                    assertFalse(client.checkOffline())
                    assertFalse(client.isOffLineFlow.value)
                    assertFalse(client.checkStartupOffline())
                    assertFalse(client.isOffLineFlow.value)
                    assertEquals(1, site.requests.size)

                    clock.addAndGet(80_000L)
                    assertEquals("Next resource", client.loadHtml("${site.host}/next"))
                    assertEquals(listOf(20_000L), waits.toList())
                    assertEquals(1_120_000L, clock.get())
                }
                assertEquals(listOf("/limited", "/next"), site.requests.map { it.path })
                assertFalse(client.isOffLineFlow.value)
            }
        }
    }

    @Test
    fun retryAfterHttpDateIsCalibratedByServerDateDespiteSkewedDeviceClock() = runBlocking {
        val httpDate = DateTimeFormatter.ofPattern("EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC)
        val skewOffsetsSeconds = listOf(-10L * 3_600L, 10L * 3_600L)
        for (status in listOf(429, 503)) {
            for (skewSeconds in skewOffsetsSeconds) {
                val time = AtomicLong(0L)
                val waits = CopyOnWriteArrayList<Long>()
                // Raw socket avoids JDK HttpServer overwriting the Date header with local clock.
                RawHttpResponseServer { attempt ->
                    if (attempt == 1) {
                        val serverNow = Instant.now().plusSeconds(skewSeconds).truncatedTo(ChronoUnit.SECONDS)
                        "HTTP/1.1 $status Test\r\n" +
                            "Connection: close\r\n" +
                            "Date: ${httpDate.format(serverNow)}\r\n" +
                            "Retry-After: ${httpDate.format(serverNow.plusSeconds(5))}\r\n" +
                            "Content-Length: 0\r\n\r\n"
                    } else {
                        val body = "Recovered"
                        "HTTP/1.1 200 OK\r\n" +
                            "Connection: close\r\n" +
                            "Content-Type: text/html; charset=UTF-8\r\n" +
                            "Content-Length: ${body.length}\r\n\r\n$body"
                    }
                }.use { site ->
                    val client = LinovelibHttpClient(
                        host = site.host,
                        diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                        requestCoordinator = LinovelibRequestCoordinator(
                            refillIntervalMillis = 0,
                            waitForWindow = {
                                waits += it
                                time.addAndGet(it)
                            },
                            clock = time::get
                        )
                    )
                    assertEquals("Recovered", client.loadHtml("${site.host}/skewed"))
                    assertEquals(2, site.requests.get())
                    assertEquals(listOf(5_000L), waits.toList())
                    assertEquals(5_000L, time.get())
                    assertFalse(client.isOffLineFlow.value)
                }
            }
        }
    }

    @Test
    fun longCooldownErrorResponseSkipsStalledErrorBodyAndRecordsCooldown() = runBlocking {
        for (status in listOf(429, 503)) {
            val releaseStalledBody = CountDownLatch(1)
            val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
            val executor = Executors.newCachedThreadPool()
            val requests = AtomicInteger()
            val acceptLoop = executor.submit {
                while (!server.isClosed) {
                    val socket = try {
                        server.accept()
                    } catch (_: SocketException) {
                        break
                    }
                    executor.submit {
                        socket.use {
                            it.soTimeout = 5_000
                            val reader = it.getInputStream().bufferedReader()
                            while (!reader.readLine().isNullOrEmpty()) { /* Consume request headers. */ }
                            requests.incrementAndGet()
                            val out = it.getOutputStream()
                            out.write(
                                (
                                    "HTTP/1.1 $status Rate Limited\r\n" +
                                        "Retry-After: 120\r\n" +
                                        "Content-Type: text/html; charset=UTF-8\r\n" +
                                        "Transfer-Encoding: chunked\r\n" +
                                        "Connection: close\r\n\r\n" +
                                        "4\r\npart"
                                    ).toByteArray(Charsets.US_ASCII)
                            )
                            out.flush()
                            // Hold the error body open well beyond the fast-fail budget.
                            releaseStalledBody.await(5, TimeUnit.SECONDS)
                        }
                    }
                }
            }
            try {
                val clock = AtomicLong(1_000_000L)
                val waits = CopyOnWriteArrayList<Long>()
                val host = "http://127.0.0.1:${server.localPort}"
                val client = LinovelibHttpClient(
                    host = host,
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                    requestCoordinator = LinovelibRequestCoordinator(
                        refillIntervalMillis = 0,
                        waitForWindow = {
                            waits += it
                            clock.addAndGet(it)
                        },
                        clock = clock::get
                    ),
                    requestTimeoutMillis = 12_000L
                )

                val startedAt = System.nanoTime()
                val firstFailure = withTimeout(2_000) {
                    runCatching { client.loadHtml("$host/stalled-limited") }.exceptionOrNull()
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)

                assertTrue("Expected LinovelibHttpStatusException, got $firstFailure", firstFailure is LinovelibHttpStatusException)
                val statusFailure = firstFailure as LinovelibHttpStatusException
                assertEquals(status, statusFailure.statusCode)
                assertTrue(statusFailure.cooldownExceeded)
                assertTrue("Long cooldown response waited ${elapsedMs}ms for stalled error body", elapsedMs < 1_000L)
                assertEquals(1, requests.get())
                assertTrue(waits.isEmpty())

                clock.addAndGet(20_000L)
                val secondFailure = runCatching { client.loadHtml("$host/next") }.exceptionOrNull()
                assertTrue(secondFailure is LinovelibCooldownActiveException)
                assertEquals(100_000L, (secondFailure as LinovelibCooldownActiveException).remainingMillis)
                assertEquals(1, requests.get())
                assertTrue(waits.isEmpty())
            } finally {
                releaseStalledBody.countDown()
                server.close()
                executor.shutdownNow()
                runCatching { acceptLoop.get(2, TimeUnit.SECONDS) }
            }
        }
    }

    @Test
    fun availabilityProbesReceivingLongCooldownDirectlyDoNotMarkSourceOffline() = runBlocking {
        for (status in listOf(429, 503)) {
            for (startupProbe in listOf(true, false)) {
                val clock = AtomicLong(1_000_000L)
                val waits = CopyOnWriteArrayList<Long>()
                val attempts = AtomicInteger()
                LinovelibHttpTestSite { exchange ->
                    if (attempts.incrementAndGet() == 1) {
                        exchange.responseHeaders.set("Retry-After", "120")
                        exchange.respond(status)
                    } else {
                        exchange.respond(200, "Recovered")
                    }
                }.use { site ->
                    val client = LinovelibHttpClient(
                        host = site.host,
                        diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                        requestCoordinator = LinovelibRequestCoordinator(
                            refillIntervalMillis = 0,
                            waitForWindow = {
                                waits += it
                                clock.addAndGet(it)
                            },
                            clock = clock::get
                        )
                    )

                    val offline = if (startupProbe) client.checkStartupOffline() else client.checkOffline()
                    assertFalse("Direct HTTP $status long cooldown marked source offline (startup=$startupProbe)", offline)
                    assertFalse(client.isOffLineFlow.value)
                    assertEquals(1, site.requests.size)
                    assertTrue(waits.isEmpty())

                    clock.addAndGet(20_000L)
                    val cooldownFailure = runCatching { client.loadHtml("${site.host}/chapter") }.exceptionOrNull()
                    assertTrue(cooldownFailure is LinovelibCooldownActiveException)
                    assertEquals(100_000L, (cooldownFailure as LinovelibCooldownActiveException).remainingMillis)
                    assertFalse(client.checkOffline())
                    assertFalse(client.checkStartupOffline())
                    assertFalse(client.isOffLineFlow.value)
                    assertEquals(1, site.requests.size)

                    clock.addAndGet(80_000L)
                    assertEquals("Recovered", client.loadHtml("${site.host}/chapter"))
                    assertEquals(listOf(20_000L), waits.toList())
                    assertEquals(1_120_000L, clock.get())
                    assertEquals(2, site.requests.size)
                    assertFalse(client.isOffLineFlow.value)
                }
            }
        }
    }

    @Test
    fun `ordinary and chapter requests preserve their headers and merge response cookies`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/seed" -> {
                    exchange.responseHeaders.add("Set-Cookie", "session=normal; Path=/")
                    exchange.responseHeaders.add("Set-Cookie", "night=1; Path=/")
                }
                "/chapter" -> exchange.responseHeaders.add("Set-Cookie", "chapter=read; Path=/")
            }
            exchange.respond(200, "Page")
        }.use { site ->
            val client = site.client()
            assertEquals("Page", client.loadHtml("${site.host}/seed"))
            val chapter = client.loadChapterPage("${site.host}/chapter")
            client.loadHtml("${site.host}/after")

            assertEquals("${site.host}/chapter", chapter.finalUrl)
            assertEquals("Page", chapter.html)
            val normal = site.requests[0]
            assertTrue(normal.headers.getValue("user-agent").contains("Chrome/125 Mobile"))
            assertEquals(site.host, normal.headers["referer"])
            assertEquals("zh-CN,zh;q=0.9,en;q=0.7", normal.headers["accept-language"])
            assertEquals("*/*", normal.headers["accept"])
            assertFalse(normal.headers.containsKey("cache-control"))
            assertFalse(normal.headers.containsKey("pragma"))
            val content = site.requests[1]
            assertTrue(content.headers.getValue("user-agent").contains("Chrome/135.0.0.0"))
            assertEquals("${site.host}/", content.headers["referer"])
            assertEquals("no-cache", content.headers["cache-control"])
            assertFalse(content.headers.containsKey("pragma"))
            assertEquals(mapOf("session" to "normal", "night" to "0"), content.cookies)
            assertEquals(mapOf("session" to "normal", "night" to "1", "chapter" to "read"), site.requests[2].cookies)
        }
    }

    @Test
    fun searchPreservesTheEncodedQueryAndIsolatesCookiesThroughBookRedirects() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/seed" -> {
                    exchange.responseHeaders.add("Set-Cookie", "session=normal; Path=/")
                    exchange.responseHeaders.add("Set-Cookie", "night=1; Path=/")
                    exchange.respond(200)
                }
                "/search.html" -> {
                    exchange.responseHeaders.add("Set-Cookie", "temporary=search; Path=/")
                    exchange.responseHeaders.add("Location", "/novel/100.html")
                    exchange.respond(302)
                }
                else -> exchange.respond(200, "<h1 class=book-title>Book</h1>")
            }
        }.use { site ->
            val client = site.client()
            client.loadHtml("${site.host}/seed")
            repeat(2) { attempt ->
                val result = client.loadSearchPage(LinovelibUrls.search(site.host, "川原 礫&+"))
                assertEquals("${site.host}/novel/100.html", result.finalUrl)
                assertEquals("<h1 class=book-title>Book</h1>", result.html)
                val requests = site.requests.drop(1 + attempt * 2).take(2)
                assertEquals(listOf("/search.html", "/novel/100.html"), requests.map { it.path })
                assertEquals("searchkey=川原 礫&+", URLDecoder.decode(requests.first().query, "UTF-8"))
                requests.forEach {
                    assertTrue(it.headers.getValue("user-agent").contains("Chrome/135.0.0.0"))
                    assertEquals("${site.host}/", it.headers["referer"])
                    assertEquals("no-cache", it.headers["cache-control"])
                }
                assertTrue(requests.first().cookies.isEmpty())
                assertEquals(mapOf("temporary" to "search"), requests.last().cookies)
            }
            client.loadHtml("${site.host}/after")
            assertEquals(mapOf("session" to "normal", "night" to "1"), site.requests.last().cookies)
        }
    }

    @Test
    fun `HTTP failures retain status and preserve retry counts without changing availability`() = runBlocking {
        for ((status, attempts) in listOf(403 to 1, 404 to 1, 429 to 3, 500 to 3)) {
            val events = CopyOnWriteArrayList<String>()
            LinovelibHttpTestSite { exchange ->
                if (status == 429) exchange.responseHeaders.add("Retry-After", "0")
                exchange.respond(status)
            }.use { site ->
                val client = site.client(LinovelibDiagnostics { _, _, message, _ -> events += message })
                val failure = runCatching { client.loadHtml("${site.host}/resource") }.exceptionOrNull()
                assertTrue(failure is LinovelibHttpStatusException)
                assertEquals("HTTP $status for ${site.host}/resource", failure?.message)
                assertEquals(attempts, site.requests.size)
                val retries = events.filter { it.startsWith("HTTP_RETRY") }
                assertEquals(attempts - 1, retries.size)
                assertTrue(retries.all { it.contains("delayMs=0") })
                assertFalse(client.isOffLineFlow.value)
            }
        }
    }

    @Test
    fun `only the final failed probe publishes offline and a successful request recovers it`() = runBlocking {
        for (status in listOf(404, 429, 500, 503)) {
            val rootStatus = AtomicInteger(status)
            val observedStates = CopyOnWriteArrayList<Boolean>()
            lateinit var client: LinovelibHttpClient
            LinovelibHttpTestSite { exchange ->
                observedStates += client.isOffLineFlow.value
                if (exchange.requestURI.path == "/") {
                    exchange.responseHeaders.add("Retry-After", "0")
                    exchange.respond(rootStatus.get())
                } else {
                    exchange.respond(200)
                }
            }.use { site ->
                client = site.client()
                assertFalse(client.isOffLineFlow.value)
                assertTrue(client.checkOffline())
                assertTrue(client.isOffLineFlow.value)
                assertEquals(if (status == 404) 1 else 3, site.requests.size)
                assertTrue(observedStates.none { it })
                client.loadHtml("${site.host}/success")
                assertFalse(client.isOffLineFlow.value)
                rootStatus.set(200)
                assertFalse(client.checkOffline())
                assertFalse(client.isOffLineFlow.value)
            }
        }
    }

    @Test
    fun `exhausted transport failures propagate and only an active probe marks offline`() = runBlocking {
        withTimeout(5_000) {
            val events = CopyOnWriteArrayList<String>()
            LinovelibHttpTestSite { it.close() }.use { site ->
                val client = site.client(LinovelibDiagnostics { _, _, message, _ -> events += message })
                assertTrue(runCatching { client.loadHtml("${site.host}/resource") }.exceptionOrNull() is IOException)
                assertEquals(2, events.count { it.startsWith("HTTP_RETRY") })
                assertFalse(client.isOffLineFlow.value)
                events.clear()
                assertTrue(client.checkOffline())
                assertEquals(2, events.count { it.startsWith("HTTP_RETRY") })
                assertTrue(client.isOffLineFlow.value)
            }
        }
    }

    @Test
    fun `programming failures are propagated without retries or offline publication`() = runBlocking {
        val events = mutableListOf<String>()
        val client = LinovelibHttpClient(
            host = "not-a-url", diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message },
            requestCoordinator = LinovelibRequestCoordinator(refillIntervalMillis = 0)
        )
        assertTrue(runCatching { client.checkOffline() }.exceptionOrNull() is IllegalArgumentException)
        assertFalse(client.isOffLineFlow.value)
        assertTrue(events.none { it.startsWith("HTTP_RETRY") })
    }

    @Test
    fun `source instances do not share session cookies`() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path == "/seed") exchange.responseHeaders.add("Set-Cookie", "owner=first; Path=/")
            exchange.respond(200)
        }.use { site ->
            val first = site.client()
            val second = site.client()
            first.loadHtml("${site.host}/seed")
            second.loadHtml("${site.host}/plain")
            first.loadHtml("${site.host}/plain")
            assertTrue(site.requests[1].cookies.isEmpty())
            assertEquals(mapOf("owner" to "first"), site.requests[2].cookies)
        }
    }

    private class RawHttpResponseServer(respond: (Int) -> String) : Closeable {
        private val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        val requests = AtomicInteger()
        val host = "http://127.0.0.1:${server.localPort}"
        private val worker = executor.submit {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (failure: SocketException) {
                    if (server.isClosed) break else throw failure
                }
                socket.use {
                    it.soTimeout = 5_000
                    val reader = it.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) { /* Consume request headers. */ }
                    val output = it.getOutputStream()
                    output.write(respond(requests.incrementAndGet()).toByteArray(Charsets.US_ASCII))
                    output.flush()
                }
            }
        }

        override fun close() {
            server.close()
            executor.shutdown()
            worker.get(5, TimeUnit.SECONDS)
        }
    }
}

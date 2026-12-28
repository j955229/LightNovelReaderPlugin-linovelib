package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.ServerSocket
import java.net.SocketException
import java.net.URI
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.cancellation.CancellationException

// Signature fixtures exercise HTTP transport, size/MIME checks and file caching.
// They are not complete images and do not test decoding, display or EPUB export.
class LinovelibStoredImageTest {
    @Test
    fun downloadsWithTheContentSiteReferer() = runBlocking {
        LinovelibHttpTestSite { exchange -> exchange.respond(200, "GIF89a", "image/gif") }.use { site ->
            val image = LinovelibImageStore.downloadImage("${site.host}/image.gif")

            assertEquals("${LinovelibUrls.HOST}/", site.requests.single().headers["referer"])
            assertArrayEquals("GIF89a".toByteArray(), image.bytes)
            assertEquals("image/gif", image.mimeType)
        }
    }

    @Test
    fun retryAfterHttpDateDelaysTheSecondRequest() = runBlocking {
        for (status in listOf(429, 503)) assertRetryAfterDate(status)
    }

    private suspend fun assertRetryAfterDate(status: Int) {
        val retryAtMillis = AtomicLong()
        val retrySentAtMillis = AtomicLong()
        LinovelibHttpTestSite { exchange ->
            if (retryAtMillis.get() == 0L) {
                val retryAt = Instant.ofEpochSecond(Instant.now().epochSecond + 3)
                retryAtMillis.set(retryAt.toEpochMilli())
                exchange.responseHeaders.set(
                    "Retry-After", DateTimeFormatter.RFC_1123_DATE_TIME.format(retryAt.atZone(ZoneOffset.UTC))
                )
                exchange.respond(status)
            } else {
                retrySentAtMillis.set(System.currentTimeMillis())
                exchange.respond(200, "GIF89a", "image/gif")
            }
        }.use { site ->
            val image = withTimeout(6_000) { LinovelibImageStore.downloadImage("${site.host}/dated.gif") }

            assertEquals(2, site.requests.size)
            assertTrue("HTTP $status retried before the requested date", retrySentAtMillis.get() + 2 >= retryAtMillis.get())
            assertArrayEquals("GIF89a".toByteArray(), image.bytes)
        }
    }

    @Test
    fun finalRetryAfterStillDelaysTheNextImageOnTheSameHost() = runBlocking {
        for (status in listOf(429, 503)) assertFinalCooldown(status)
    }

    private suspend fun assertFinalCooldown(status: Int) {
        val attempts = AtomicInteger()
        val lastRateLimitAt = AtomicLong()
        val nextRequestAt = AtomicLong()
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path == "/limited.gif") {
                val finalAttempt = attempts.incrementAndGet() == 2
                if (finalAttempt) lastRateLimitAt.set(System.nanoTime())
                exchange.responseHeaders.set("Retry-After", if (finalAttempt) "1" else "0")
                exchange.respond(status)
            } else {
                nextRequestAt.set(System.nanoTime())
                exchange.respond(200, "GIF89a", "image/gif")
            }
        }.use { site ->
            val failure = runCatching { LinovelibImageStore.downloadImage("${site.host}/limited.gif") }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(2, attempts.get())

            val image = withTimeout(4_000) { LinovelibImageStore.downloadImage("${site.host}/next.gif") }
            val waitMillis = TimeUnit.NANOSECONDS.toMillis(nextRequestAt.get() - lastRateLimitAt.get())
            assertTrue("Next image waited only $waitMillis ms after HTTP $status", waitMillis >= 990)
            assertArrayEquals("GIF89a".toByteArray(), image.bytes)
        }
    }

    @Test
    fun `retries only temporary http errors and stops after two attempts`() = runBlocking {
        for (status in listOf(400, 401, 403, 404, 410, 422, 408, 425, 429, 500, 503, 599)) {
            ImageServer { response(status, retryAfter = if (status == 429) "0" else null) }.use { server ->
                val failure = runCatching {
                    LinovelibImageStore.downloadImage(server.url)
                }.exceptionOrNull()

                assertTrue("HTTP $status should fail", failure is IOException)
                assertEquals("Image server returned HTTP $status", failure?.message)
                val expectedAttempts = if (status in listOf(408, 425, 429) || status in 500..599) 2 else 1
                assertEquals("HTTP $status attempts", expectedAttempts, server.requests.get())
            }
        }
    }

    @Test
    fun rateLimitedImageWithoutAValidWaitIsNotRetriedOrGivenASharedCooldown() = runBlocking {
        for (header in listOf(null, "-1")) {
            ImageServer { response(429, retryAfter = header) }.use { server ->
                val failure = runCatching { LinovelibImageStore.downloadImage(server.url) }.exceptionOrNull()
                assertTrue(failure is IOException)
                assertEquals(1, server.requests.get())
                assertEquals(0L, LinovelibImageStore.hostCooldowns.remainingMillis(URI(server.url).host))
            }
        }
    }

    @Test
    fun selfRedirectStopsAfterOneRequest() = runBlocking {
        assertRedirectLoop("/a.gif")
    }

    @Test
    fun redirectBackToAnEarlierUrlStopsAfterTwoRequests() = runBlocking {
        assertRedirectLoop("/a.gif", "/b.gif")
    }

    @Test
    fun exceedingTheRedirectLimitDoesNotReplayTheChain() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            val hop = exchange.requestURI.path.removePrefix("/").removeSuffix(".gif").toInt()
            exchange.responseHeaders.set("Location", "/${hop + 1}.gif")
            exchange.sendResponseHeaders(302, -1)
        }.use { site ->
            val failure = runCatching { LinovelibImageStore.downloadImage("${site.host}/0.gif") }.exceptionOrNull()

            assertTrue(failure is ProtocolException)
            assertEquals("Too many image redirects", failure?.message)
            assertEquals((0..20).map { "/$it.gif" }, site.requests.map { it.path })
        }
    }

    private suspend fun assertRedirectLoop(vararg paths: String) {
        LinovelibHttpTestSite { exchange ->
            val index = paths.indexOf(exchange.requestURI.path)
            check(index >= 0)
            exchange.responseHeaders.set("Location", paths[(index + 1) % paths.size])
            exchange.sendResponseHeaders(302, -1)
        }.use { site ->
            val failure = runCatching {
                LinovelibImageStore.downloadImage("${site.host}${paths.first()}")
            }.exceptionOrNull()

            assertTrue(failure is ProtocolException)
            assertEquals(paths.toList(), site.requests.map { it.path })
        }
    }

    @Test
    fun redirectToCoolingHostWaitsAlongWithTheRetry() = runBlocking {
        for (status in listOf(429, 503)) assertRedirectWaitsForCooldown(status)
    }

    private suspend fun assertRedirectWaitsForCooldown(status: Int) {
        withTimeout(5_000) {
            val firstLimitedAt = CompletableDeferred<Long>()
            val targetArrivals = mutableMapOf<String, Long>()
            val targetAttempts = AtomicInteger()
            LinovelibHttpTestSite { exchange ->
                val path = exchange.requestURI.path
                if (path == "/a.gif" && targetAttempts.incrementAndGet() == 1) {
                    exchange.responseHeaders.set("Retry-After", "1")
                    firstLimitedAt.complete(System.nanoTime())
                    exchange.sendResponseHeaders(status, -1)
                } else {
                    synchronized(targetArrivals) { targetArrivals[path] = System.nanoTime() }
                    exchange.respond(200, "GIF89a", "image/gif")
                }
            }.use { target ->
                LinovelibHttpTestSite { exchange ->
                    exchange.responseHeaders.set("Location", "${target.host}/b.gif")
                    exchange.sendResponseHeaders(302, -1)
                }.use { origin ->
                    val a = async {
                        LinovelibImageStore.downloadImage("${target.host}/a.gif")
                    }
                    val limitedAt = firstLimitedAt.await()
                    // 服务器发出响应后，等下载方确实登记了冷却，再让另一个请求重定向到这里。
                    val targetHost = URI(target.host).host
                    while (LinovelibImageStore.hostCooldowns.remainingMillis(targetHost) == 0L) yield()

                    val b = async {
                        val differentHost = origin.host.replace("127.0.0.1", "localhost")
                        LinovelibImageStore.downloadImage("$differentHost/b.gif")
                    }

                    assertArrayEquals("GIF89a".toByteArray(), a.await().bytes)
                    assertArrayEquals("GIF89a".toByteArray(), b.await().bytes)
                    assertEquals(listOf("/b.gif"), origin.requests.map { it.path })
                    assertEquals(2, targetAttempts.get())
                    assertEquals(3, target.requests.size)
                    val originRequest = origin.requests.single()
                    val redirectedRequest = target.requests.single { it.path == "/b.gif" }
                    for (header in listOf("referer", "user-agent", "accept")) {
                        assertEquals(originRequest.headers.getValue(header), redirectedRequest.headers[header])
                    }
                    synchronized(targetArrivals) {
                        for (path in listOf("/a.gif", "/b.gif")) {
                            val elapsed = (targetArrivals.getValue(path) - limitedAt) / 1_000_000
                            assertTrue("$path reached the host after only ${elapsed}ms for HTTP $status", elapsed >= 990)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `recovers from temporary http and io failures while keeping the attempt limit`() = runBlocking {
        val brokenBody = "HTTP/1.1 200 OK\r\nConnection: close\r\nTransfer-Encoding: chunked\r\n\r\ninvalid-chunk\r\n"
        for (initialResponse in listOf(response(503), brokenBody)) {
            ImageServer { attempt ->
                if (attempt == 1) initialResponse else response(200, "GIF89a")
            }.use { server ->
                val image = LinovelibImageStore.downloadImage(server.url)

                assertArrayEquals("GIF89a".toByteArray(), image.bytes)
                assertEquals("image/gif", image.mimeType)
                assertEquals(2, server.requests.get())
            }
        }
        ImageServer { brokenBody }.use { server ->
            val failure = runCatching {
                LinovelibImageStore.downloadImage(server.url)
            }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertEquals(2, server.requests.get())
        }
    }

    @Test
    fun `does not wait to retry non io programming errors`() = runBlocking(Dispatchers.IO) {
        ImageServer { response(200, "GIF89a") }.use { server ->
            val download = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    LinovelibImageStore.downloadImage(server.url.replaceFirst("http:", "file:"))
                }
            }
            try {
                assertTrue("Programming errors should fail without suspending for a retry", download.isCompleted)
                val failure = download.await().exceptionOrNull()
                assertTrue("Expected the original connection type error, got $failure", failure is ClassCastException)
                assertEquals(0, server.requests.get())
            } finally {
                download.cancelAndJoin()
            }
        }
    }

    @Test
    fun `cancelling a download propagates cancellation without retrying`() = runBlocking {
        val firstRequest = CompletableDeferred<Unit>()
        ImageServer {
            firstRequest.complete(Unit)
            response(503)
        }.use { server ->
            val download = async { LinovelibImageStore.downloadImage(server.url) }
            withTimeout(5_000) { firstRequest.await() }
            download.cancel()
            val failure = runCatching { download.await() }.exceptionOrNull()

            assertTrue(failure is CancellationException)
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun cancellationReleasesTheChapterWhileTheImageServerIsStillStalled() = runBlocking {
        for (waitingForBody in listOf(false, true)) {
            val received = CompletableDeferred<Unit>()
            val releaseServer = CountDownLatch(1)
            LinovelibHttpTestSite { exchange ->
                if (waitingForBody) {
                    exchange.responseHeaders.set("Content-Type", "image/gif")
                    exchange.sendResponseHeaders(200, 6)
                    exchange.responseBody.write("GIF".toByteArray())
                    exchange.responseBody.flush()
                }
                received.complete(Unit)
                releaseServer.await(5, TimeUnit.SECONDS)
            }.use { site ->
                val download = async { LinovelibImageStore.downloadImage("${site.host}/slow.gif") }
                try {
                    withTimeout(5_000) { received.await() }
                    withTimeout(1_000) { download.cancelAndJoin() }
                    assertTrue(download.isCancelled)
                    assertEquals(1, site.requests.size)
                } finally {
                    releaseServer.countDown()
                }
            }
        }
    }

    @Test
    fun downloadAcceptsSignaturePayloadAtFifteenMiBLimit() = runBlocking {
        val limit = 15 * 1024 * 1024
        val body = "GIF89a".padEnd(limit, 'x')
        ImageServer { response(200, body) }.use { server ->
            val image = LinovelibImageStore.downloadImage(server.url)

            assertEquals(limit, image.bytes.size)
            assertTrue(LinovelibImageValidation.isValid(image.bytes, image.mimeType))
            assertEquals('x'.code.toByte(), image.bytes.last())
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun oversizedContentLengthRejectsResponseWithoutBodyOrRetry() = runBlocking {
        val oversizedLength = 15 * 1024 * 1024 + 1
        ImageServer {
            "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: image/gif\r\n" +
                "Content-Length: $oversizedLength\r\n\r\n"
        }.use { server ->
            val failure = runCatching { LinovelibImageStore.downloadImage(server.url) }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertEquals("Image response was too large", failure?.message)
            assertEquals(1, server.requests.get())
        }
    }

    @Test
    fun oversizedFixedLengthImageIsRejectedOnceAndLaterRequestRecovers() = runBlocking {
        assertOversizedImageIsRejectedOnceAndLaterRequestRecovers(chunked = false)
    }

    @Test
    fun oversizedChunkedImageIsRejectedOnceAndLaterRequestRecovers() = runBlocking {
        assertOversizedImageIsRejectedOnceAndLaterRequestRecovers(chunked = true)
    }

    private suspend fun assertOversizedImageIsRejectedOnceAndLaterRequestRecovers(chunked: Boolean) {
        val gif = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAICRAEAOw==")
        val oversizedImage = gif.copyOf(15 * 1024 * 1024 + 1)
        val serveOversizedImage = AtomicBoolean(true)
        val directory = Files.createTempDirectory("linovelib-image-limit").toFile()
        val failures = mutableListOf<Throwable>()
        try {
            LinovelibHttpTestSite { exchange ->
                val oversized = serveOversizedImage.get()
                val body = if (oversized) oversizedImage else gif
                exchange.responseHeaders.set("Content-Type", "image/gif")
                exchange.sendResponseHeaders(200, if (oversized && chunked) 0L else body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }.use { site ->
                val store = LinovelibImageStore(
                    directory = directory,
                    downloader = { LinovelibImageStore.downloadImage("${site.host}/image.gif") },
                    diagnostics = LinovelibDiagnostics { _, _, _, failure -> failure?.let(failures::add) }
                )
                val blocks = listOf(ParsedContentBlock.Image("https://img.readpai.com/size-limit.gif"))

                assertTrue(store.localize(blocks).isEmpty())
                assertEquals(1, site.requests.size)
                assertTrue(directory.listFiles().orEmpty().isEmpty())
                assertTrue(failures.single() is IOException)
                assertEquals("Image response was too large", failures.single().message)

                serveOversizedImage.set(false)
                val recovered = store.localize(blocks).single() as ParsedContentBlock.Image
                assertArrayEquals(gif, File(URI(recovered.url)).readBytes())
                assertEquals(2, site.requests.size)
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `stores signature bytes reuses file uri and replaces invalid cache`() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-images").toFile()
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0x00)
        var downloads = 0
        val store = LinovelibImageStore(
            directory = directory,
            downloader = {
                downloads++
                DownloadedLinovelibImage(jpeg, " \tIMAGE/JPEG; charset=binary \t")
            },
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
        )
        val remote = "https://img.readpai.com/cover.jpg"
        val blocks = listOf(ParsedContentBlock.Image(remote), ParsedContentBlock.Image(remote))

        val first = store.localize(blocks)
        val second = store.localize(blocks)

        val firstUri = (first.first() as ParsedContentBlock.Image).url
        assertTrue(firstUri.startsWith("file:"))
        assertEquals(firstUri, (first.last() as ParsedContentBlock.Image).url)
        assertEquals(firstUri, (second.first() as ParsedContentBlock.Image).url)
        val cachedFile = File(URI(firstUri))
        assertArrayEquals(jpeg, cachedFile.readBytes())
        assertEquals(1, downloads)

        cachedFile.writeBytes(byteArrayOf(0))
        val recovered = store.localize(blocks)
        assertEquals(first, recovered)
        assertArrayEquals(jpeg, cachedFile.readBytes())
        assertEquals(2, downloads)
        directory.deleteRecursively()
        Unit
    }

    @Test
    fun `omits protected image when downloader fails`() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-images").toFile()
        val store = LinovelibImageStore(
            directory = directory,
            downloader = { error("blocked") },
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
        )
        val remote = "https://img.readpai.com/illustration.webp"

        val text = ParsedContentBlock.Text("正文")
        val publicImage = ParsedContentBlock.Image("https://example.com/illustration.webp")
        val result = store.localize(listOf(text, ParsedContentBlock.Image(remote), publicImage, ParsedContentBlock.Image(remote)))

        assertEquals(listOf(text, publicImage), result)
        directory.deleteRecursively()
        Unit
    }

    @Test
    fun `unavailable directory omits only protected images without downloading`() = runBlocking {
        val directory = Files.createTempFile("linovelib-image-directory", ".file").toFile()
        try {
            val events = mutableListOf<String>()
            val store = LinovelibImageStore(
                directory = directory,
                downloader = { error("Directory failure must stop before downloading") },
                diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
            )
            val text = ParsedContentBlock.Text("正文")
            val publicImage = ParsedContentBlock.Image("https://example.com/illustration.webp")
            val protectedImage = ParsedContentBlock.Image("https://img.readpai.com/illustration.webp")

            assertEquals(listOf(text, publicImage), store.localize(listOf(text, protectedImage, publicImage)))
            assertTrue(events.single().startsWith("IMAGE_DIRECTORY_ERROR"))
        } finally {
            directory.delete()
        }
    }

    @Test
    fun rejectsHtmlPayloadFromDownloaderWithoutCreatingCache() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-images").toFile()
        val store = LinovelibImageStore(
            directory = directory,
            downloader = {
                DownloadedLinovelibImage("<html>blocked</html>".toByteArray(), "text/html")
            },
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
        )

        val result = store.localize(
            listOf(ParsedContentBlock.Image("https://img.readpai.com/intercept.jpg"))
        )

        assertTrue(result.isEmpty())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        directory.deleteRecursively()
        Unit
    }

    @Test
    fun aFreeSlotStartsTheNextImageWhileTheFirstOneIsStillPending() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-queue").toFile()
        try {
            withTimeout(5_000) {
                val firstBatchStarted = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val fifthStarted = CompletableDeferred<Unit>()
                val active = AtomicInteger()
                val peak = AtomicInteger()
                val downloads = AtomicInteger()
                val images = (1..6).map { ParsedContentBlock.Image("https://img.readpai.com/$it") }
                val store = LinovelibImageStore(
                    directory = directory,
                    downloader = { url ->
                        downloads.incrementAndGet()
                        val concurrent = active.incrementAndGet()
                        peak.accumulateAndGet(concurrent, ::maxOf)
                        // 等第一批下载全部启动，再让快图腾出位置，避免依赖线程调度顺序。
                        if (concurrent == LinovelibImageStore.MAX_CONCURRENT_DOWNLOADS) {
                            firstBatchStarted.complete(Unit)
                        }
                        try {
                            val id = url.substringAfterLast('/')
                            when (id) {
                                "1" -> releaseFirst.await()
                                "2", "3", "4" -> firstBatchStarted.await()
                                "5" -> fifthStarted.complete(Unit)
                            }
                            DownloadedLinovelibImage("GIF89a$id".toByteArray(), "image/gif")
                        } finally {
                            active.decrementAndGet()
                        }
                    },
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                )
                val result = async { store.localize(images + images.first()) }
                fifthStarted.await()
                assertFalse(result.isCompleted)
                releaseFirst.complete(Unit)
                val ids = result.await().map { File(URI((it as ParsedContentBlock.Image).url)).readText().last() }
                assertEquals(listOf('1', '2', '3', '4', '5', '6', '1'), ids)
                assertEquals(6, downloads.get())
                assertEquals(LinovelibImageStore.MAX_CONCURRENT_DOWNLOADS, peak.get())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun overlappingLoadsShareOneDownloadAndLeaveADiskCacheHit() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-overlap").toFile()
        try {
            withTimeout(5_000) {
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val downloads = AtomicInteger()
                val gif = "GIF89a".toByteArray()
                val blocks = listOf(ParsedContentBlock.Image("https://img.readpai.com/overlap.gif"))
                val store = LinovelibImageStore(
                    directory = directory,
                    downloader = {
                        downloads.incrementAndGet()
                        started.complete(Unit)
                        release.await()
                        DownloadedLinovelibImage(gif, "image/gif")
                    },
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                )
                val owner = async { store.localize(blocks) }
                started.await()
                val waiter = startOverlappingLoad(store, blocks)
                assertFalse(waiter.isCompleted)
                assertEquals(1, downloads.get())

                release.complete(Unit)
                val result = owner.await()
                assertEquals(result, waiter.await())
                val localFile = File(URI((result.single() as ParsedContentBlock.Image).url))
                assertArrayEquals(gif, localFile.readBytes())
                assertEquals(listOf(localFile), directory.listFiles().orEmpty().toList())
                assertEquals(result, store.localize(blocks))
                assertEquals(1, downloads.get())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun overlappingFailureIsSharedAndTheNextLoadCanRetry() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-overlap-failure").toFile()
        try {
            withTimeout(5_000) {
                val started = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val downloads = AtomicInteger()
                val blocks = listOf(ParsedContentBlock.Image("https://img.readpai.com/retry.gif"))
                val store = LinovelibImageStore(
                    directory = directory,
                    downloader = {
                        if (downloads.incrementAndGet() == 1) {
                            started.complete(Unit)
                            release.await()
                            throw IOException("Download failed")
                        }
                        DownloadedLinovelibImage("GIF89a".toByteArray(), "image/gif")
                    },
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                )
                val owner = async { store.localize(blocks) }
                started.await()
                val waiter = startOverlappingLoad(store, blocks)
                assertEquals(1, downloads.get())

                release.complete(Unit)
                assertTrue(owner.await().isEmpty())
                assertTrue(waiter.await().isEmpty())
                assertTrue(directory.listFiles().orEmpty().isEmpty())
                val recovered = store.localize(blocks).single() as ParsedContentBlock.Image
                assertArrayEquals("GIF89a".toByteArray(), File(URI(recovered.url)).readBytes())
                assertEquals(2, downloads.get())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun waiterCancellationLeavesDownloadRunningAndOwnerCancellationAllowsTakeover() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-overlap-cancel").toFile()
        try {
            withTimeout(5_000) {
                val started = CompletableDeferred<Unit>()
                val downloads = AtomicInteger()
                val blocks = listOf(ParsedContentBlock.Image("https://img.readpai.com/cancel.gif"))
                val store = LinovelibImageStore(
                    directory = directory,
                    downloader = {
                        if (downloads.incrementAndGet() == 1) {
                            started.complete(Unit)
                            awaitCancellation()
                        }
                        DownloadedLinovelibImage("GIF89a".toByteArray(), "image/gif")
                    },
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                )
                val owner = async { store.localize(blocks) }
                started.await()
                val cancelledWaiter = startOverlappingLoad(store, blocks)
                cancelledWaiter.cancelAndJoin()
                assertTrue(owner.isActive)
                assertEquals(1, downloads.get())

                val activeWaiter = startOverlappingLoad(store, blocks)
                owner.cancelAndJoin()
                val recovered = activeWaiter.await().single() as ParsedContentBlock.Image
                assertArrayEquals("GIF89a".toByteArray(), File(URI(recovered.url)).readBytes())
                assertEquals(2, downloads.get())
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun imageDownloadAndLocalizeLogTimingRetriesAndCacheHits() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-logs").toFile()
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> synchronized(events) { events += message } }
        val attempts = AtomicInteger()
        try {
            LinovelibHttpTestSite { exchange ->
                if (attempts.incrementAndGet() == 1) {
                    exchange.responseHeaders.set("Retry-After", "0")
                    exchange.respond(503)
                } else {
                    exchange.respond(200, "GIF89a", "image/gif")
                }
            }.use { site ->
                val store = LinovelibImageStore(
                    directory = directory,
                    downloader = { LinovelibImageStore.downloadImage("${site.host}/cover.gif", diagnostics) },
                    diagnostics = diagnostics
                )
                val blocks = listOf(ParsedContentBlock.Image("https://img3.readpai.com/cover.gif"))

                assertEquals(1, store.localize(blocks).size)
                assertEquals(1, store.localize(blocks).size)
            }
            val retry = events.single { it.startsWith("IMAGE_DOWNLOAD_RETRY ") }
            assertTrue(retry.contains("status=503"))
            assertTrue(retry.contains("attempt=1"))
            assertTrue(retry.contains("delayMs=0"))
            val ok = events.single { it.startsWith("IMAGE_DOWNLOAD_OK ") }
            assertTrue(ok.contains("status=200"))
            assertTrue(ok.contains("bytes=6"))
            assertTrue(ok.contains("attempts=2"))
            assertTrue(ok.contains("headersMs="))
            assertTrue(ok.contains("readMs="))
            assertTrue(ok.contains("cooldownMs="))
            val summaries = events.filter { it.startsWith("IMAGE_LOCALIZE_DONE ") }
            assertEquals(2, summaries.size)
            assertTrue(summaries[0].contains("total=1 cached=0 downloaded=1 failed=0"))
            assertTrue(summaries[1].contains("total=1 cached=1 downloaded=0 failed=0"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun slowTricklingFirstAttemptTimesOutAndRecoversOnRetry() = runBlocking {
        val attempts = AtomicInteger()
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> synchronized(events) { events += message } }
        val stopTrickle = AtomicBoolean(false)
        val executor = Executors.newCachedThreadPool()
        ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { server ->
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
                            val out = it.getOutputStream()
                            if (attempts.incrementAndGet() == 1) {
                                out.write(
                                    "HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: image/gif\r\nContent-Length: 1024\r\n\r\n"
                                        .toByteArray(Charsets.US_ASCII)
                                )
                                out.flush()
                                try {
                                    // 持续慢速吐字节，模拟单次 read 不会空闲超时但整体拖死的连接。
                                    repeat(100) {
                                        if (stopTrickle.get()) return@submit
                                        out.write('x'.code)
                                        out.flush()
                                        Thread.sleep(40)
                                    }
                                } catch (_: IOException) {
                                    // 客户端熔断关闭连接后正常退出。
                                }
                            } else {
                                out.write(response(200, "GIF89a").toByteArray(Charsets.US_ASCII))
                                out.flush()
                            }
                        }
                    }
                }
            }
            try {
                val image = withTimeout(5_000) {
                    LinovelibImageStore.downloadImage(
                        url = "http://127.0.0.1:${server.localPort}/trickle.gif",
                        diagnostics = diagnostics,
                        firstAttemptTimeoutMillis = 250L,
                        finalAttemptTimeoutMillis = 2_000L
                    )
                }
                assertArrayEquals("GIF89a".toByteArray(), image.bytes)
                assertEquals(2, attempts.get())
                val retry = events.single { it.startsWith("IMAGE_DOWNLOAD_RETRY ") }
                assertTrue(retry.contains("reason=SocketTimeoutException"))
                val ok = events.single { it.startsWith("IMAGE_DOWNLOAD_OK ") }
                assertTrue(ok.contains("attempts=2"))
            } finally {
                stopTrickle.set(true)
                server.close()
                executor.shutdownNow()
                runCatching { acceptLoop.get(2, TimeUnit.SECONDS) }
            }
        }
    }

    @Test
    fun hostCooldownDoesNotConsumeTheAttemptNetworkTimeoutBudget() = runBlocking {
        val attempts = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            if (attempts.incrementAndGet() == 1) {
                exchange.responseHeaders.set("Retry-After", "1")
                exchange.respond(429)
            } else {
                exchange.respond(200, "GIF89a", "image/gif")
            }
        }.use { site ->
            val image = withTimeout(5_000) {
                LinovelibImageStore.downloadImage(
                    url = "${site.host}/cooled.gif",
                    firstAttemptTimeoutMillis = 500L,
                    finalAttemptTimeoutMillis = 500L
                )
            }
            assertArrayEquals("GIF89a".toByteArray(), image.bytes)
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun batchPrefetchOverlapsDownloadsAndCancelsCleanlyOnFailure() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-batch").toFile()
        try {
            withTimeout(5_000) {
                val firstStarted = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val downloads = AtomicInteger()
                val events = mutableListOf<String>()
                val store = LinovelibImageStore(
                    directory = directory,
                    downloader = { url ->
                        downloads.incrementAndGet()
                        val name = url.substringAfterLast('/')
                        if (name == "1.gif") {
                            firstStarted.complete(Unit)
                            releaseFirst.await()
                        }
                        DownloadedLinovelibImage("GIF89a$name".toByteArray(), "image/gif")
                    },
                    diagnostics = LinovelibDiagnostics { _, _, message, _ -> synchronized(events) { events += message } }
                )
                val page1 = listOf(ParsedContentBlock.Image("https://img3.readpai.com/1.gif"))
                val page2 = listOf(ParsedContentBlock.Image("https://img3.readpai.com/2.gif"))

                val localized = store.withBatch { batch ->
                    batch.prefetch(page1)
                    firstStarted.await()
                    releaseFirst.complete(Unit)
                    batch.localize(page1 + page2)
                }
                assertEquals(2, localized.size)
                assertEquals(2, downloads.get())
                val done = events.single { it.startsWith("IMAGE_LOCALIZE_DONE ") }
                assertTrue(done.contains("prefetched=1"))

                val stuckStarted = CompletableDeferred<Unit>()
                val stuckCancelled = CompletableDeferred<Unit>()
                val cancelStore = LinovelibImageStore(
                    directory = directory,
                    downloader = {
                        stuckStarted.complete(Unit)
                        try {
                            awaitCancellation()
                        } finally {
                            stuckCancelled.complete(Unit)
                        }
                    },
                    diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                )
                val failure = runCatching {
                    cancelStore.withBatch { batch ->
                        batch.prefetch(listOf(ParsedContentBlock.Image("https://img3.readpai.com/3.gif")))
                        stuckStarted.await()
                        throw IOException("page 2 failed")
                    }
                }.exceptionOrNull()
                assertTrue(failure is IOException)
                stuckCancelled.await()
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun cleansUpOnlyStaleDownloadTempFilesWithoutTouchingActiveTempsOrStoredImages() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-temp-cleanup").toFile()
        try {
            val now = 100_000_000L
            val staleTemp = File(directory, "download-stale.tmp").apply {
                writeBytes(byteArrayOf(1, 2, 3))
                setLastModified(now - 601_000L)
            }
            val freshTemp = File(directory, "download-active.tmp").apply {
                writeBytes(byteArrayOf(4, 5, 6))
                setLastModified(now - 60_000L)
            }
            val storedImage = File(directory, "0123456789abcdef").apply {
                writeBytes("GIF89a".toByteArray())
                setLastModified(now - 86_400_000L)
            }

            val store = LinovelibImageStore(
                directory = directory,
                downloader = { DownloadedLinovelibImage("GIF89a".toByteArray(), "image/gif") },
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                currentTimeMillis = { now }
            )
            val result = store.localize(listOf(ParsedContentBlock.Image("https://img.readpai.com/new.gif")))

            assertEquals(1, result.size)
            assertFalse(staleTemp.exists())
            assertTrue(freshTemp.exists())
            assertTrue(storedImage.exists())
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun temporaryImageFailureThrowsAfterSavingHealthyImagesWhilePermanentFailureStillOmits() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-classify").toFile()
        try {
            val goodUrl = "https://img.readpai.com/good.gif"
            val flakyUrl = "https://img.readpai.com/flaky.gif"
            val missingUrl = "https://img.readpai.com/missing.gif"
            val htmlUrl = "https://img.readpai.com/html.gif"
            val goodAttempts = AtomicInteger()
            val flakyAttempts = AtomicInteger()
            val text = ParsedContentBlock.Text("正文")

            // 用真实本地 HTTP 服务覆盖 404（永久）与 503（临时），并混入健康图和超时图。
            ImageServer { response(404) }.use { notFoundServer ->
                ImageServer { response(503) }.use { unavailableServer ->
                    val store = LinovelibImageStore(
                        directory = directory,
                        downloader = { url ->
                            when (url) {
                                goodUrl -> {
                                    goodAttempts.incrementAndGet()
                                    DownloadedLinovelibImage("GIF89a1".toByteArray(), "image/gif")
                                }
                                flakyUrl -> {
                                    if (flakyAttempts.incrementAndGet() == 1) {
                                        throw java.net.SocketTimeoutException("read timed out")
                                    }
                                    DownloadedLinovelibImage("GIF89a2".toByteArray(), "image/gif")
                                }
                                missingUrl -> LinovelibImageStore.downloadImage(notFoundServer.url)
                                htmlUrl -> DownloadedLinovelibImage("<html>blocked</html>".toByteArray(), "text/html")
                                else -> LinovelibImageStore.downloadImage(unavailableServer.url)
                            }
                        },
                        diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                    )

                    // 临时超时：先等健康图落盘，再抛 TemporaryImageDownloadException，避免缺图固化进缓存。
                    val timeoutFailure = runCatching {
                        store.localize(
                            listOf(text, ParsedContentBlock.Image(goodUrl), ParsedContentBlock.Image(flakyUrl)),
                            failOnTemporaryFailure = true
                        )
                    }.exceptionOrNull()
                    assertTrue(timeoutFailure is TemporaryImageDownloadException)
                    assertEquals(1, (timeoutFailure as TemporaryImageDownloadException).failedCount)
                    assertEquals(1, goodAttempts.get())

                    // 重试时健康图命中磁盘缓存不再重下，临时失败图恢复后整批完整返回。
                    val recovered = store.localize(
                        listOf(text, ParsedContentBlock.Image(goodUrl), ParsedContentBlock.Image(flakyUrl)),
                        failOnTemporaryFailure = true
                    )
                    assertEquals(3, recovered.size)
                    assertEquals(1, goodAttempts.get())
                    assertEquals(2, flakyAttempts.get())

                    // HTTP 503 同样归类为临时失败并抛异常；宽松模式（failOnTemporaryFailure=false）则省略不抛。
                    val http503Url = "https://img.readpai.com/503.gif"
                    assertTrue(
                        runCatching {
                            store.localize(listOf(text, ParsedContentBlock.Image(http503Url)), failOnTemporaryFailure = true)
                        }.exceptionOrNull() is TemporaryImageDownloadException
                    )
                    assertEquals(
                        listOf(text),
                        store.localize(listOf(text, ParsedContentBlock.Image(http503Url)), failOnTemporaryFailure = false)
                    )

                    // 404 死链和非法 HTML 属于永久失败：即使严格模式也省略坏图、放行正文与健康图。
                    val withPermanentFailures = store.localize(
                        listOf(
                            text,
                            ParsedContentBlock.Image(goodUrl),
                            ParsedContentBlock.Image(missingUrl),
                            ParsedContentBlock.Image(htmlUrl)
                        ),
                        failOnTemporaryFailure = true
                    )
                    assertEquals(2, withPermanentFailures.size)
                    assertEquals(text, withPermanentFailures[0])
                    assertTrue((withPermanentFailures[1] as ParsedContentBlock.Image).url.startsWith("file:"))
                }
            }
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun longImageRetryAfterCalibratedByServerDateFailsFastAsTemporaryIsolatedByHostAndRecovers() = runBlocking {
        val directory = Files.createTempDirectory("linovelib-image-long-cooldown").toFile()
        try {
            val now = AtomicLong(1_000_000L)
            val waits = CopyOnWriteArrayList<Long>()
            val cooldowns = LinovelibImageCooldown(
                waitForCooldown = {
                    waits += it
                    now.addAndGet(it)
                },
                nowMillis = now::get
            )
            // Raw ImageServer avoids JDK HttpServer overwriting the Date header with local clock.
            ImageServer { attempt ->
                if (attempt == 1) {
                    val skewedServerNow = Instant.ofEpochSecond(Instant.now().epochSecond + 10L * 3_600L)
                    response(
                        status = 429,
                        date = DateTimeFormatter.RFC_1123_DATE_TIME.format(skewedServerNow.atZone(ZoneOffset.UTC)),
                        retryAfter = DateTimeFormatter.RFC_1123_DATE_TIME.format(
                            skewedServerNow.plusSeconds(120).atZone(ZoneOffset.UTC)
                        )
                    )
                } else {
                    response(200, "GIF89aA")
                }
            }.use { limitedServer ->
                LinovelibHttpTestSite { exchange ->
                    exchange.respond(200, "GIF89aB", "image/gif")
                }.use { healthySite ->
                    val imgA = "https://img1.readpai.com/limited.gif"
                    val imgB = "https://img2.readpai.com/other.gif"
                    val otherHostBase = healthySite.host.replace("127.0.0.1", "localhost")
                    val text = ParsedContentBlock.Text("正文")
                    val store = LinovelibImageStore(
                        directory = directory,
                        downloader = { url ->
                            val target = when (url) {
                                imgA -> limitedServer.url
                                imgB -> "$otherHostBase/other.gif"
                                else -> error("Unexpected image URL: $url")
                            }
                            LinovelibImageStore.downloadImage(target, cooldowns = cooldowns)
                        },
                        diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
                    )

                    withTimeout(5_000) {
                        val firstFailure = runCatching {
                            store.localize(listOf(text, ParsedContentBlock.Image(imgA)), failOnTemporaryFailure = true)
                        }.exceptionOrNull()
                        assertTrue(firstFailure is TemporaryImageDownloadException)
                        assertEquals(1, (firstFailure as TemporaryImageDownloadException).failedCount)
                        assertEquals(1, limitedServer.requests.get())
                        assertEquals(120_000L, cooldowns.remainingMillis("127.0.0.1"))
                        assertTrue(waits.isEmpty())

                        now.addAndGet(20_000L)
                        val cooldownFailure = runCatching {
                            store.localize(listOf(text, ParsedContentBlock.Image(imgA)), failOnTemporaryFailure = true)
                        }.exceptionOrNull()
                        assertTrue(cooldownFailure is TemporaryImageDownloadException)
                        val cause = (cooldownFailure as TemporaryImageDownloadException).cause
                        assertTrue(cause is LinovelibCooldownActiveException)
                        assertEquals(100_000L, (cause as LinovelibCooldownActiveException).remainingMillis)
                        assertEquals(1, limitedServer.requests.get())
                        assertTrue(waits.isEmpty())

                        // A different CDN host is unaffected by the active cooldown on 127.0.0.1.
                        val otherHostBlocks = store.localize(
                            listOf(text, ParsedContentBlock.Image(imgB)),
                            failOnTemporaryFailure = true
                        )
                        assertEquals(2, otherHostBlocks.size)
                        assertEquals(1, healthySite.requests.size)
                        assertArrayEquals(
                            "GIF89aB".toByteArray(),
                            File(URI((otherHostBlocks[1] as ParsedContentBlock.Image).url)).readBytes()
                        )
                        assertTrue(waits.isEmpty())

                        // At t=100s (20s left <= 30s), the image waits the remaining cooldown and succeeds at t=120s.
                        now.addAndGet(80_000L)
                        val recovered = store.localize(
                            listOf(text, ParsedContentBlock.Image(imgA)),
                            failOnTemporaryFailure = true
                        )
                        assertEquals(2, recovered.size)
                        assertEquals(2, limitedServer.requests.get())
                        assertEquals(listOf(20_000L), waits.toList())
                        assertEquals(1_120_000L, now.get())
                        assertArrayEquals(
                            "GIF89aA".toByteArray(),
                            File(URI((recovered[1] as ParsedContentBlock.Image).url)).readBytes()
                        )
                    }
                }
            }

            // Protection cap clamps absurd delays to 1 hour and preserves deadline on fast-fail.
            val capCooldowns = LinovelibImageCooldown(nowMillis = { 5_000L })
            capCooldowns.postpone("cdn.readpai.com", Long.MAX_VALUE)
            assertEquals(
                LinovelibRequestPolicy.maxCooldownProtectionMillis,
                capCooldowns.remainingMillis("cdn.readpai.com")
            )
            val capFailure = runCatching { capCooldowns.await("cdn.readpai.com") }.exceptionOrNull()
            assertTrue(capFailure is LinovelibCooldownActiveException)
            assertEquals(
                LinovelibRequestPolicy.maxCooldownProtectionMillis,
                (capFailure as LinovelibCooldownActiveException).remainingMillis
            )
            assertEquals(
                LinovelibRequestPolicy.maxCooldownProtectionMillis,
                capCooldowns.remainingMillis("cdn.readpai.com")
            )
        } finally {
            directory.deleteRecursively()
        }
    }

    private suspend fun CoroutineScope.startOverlappingLoad(
        store: LinovelibImageStore,
        blocks: List<ParsedContentBlock>
    ): Deferred<List<ParsedContentBlock>> {
        val ioStepFinished = CompletableDeferred<Unit>()
        val load = async(ObserveIoStep(ioStepFinished)) { store.localize(blocks) }
        ioStepFinished.await()
        return load
    }

    // The marker is inherited by localize's IO child and reports when that child first yields.
    private class ObserveIoStep(
        private val finished: CompletableDeferred<Unit>
    ) : ThreadContextElement<Unit>, AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ObserveIoStep>

        override fun updateThreadContext(context: CoroutineContext) = Unit

        override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) {
            if (context[ContinuationInterceptor] == Dispatchers.IO) finished.complete(Unit)
        }
    }

    private fun response(
        status: Int,
        body: String = "",
        retryAfter: String? = null,
        date: String? = null
    ): String {
        val dateHeader = date?.let { "Date: $it\r\n" }.orEmpty()
        val retryAfterHeader = retryAfter?.let { "Retry-After: $it\r\n" }.orEmpty()
        return "HTTP/1.1 $status Test\r\nConnection: close\r\nContent-Type: image/gif\r\n" +
            "Content-Length: ${body.length}\r\n$dateHeader$retryAfterHeader\r\n$body"
    }

    private class ImageServer(respond: (Int) -> String) : Closeable {
        private val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        val requests = AtomicInteger()
        val url = "http://127.0.0.1:${server.localPort}/image.gif"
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
                    it.getOutputStream().write(respond(requests.incrementAndGet()).toByteArray(Charsets.US_ASCII))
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

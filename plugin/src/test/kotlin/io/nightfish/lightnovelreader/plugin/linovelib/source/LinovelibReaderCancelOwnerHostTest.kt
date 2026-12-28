package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.content.ContextWrapper
import android.graphics.Bitmap
import io.nightfish.lightnovelreader.api.book.ChapterContent
import io.nightfish.lightnovelreader.api.web.WebBookDataSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Verifies real LightNovelReader 1.2.4 MutableWebDataSourceProvider Job.parent identity
 * and owner-scoped background reader-verification cancel suppression on the installed host.
 */
class LinovelibReaderCancelOwnerHostTest {

    // --- Group 1: Real 1.2.4 Job.parent identity proof ---

    @Test
    fun defaultLoopHasIdenticalRequestOwnerAcrossEightAttempts() = runBlocking {
        withTimeout(10_000) {
            val owners = CopyOnWriteArrayList<Job?>()
            val provider = HostWebDataSourceProvider(recordingDataSource { _, _, owner -> owners += owner })

            launch {
                repeat(8) {
                    val content = provider.default.getChapterContent("linovelib-v3:101", "100")
                    assertTrue(content.isEmpty())
                }
            }.join()

            assertEquals(8, owners.size)
            val firstDefaultOwner = owners[0]
            assertNotNull(firstDefaultOwner)
            owners.forEach { assertSame(firstDefaultOwner, it) }

            val ioOwners = CopyOnWriteArrayList<Job?>()
            val ioProvider = HostWebDataSourceProvider(recordingDataSource { _, _, owner -> ioOwners += owner })

            withContext(Dispatchers.IO) {
                repeat(8) {
                    val content = ioProvider.default.getChapterContent("linovelib-v3:101", "100")
                    assertTrue(content.isEmpty())
                }
            }

            assertEquals(8, ioOwners.size)
            val firstIoOwner = ioOwners[0]
            assertNotNull(firstIoOwner)
            ioOwners.forEach { assertSame(firstIoOwner, it) }
            assertNotSame(firstDefaultOwner, firstIoOwner)
        }
    }

    @Test
    fun lowPriorityIoLoopHasIdenticalRequestOwnerAcrossEightAttempts() = runBlocking {
        withTimeout(10_000) {
            val owners = CopyOnWriteArrayList<Job?>()
            val provider = HostWebDataSourceProvider(recordingDataSource { _, _, owner -> owners += owner })

            // Simulates ExportBookToEPUBWork running inside withContext(Dispatchers.IO).
            withContext(Dispatchers.IO) {
                repeat(8) {
                    val content = provider.lowPriority.getChapterContent("linovelib-v3:101", "100")
                    assertTrue(content.isEmpty())
                }
            }

            assertEquals(8, owners.size)
            val firstOwner = owners[0]
            assertNotNull(firstOwner)
            owners.forEach { assertSame(firstOwner, it) }
        }
    }

    @Test
    fun scrollModeSeparateDefaultLaunchesHaveDistinctRequestOwners() = runBlocking {
        withTimeout(10_000) {
            val owners = CopyOnWriteArrayList<Job?>()
            val provider = HostWebDataSourceProvider(recordingDataSource { _, _, owner -> owners += owner })

            launch(Dispatchers.IO) {
                assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
            }.join()
            launch(Dispatchers.IO) {
                assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
            }.join()

            assertEquals(2, owners.size)
            assertNotNull(owners[0])
            assertNotNull(owners[1])
            assertNotSame(owners[0], owners[1])
        }
    }

    @Test
    fun flipModeSeparateHighPriorityLaunchesHaveDistinctRequestOwners() = runBlocking {
        withTimeout(10_000) {
            val owners = CopyOnWriteArrayList<Job?>()
            val provider = HostWebDataSourceProvider(recordingDataSource { _, _, owner -> owners += owner })

            launch {
                assertTrue(provider.highPriority.getChapterContent("linovelib-v3:101", "100").isEmpty())
            }.join()
            launch {
                assertTrue(provider.highPriority.getChapterContent("linovelib-v3:101", "100").isEmpty())
            }.join()

            assertEquals(2, owners.size)
            assertNotNull(owners[0])
            assertNotNull(owners[1])
            assertNotSame(owners[0], owners[1])
        }
    }

    // --- Group 2: Real plugin + real 1.2.4 wrapper + local HTTP verification server ---

    @Test
    fun backgroundDefaultLoopPromptsOnlyOnceAndSkipsHttpOnRetries() = runBlocking {
        withTimeout(20_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            try {
                LocalHostHttpServer { request ->
                    when (request.path) {
                        "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        "/novel/100/101.html" -> LocalHttpResponse(
                            status = 200,
                            body = readerChallengeHtml().toByteArray(),
                            headers = listOf(
                                "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                            )
                        )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val events = CopyOnWriteArrayList<String>()
                    val prompts = AtomicInteger()
                    val source = pluginSource(
                        directory = directory,
                        host = server.host,
                        diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
                    ) { _, _ ->
                        prompts.incrementAndGet()
                        SearchAnswer.Cancel
                    }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    var requestsAfterAttempt1 = -1
                    launch {
                        repeat(8) { attempt ->
                            val content = provider.default.getChapterContent("linovelib-v3:101", "100")
                            assertTrue(content.isEmpty())
                            if (attempt == 0) {
                                requestsAfterAttempt1 = server.requests.size
                            }
                        }
                    }.join()

                    assertEquals(1, prompts.get())
                    assertEquals(2, requestsAfterAttempt1)
                    assertEquals(requestsAfterAttempt1, server.requests.size)
                    assertEquals(1, events.count { it.startsWith("CHAPTER_ERROR ") })
                    assertEquals(7, events.count { it == "READER_VERIFICATION outcome=suppressed" })
                    assertEquals(0, source.cancelledReaderOwnerCount())
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun foregroundCanImmediatelyVerifySameChapterAfterBackgroundCancel() = runBlocking {
        withTimeout(20_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            val verifiedTokens = ConcurrentHashMap.newKeySet<String>()
            try {
                LocalHostHttpServer { request ->
                    val cookies = request.cookies
                    when {
                        request.path == "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        request.method == "POST" && request.path == "/novel/100/101.html" -> {
                            val fields = request.postFields()
                            if (fields["search_code"] == "Ab12") {
                                verifiedTokens += "verified-fg"
                                LocalHttpResponse(
                                    status = 200,
                                    body = chapterHtml("Chapter 101", "Foreground verified body", "100.html", "102.html").toByteArray(),
                                    headers = listOf(
                                        "Set-Cookie" to "$READER_VERIFICATION_COOKIE=verified-fg; Max-Age=1800; Path=/"
                                    )
                                )
                            } else {
                                LocalHttpResponse(200, body = readerChallengeHtml().toByteArray())
                            }
                        }
                        request.path == "/novel/100/101.html" &&
                            cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::contains) == true ->
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Chapter 101", "Foreground verified body", "100.html", "102.html").toByteArray()
                            )
                        request.path == "/novel/100/101.html" -> LocalHttpResponse(
                            status = 200,
                            body = readerChallengeHtml().toByteArray(),
                            headers = listOf(
                                "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                            )
                        )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val prompts = AtomicInteger()
                    val source = pluginSource(directory, server.host) { _, _ ->
                        if (prompts.incrementAndGet() == 1) SearchAnswer.Cancel else SearchAnswer.Submit("Ab12")
                    }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    val backgroundCancelled = CompletableDeferred<Unit>()
                    val finishBackground = CompletableDeferred<Unit>()
                    val backgroundJob = launch {
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        backgroundCancelled.complete(Unit)
                        finishBackground.await()
                    }
                    backgroundCancelled.await()
                    assertEquals(1, prompts.get())

                    // Foreground opens the exact same chapter immediately in a new launch while background is still alive.
                    var foregroundContent: ChapterContent? = null
                    launch(Dispatchers.IO) {
                        foregroundContent = provider.default.getChapterContent("linovelib-v3:101", "100")
                    }.join()

                    val loaded = requireNotNull(foregroundContent)
                    assertFalse(loaded.isEmpty())
                    assertEquals("Chapter 101", loaded.title)
                    assertTrue(loaded.content.toString().contains("Foreground verified body"))
                    assertEquals(2, prompts.get())

                    finishBackground.complete(Unit)
                    backgroundJob.join()
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun sameBackgroundTaskCanStillPromptForDifferentChapterOrDifferentBook() = runBlocking {
        withTimeout(25_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            try {
                LocalHostHttpServer { request ->
                    when {
                        request.path == "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        request.method == "POST" && request.path == "/novel/200/101.html" -> {
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Book 200 Ch 101", "Other book verified", "100.html", "102.html").toByteArray(),
                                headers = listOf(
                                    "Set-Cookie" to "$READER_VERIFICATION_COOKIE=verified-200; Max-Age=1800; Path=/"
                                )
                            )
                        }
                        request.path == "/novel/100/101.html" ||
                            request.path == "/novel/100/102.html" ||
                            request.path == "/novel/200/101.html" -> LocalHttpResponse(
                            status = 200,
                            body = readerChallengeHtml().toByteArray(),
                            headers = listOf(
                                "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                            )
                        )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val prompts = AtomicInteger()
                    val source = pluginSource(directory, server.host) { _, _ ->
                        when (prompts.incrementAndGet()) {
                            1, 2 -> SearchAnswer.Cancel
                            else -> SearchAnswer.Submit("Ab12")
                        }
                    }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    launch {
                        // Book 100, Chapter 101 cancelled -> retry is suppressed.
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        assertEquals(1, prompts.get())
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        assertEquals(1, prompts.get())

                        // Same book, different chapter -> unaffected, prompts again.
                        assertTrue(provider.default.getChapterContent("linovelib-v3:102", "100").isEmpty())
                        assertEquals(2, prompts.get())

                        // Same chapter ID, different book -> unaffected, prompts and verifies.
                        val otherBook = provider.default.getChapterContent("linovelib-v3:101", "200")
                        assertFalse(otherBook.isEmpty())
                        assertTrue(otherBook.content.toString().contains("Other book verified"))
                        assertEquals(3, prompts.get())
                    }.join()
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun pageTwoVerificationCancelSuppressesRetriesBeforeAndAfterResumeCacheExpires() = runBlocking {
        withTimeout(25_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            val verifiedTokens = ConcurrentHashMap.newKeySet<String>()
            val page1Fetches = AtomicInteger()
            val page2Fetches = AtomicInteger()
            try {
                LocalHostHttpServer { request ->
                    val cookies = request.cookies
                    when {
                        request.path == "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        request.method == "POST" && request.path == "/novel/200/201_2.html" -> {
                            verifiedTokens += "verified-p2"
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Multi Page", "Page 2 body", "200.html", "202.html").toByteArray(),
                                headers = listOf(
                                    "Set-Cookie" to "$READER_VERIFICATION_COOKIE=verified-p2; Max-Age=1800; Path=/"
                                )
                            )
                        }
                        request.path == "/novel/100/101.html" || request.path == "/novel/200/201.html" -> {
                            page1Fetches.incrementAndGet()
                            val nextPage = if (request.path.contains("/100/")) "101_2.html" else "201_2.html"
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Multi Page", "Page 1 body", "100.html", nextPage).toByteArray()
                            )
                        }
                        request.path == "/novel/100/101_2.html" || request.path == "/novel/200/201_2.html" -> {
                            page2Fetches.incrementAndGet()
                            if (cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::contains) == true) {
                                LocalHttpResponse(
                                    status = 200,
                                    body = chapterHtml("Multi Page", "Page 2 body", "100.html", "102.html").toByteArray()
                                )
                            } else {
                                LocalHttpResponse(
                                    status = 200,
                                    body = readerChallengeHtml().toByteArray(),
                                    headers = listOf(
                                        "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                                    )
                                )
                            }
                        }
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val resumeClock = AtomicLong(10_000L)
                    val prompts = AtomicInteger()
                    val source = pluginSource(
                        directory = directory,
                        host = server.host,
                        chapterResumeNowMillis = { resumeClock.get() }
                    ) { _, _ ->
                        prompts.incrementAndGet()
                        SearchAnswer.Cancel
                    }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    launch {
                        // Attempt 1 fetches Page 1 + Page 2 challenge, user cancels -> Page 1 saved in resume cache.
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        assertEquals(1, prompts.get())
                        assertEquals(1, page1Fetches.get())
                        assertEquals(1, page2Fetches.get())
                        val requestsAfterCancel = server.requests.size

                        // Retry while resume cache is active (< 30s) -> suppressed with 0 HTTP requests.
                        resumeClock.set(15_000L)
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        assertEquals(1, prompts.get())
                        assertEquals(requestsAfterCancel, server.requests.size)

                        // Retry after resume cache expires (> 30s) -> still suppressed with 0 HTTP requests.
                        resumeClock.set(45_000L)
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        assertEquals(1, prompts.get())
                        assertEquals(requestsAfterCancel, server.requests.size)
                    }.join()

                    // Verify on a fresh source that a suppressed background retry also preserves resume cache for foreground.
                    page1Fetches.set(0)
                    page2Fetches.set(0)
                    val resumeClock2 = AtomicLong(10_000L)
                    val prompts2 = AtomicInteger()
                    val source2 = pluginSource(
                        directory = directory,
                        host = server.host,
                        chapterResumeNowMillis = { resumeClock2.get() }
                    ) { _, _ ->
                        if (prompts2.incrementAndGet() == 1) SearchAnswer.Cancel else SearchAnswer.Submit("Ab12")
                    }
                    val provider2 = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source2, source2::openRelatedPage)
                    )

                    val bgRetried = CompletableDeferred<Unit>()
                    val finishBg = CompletableDeferred<Unit>()
                    val bgJob = launch {
                        assertTrue(provider2.default.getChapterContent("linovelib-v3:201", "200").isEmpty())
                        assertTrue(provider2.default.getChapterContent("linovelib-v3:201", "200").isEmpty())
                        bgRetried.complete(Unit)
                        finishBg.await()
                    }
                    bgRetried.await()
                    assertEquals(1, prompts2.get())
                    assertEquals(1, page1Fetches.get())

                    var fgChapter: ChapterContent? = null
                    launch {
                        fgChapter = provider2.highPriority.getChapterContent("linovelib-v3:201", "200")
                    }.join()
                    val loaded = requireNotNull(fgChapter)
                    assertFalse(loaded.isEmpty())
                    assertEquals(1, page1Fetches.get())
                    assertTrue(loaded.content.toString().contains("Page 1 body"))
                    assertTrue(loaded.content.toString().contains("Page 2 body"))
                    assertEquals(2, prompts2.get())

                    finishBg.complete(Unit)
                    bgJob.join()
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun foregroundVerificationClearsOwnerSuppressionSoBackgroundCanRetryWithoutRepop() = runBlocking {
        withTimeout(25_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            val verifiedTokens = ConcurrentHashMap.newKeySet<String>()
            try {
                LocalHostHttpServer { request ->
                    val cookies = request.cookies
                    when {
                        request.path == "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        request.method == "POST" && request.path == "/novel/100/102.html" -> {
                            verifiedTokens += "verified-shared"
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Chapter 102", "Foreground chapter 102", "101.html", "103.html").toByteArray(),
                                headers = listOf(
                                    "Set-Cookie" to "$READER_VERIFICATION_COOKIE=verified-shared; Max-Age=1800; Path=/"
                                )
                            )
                        }
                        request.path == "/novel/100/101.html" &&
                            cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::contains) == true ->
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Chapter 101", "Background resumed 101", "100.html", "102.html").toByteArray()
                            )
                        request.path == "/novel/100/101.html" || request.path == "/novel/100/102.html" ->
                            LocalHttpResponse(
                                status = 200,
                                body = readerChallengeHtml().toByteArray(),
                                headers = listOf(
                                    "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                                )
                            )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val prompts = AtomicInteger()
                    val source = pluginSource(directory, server.host) { _, _ ->
                        if (prompts.incrementAndGet() == 1) SearchAnswer.Cancel else SearchAnswer.Submit("Ab12")
                    }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    val step1Done = CompletableDeferred<Unit>()
                    val proceedStep2 = CompletableDeferred<Unit>()
                    var resumedChapter: ChapterContent? = null

                    val backgroundJob = launch {
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        step1Done.complete(Unit)
                        proceedStep2.await()
                        resumedChapter = provider.default.getChapterContent("linovelib-v3:101", "100")
                    }
                    step1Done.await()
                    assertEquals(1, prompts.get())
                    assertEquals(1, source.cancelledReaderOwnerCount())

                    // Foreground verifies a DIFFERENT chapter (102).
                    var fgChapter: ChapterContent? = null
                    launch {
                        fgChapter = provider.highPriority.getChapterContent("linovelib-v3:102", "100")
                    }.join()
                    assertFalse(requireNotNull(fgChapter).isEmpty())
                    assertEquals(2, prompts.get())
                    assertEquals(0, source.cancelledReaderOwnerCount())

                    // Original background task retries previously cancelled chapter 101 and succeeds with no re-pop.
                    proceedStep2.complete(Unit)
                    backgroundJob.join()
                    val bgLoaded = requireNotNull(resumedChapter)
                    assertFalse(bgLoaded.isEmpty())
                    assertTrue(bgLoaded.content.toString().contains("Background resumed 101"))
                    assertEquals(2, prompts.get())
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun cancelledOwnerEntryIsCleanedUpWhenParentJobCompletesOrCancels() = runBlocking {
        withTimeout(25_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            try {
                LocalHostHttpServer { request ->
                    when (request.path) {
                        "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        "/novel/100/101.html", "/novel/100/102.html" -> LocalHttpResponse(
                            status = 200,
                            body = readerChallengeHtml().toByteArray(),
                            headers = listOf(
                                "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                            )
                        )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val source = pluginSource(directory, server.host) { _, _ -> SearchAnswer.Cancel }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    // 1. Normal completion cleans up the recorded owner entry.
                    val recorded1 = CompletableDeferred<Unit>()
                    val finish1 = CompletableDeferred<Unit>()
                    val job1 = launch {
                        assertTrue(provider.default.getChapterContent("linovelib-v3:101", "100").isEmpty())
                        recorded1.complete(Unit)
                        finish1.await()
                    }
                    recorded1.await()
                    assertTrue(source.hasCancelledReaderOwner(job1))
                    assertEquals(1, source.cancelledReaderOwnerCount())
                    finish1.complete(Unit)
                    job1.join()
                    assertFalse(source.hasCancelledReaderOwner(job1))
                    assertEquals(0, source.cancelledReaderOwnerCount())

                    // 2. Cancellation cleans up the recorded owner entry.
                    val recorded2 = CompletableDeferred<Unit>()
                    val job2 = launch {
                        assertTrue(provider.default.getChapterContent("linovelib-v3:102", "100").isEmpty())
                        recorded2.complete(Unit)
                        awaitCancellation()
                    }
                    recorded2.await()
                    assertTrue(source.hasCancelledReaderOwner(job2))
                    assertEquals(1, source.cancelledReaderOwnerCount())
                    job2.cancelAndJoin()
                    assertFalse(source.hasCancelledReaderOwner(job2))
                    assertEquals(0, source.cancelledReaderOwnerCount())
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun concurrentDefaultRequestMergeOverlapDoesNotCauseSecondPrompt() = runBlocking {
        withTimeout(20_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            val verifiedTokens = ConcurrentHashMap.newKeySet<String>()
            try {
                LocalHostHttpServer { request ->
                    val cookies = request.cookies
                    when {
                        request.path == "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        request.method == "POST" && request.path == "/novel/100/101.html" -> {
                            verifiedTokens += "verified-merge"
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Merged Chapter", "Verified merged body", "100.html", "102.html").toByteArray(),
                                headers = listOf(
                                    "Set-Cookie" to "$READER_VERIFICATION_COOKIE=verified-merge; Max-Age=1800; Path=/"
                                )
                            )
                        }
                        request.path == "/novel/100/101.html" &&
                            cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::contains) == true ->
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml("Merged Chapter", "Verified merged body", "100.html", "102.html").toByteArray()
                            )
                        request.path == "/novel/100/101.html" -> LocalHttpResponse(
                            status = 200,
                            body = readerChallengeHtml().toByteArray(),
                            headers = listOf(
                                "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                            )
                        )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val promptEntered = CompletableDeferred<Unit>()
                    val releasePrompt = CompletableDeferred<Unit>()
                    val prompts = AtomicInteger()
                    val source = pluginSource(directory, server.host) { _, _ ->
                        prompts.incrementAndGet()
                        promptEntered.complete(Unit)
                        releasePrompt.await()
                        SearchAnswer.Submit("Ab12")
                    }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    // Run both async calls on runBlocking's event loop so 1.2.4 RequestMerge's unsynchronized
                    // resultMap is mutated safely on one thread while both overlap on the same chapter key.
                    val first = async { provider.default.getChapterContent("linovelib-v3:101", "100") }
                    promptEntered.await()
                    val second = async { provider.default.getChapterContent("linovelib-v3:101", "100") }
                    delay(40)
                    releasePrompt.complete(Unit)

                    val firstContent = first.await()
                    val secondContent = second.await()
                    assertFalse(firstContent.isEmpty())
                    assertFalse(secondContent.isEmpty())
                    assertTrue(firstContent.content.toString().contains("Verified merged body"))
                    assertTrue(secondContent.content.toString().contains("Verified merged body"))
                    assertEquals(1, prompts.get())
                    // In real 1.2.4 RequestMerge.kt:15-34, the first caller removes resultMap[key]
                    // immediately upon returning before the second caller wakes from delay(16),
                    // so the second caller executes the fallback block once using the verified cookie.
                    assertEquals(2, server.requests.count { it.method == "GET" && it.path == "/novel/100/101.html" })
                    assertEquals(1, server.requests.count { it.method == "GET" && it.path == "/checkcode.php" })
                    assertEquals(1, server.requests.count { it.method == "POST" && it.path == "/novel/100/101.html" })
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    @Test
    fun concurrentDefaultRequestMergeCancelDocumentsHostFallbackAndSuppressesFirstOwnerRetry() = runBlocking {
        withTimeout(25_000) {
            val directory = temporaryDirectory()
            val captchaImage = validPngBytes()
            val verifiedTokens = ConcurrentHashMap.newKeySet<String>()
            try {
                LocalHostHttpServer { request ->
                    val cookies = request.cookies
                    when {
                        request.path == "/checkcode.php" -> LocalHttpResponse(
                            status = 200,
                            contentType = "image/png",
                            body = captchaImage
                        )
                        request.method == "POST" && request.path == "/novel/100/101.html" -> {
                            verifiedTokens += "verified-fallback"
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml(
                                    "Merged Chapter",
                                    "Verified after host RequestMerge fallback",
                                    "100.html",
                                    "102.html"
                                ).toByteArray(),
                                headers = listOf(
                                    "Set-Cookie" to "$READER_VERIFICATION_COOKIE=verified-fallback; Max-Age=1800; Path=/"
                                )
                            )
                        }
                        request.path == "/novel/100/101.html" &&
                            cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::contains) == true ->
                            LocalHttpResponse(
                                status = 200,
                                body = chapterHtml(
                                    "Merged Chapter",
                                    "Verified after host RequestMerge fallback",
                                    "100.html",
                                    "102.html"
                                ).toByteArray()
                            )
                        request.path == "/novel/100/101.html" -> LocalHttpResponse(
                            status = 200,
                            body = readerChallengeHtml().toByteArray(),
                            headers = listOf(
                                "Set-Cookie" to "$READER_VERIFICATION_COOKIE=pending; Max-Age=1800; Path=/"
                            )
                        )
                        else -> LocalHttpResponse(404)
                    }
                }.use { server ->
                    val prompt1Entered = CompletableDeferred<Unit>()
                    val releasePrompt1 = CompletableDeferred<Unit>()
                    val firstAttempt2Done = CompletableDeferred<Unit>()
                    val prompts = AtomicInteger()
                    val source = pluginSource(directory, server.host) { _, _ ->
                        if (prompts.incrementAndGet() == 1) {
                            prompt1Entered.complete(Unit)
                            releasePrompt1.await()
                            SearchAnswer.Cancel
                        } else {
                            firstAttempt2Done.await()
                            SearchAnswer.Submit("Ab12")
                        }
                    }
                    val provider = HostWebDataSourceProvider(
                        LinovelibHostDataSource.wrap(source, source::openRelatedPage)
                    )

                    // First owner cancels on attempt 1, then immediately retries on attempt 2 (suppressed with 0 HTTP).
                    // Meanwhile a second independent caller overlaps in 1.2.4 RequestMerge; when RequestMerge.kt:33
                    // removes resultMap[key] before delay(16) wakes, the second caller falls through to block.invoke()
                    // under its own Job.parent and is still allowed to prompt and verify once.
                    val first = async {
                        val attempt1 = provider.default.getChapterContent("linovelib-v3:101", "100")
                        val attempt2 = provider.default.getChapterContent("linovelib-v3:101", "100")
                        firstAttempt2Done.complete(Unit)
                        attempt1 to attempt2
                    }
                    prompt1Entered.await()
                    val second = async { provider.default.getChapterContent("linovelib-v3:101", "100") }
                    delay(40)
                    releasePrompt1.complete(Unit)

                    val (attempt1, attempt2) = first.await()
                    val secondContent = second.await()
                    assertTrue(attempt1.isEmpty())
                    assertTrue(attempt2.isEmpty())
                    assertFalse(secondContent.isEmpty())
                    assertTrue(secondContent.content.toString().contains("Verified after host RequestMerge fallback"))
                    assertEquals(2, prompts.get())
                    assertEquals(2, server.requests.count { it.method == "GET" && it.path == "/novel/100/101.html" })
                    assertEquals(2, server.requests.count { it.method == "GET" && it.path == "/checkcode.php" })
                    assertEquals(1, server.requests.count { it.method == "POST" && it.path == "/novel/100/101.html" })
                }
            } finally {
                directory.deleteRecursively()
            }
        }
    }

    // --- Self-contained helpers for Android device HostTest execution ---

    private class HostWebDataSourceProvider(source: WebBookDataSource) {
        private val providerClass =
            Class.forName("indi.dmzz_yyhyy.lightnovelreader.data.web.MutableWebDataSourceProvider")
        private val instance = providerClass.getDeclaredConstructor().newInstance()

        init {
            providerClass
                .getMethod("update", WebBookDataSource::class.java)
                .invoke(instance, source)
        }

        val highPriority: WebBookDataSource
            get() = providerClass.getMethod("getHighPriority").invoke(instance) as WebBookDataSource

        val default: WebBookDataSource
            get() = providerClass.getMethod("getDefault").invoke(instance) as WebBookDataSource

        val lowPriority: WebBookDataSource
            get() = providerClass.getMethod("getLowPriority").invoke(instance) as WebBookDataSource
    }

    private fun recordingDataSource(
        onChapterRequest: (chapterId: String, bookId: String, owner: Job?) -> Unit
    ): WebBookDataSource {
        val base = LinovelibWebDataSource(
            context = context(File("/data/local/tmp/linovelib-cancel-owner-unused")),
            metadata = LinovelibMetadataStore(),
            diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
            autoRecognizeReaderCaptcha = false
        )
        val recording = object : WebBookDataSource by base {
            override suspend fun getChapterContent(chapterId: String, bookId: String): ChapterContent {
                val owner = currentRequestOwner(currentCoroutineContext())
                onChapterRequest(chapterId, bookId, owner)
                return ChapterContent.empty(chapterId)
            }
        }
        return LinovelibHostDataSource.wrap(recording) { _, _ -> }
    }

    private fun pluginSource(
        directory: File,
        host: String,
        diagnostics: LinovelibDiagnostics = LinovelibDiagnostics { _, _, _, _ -> },
        chapterResumeNowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
        readerPrompt: LinovelibSearchPrompt
    ): LinovelibWebDataSource = LinovelibWebDataSource(
        context = context(directory),
        metadata = LinovelibMetadataStore(),
        diagnostics = diagnostics,
        host = host,
        readerPrompt = readerPrompt,
        autoRecognizeReaderCaptcha = false,
        chapterResumeNowMillis = chapterResumeNowMillis
    )

    private fun context(directory: File) = object : ContextWrapper(null) {
        override fun getFilesDir() = directory
    }

    private fun temporaryDirectory(): File =
        File.createTempFile("linovelib-cancel-owner-host-", ".tmp", File("/data/local/tmp")).apply {
            check(delete())
            check(mkdir())
        }

    private fun chapterHtml(title: String, text: String, prevHref: String, nextHref: String): String = """
        <h1 id="atitle">$title</h1>
        <div id="acontent"><p>$text</p></div>
        <script>var ReadParams={url_previous:"$prevHref",url_next:"$nextHref"};</script>
    """.trimIndent()

    private fun readerChallengeHtml(id: String = "first"): String = """
        <!DOCTYPE html><html><head><title>人机阅读验证</title></head><body><main>
          <h1>人机阅读验证</h1>
          <form method="post" action="">
            <input type="hidden" name="search_challenge" value="$id">
            <input id="search_code" name="search_code" maxlength="4">
            <img id="search-captcha" src="/checkcode.php?scope=search&module=reader&id=$id">
          </form>
        </main></body></html>
    """.trimIndent()

    private fun validPngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return try {
            ByteArrayOutputStream().also { out ->
                assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private class LocalHttpRequest(
        val method: String,
        val path: String,
        val headers: Map<String, List<String>>,
        val body: ByteArray
    ) {
        val cookies: Map<String, String>
            get() = headers["cookie"].orEmpty()
                .flatMap { it.split(';') }
                .mapNotNull { part ->
                    val pair = part.trim().split('=', limit = 2)
                    if (pair.size == 2 && pair[0].isNotEmpty()) pair[0] to pair[1] else null
                }
                .toMap()

        fun postFields(): Map<String, String> = body.decodeToString()
            .split('&')
            .filter(String::isNotBlank)
            .associate { entry ->
                val pair = entry.split('=', limit = 2)
                if (pair.size == 2) {
                    URLDecoder.decode(pair[0], "UTF-8") to URLDecoder.decode(pair[1], "UTF-8")
                } else {
                    URLDecoder.decode(pair[0], "UTF-8") to ""
                }
            }
    }

    private class LocalHttpResponse(
        val status: Int,
        val contentType: String = "text/html; charset=UTF-8",
        val body: ByteArray = ByteArray(0),
        val headers: List<Pair<String, String>> = emptyList()
    )

    private class LocalHostHttpServer(
        private val handle: (LocalHttpRequest) -> LocalHttpResponse
    ) : Closeable {
        val requests = CopyOnWriteArrayList<LocalHttpRequest>()
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val serverFailure = AtomicReference<Throwable?>(null)
        val host: String = "http://127.0.0.1:${server.localPort}"
        private val worker = Thread(::serve, "linovelib-cancel-owner-http").apply {
            isDaemon = true
            start()
        }

        private fun serve() {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: IOException) {
                    break
                }
                try {
                    socket.use(::handleSocket)
                } catch (_: IOException) {
                    // Ignore disconnects during shutdown.
                } catch (failure: Throwable) {
                    serverFailure.compareAndSet(null, failure)
                }
            }
        }

        private fun handleSocket(socket: Socket) {
            socket.soTimeout = 5_000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readAsciiLine(input) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1].substringBefore('?')
            val headers = linkedMapOf<String, MutableList<String>>()
            while (true) {
                val line = readAsciiLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers.getOrPut(name) { mutableListOf() }.add(value)
                }
            }
            val contentLength = headers["content-length"]?.firstOrNull()?.toIntOrNull()?.coerceAtLeast(0) ?: 0
            val body = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(body, offset, contentLength - offset)
                if (read < 0) break
                offset += read
            }
            val request = LocalHttpRequest(method, path, headers, body)
            requests += request
            val response = handle(request)
            val reason = when (response.status) {
                200 -> "OK"
                302 -> "Found"
                404 -> "Not Found"
                else -> "Status"
            }
            val head = buildString {
                append("HTTP/1.1 ").append(response.status).append(' ').append(reason).append("\r\n")
                append("Content-Type: ").append(response.contentType).append("\r\n")
                append("Content-Length: ").append(response.body.size).append("\r\n")
                for ((name, value) in response.headers) {
                    append(name).append(": ").append(value).append("\r\n")
                }
                append("Connection: close\r\n\r\n")
            }
            socket.getOutputStream().apply {
                write(head.toByteArray(Charsets.ISO_8859_1))
                write(response.body)
                flush()
            }
        }

        private fun readAsciiLine(input: InputStream): String? {
            val bytes = ByteArrayOutputStream()
            while (true) {
                val next = input.read()
                if (next < 0) {
                    return if (bytes.size() == 0) null else bytes.toString("ISO-8859-1")
                }
                if (next == '\n'.code) break
                if (next != '\r'.code) bytes.write(next)
            }
            return bytes.toString("ISO-8859-1")
        }

        override fun close() {
            runCatching { server.close() }
            worker.join(2_000)
            serverFailure.get()?.let { throw AssertionError("LocalHostHttpServer handler failed", it) }
        }
    }
}

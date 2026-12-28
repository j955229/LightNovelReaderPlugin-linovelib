package io.nightfish.lightnovelreader.plugin.linovelib.source

import com.sun.net.httpserver.HttpExchange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class LinovelibReaderVerificationTest {
    @Test
    fun readerVerificationSubmitsUsersAnswerAndReusesCookieAcrossChapters() = runBlocking {
        val submissions = mutableListOf<Map<String, String>>()
        val verifiedTokens = mutableSetOf<String>()
        var now = 10_000L
        LinovelibHttpTestSite { exchange ->
            val cookies = exchange.parsedCookies()
            when {
                exchange.requestURI.path == "/checkcode.php" -> {
                    exchange.responseHeaders.add("Set-Cookie", "imageSession=img1; Path=/; HttpOnly")
                    exchange.respond(200, "reader-image", "image/png")
                }
                exchange.requestMethod == "POST" -> {
                    submissions += exchange.postFields()
                    cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::add)
                    exchange.responseHeaders.add("Location", exchange.requestURI.path)
                    exchange.respond(302)
                }
                cookies[READER_VERIFICATION_COOKIE] in verifiedTokens -> {
                    val pageNum = exchange.requestURI.path.substringAfterLast('/').removeSuffix(".html")
                    exchange.respond(200, chapterHtml("Verified $pageNum", "102.html"))
                }
                else -> exchange.readerChallenge(cookie = "pending-token", maxAge = 1800)
            }
        }.use { site ->
            val events = CopyOnWriteArrayList<String>()
            var prompts = 0
            val client = site.client(
                diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message },
                nowMillis = { now },
                readerPrompt = { image, reason ->
                    prompts++
                    assertEquals("reader-image", image.decodeToString())
                    assertEquals(SearchPromptReason.INITIAL, reason)
                    SearchAnswer.Submit("Ab12")
                }
            )

            val first = client.loadChapterPage("${site.host}/novel/5650/353798.html")
            assertTrue(first.html.contains("Verified 353798"))
            assertEquals(1, prompts)
            assertEquals(
                listOf(mapOf("search_challenge" to "first", "search_code" to "Ab12")),
                submissions
            )
            assertEquals(
                listOf(
                    "/novel/5650/353798.html",
                    "/checkcode.php",
                    "/novel/5650/353798.html",
                    "/novel/5650/353798.html"
                ),
                site.requests.map { it.path }
            )
            assertEquals("pending-token", site.requests[1].cookies[READER_VERIFICATION_COOKIE])
            assertEquals("pending-token", site.requests[2].cookies[READER_VERIFICATION_COOKIE])
            assertEquals("img1", site.requests[2].cookies["imageSession"])
            assertTrue(events.any { it.contains("READER_VERIFICATION outcome=verified") })

            // 有效期内后续章节复用 jieqiReaderVerified，不再弹窗。
            val second = client.loadChapterPage("${site.host}/novel/5650/353799.html")
            assertTrue(second.html.contains("Verified 353799"))
            assertEquals(1, prompts)
            assertEquals("pending-token", site.requests.last().cookies[READER_VERIFICATION_COOKIE])

            // 过期后不再携带旧凭据，重新触发验证。
            now += 1_800_000L
            verifiedTokens.clear()
            val third = client.loadChapterPage("${site.host}/novel/5650/353800.html")
            assertTrue(third.html.contains("Verified 353800"))
            assertEquals(2, prompts)
            assertNull(site.requests[5].cookies[READER_VERIFICATION_COOKIE])
        }
    }

    @Test
    fun readerVerificationHandlesDirect200CookieRenewalAndRevocation() = runBlocking {
        var now = 1_000L
        var stage = 0
        LinovelibHttpTestSite { exchange ->
            val cookies = exchange.parsedCookies()
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$READER_VERIFICATION_COOKIE=verified-v1; Max-Age=60; Path=/"
                    )
                    exchange.respond(200, chapterHtml("Direct 200", "102.html"))
                }
                cookies[READER_VERIFICATION_COOKIE] == "verified-v1" && stage == 1 -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$READER_VERIFICATION_COOKIE=verified-v2; Max-Age=60; Path=/"
                    )
                    exchange.respond(200, chapterHtml("Renewed", "103.html"))
                }
                cookies[READER_VERIFICATION_COOKIE] == "verified-v2" && stage == 2 -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$READER_VERIFICATION_COOKIE=; Max-Age=0; Path=/"
                    )
                    exchange.respond(200, chapterHtml("Revoked", "104.html"))
                }
                else -> exchange.readerChallenge(cookie = "pending")
            }
        }.use { site ->
            var prompts = 0
            val client = site.client(
                nowMillis = { now },
                readerPrompt = { _, _ ->
                    prompts++
                    SearchAnswer.Submit("9z8Y")
                }
            )
            assertTrue(client.loadChapterPage("${site.host}/novel/1/101.html").html.contains("Direct 200"))
            stage = 1
            assertTrue(client.loadChapterPage("${site.host}/novel/1/102.html").html.contains("Renewed"))
            assertEquals("verified-v1", site.requests.last().cookies[READER_VERIFICATION_COOKIE])

            stage = 2
            assertTrue(client.loadChapterPage("${site.host}/novel/1/103.html").html.contains("Revoked"))
            assertEquals("verified-v2", site.requests.last().cookies[READER_VERIFICATION_COOKIE])

            stage = 3
            assertTrue(client.loadChapterPage("${site.host}/novel/1/104.html").html.contains("Direct 200"))
            assertEquals(2, prompts)
        }
    }

    @Test
    fun readerVerificationSupportsRefreshAndRetryOnWrongCode() = runBlocking {
        val prompts = mutableListOf<Pair<String?, SearchPromptReason>>()
        val submitted = mutableListOf<Map<String, String>>()
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> {
                    exchange.respond(200, exchange.requestURI.rawQuery.orEmpty(), "image/png")
                }
                exchange.requestMethod == "POST" -> {
                    submitted += exchange.postFields()
                    if (submitted.size == 1) exchange.readerChallenge(id = "second")
                    else exchange.respond(200, chapterHtml("Accepted", "102.html"))
                }
                else -> exchange.readerChallenge(id = "first")
            }
        }.use { site ->
            val answers = ArrayDeque<SearchAnswer>(
                listOf(
                    SearchAnswer.Refresh,
                    SearchAnswer.Submit("abcdef"),
                    SearchAnswer.Submit(" Ab\t12 ")
                )
            )
            val client = site.client(
                readerPrompt = { image, reason ->
                    prompts += image.decodeToString() to reason
                    answers.removeFirst()
                }
            )
            val response = client.loadChapterPage("${site.host}/novel/1/101.html")
            assertTrue(response.html.contains("Accepted"))
            assertEquals(listOf("abcdef", "Ab12"), submitted.map { it["search_code"] })
            assertEquals(listOf("first", "second"), submitted.map { it["search_challenge"] })
            assertEquals(3, prompts.size)
            assertEquals("scope=search&module=reader&id=first", prompts[0].first)
            assertEquals(SearchPromptReason.INITIAL, prompts[0].second)
            assertTrue(prompts[1].first.orEmpty().startsWith("scope=search&module=reader&id=first&refresh="))
            assertEquals(SearchPromptReason.INITIAL, prompts[1].second)
            assertEquals("scope=search&module=reader&id=second", prompts[2].first)
            assertEquals(SearchPromptReason.RETRY, prompts[2].second)
        }
    }

    @Test
    fun readerAutoRecognitionSubmitsOnceWithoutPromptAndReusesCookieUntilExpiry() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val submissions = mutableListOf<Map<String, String>>()
        var now = 10_000L
        val verifiedTokens = mutableSetOf<String>()
        LinovelibHttpTestSite { exchange ->
            val cookies = exchange.parsedCookies()
            when {
                exchange.requestURI.path == "/checkcode.php" -> {
                    exchange.responseHeaders.add("Set-Cookie", "imageSession=img1; Path=/; HttpOnly")
                    exchange.respond(200, "secret-reader-image", "image/png")
                }
                exchange.requestMethod == "POST" -> {
                    submissions += exchange.postFields()
                    verifiedTokens += "verified-auto"
                    exchange.responseHeaders.add("Set-Cookie", "$READER_VERIFICATION_COOKIE=verified-auto; Max-Age=60; Path=/")
                    exchange.responseHeaders.add("Location", exchange.requestURI.path)
                    exchange.respond(302)
                }
                cookies[READER_VERIFICATION_COOKIE] in verifiedTokens -> {
                    val chapter = exchange.requestURI.path.substringAfterLast('/').removeSuffix(".html")
                    exchange.respond(200, chapterHtml("Verified $chapter", "102.html"))
                }
                else -> exchange.readerChallenge(cookie = "pending-auto", maxAge = 1800)
            }
        }.use { site ->
            var recognizedCalls = 0
            var prompts = 0
            val client = site.client(
                diagnostics = diagnostics,
                nowMillis = { now },
                readerCaptchaRecognizer = { bytes ->
                    recognizedCalls++
                    assertEquals("secret-reader-image", bytes.decodeToString())
                    "a9b2"
                },
                readerPrompt = { _, _ ->
                    prompts++
                    SearchAnswer.Cancel
                }
            )

            val first = client.loadChapterPage("${site.host}/novel/5650/353798.html")
            assertTrue(first.html.contains("Verified 353798"))
            assertEquals(0, prompts)
            assertEquals(1, recognizedCalls)
            assertEquals(
                listOf(mapOf("search_challenge" to "first", "search_code" to "a9b2")),
                submissions
            )
            // 章节页、验证图、自动提交、带新 Cookie 重取章节页：请求数与手动流程相同，没有额外重试。
            assertEquals(
                listOf(
                    "/novel/5650/353798.html",
                    "/checkcode.php",
                    "/novel/5650/353798.html",
                    "/novel/5650/353798.html"
                ),
                site.requests.map { it.path }
            )
            assertEquals("pending-auto", site.requests[1].cookies[READER_VERIFICATION_COOKIE])
            assertEquals("pending-auto", site.requests[2].cookies[READER_VERIFICATION_COOKIE])
            // 阅读流程只写自己的事件名，不借用搜索事件。
            assertTrue(events.none { "SEARCH_CAPTCHA_AUTO" in it })
            assertTrue(events.any { "READER_VERIFICATION outcome=matched elapsedMs=" in it })
            assertTrue(events.any { it == "READER_VERIFICATION outcome=verified" })
            assertTrue(events.none {
                "a9b2" in it || "secret-reader-image" in it || "first" in it || "verified-auto" in it
            })

            // 有效期内后续章节复用凭据，不再识别也不再弹窗。
            val second = client.loadChapterPage("${site.host}/novel/5650/353799.html")
            assertTrue(second.html.contains("Verified 353799"))
            assertEquals(1, recognizedCalls)
            assertEquals(0, prompts)
            assertEquals("verified-auto", site.requests.last().cookies[READER_VERIFICATION_COOKIE])

            // 过期后重新走首图自动识别；先前通过不影响下一轮。
            now += 60_000L
            val third = client.loadChapterPage("${site.host}/novel/5650/353800.html")
            assertTrue(third.html.contains("Verified 353800"))
            assertEquals(2, recognizedCalls)
            assertEquals(0, prompts)
            assertEquals(2, submissions.size)
        }
    }

    @Test
    fun readerAutoRecognitionSucceedsWhenPromptIsNull() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    exchange.responseHeaders.add("Set-Cookie", "$READER_VERIFICATION_COOKIE=verified-auto; Max-Age=60; Path=/")
                    exchange.respond(200, chapterHtml("Auto only", "102.html"))
                }
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            var recognizedCalls = 0
            val client = site.client(
                readerCaptchaRecognizer = {
                    recognizedCalls++
                    "k7m2"
                },
                readerPrompt = null
            )
            val response = client.loadChapterPage("${site.host}/novel/1/101.html")
            assertTrue(response.html.contains("Auto only"))
            assertEquals(1, recognizedCalls)
            assertEquals(3, site.requests.size)
        }
    }

    @Test
    fun readerLocalMissInvalidOutputAndErrorFallbackToSameImageWithInitialPromptWithoutTrippingBreaker() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val prompted = mutableListOf<Pair<String, SearchPromptReason>>()
        var calls = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "same-bytes", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, chapterHtml("Manual $calls", "102.html"))
                else -> exchange.readerChallenge(id = "c-$calls", cookie = null)
            }
        }.use { site ->
            val client = site.client(
                diagnostics = diagnostics,
                readerCaptchaRecognizer = {
                    when (++calls) {
                        1 -> null
                        2 -> "bad!"
                        3 -> throw IllegalStateException("do-not-log-this-secret-message")
                        else -> "z9x8"
                    }
                },
                readerPrompt = { bytes, reason ->
                    prompted += bytes.decodeToString() to reason
                    SearchAnswer.Submit("7777")
                }
            )
            repeat(3) { idx ->
                val before = site.requests.size
                val response = client.loadChapterPage("${site.host}/novel/1/101.html")
                assertTrue(response.html.contains("Manual ${idx + 1}"))
                // 章节页、验证图、手动提交：回退手动不额外取图，也不重放提交。
                assertEquals(before + 3, site.requests.size)
            }

            assertEquals(3, calls)
            assertEquals(
                listOf(
                    "same-bytes" to SearchPromptReason.INITIAL,
                    "same-bytes" to SearchPromptReason.INITIAL,
                    "same-bytes" to SearchPromptReason.INITIAL
                ),
                prompted
            )
            assertEquals(2, events.count { "READER_VERIFICATION outcome=miss elapsedMs=" in it })
            assertEquals(1, events.count {
                "READER_VERIFICATION outcome=error elapsedMs=" in it && "reason=IllegalStateException" in it
            })
            assertTrue(events.none {
                "do-not-log-this-secret-message" in it || "outcome=disabled" in it || "outcome=rejected" in it
            })

            // 本地失败不熔断：下一次新挑战仍会调用识别器，并可自动通过。
            val next = client.loadChapterPage("${site.host}/novel/1/101.html")
            assertTrue(next.html.contains("Manual 4"))
            assertEquals(4, calls)
            assertEquals(3, prompted.size)
            assertTrue(events.any { "READER_VERIFICATION outcome=matched elapsedMs=" in it })
        }
    }

    @Test
    fun readerAutoRejectionFallsBackToNewImageWithAutoRejectedCopyAndDisablesUntilReload() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val prompted = mutableListOf<Pair<String, SearchPromptReason>>()
        var recognizerCalls = 0
        var posts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" ->
                    exchange.respond(200, "img-${exchange.requestURI.rawQuery.orEmpty()}", "image/png")
                exchange.requestMethod == "POST" -> {
                    posts++
                    // 拒绝自动提交 #1；接受后续手动提交。
                    if (posts == 1) exchange.readerChallenge(id = "second", cookie = "pending-again")
                    else exchange.respond(200, chapterHtml("Manual accepted", "102.html"))
                }
                else -> exchange.readerChallenge(id = "first")
            }
        }.use { site ->
            val client = site.client(
                diagnostics = diagnostics,
                readerCaptchaRecognizer = {
                    recognizerCalls++
                    "abcd"
                },
                readerPrompt = { bytes, reason ->
                    prompted += bytes.decodeToString() to reason
                    SearchAnswer.Submit("1234")
                }
            )
            val first = client.loadChapterPage("${site.host}/novel/1/101.html")
            assertTrue(first.html.contains("Manual accepted"))
            assertEquals(1, recognizerCalls)
            // 自动提交被拒后，弹窗拿到的必须是新表单对应的新图，而不是被拒时的旧图。
            assertEquals(listOf("img-scope=search&module=reader&id=second" to SearchPromptReason.AUTO_REJECTED), prompted)
            assertTrue(events.any { "READER_VERIFICATION outcome=matched elapsedMs=" in it })
            assertTrue(events.any { it == "READER_VERIFICATION outcome=rejected" })

            // 熔断后：新的验证挑战跳过识别器，直接用首次提示走手动验证。
            val second = client.loadChapterPage("${site.host}/novel/1/102.html")
            assertTrue(second.html.contains("Manual accepted"))
            assertEquals(1, recognizerCalls)
            assertEquals(
                listOf(
                    "img-scope=search&module=reader&id=second" to SearchPromptReason.AUTO_REJECTED,
                    "img-scope=search&module=reader&id=first" to SearchPromptReason.INITIAL
                ),
                prompted
            )
            assertEquals(1, events.count { it == "READER_VERIFICATION outcome=disabled" })
            assertEquals(1, events.count { it == "READER_VERIFICATION outcome=rejected" })
        }
    }

    @Test
    fun readerRefreshAfterAutoMissStaysPurelyManual() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        var verified = false
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> {
                    val refreshed = "refresh=" in exchange.requestURI.rawQuery.orEmpty()
                    exchange.respond(200, if (refreshed) "refreshed-img" else "first-img", "image/png")
                }
                exchange.requestMethod == "POST" -> {
                    verified = true
                    exchange.respond(200, chapterHtml("Done", "102.html"))
                }
                verified -> exchange.respond(200, chapterHtml("Done", "102.html"))
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            val images = mutableListOf<String>()
            val answers = ArrayDeque<SearchAnswer>(listOf(SearchAnswer.Refresh, SearchAnswer.Submit("5678")))
            val client = site.client(
                diagnostics = diagnostics,
                nowMillis = { 100_000L },
                readerCaptchaRecognizer = { bytes ->
                    // 首图识别为空，之后的手动换图不应再调用识别器。
                    images += bytes.decodeToString()
                    null
                },
                readerPrompt = { bytes, reason ->
                    images += bytes.decodeToString()
                    assertEquals(SearchPromptReason.INITIAL, reason)
                    answers.removeFirst()
                }
            )
            val response = client.loadChapterPage("${site.host}/novel/1/101.html")
            assertTrue(response.html.contains("Done"))
            assertEquals(
                listOf("first-img", "first-img", "refreshed-img"),
                images
            )
            assertEquals(1, events.count { "READER_VERIFICATION outcome=miss elapsedMs=" in it })
        }
    }

    @Test
    fun readerCancelDuringManualFallbackAfterAutoMissPropagatesWithoutSuppressingDifferentFlow() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        var posts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    posts++
                    exchange.respond(200, chapterHtml("Done", "102.html"))
                }
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            var recognizerCalls = 0
            val client = site.client(
                diagnostics = diagnostics,
                readerCaptchaRecognizer = {
                    recognizerCalls++
                    null
                },
                readerPrompt = { _, reason ->
                    assertEquals(SearchPromptReason.INITIAL, reason)
                    throw SearchVerificationCancelled()
                }
            )
            val error = runCatching { client.loadChapterPage("${site.host}/novel/1/101.html") }.exceptionOrNull()
            assertTrue(error is ReaderVerificationCancelled)
            assertEquals(1, recognizerCalls)
            assertEquals(0, posts)
            assertTrue(events.any { it == "READER_VERIFICATION outcome=cancelled" })
        }
    }

    @Test
    fun readerManualOnlyConfigurationDoesNotLogAutoEventsOrInvokeRecognizer() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, chapterHtml("Manual only", "102.html"))
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            var prompts = 0
            val client = site.client(
                diagnostics = diagnostics,
                readerPrompt = { _, reason ->
                    prompts++
                    assertEquals(SearchPromptReason.INITIAL, reason)
                    SearchAnswer.Submit("M1n2")
                }
            )
            assertTrue(client.loadChapterPage("${site.host}/novel/1/101.html").html.contains("Manual only"))
            assertEquals(1, prompts)
            assertTrue(events.none { "outcome=miss" in it || "outcome=matched" in it || "outcome=disabled" in it })
        }
    }

    @Test
    fun readerVerificationCancelAllowsImmediateRetryAndPreservesParsedPages() = runBlocking {
        var verified = false
        var page1Fetches = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    verified = true
                    exchange.respond(200, chapterHtml("Page 2", "102.html"))
                }
                exchange.requestURI.path == "/novel/100/101.html" -> {
                    page1Fetches++
                    exchange.respond(200, chapterHtml("Page 1", "101_2.html"))
                }
                exchange.requestURI.path == "/novel/100/101_2.html" -> {
                    if (verified) exchange.respond(200, chapterHtml("Page 2", "102.html"))
                    else exchange.readerChallenge()
                }
                else -> exchange.respond(404)
            }
        }.use { site ->
            val events = CopyOnWriteArrayList<String>()
            var prompts = 0
            val answers = ArrayDeque<SearchAnswer>(listOf(SearchAnswer.Cancel, SearchAnswer.Submit("Ok99")))
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
            val client = site.client(
                diagnostics = diagnostics,
                nowMillis = { 10_000L },
                readerPrompt = { _, _ ->
                    prompts++
                    answers.removeFirst()
                }
            )
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host),
                diagnostics,
                client::loadChapterPage,
                site.host
            )

            // 首次触发验证，用户点取消：保留第 1 页进度。
            val firstFailure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue(firstFailure is ReaderVerificationCancelled)
            assertEquals(1, prompts)
            assertEquals(1, page1Fetches)

            // 不推进时钟，立即从第 2 页重新验证，无需再请求第 1 页。
            val chapter = loader.load("101", "100") { it }
            assertEquals(2, prompts)
            assertEquals(1, page1Fetches)
            assertTrue(events.none { it.contains("READER_VERIFICATION outcome=suppressed") })
            assertEquals(
                listOf(ParsedContentBlock.Text("Page 1"), ParsedContentBlock.Text("Page 2")),
                chapter.blocks
            )
        }
    }

    @Test
    fun concurrentChapterRequestsShareSingleVerificationPrompt() = runBlocking {
        val verifiedTokens = mutableSetOf<String>()
        LinovelibHttpTestSite { exchange ->
            val cookies = exchange.parsedCookies()
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    cookies[READER_VERIFICATION_COOKIE]?.let(verifiedTokens::add)
                    val chapter = exchange.requestURI.path.substringAfterLast('/').removeSuffix(".html")
                    exchange.respond(200, chapterHtml("Body $chapter", "999.html"))
                }
                cookies[READER_VERIFICATION_COOKIE] in verifiedTokens -> {
                    val chapter = exchange.requestURI.path.substringAfterLast('/').removeSuffix(".html")
                    exchange.respond(200, chapterHtml("Body $chapter", "999.html"))
                }
                else -> exchange.readerChallenge(cookie = "shared-token", maxAge = 1800)
            }
        }.use { site ->
            val promptEntered = CompletableDeferred<Unit>()
            val releasePrompt = CompletableDeferred<Unit>()
            val prompts = AtomicInteger()
            val client = site.client(
                readerPrompt = { _, _ ->
                    prompts.incrementAndGet()
                    promptEntered.complete(Unit)
                    releasePrompt.await()
                    SearchAnswer.Submit("Aa11")
                }
            )

            val first = async { client.loadChapterPage("${site.host}/novel/1/101.html") }
            promptEntered.await()
            val second = async { client.loadChapterPage("${site.host}/novel/1/102.html") }
            releasePrompt.complete(Unit)

            assertTrue(first.await().html.contains("Body 101"))
            assertTrue(second.await().html.contains("Body 102"))
            assertEquals(1, prompts.get())
        }
    }

    @Test
    fun waitingForReaderVerificationDoesNotBlockNonChapterRequests() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                "/details" -> exchange.respond(200, "<title>Details</title>")
                else -> if (exchange.requestMethod == "POST") {
                    exchange.respond(200, chapterHtml("Done", "102.html"))
                } else {
                    exchange.readerChallenge()
                }
            }
        }.use { site ->
            val promptEntered = CompletableDeferred<Unit>()
            val releasePrompt = CompletableDeferred<Unit>()
            val client = site.client(
                readerPrompt = { _, _ ->
                    promptEntered.complete(Unit)
                    releasePrompt.await()
                    SearchAnswer.Submit("Xy78")
                }
            )

            val pendingChapter = async { client.loadChapterPage("${site.host}/novel/1/101.html") }
            promptEntered.await()
            val detailsHtml = withTimeout(2_000L) { client.loadHtml("${site.host}/details") }
            assertEquals("<title>Details</title>", detailsHtml)
            releasePrompt.complete(Unit)
            assertTrue(pendingChapter.await().html.contains("Done"))
        }
    }

    @Test
    fun missingPromptThrowsReaderVerificationRequiredAndPreservesProgress() = runBlocking {
        var page1Count = 0
        LinovelibHttpTestSite { exchange ->
            when (exchange.requestURI.path) {
                "/novel/100/101.html" -> {
                    page1Count++
                    exchange.respond(200, chapterHtml("Page 1", "101_2.html"))
                }
                "/novel/100/101_2.html" -> exchange.readerChallenge()
                else -> exchange.respond(404)
            }
        }.use { site ->
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
            val client = site.client(diagnostics = diagnostics, readerPrompt = null)
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host),
                diagnostics,
                client::loadChapterPage,
                site.host
            )
            val error = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue(error is ReaderVerificationRequiredException)
            assertTrue(events.any { it.contains("READER_VERIFICATION outcome=unavailable") })
            assertEquals(1, page1Count)

            // 再次进入仍从第 2 页续取，不重复拉第 1 页。
            val secondError = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertTrue(secondError is ReaderVerificationRequiredException)
            assertEquals(1, page1Count)
            assertTrue(events.any { it.contains("CHAPTER_RESUME") && it.contains("pages=1") })
        }
    }

    @Test
    fun chapterTextMentioningSearchChallengeDoesNotTriggerVerification() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            exchange.respond(
                200,
                chapterHtml("正文里提到了 search_challenge 字符串", "102.html")
            )
        }.use { site ->
            var prompted = false
            val client = site.client(readerPrompt = { _, _ ->
                prompted = true
                SearchAnswer.Cancel
            })
            val response = client.loadChapterPage("${site.host}/novel/1/101.html")
            assertFalse(prompted)
            assertTrue(response.html.contains("search_challenge"))
        }
    }

    @Test
    fun readerVerificationRejectsCrossOriginImageActionAndPostRedirect() = runBlocking {
        LinovelibHttpTestSite { it.respond(200, "other") }.use { other ->
            for (mode in listOf("image", "action", "redirect")) {
                LinovelibHttpTestSite { exchange ->
                    when {
                        exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                        exchange.requestMethod == "POST" -> {
                            exchange.responseHeaders.add("Location", "${other.host}/stolen")
                            exchange.respond(302)
                        }
                        mode == "image" -> exchange.readerChallenge(picture = "${other.host}/checkcode.php")
                        mode == "action" -> exchange.readerChallenge(action = "${other.host}/post")
                        else -> exchange.readerChallenge()
                    }
                }.use { site ->
                    val client = site.client(readerPrompt = { _, _ -> SearchAnswer.Submit("Aa11") })
                    val failure = runCatching { client.loadChapterPage("${site.host}/novel/1/101.html") }.exceptionOrNull()
                    assertTrue("Expected failure for mode=$mode", failure is IllegalArgumentException)
                }
            }
            assertTrue(other.requests.isEmpty())
        }
    }

    @Test
    fun readerAutoRejectionWithNullPromptSkipsUnusedCaptchaImageFetchesAndRedactsVerifyUrl() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> exchange.readerChallenge(
                    id = "second-secret-token",
                    action = "/novel/1/101.html?challenge=second-secret-token",
                    cookie = null
                )
                else -> exchange.readerChallenge(
                    id = "first-secret-token",
                    action = "/novel/1/101.html?challenge=first-secret-token",
                    cookie = null
                )
            }
        }.use { site ->
            var recognizerCalls = 0
            val client = site.client(
                diagnostics = diagnostics,
                readerCaptchaRecognizer = {
                    recognizerCalls++
                    "a1b2"
                },
                readerPrompt = null
            )

            val firstFailure = runCatching { client.loadChapterPage("${site.host}/novel/1/101.html") }.exceptionOrNull()
            assertTrue(firstFailure is ReaderVerificationRequiredException)
            assertEquals(1, recognizerCalls)
            // 首轮取章 + 取首图 + 自动 POST 后被拒，不再为无法展示的 AUTO_REJECTED 表单额外取第二张图。
            assertEquals(1, site.requests.count { it.path == "/checkcode.php" })
            assertTrue(events.any { it == "READER_VERIFICATION outcome=rejected" })

            // 已熔断且无手动弹窗：后续验证直接记录 disabled 并抛异常，不再请求 /checkcode.php。
            val secondFailure = runCatching { client.loadChapterPage("${site.host}/novel/1/102.html") }.exceptionOrNull()
            assertTrue(secondFailure is ReaderVerificationRequiredException)
            assertEquals(1, recognizerCalls)
            assertEquals(1, site.requests.count { it.path == "/checkcode.php" })
            assertTrue(events.any { it == "READER_VERIFICATION outcome=disabled" })
            assertTrue(events.none { "first-secret-token" in it || "second-secret-token" in it })
        }
    }

    @Test
    fun temporaryHttpFailureDuringReaderVerificationPreservesParsedPagesAndRedactsChallenge() = runBlocking {
        for (stage in listOf("captcha", "post", "redirect")) {
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, failure ->
                events += message + failure?.message.orEmpty()
            }
            var page1Fetches = 0
            var failStage = true
            var verified = false
            LinovelibHttpTestSite { exchange ->
                when {
                    exchange.requestURI.path == "/checkcode.php" -> {
                        if (stage == "captcha" && failStage) exchange.respond(503)
                        else exchange.respond(200, "img", "image/png")
                    }
                    exchange.requestMethod == "POST" -> {
                        if (stage == "post" && failStage) {
                            exchange.respond(429)
                        } else if (stage == "redirect") {
                            verified = true
                            exchange.responseHeaders.add("Location", "/novel/100/101_2.html")
                            exchange.respond(302)
                        } else {
                            verified = true
                            exchange.respond(200, chapterHtml("Page 2", "102.html"))
                        }
                    }
                    exchange.requestURI.path == "/novel/100/101.html" -> {
                        page1Fetches++
                        exchange.respond(200, chapterHtml("Page 1", "101_2.html"))
                    }
                    exchange.requestURI.path == "/novel/100/101_2.html" -> {
                        when {
                            verified && stage == "redirect" && failStage -> exchange.respond(503)
                            verified -> exchange.respond(200, chapterHtml("Page 2", "102.html"))
                            else -> exchange.readerChallenge(
                                id = "secret-challenge-token",
                                action = "/novel/100/101_2.html?challenge=secret-challenge-token",
                                cookie = "tok"
                            )
                        }
                    }
                    else -> exchange.respond(404)
                }
            }.use { site ->
                val client = site.client(
                    diagnostics = diagnostics,
                    readerCaptchaRecognizer = { "a1b2" },
                    readerPrompt = null
                )
                val loader = LinovelibChapterLoader(
                    LinovelibHtmlParser(site.host), diagnostics, client::loadChapterPage, site.host
                )

                val failure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
                assertTrue("Expected LinovelibHttpStatusException for stage=$stage, got $failure", failure is LinovelibHttpStatusException)
                assertFalse("Message must redact challenge for stage=$stage", failure?.message.orEmpty().contains("secret-challenge-token"))
                assertTrue("Logs must redact challenge for stage=$stage", events.none { "secret-challenge-token" in it })
                assertEquals(1, page1Fetches)

                failStage = false
                val recovered = loader.load("101", "100") { it }
                assertEquals(
                    listOf(ParsedContentBlock.Text("Page 1"), ParsedContentBlock.Text("Page 2")),
                    recovered.blocks
                )
                assertEquals("Page 1 should not be refetched on resume for stage=$stage", 1, page1Fetches)
                assertTrue(events.any { it.startsWith("CHAPTER_RESUME ") && it.contains("pages=1") })
            }
        }
    }

    @Test
    fun wrongChapter503AfterReaderVerificationRedirectDoesNotPreserveEarlierPages() = runBlocking {
        var page1Fetches = 0
        var redirectWrong = true
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    if (redirectWrong) {
                        exchange.responseHeaders.add("Location", "/novel/100/102.html")
                        exchange.respond(302)
                    } else {
                        exchange.respond(200, chapterHtml("Page 2", "102.html"))
                    }
                }
                exchange.requestURI.path == "/novel/100/101.html" -> {
                    page1Fetches++
                    exchange.respond(200, chapterHtml("Page 1-$page1Fetches", "101_2.html"))
                }
                exchange.requestURI.path == "/novel/100/101_2.html" -> exchange.readerChallenge(cookie = null)
                exchange.requestURI.path == "/novel/100/102.html" -> exchange.respond(503)
                else -> exchange.respond(404)
            }
        }.use { site ->
            val client = site.client(readerCaptchaRecognizer = { "a1b2" }, readerPrompt = null)
            val loader = LinovelibChapterLoader(
                LinovelibHtmlParser(site.host), LinovelibDiagnostics { _, _, _, _ -> }, client::loadChapterPage, site.host
            )

            val failure = runCatching { loader.load("101", "100") { it } }.exceptionOrNull()
            assertEquals(503, (failure as? LinovelibHttpStatusException)?.statusCode)

            redirectWrong = false
            val fresh = loader.load("101", "100") { it }
            assertEquals(2, page1Fetches)
            assertEquals(ParsedContentBlock.Text("Page 1-2"), fresh.blocks.first())
        }
    }

    @Test
    fun readerPromptMessagesMatchExpectedCopy() {
        assertEquals(
            "原站触发人机阅读验证，验证通过后自动继续加载章节，免验证时长由原站决定。",
            readerPromptMessage(SearchPromptReason.INITIAL)
        )
        assertEquals(
            "验证未通过，请按新图重新输入。",
            readerPromptMessage(SearchPromptReason.RETRY)
        )
        assertEquals(
            "自动识别未通过，请按新图手动输入。",
            readerPromptMessage(SearchPromptReason.AUTO_REJECTED)
        )
    }

    @Test
    fun cancelOnlySuppressesConcurrentChaptersAlreadyInFlight() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
        val promptEntered = CompletableDeferred<Unit>()
        val secondRequested = CompletableDeferred<Unit>()
        val releaseCancel = CompletableDeferred<Unit>()
        val prompts = AtomicInteger()
        LinovelibHttpTestSite { exchange ->
            if (exchange.requestURI.path == "/novel/1/102.html") secondRequested.complete(Unit)
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, chapterHtml("Verified", "999.html"))
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            val client = site.client(
                diagnostics = diagnostics,
                nowMillis = { 10_000L },
                readerPrompt = { _, _ ->
                    if (prompts.incrementAndGet() == 1) {
                        promptEntered.complete(Unit)
                        releaseCancel.await()
                        SearchAnswer.Cancel
                    } else {
                        SearchAnswer.Submit("Ab12")
                    }
                }
            )

            // 第二章在取消前就已发起请求，收到验证页时应沿用同批的取消结果。
            val first = async { runCatching { client.loadChapterPage("${site.host}/novel/1/101.html") }.exceptionOrNull() }
            withTimeout(5_000L) { promptEntered.await() }
            val second = async { runCatching { client.loadChapterPage("${site.host}/novel/1/102.html") }.exceptionOrNull() }
            withTimeout(5_000L) { secondRequested.await() }
            releaseCancel.complete(Unit)

            assertTrue(first.await() is ReaderVerificationCancelled)
            assertTrue(second.await() is ReaderVerificationCancelled)
            assertEquals(1, prompts.get())
            assertTrue(events.any { it.contains("READER_VERIFICATION outcome=suppressed") })

            // 同批结束后，后续主动发起的新请求可立即重新弹出验证。
            assertTrue(client.loadChapterPage("${site.host}/novel/1/103.html").html.contains("Verified"))
            assertEquals(2, prompts.get())
        }
    }

    @Test
    fun repeatedCancelsAllowImmediateRetryAcrossChaptersAndBooks() = runBlocking {
        var prompts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, chapterHtml("Verified", "999.html"))
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            val client = site.client(
                nowMillis = { 10_000L },
                readerPrompt = { _, _ ->
                    if (++prompts <= 3) SearchAnswer.Cancel else SearchAnswer.Submit("Ab12")
                }
            )

            // 同章重试、切章和换书均为新请求，连续取消也不会使后续请求静默失败。
            for ((index, path) in listOf("1/101", "1/101", "1/102").withIndex()) {
                val failure = runCatching { client.loadChapterPage("${site.host}/novel/$path.html") }.exceptionOrNull()
                assertTrue(failure is ReaderVerificationCancelled)
                assertEquals(index + 1, prompts)
            }
            assertTrue(client.loadChapterPage("${site.host}/novel/2/201.html").html.contains("Verified"))
            assertEquals(4, prompts)
        }
    }

    @Test
    fun readerVerificationExcludesSessionCookieDeletedByCaptchaWithoutPollutingGlobalCookies() = runBlocking {
        var verified = false
        val postCookies = mutableListOf<Map<String, String>>()
        val followUpRedirectCookies = mutableListOf<Map<String, String>>()
        LinovelibHttpTestSite { exchange ->
            val cookies = exchange.parsedCookies()
            when {
                exchange.requestURI.path == "/seed" -> {
                    exchange.responseHeaders.add("Set-Cookie", "session=old; Path=/")
                    exchange.respond(200, "Seeded")
                }
                exchange.requestURI.path == "/after-cancel" -> exchange.respond(200, "Still seeded")
                exchange.requestURI.path == "/checkcode.php" -> {
                    exchange.responseHeaders.add("Set-Cookie", "session=; Max-Age=0; Path=/")
                    exchange.respond(200, "img", "image/png")
                }
                exchange.requestMethod == "POST" -> {
                    postCookies += cookies
                    verified = true
                    exchange.responseHeaders.add("Location", "/novel/1/101.html?verified=1")
                    exchange.respond(302)
                }
                exchange.requestURI.path == "/novel/1/101.html" && exchange.requestURI.rawQuery == "verified=1" -> {
                    followUpRedirectCookies += cookies
                    exchange.respond(200, chapterHtml("Verified body", "102.html"))
                }
                verified -> exchange.respond(200, chapterHtml("Verified body", "102.html"))
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            val answers = ArrayDeque<SearchAnswer>(listOf(SearchAnswer.Cancel, SearchAnswer.Submit("Ab12")))
            val client = site.client(readerPrompt = { _, _ -> answers.removeFirst() })

            assertEquals("Seeded", client.loadHtml("${site.host}/seed"))
            // Cancel after captcha deletes session=old: global sessionCookies must remain unpolluted.
            assertTrue(
                runCatching { client.loadChapterPage("${site.host}/novel/1/101.html") }
                    .exceptionOrNull() is ReaderVerificationCancelled
            )
            assertEquals("Still seeded", client.loadHtml("${site.host}/after-cancel"))
            assertEquals("old", site.requests.last().cookies["session"])

            // Submit after captcha deletes session=old: neither POST nor follow-up redirect sends session=old.
            val response = client.loadChapterPage("${site.host}/novel/1/101.html")
            assertTrue(response.html.contains("Verified body"))
            assertEquals(1, postCookies.size)
            assertFalse("Verification POST must not re-inject deleted session cookie", postCookies.single().containsKey("session"))
            assertEquals(1, followUpRedirectCookies.size)
            assertFalse(
                "Follow-up redirect must not re-inject deleted session cookie",
                followUpRedirectCookies.single().containsKey("session")
            )
        }
    }

    @Test
    fun normalChapterRedirectPropagatesIntermediateReaderVerificationCookieRenewalAndRevocation() = runBlocking {
        val now = 1_000L
        LinovelibHttpTestSite { exchange ->
            val cookies = exchange.parsedCookies()
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$READER_VERIFICATION_COOKIE=verified-v1; Max-Age=60; Path=/"
                    )
                    exchange.respond(200, chapterHtml("Verified 101", "102.html"))
                }
                exchange.requestURI.path == "/novel/1/102.html" && cookies[READER_VERIFICATION_COOKIE] == "verified-v1" -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$READER_VERIFICATION_COOKIE=verified-v2; Max-Age=60; Path=/"
                    )
                    exchange.responseHeaders.add("Location", "/mirror/novel/1/102.html")
                    exchange.respond(302)
                }
                exchange.requestURI.path == "/mirror/novel/1/102.html" -> {
                    exchange.respond(200, chapterHtml("Renewed on 302", "103.html"))
                }
                exchange.requestURI.path == "/novel/1/103.html" && cookies[READER_VERIFICATION_COOKIE] == "verified-v2" -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$READER_VERIFICATION_COOKIE=; Max-Age=0; Path=/"
                    )
                    exchange.responseHeaders.add("Location", "/mirror/novel/1/103.html")
                    exchange.respond(302)
                }
                exchange.requestURI.path == "/mirror/novel/1/103.html" -> {
                    exchange.respond(200, chapterHtml("Revoked on 302", "104.html"))
                }
                else -> exchange.readerChallenge(cookie = "pending")
            }
        }.use { site ->
            var prompts = 0
            val client = site.client(
                nowMillis = { now },
                readerPrompt = { _, _ ->
                    prompts++
                    SearchAnswer.Submit("9z8Y")
                }
            )
            assertTrue(client.loadChapterPage("${site.host}/novel/1/101.html").html.contains("Verified 101"))
            assertEquals(1, prompts)

            // 302 hop renews jieqiReaderVerified to verified-v2; 200 final hop omits Set-Cookie.
            assertTrue(client.loadChapterPage("${site.host}/novel/1/102.html").html.contains("Renewed on 302"))
            assertEquals(
                "verified-v2",
                site.requests.single { it.path == "/mirror/novel/1/102.html" }.cookies[READER_VERIFICATION_COOKIE]
            )

            // Subsequent chapter sends verified-v2; 302 hop revokes it; 200 final hop omits Set-Cookie.
            assertTrue(client.loadChapterPage("${site.host}/novel/1/103.html").html.contains("Revoked on 302"))
            assertEquals(
                "verified-v2",
                site.requests.single { it.path == "/novel/1/103.html" }.cookies[READER_VERIFICATION_COOKIE]
            )
            assertNull(
                site.requests.single { it.path == "/mirror/novel/1/103.html" }.cookies[READER_VERIFICATION_COOKIE]
            )

            // After 302 revocation, next chapter sends no reader verification cookie and triggers a fresh prompt.
            val before104 = site.requests.size
            assertTrue(client.loadChapterPage("${site.host}/novel/1/104.html").html.contains("Verified 101"))
            assertNull(site.requests[before104].cookies[READER_VERIFICATION_COOKIE])
            assertEquals(2, prompts)
        }
    }

    @Test
    fun passiveDismissDoesNotRecordOwnerCancellation() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "$READER_VERIFICATION_COOKIE=verified-passive; Max-Age=1800; Path=/"
                    )
                    exchange.respond(200, chapterHtml("Verified after passive close", "102.html"))
                }
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            var prompts = 0
            val client = site.client(
                readerPrompt = { _, _ ->
                    if (++prompts == 1) throw SearchVerificationCancelled()
                    SearchAnswer.Submit("Ab12")
                }
            )
            val owner = Job()
            val key = ReaderChapterKey("100", "101")
            try {
                val firstFailure = runCatching {
                    client.loadChapterPage("${site.host}/novel/100/101.html", requestOwner = owner, chapter = key)
                }.exceptionOrNull()
                assertTrue(firstFailure is ReaderVerificationCancelled)
                assertEquals(1, prompts)
                assertFalse(client.isReaderVerificationCancelled(owner, key))
                assertFalse(client.hasCancelledReaderOwner(owner))
                assertEquals(0, client.cancelledReaderOwnerCount())

                // Same owner retrying after passive dismiss must still prompt and be able to verify.
                val retry = client.loadChapterPage(
                    "${site.host}/novel/100/101.html",
                    requestOwner = owner,
                    chapter = key
                )
                assertTrue(retry.html.contains("Verified after passive close"))
                assertEquals(2, prompts)
            } finally {
                owner.cancel()
            }
        }
    }

    @Test
    fun normalizedChapterIdsShareOwnerCancellationKey() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            val events = CopyOnWriteArrayList<String>()
            val diagnostics = LinovelibDiagnostics { _, _, message, _ -> events += message }
            var prompts = 0
            val client = site.client(
                diagnostics = diagnostics,
                readerPrompt = { _, _ ->
                    prompts++
                    SearchAnswer.Cancel
                }
            )
            val loader = LinovelibChapterLoader(
                parser = LinovelibHtmlParser(site.host),
                diagnostics = diagnostics,
                loadPage = client::loadChapterPage,
                host = site.host,
                isReaderVerificationCancelled = client::isReaderVerificationCancelled,
                loadChapterPage = { url, attempts, owner, chapter ->
                    client.loadChapterPage(url, attempts, owner, chapter)
                }
            )
            val owner = Job()
            try {
                // Cancel with raw website ID "101", retry with prefixed app ID "linovelib-v3:101".
                val first = runCatching { loader.load("101", "100", requestOwner = owner) { it } }.exceptionOrNull()
                assertTrue(first is ReaderVerificationCancelled)
                assertEquals(1, prompts)
                val requestsAfterFirst = site.requests.size
                assertTrue(client.isReaderVerificationCancelled(owner, ReaderChapterKey("100", "101")))
                assertTrue(client.isReaderVerificationCancelled(owner, ReaderChapterKey("100", "linovelib-v3:101")))

                val retryPrefixed = runCatching {
                    loader.load("linovelib-v3:101", "100", requestOwner = owner) { it }
                }.exceptionOrNull()
                assertTrue(retryPrefixed is ReaderVerificationCancelled)
                assertEquals(1, prompts)
                assertEquals(requestsAfterFirst, site.requests.size)

                // Cancel with prefixed app ID "linovelib-v3:201", retry with raw website ID "201".
                val second = runCatching {
                    loader.load("linovelib-v3:201", "200", requestOwner = owner) { it }
                }.exceptionOrNull()
                assertTrue(second is ReaderVerificationCancelled)
                assertEquals(2, prompts)
                val requestsAfterSecond = site.requests.size

                val retryRaw = runCatching {
                    loader.load("201", "200", requestOwner = owner) { it }
                }.exceptionOrNull()
                assertTrue(retryRaw is ReaderVerificationCancelled)
                assertEquals(2, prompts)
                assertEquals(requestsAfterSecond, site.requests.size)
                assertTrue(events.count { it == "READER_VERIFICATION outcome=suppressed" } >= 2)
            } finally {
                owner.cancel()
            }
        }
    }

    @Test
    fun onlyReaderVerificationSuccessClearsCancelledOwners() = runBlocking {
        val verifiedTokens = mutableSetOf<String>()
        LinovelibHttpTestSite { exchange ->
            val cookies = exchange.parsedCookies()
            when {
                exchange.requestURI.path == "/ordinary" -> exchange.respond(200, "<html>Normal GET</html>")
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestURI.path == "/search/test.html" && exchange.requestMethod == "POST" -> {
                    exchange.responseHeaders.add(
                        "Set-Cookie",
                        "jieqiSearchVerified_article=search-ok; Max-Age=1800; Path=/"
                    )
                    exchange.respond(
                        200,
                        """
                        <ol class="book-ol">
                          <li class="book-li"><a class="book-layout" href="/novel/100.html"><h4 class="book-title">Book 100</h4></a></li>
                        </ol>
                        """.trimIndent()
                    )
                }
                exchange.requestURI.path == "/search/test.html" -> {
                    exchange.respond(
                        200,
                        """
                        <!DOCTYPE html><html><body>
                          <form method="post" action="">
                            <input type="hidden" name="searchkey" value="test">
                            <input type="hidden" name="searchtype" value="all">
                            <input type="hidden" name="search_challenge" value="search-first">
                            <input id="search_code" name="search_code" maxlength="4">
                            <img id="search-captcha" src="/checkcode.php?scope=search&id=search-first">
                          </form>
                        </body></html>
                        """.trimIndent()
                    )
                }
                exchange.requestMethod == "POST" -> {
                    val fields = exchange.postFields()
                    if (fields["search_code"] == "Ok99") {
                        verifiedTokens += "reader-ok"
                        exchange.responseHeaders.add(
                            "Set-Cookie",
                            "$READER_VERIFICATION_COOKIE=reader-ok; Max-Age=1800; Path=/"
                        )
                        exchange.respond(200, chapterHtml("Verified body", "103.html"))
                    } else {
                        exchange.readerChallenge(id = "retry")
                    }
                }
                cookies[READER_VERIFICATION_COOKIE] in verifiedTokens -> {
                    val chapter = exchange.requestURI.path.substringAfterLast('/').removeSuffix(".html")
                    exchange.respond(200, chapterHtml("Verified $chapter", "103.html"))
                }
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            var searchPrompts = 0
            var readerPrompts = 0
            val readerAnswers = ArrayDeque<SearchAnswer>(
                listOf(
                    SearchAnswer.Cancel,
                    SearchAnswer.Refresh,
                    SearchAnswer.Cancel,
                    SearchAnswer.Submit("Ok99")
                )
            )
            val client = site.client(
                prompt = { _, _ ->
                    searchPrompts++
                    SearchAnswer.Submit("Sr11")
                },
                readerPrompt = { _, _ ->
                    readerPrompts++
                    readerAnswers.removeFirst()
                }
            )
            val owner = Job()
            val otherOwner = Job()
            val verifierOwner = Job()
            val key101 = ReaderChapterKey("100", "101")
            val key102 = ReaderChapterKey("100", "102")
            try {
                // 1. Explicit reader cancel records owner + chapter.
                val cancelled = runCatching {
                    client.loadChapterPage("${site.host}/novel/100/101.html", requestOwner = owner, chapter = key101)
                }.exceptionOrNull()
                assertTrue(cancelled is ReaderVerificationCancelled)
                assertTrue(client.isReaderVerificationCancelled(owner, key101))
                assertEquals(1, readerPrompts)

                // 2. Ordinary GET does not clear cancelled reader owners.
                assertEquals("<html>Normal GET</html>", client.loadHtml("${site.host}/ordinary"))
                assertTrue(client.isReaderVerificationCancelled(owner, key101))

                // 3. Search verification success does not clear cancelled reader owners.
                val searchResponse = client.loadSearchPage("${site.host}/search/test.html")
                assertTrue(searchResponse.html.contains("Book 100"))
                assertEquals(1, searchPrompts)
                assertTrue(client.isReaderVerificationCancelled(owner, key101))

                // 4. Successful captcha image fetch + refresh + cancel on another owner does not clear it.
                val otherCancelled = runCatching {
                    client.loadChapterPage(
                        "${site.host}/novel/100/102.html",
                        requestOwner = otherOwner,
                        chapter = key102
                    )
                }.exceptionOrNull()
                assertTrue(otherCancelled is ReaderVerificationCancelled)
                assertEquals(3, readerPrompts)
                assertTrue(client.isReaderVerificationCancelled(owner, key101))

                // Still suppressed with zero HTTP requests.
                val requestsBeforeSuppressed = site.requests.size
                val suppressed = runCatching {
                    client.loadChapterPage("${site.host}/novel/100/101.html", requestOwner = owner, chapter = key101)
                }.exceptionOrNull()
                assertTrue(suppressed is ReaderVerificationCancelled)
                assertEquals(requestsBeforeSuppressed, site.requests.size)

                // 5. Reader verification success clears all cancelled owners so original owner resumes cleanly.
                val verified = client.loadChapterPage(
                    "${site.host}/novel/100/102.html",
                    requestOwner = verifierOwner,
                    chapter = key102
                )
                assertTrue(verified.html.contains("Verified body"))
                assertEquals(4, readerPrompts)
                assertFalse(client.isReaderVerificationCancelled(owner, key101))
                assertEquals(0, client.cancelledReaderOwnerCount())

                val resumed = client.loadChapterPage(
                    "${site.host}/novel/100/101.html",
                    requestOwner = owner,
                    chapter = key101
                )
                assertTrue(resumed.html.contains("Verified 101"))
                assertEquals(4, readerPrompts)
            } finally {
                owner.cancel()
                otherOwner.cancel()
                verifierOwner.cancel()
            }
        }
    }

    @Test
    fun alreadyCompletedOwnerJobDoesNotLeakIntoCancelledByOwner() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            val client = site.client(readerPrompt = { _, _ -> SearchAnswer.Cancel })
            val completedOwner = Job().apply { complete() }
            val cancelledOwner = Job().apply { cancel() }
            val activeOwner = Job()
            try {
                assertTrue(
                    runCatching {
                        client.loadChapterPage(
                            "${site.host}/novel/100/101.html",
                            requestOwner = completedOwner,
                            chapter = ReaderChapterKey("100", "101")
                        )
                    }.exceptionOrNull() is ReaderVerificationCancelled
                )
                assertFalse(client.hasCancelledReaderOwner(completedOwner))
                assertFalse(client.isReaderVerificationCancelled(completedOwner, ReaderChapterKey("100", "101")))
                assertEquals(0, client.cancelledReaderOwnerCount())

                assertTrue(
                    runCatching {
                        client.loadChapterPage(
                            "${site.host}/novel/100/102.html",
                            requestOwner = cancelledOwner,
                            chapter = ReaderChapterKey("100", "102")
                        )
                    }.exceptionOrNull() is ReaderVerificationCancelled
                )
                assertFalse(client.hasCancelledReaderOwner(cancelledOwner))
                assertEquals(0, client.cancelledReaderOwnerCount())

                // Active owner is recorded, and explicit clearCancelledReaderOwners() removes it cleanly.
                assertTrue(
                    runCatching {
                        client.loadChapterPage(
                            "${site.host}/novel/100/103.html",
                            requestOwner = activeOwner,
                            chapter = ReaderChapterKey("100", "103")
                        )
                    }.exceptionOrNull() is ReaderVerificationCancelled
                )
                assertTrue(client.hasCancelledReaderOwner(activeOwner))
                assertEquals(1, client.cancelledReaderOwnerCount())
                client.clearCancelledReaderOwners()
                assertFalse(client.hasCancelledReaderOwner(activeOwner))
                assertEquals(0, client.cancelledReaderOwnerCount())
            } finally {
                activeOwner.cancel()
            }
        }
    }

    @Test
    fun suppressedOwnerRetryDoesNotConsumeResumeCacheForOtherOwner() = runBlocking {
        var verified = false
        var page1Fetches = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    verified = true
                    exchange.respond(200, chapterHtml("Page 2", "102.html"))
                }
                exchange.requestURI.path == "/novel/100/101.html" -> {
                    page1Fetches++
                    exchange.respond(200, chapterHtml("Page 1", "101_2.html"))
                }
                exchange.requestURI.path == "/novel/100/101_2.html" -> {
                    if (verified) exchange.respond(200, chapterHtml("Page 2", "102.html"))
                    else exchange.readerChallenge()
                }
                else -> exchange.respond(404)
            }
        }.use { site ->
            val diagnostics = LinovelibDiagnostics { _, _, _, _ -> }
            var prompts = 0
            val answers = ArrayDeque<SearchAnswer>(listOf(SearchAnswer.Cancel, SearchAnswer.Submit("Ok99")))
            val client = site.client(
                diagnostics = diagnostics,
                readerPrompt = { _, _ ->
                    prompts++
                    answers.removeFirst()
                }
            )
            val loader = LinovelibChapterLoader(
                parser = LinovelibHtmlParser(site.host),
                diagnostics = diagnostics,
                loadPage = client::loadChapterPage,
                host = site.host,
                isReaderVerificationCancelled = client::isReaderVerificationCancelled,
                loadChapterPage = { url, attempts, owner, chapter ->
                    client.loadChapterPage(url, attempts, owner, chapter)
                }
            )
            val backgroundOwner = Job()
            val foregroundOwner = Job()
            try {
                val first = runCatching {
                    loader.load("101", "100", requestOwner = backgroundOwner) { it }
                }.exceptionOrNull()
                assertTrue(first is ReaderVerificationCancelled)
                assertEquals(1, page1Fetches)
                assertEquals(1, prompts)
                val requestsAfterFirst = site.requests.size

                // Background retry is suppressed BEFORE interrupted.take(), leaving Page 1 cached.
                val retry = runCatching {
                    loader.load("101", "100", requestOwner = backgroundOwner) { it }
                }.exceptionOrNull()
                assertTrue(retry is ReaderVerificationCancelled)
                assertEquals(requestsAfterFirst, site.requests.size)
                assertEquals(1, prompts)

                // Foreground opens the same chapter and still resumes from Page 2 without refetching Page 1.
                val chapter = loader.load("101", "100", requestOwner = foregroundOwner) { it }
                assertEquals(1, page1Fetches)
                assertEquals(2, prompts)
                assertEquals(
                    listOf(ParsedContentBlock.Text("Page 1"), ParsedContentBlock.Text("Page 2")),
                    chapter.blocks
                )
            } finally {
                backgroundOwner.cancel()
                foregroundOwner.cancel()
            }
        }
    }

    @Test
    fun lateCancelAfterClearCancelledOwnersDoesNotReinsertOwner() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                else -> exchange.readerChallenge()
            }
        }.use { site ->
            lateinit var client: LinovelibHttpClient
            client = site.client(
                readerPrompt = { _, _ ->
                    // Simulate plugin onUnload() clearing cancelled owners right before SearchAnswer.Cancel returns.
                    client.clearCancelledReaderOwners()
                    SearchAnswer.Cancel
                }
            )
            val owner = Job()
            val key = ReaderChapterKey("100", "101")
            try {
                val failure = runCatching {
                    client.loadChapterPage(
                        "${site.host}/novel/100/101.html",
                        requestOwner = owner,
                        chapter = key
                    )
                }.exceptionOrNull()
                assertTrue(failure is ReaderVerificationCancelled)
                assertFalse(client.hasCancelledReaderOwner(owner))
                assertFalse(client.isReaderVerificationCancelled(owner, key))
                assertEquals(0, client.cancelledReaderOwnerCount())
            } finally {
                owner.cancel()
            }
            assertEquals(0, client.cancelledReaderOwnerCount())
        }
    }

    private fun HttpExchange.readerChallenge(
        id: String = "first",
        action: String = "",
        picture: String = "/checkcode.php?scope=search&module=reader&id=$id",
        cookie: String? = "pending",
        maxAge: Long = 1800
    ) {
        if (cookie != null) {
            responseHeaders.add("Set-Cookie", "$READER_VERIFICATION_COOKIE=$cookie; Max-Age=$maxAge; Path=/")
        }
        respond(
            200,
            """
            <!DOCTYPE html><html><head><title>人机阅读验证</title></head><body><main>
              <h1>人机阅读验证</h1>
              <form method="post" action="$action">
                <input type="hidden" name="search_challenge" value="$id">
                <input id="search_code" name="search_code" maxlength="4">
                <img id="search-captcha" src="$picture">
              </form>
            </main></body></html>
            """.trimIndent()
        )
    }

    private fun chapterHtml(text: String, nextHref: String): String = """
        <h1 id="atitle">Chapter</h1>
        <div id="acontent"><p>$text</p></div>
        <script>var ReadParams={url_previous:"100.html",url_next:"$nextHref"};</script>
    """.trimIndent()

    private fun HttpExchange.parsedCookies(): Map<String, String> =
        requestHeaders["Cookie"].orEmpty()
            .flatMap { it.split(';') }
            .mapNotNull { part ->
                val pair = part.trim().split('=', limit = 2)
                if (pair.size == 2) pair[0] to pair[1] else null
            }.toMap()

    private fun HttpExchange.postFields(): Map<String, String> =
        requestBody.readBytes().decodeToString()
            .split('&')
            .filter(String::isNotBlank)
            .associate { entry ->
                val (key, value) = entry.split('=', limit = 2)
                URLDecoder.decode(key, "UTF-8") to URLDecoder.decode(value, "UTF-8")
            }
}

package io.nightfish.lightnovelreader.plugin.linovelib.source

import com.sun.net.httpserver.HttpExchange
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

class LinovelibSearchVerificationTest {
    @Test
    fun verifiedSearchThenDetailsAndSixChapterPagesUseTheSameRefillingBudget() = runBlocking {
        // 按调度方案回放一次连续操作。网页耗时和停留时间都用虚拟时钟推进。
        val time = AtomicLong()
        val waits = mutableListOf<Long>()
        LinovelibHttpTestSite { exchange ->
            time.addAndGet(700L)
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "image", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, searchPage(listOf("123")))
                exchange.requestURI.path == "/search.html" -> exchange.challenge()
                else -> exchange.respond(200)
            }
        }.use { site ->
            val client = LinovelibHttpClient(
                host = site.host,
                diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
                searchPrompt = { _, _ -> SearchAnswer.Submit("a1B9") },
                requestCoordinator = LinovelibRequestCoordinator(
                    waitForWindow = { waits += it; time.addAndGet(it) }, clock = time::get
                )
            )
            client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            time.addAndGet(500L)
            client.loadHtml("${site.host}/details")
            client.loadHtml("${site.host}/catalog")
            time.addAndGet(500L)
            repeat(6) { client.loadChapterPage("${site.host}/chapter/$it") }
            assertEquals(11, site.requests.size)
            // 前 11 次请求及两次停留共用时 8.7 秒，第 12 次只需再等 300 毫秒。
            assertEquals(8_700L, time.get())
            assertTrue(waits.isEmpty())
            client.loadChapterPage("${site.host}/chapter/6")
            assertEquals(listOf(300L), waits)
        }
    }

    @Test
    fun verificationPostsTheUsersAnswerAndReturnsTheOriginalSearchResult() = runBlocking {
        val submissions = mutableListOf<Map<String, String>>()
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> {
                    exchange.responseHeaders.add("Set-Cookie", "imageSession=one; Path=/; HttpOnly")
                    exchange.respond(200, "image-one", "Image/PNG")
                }
                exchange.requestMethod == "POST" -> {
                    submissions += exchange.postFields()
                    exchange.respond(200, searchPage(listOf("123")))
                }
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { image, reason ->
                assertEquals("image-one", image.decodeToString())
                assertEquals(SearchPromptReason.INITIAL, reason)
                SearchAnswer.Submit("a1B9")
            })
            val url = LinovelibUrls.search(site.host, "川原 礫&+")
            val response = client.loadSearchPage(url)

            assertEquals(searchPage(listOf("123")), response.html)
            val page = requireNotNull(response.listPage(LinovelibHtmlParser(site.host)))
            assertEquals("123", page.books.single().id)
            assertSame(page, response.listPage(LinovelibHtmlParser(site.host)))
            assertEquals(url, response.finalUrl)
            assertEquals(listOf("/search.html", "/checkcode.php", "/search.html"), site.requests.map { it.path })
            assertEquals("challenge=first", site.requests[1].query)
            assertEquals(url, site.requests[1].headers["referer"])
            assertEquals(site.requests.first().query, site.requests.last().query)
            assertEquals(mapOf(COOKIE to "pending"), site.requests[1].cookies)
            assertEquals(mapOf(COOKIE to "pending", "imageSession" to "one"), site.requests.last().cookies)
            assertEquals(listOf(mapOf(
                "searchkey" to "川原 礫&+", "searchtype" to "all",
                "search_challenge" to "first", "search_code" to "a1B9"
            )), submissions)
        }
    }

    @Test
    fun redirectSharesOnlyTheVerifiedCookieAndOnlyTheServerCanRenewIt() = runBlocking {
        var now = 10_000L
        var prompts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "picture", "image/png")
                exchange.requestMethod == "POST" -> {
                    exchange.responseHeaders.add("Set-Cookie", "$COOKIE=verified; Max-Age=10; Path=/; HttpOnly")
                    exchange.responseHeaders.add("Set-Cookie", "temporary=one; Path=/")
                    exchange.responseHeaders.add("Location", "/search/Book_1.html")
                    exchange.respond(303)
                }
                exchange.requestHeaders.getFirst("Cookie").orEmpty().contains("$COOKIE=verified") -> {
                    if (exchange.requestURI.path == "/search/Book_2.html") {
                        exchange.responseHeaders.add("Set-Cookie", "$COOKIE=verified; Max-Age=60; Path=/")
                    }
                    exchange.respond(200, searchPage(listOf("42")))
                }
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { _, _ ->
                prompts++
                SearchAnswer.Submit("Z234")
            }, nowMillis = { now })
            val result = client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            assertEquals("${site.host}/search/Book_1.html", result.finalUrl)
            assertEquals(searchPage(listOf("42")), result.html)
            now += 5_000
            client.loadSearchPage("${site.host}/search/Book_2.html")
            assertEquals(mapOf(COOKIE to "verified"), site.requests.last().cookies)
            now += 59_999
            client.loadSearchPage(LinovelibUrls.search(site.host, "Other"))
            assertEquals(1, prompts)
            assertEquals(mapOf(COOKIE to "verified"), site.requests.last().cookies)
            val beforeExpiry = site.requests.size
            now++
            client.loadSearchPage(LinovelibUrls.search(site.host, "Again"))
            assertTrue(site.requests[beforeExpiry].cookies.isEmpty())
            assertEquals(2, prompts)
        }
    }

    @Test
    fun refreshFetchesAnotherPictureAndRejectedInputUsesTheNewForm() = runBlocking {
        val prompted = mutableListOf<Pair<String, SearchPromptReason>>()
        val submitted = mutableListOf<Map<String, String>>()
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" ->
                    exchange.respond(200, exchange.requestURI.query.substringBefore('&'), "image/png")
                exchange.requestMethod == "POST" -> {
                    submitted += exchange.postFields()
                    if (submitted.size == 1) exchange.challenge("next")
                    else exchange.respond(200, searchPage(listOf("7")))
                }
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { image, reason ->
                prompted += image.decodeToString() to reason
                when (prompted.size) {
                    1 -> SearchAnswer.Refresh
                    2 -> SearchAnswer.Submit("abc")
                    3 -> SearchAnswer.Submit(" A b 1 2 ")
                    else -> error("Unexpected prompt")
                }
            })
            val page = client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            assertEquals(searchPage(listOf("7")), page.html)
            assertEquals(
                listOf(
                    "challenge=first" to SearchPromptReason.INITIAL,
                    "challenge=first" to SearchPromptReason.INITIAL,
                    "challenge=next" to SearchPromptReason.RETRY
                ),
                prompted
            )
            assertTrue(site.requests[2].query!!.startsWith("challenge=first&refresh="))
            assertEquals(listOf("first", "next"), submitted.map { it["search_challenge"] })
            assertEquals(listOf("abc", "Ab12"), submitted.map { it["search_code"] })
        }
    }

    @Test
    fun earlyRecheckKeepsTheNewCookieWhenTheOldOneExpiresDuringInput() = runBlocking {
        assertRecheckCookies(at = 1_790_000, replacement = "new")
    }

    @Test
    fun earlyRecheckWithoutAReplacementDropsTheRejectedCookie() = runBlocking {
        assertRecheckCookies(at = 60_000, replacement = null)
    }

    private suspend fun assertRecheckCookies(at: Long, replacement: String?) {
        var now = 0L
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "image", "image/png")
                exchange.requestMethod == "POST" || exchange.requestURI.query == "searchkey=Next" ->
                    exchange.respond(200, searchPage(listOf("7")))
                exchange.requestURI.query == "searchkey=Recheck" -> exchange.challenge(cookie = replacement)
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { _, _ ->
                now += 15_000
                SearchAnswer.Submit("A111")
            }, nowMillis = { now })
            client.loadSearchPage(LinovelibUrls.search(site.host, "First"))
            now = at
            val before = site.requests.size
            client.loadSearchPage(LinovelibUrls.search(site.host, "Recheck"))
            client.loadSearchPage(LinovelibUrls.search(site.host, "Next"))
            val cookies = site.requests.drop(before).map { it.cookies[COOKIE] }
            assertEquals(listOf("pending", replacement, replacement, replacement), cookies)
        }
    }

    @Test
    fun aFailedRedirectCannotRestoreACookieDeletedByTheServer() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "image", "image/png")
                exchange.requestMethod == "POST" || exchange.requestURI.query == "searchkey=Next" ->
                    exchange.respond(200, searchPage(listOf("7")))
                exchange.requestURI.query == "searchkey=Expired" -> {
                    exchange.responseHeaders.add("Set-Cookie", "$COOKIE=; Max-Age=0; Path=/")
                    exchange.responseHeaders.add("Location", "/missing")
                    exchange.respond(302)
                }
                exchange.requestURI.path == "/missing" -> exchange.respond(404)
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { _, _ -> SearchAnswer.Submit("A111") })
            client.loadSearchPage(LinovelibUrls.search(site.host, "First"))
            assertTrue(runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Expired")) }.isFailure)
            client.loadSearchPage(LinovelibUrls.search(site.host, "Next"))
            assertTrue(site.requests.last().cookies.isEmpty())
        }
    }

    @Test
    fun cancellingAnEarlyRecheckDiscardsThePreviousVerification() = runBlocking {
        var prompts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "image", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, searchPage(listOf("7")))
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { _, _ ->
                if (++prompts == 1) SearchAnswer.Submit("A111") else SearchAnswer.Cancel
            })
            client.loadSearchPage(LinovelibUrls.search(site.host, "A"))
            repeat(2) { index ->
                val before = site.requests.size
                val failure = runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "B")) }.exceptionOrNull()
                assertTrue(failure is SearchVerificationCancelled)
                assertEquals(index == 0, COOKIE in site.requests[before].cookies)
                assertEquals(before + 2, site.requests.size)
            }
        }
    }

    @Test
    fun concurrentKeywordsShareOneVerificationAndDoNotBlockOtherPages() = runBlocking {
        val shown = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        var prompts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/normal" -> exchange.respond(200, "ordinary")
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "picture", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, searchPage(listOf("1")))
                exchange.requestHeaders.getFirst("Cookie") == "$COOKIE=pending" ->
                    exchange.respond(200, searchPage(listOf("2")))
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { _, _ ->
                prompts++
                shown.complete(Unit)
                proceed.await()
                SearchAnswer.Submit("1234")
            })
            withTimeout(5_000) {
                val first = async { client.loadSearchPage(LinovelibUrls.search(site.host, "First")) }
                shown.await()
                val second = async { client.loadSearchPage(LinovelibUrls.search(site.host, "Second")) }
                assertEquals("ordinary", client.loadHtml("${site.host}/normal"))
                assertTrue(site.requests.last().cookies.isEmpty())
                proceed.complete(Unit)
                assertEquals(searchPage(listOf("1")), first.await().html)
                assertEquals(searchPage(listOf("2")), second.await().html)
            }
            assertEquals(1, prompts)
            assertEquals("searchkey=Second", site.requests.last().query)
        }
    }

    @Test
    fun captchaSubmissionsAreNeverReplayedAndCredentialsDoNotEnterDiagnostics() = runBlocking {
        for (status in listOf(429, 503, 307)) {
            val events = mutableListOf<String>()
            val diagnostics = LinovelibDiagnostics { _, _, text, failure ->
                events += text + failure?.stackTraceToString().orEmpty()
            }
            LinovelibHttpTestSite { exchange ->
                when {
                    exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "image", "image/png")
                    exchange.requestMethod == "POST" -> {
                        exchange.responseHeaders.add("Location", "/again")
                        exchange.respond(status)
                    }
                    else -> exchange.challenge("not-for-logs")
                }
            }.use { site ->
                val client = site.client(diagnostics, prompt = { _, _ -> SearchAnswer.Submit("T8y6") })
                val result = runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Book")) }
                assertTrue("POST $status", result.isFailure)
                assertEquals(3, site.requests.size)
                assertFalse(client.isOffLineFlow.value)
                assertTrue(events.none { "not-for-logs" in it || "T8y6" in it || COOKIE in it })
            }
        }
    }

    @Test
    fun lastSearchAttemptAndSingleFormSubmissionBothProtectTheNextRequest() = runBlocking {
        for (stage in listOf("page", "image", "form", "redirect")) {
            val time = AtomicLong()
            val steps = CopyOnWriteArrayList<String>()
            val limitedAt = CopyOnWriteArrayList<Long>()
            LinovelibHttpTestSite { exchange ->
                val step = when {
                    exchange.requestMethod == "POST" -> "form"
                    exchange.requestURI.path == "/checkcode.php" -> "image"
                    exchange.requestURI.path == "/result" -> "redirect"
                    exchange.requestURI.path == "/next" -> "next"
                    else -> "page"
                }
                steps += step
                when (step) {
                    stage -> {
                        limitedAt += time.get()
                        exchange.responseHeaders.add("Retry-After", "5")
                        exchange.respond(429)
                    }
                    "page" -> exchange.challenge()
                    "image" -> exchange.respond(200, "image", "image/png")
                    "form" -> {
                        exchange.responseHeaders.add("Location", "/result")
                        exchange.respond(303)
                    }
                    else -> exchange.respond(200, "Next")
                }
            }.use { site ->
                val client = clientWithVirtualClock(site.host, time) { _, _ -> SearchAnswer.Submit("A234") }
                val failure = runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Book")) }.exceptionOrNull()
                assertEquals(429, (failure as? LinovelibHttpStatusException)?.statusCode)
                assertEquals("Next", client.loadHtml("${site.host}/next"))
                val expected = when (stage) {
                    "page" -> listOf("page", "page", "next")
                    "image" -> listOf("page", "image", "image", "next")
                    "form" -> listOf("page", "image", "form", "next")
                    else -> listOf("page", "image", "form", "redirect", "redirect", "next")
                }
                assertEquals(expected, steps)
                if (stage != "form") assertEquals(5_000L, limitedAt.last() - limitedAt.first())
                assertEquals(5_000L, time.get() - limitedAt.last())
            }
        }
    }

    @Test
    fun verificationFollowsTheServerCookieLifetimeAndDeletion() = runBlocking {
        val lifetimes = mapOf(
            "Max-Age=-100" to 0L,
            "Max-Age=-1" to 0L,
            "Max-Age=0" to 0L,
            "Expires=Wed, 01 Jan 2020 00:00:00 GMT" to 0L,
            "Max-Age=9" to 9_000L,
            "Max-Age=3600" to 3_600_000L,
            "HttpOnly" to null,
            "Max-Age=${Long.MAX_VALUE}" to null
        )
        for ((attribute, lifetimeMillis) in lifetimes) {
            var now = 100_000L
            var asked = 0
            LinovelibHttpTestSite { exchange ->
                when {
                    exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "image", "image/png")
                    exchange.requestMethod == "POST" -> {
                        exchange.responseHeaders.add("Set-Cookie", "$COOKIE=valid; $attribute; Path=/")
                        exchange.respond(200, searchPage(listOf("7")))
                    }
                    exchange.requestHeaders.getFirst("Cookie") == "$COOKIE=valid" ->
                        exchange.respond(200, searchPage(listOf("8")))
                    else -> exchange.challenge()
                }
            }.use { site ->
                val client = site.client(prompt = { _, _ ->
                    asked++
                    SearchAnswer.Submit("a234")
                }, nowMillis = { now })
                client.loadSearchPage(LinovelibUrls.search(site.host, "Verify"))
                if (lifetimeMillis != 0L) {
                    now += lifetimeMillis?.minus(1) ?: 86_400_000L
                    client.loadSearchPage(LinovelibUrls.search(site.host, "Before"))
                    assertEquals(attribute, "valid", site.requests.last().cookies[COOKIE])
                    if (lifetimeMillis == null) return@use
                    now++
                }
                val before = site.requests.size
                client.loadSearchPage(LinovelibUrls.search(site.host, "Again"))
                assertEquals(attribute, 2, asked)
                assertTrue(attribute, site.requests[before].cookies.isEmpty())
            }
        }
    }

    @Test
    fun aRetryAfterExpiryCannotCarryOrRenewVerification() = runBlocking {
        val now = AtomicLong(0)
        var retries = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "image", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, searchPage(listOf("7")))
                exchange.requestURI.query == "searchkey=Later" && retries++ == 0 -> {
                    now.set(1_800_000)
                    exchange.respond(503)
                }
                exchange.requestURI.query == "searchkey=Later" -> {
                    exchange.responseHeaders.add("Set-Cookie", "$COOKIE=unverified; Max-Age=60; Path=/")
                    exchange.respond(200, searchPage(listOf("8")))
                }
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = { _, _ -> SearchAnswer.Submit("A234") }, nowMillis = now::get)
            client.loadSearchPage(LinovelibUrls.search(site.host, "First"))
            now.set(1_799_999)
            client.loadSearchPage(LinovelibUrls.search(site.host, "Later"))
            assertEquals(mapOf(COOKIE to "pending"), site.requests[3].cookies)
            assertTrue(site.requests.last().cookies.isEmpty())
            val next = site.requests.size
            client.loadSearchPage(LinovelibUrls.search(site.host, "Next"))
            assertTrue(site.requests[next].cookies.isEmpty())
        }
    }

    @Test
    fun aKeywordMatchingTheHiddenFieldNameIsStillAValidResult() = runBlocking {
        val page = "<title>search_challenge</title>" + searchPage(listOf("9"))
        LinovelibHttpTestSite { it.respond(200, page) }.use { site ->
            val client = site.client()
            assertEquals(page, client.loadSearchPage(LinovelibUrls.search(site.host, "search_challenge")).html)
            assertEquals(1, site.requests.size)
        }
    }

    @Test
    fun verificationCannotSendCookiesOrInputToAnotherOrigin() = runBlocking {
        LinovelibHttpTestSite { it.respond(200, "Other host") }.use { other ->
            for (entry in listOf("image", "action", "redirect", "page")) {
                LinovelibHttpTestSite { exchange ->
                    when (entry) {
                        "image" -> exchange.challenge(picture = "${other.host}/checkcode.php")
                        "action" -> exchange.challenge(action = "${other.host}/search.html")
                        else -> {
                            exchange.responseHeaders.add("Location", "${other.host}/novel/1.html")
                            exchange.respond(302)
                        }
                    }
                }.use { site ->
                    var prompted = false
                    val client = site.client(prompt = { _, _ -> prompted = true; SearchAnswer.Cancel })
                    val host = if (entry == "page") other.host else site.host
                    val failure = runCatching { client.loadSearchPage(LinovelibUrls.search(host, "Book")) }.exceptionOrNull()
                    assertTrue(entry, failure is IllegalArgumentException)
                    assertFalse(prompted)
                    assertTrue(other.requests.isEmpty())
                    assertFalse(client.isOffLineFlow.value)
                }
            }
        }
    }

    @Test
    fun searchPromptMessagesPreserveExistingCopyAndAddAutoRejectedMessage() {
        assertEquals(
            "验证通过后自动继续搜索，免验证时长由原站决定。",
            searchPromptMessage(SearchPromptReason.INITIAL)
        )
        assertEquals(
            "验证未通过，请按新图重新输入。",
            searchPromptMessage(SearchPromptReason.RETRY)
        )
        assertEquals(
            "自动识别未通过，请按新图手动输入。",
            searchPromptMessage(SearchPromptReason.AUTO_REJECTED)
        )
    }

    @Test
    fun autoRecognitionSubmitsOnceWithoutPromptingReusesCookieAndKeepsLogsClean() = runBlocking {
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, text, failure ->
            events += text + failure?.stackTraceToString().orEmpty()
        }
        val submissions = mutableListOf<Map<String, String>>()
        var prompts = 0
        var recognizedCalls = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "secret-image", "image/png")
                exchange.requestMethod == "POST" -> {
                    submissions += exchange.postFields()
                    exchange.responseHeaders.add("Set-Cookie", "$COOKIE=verified-auto; Max-Age=60; Path=/; HttpOnly")
                    exchange.respond(200, searchPage(listOf("321")))
                }
                exchange.requestHeaders.getFirst("Cookie").orEmpty().contains("$COOKIE=verified-auto") ->
                    exchange.respond(200, searchPage(listOf("654")))
                else -> exchange.challenge("secret-challenge")
            }
        }.use { site ->
            val client = site.client(
                diagnostics = diagnostics,
                prompt = { _, _ ->
                    prompts++
                    SearchAnswer.Cancel
                },
                captchaRecognizer = { bytes ->
                    recognizedCalls++
                    assertEquals("secret-image", bytes.decodeToString())
                    "a9b2"
                }
            )
            val first = client.loadSearchPage(LinovelibUrls.search(site.host, "First"))
            val second = client.loadSearchPage(LinovelibUrls.search(site.host, "Second"))

            assertEquals(searchPage(listOf("321")), first.html)
            assertEquals(searchPage(listOf("654")), second.html)
            assertEquals(0, prompts)
            assertEquals(1, recognizedCalls)
            assertEquals(1, submissions.size)
            assertEquals("a9b2", submissions.single()["search_code"])
            assertEquals(mapOf(COOKIE to "verified-auto"), site.requests.last().cookies)
            assertTrue(events.any { "SEARCH_CAPTCHA_AUTO outcome=matched elapsedMs=" in it })
            assertTrue(events.none {
                "a9b2" in it || "secret-image" in it || "secret-challenge" in it || COOKIE in it || "verified-auto" in it
            })
        }
    }

    @Test
    fun autoRecognitionSucceedsWhenPromptIsNull() = runBlocking {
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, searchPage(listOf("55")))
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(prompt = null, captchaRecognizer = { "k7m2" })
            val page = client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            assertEquals(searchPage(listOf("55")), page.html)
            assertEquals(3, site.requests.size)
        }
    }

    @Test
    fun autoRejectionPromptsWithAutoRejectedMessageAndDoesNotReinvokeRecognizer() = runBlocking {
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, text, failure ->
            events += text + failure?.stackTraceToString().orEmpty()
        }
        val prompted = mutableListOf<Pair<String, SearchPromptReason>>()
        var recognizerCalls = 0
        var posts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" ->
                    exchange.respond(200, exchange.requestURI.query.orEmpty(), "image/png")
                exchange.requestMethod == "POST" -> {
                    if (++posts == 1) exchange.challenge("second")
                    else exchange.respond(200, searchPage(listOf("88")))
                }
                else -> exchange.challenge("first")
            }
        }.use { site ->
            val client = site.client(
                diagnostics = diagnostics,
                prompt = { image, reason ->
                    prompted += image.decodeToString() to reason
                    SearchAnswer.Submit("9999")
                },
                captchaRecognizer = {
                    recognizerCalls++
                    "a1b2"
                }
            )
            val page = client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            assertEquals(searchPage(listOf("88")), page.html)
            assertEquals(1, recognizerCalls)
            assertEquals(listOf("challenge=second" to SearchPromptReason.AUTO_REJECTED), prompted)
            assertTrue(events.any { "SEARCH_CAPTCHA_AUTO outcome=matched" in it })
            assertTrue(events.any { it == "SEARCH_CAPTCHA_AUTO outcome=rejected" })
            assertTrue(events.none { "outcome=disabled" in it })
        }
    }

    @Test
    fun autoRejectionDisablesAutoRecognitionUntilReload() = runBlocking {
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, text, failure ->
            events += text + failure?.stackTraceToString().orEmpty()
        }
        val prompted = mutableListOf<SearchPromptReason>()
        var recognizerCalls = 0
        var postCount = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> {
                    postCount++
                    // Reject auto POST #1; accept manual POSTs #2 and #3.
                    if (postCount == 1) exchange.challenge("retry-1")
                    else exchange.respond(200, searchPage(listOf("$postCount")))
                }
                else -> exchange.challenge("init-$postCount", cookie = null)
            }
        }.use { site ->
            val client = site.client(
                diagnostics = diagnostics,
                prompt = { _, reason ->
                    prompted += reason
                    if (prompted.size == 2) SearchAnswer.Refresh else SearchAnswer.Submit("1234")
                },
                captchaRecognizer = {
                    recognizerCalls++
                    "abcd"
                }
            )
            client.loadSearchPage(LinovelibUrls.search(site.host, "One"))
            client.loadSearchPage(LinovelibUrls.search(site.host, "Two"))

            assertEquals(1, recognizerCalls)
            assertEquals(
                listOf(
                    SearchPromptReason.AUTO_REJECTED,
                    SearchPromptReason.INITIAL,
                    SearchPromptReason.INITIAL
                ),
                prompted
            )
            assertEquals(1, events.count { it == "SEARCH_CAPTCHA_AUTO outcome=rejected" })
            assertEquals(1, events.count { it == "SEARCH_CAPTCHA_AUTO outcome=disabled" })
        }
    }

    @Test
    fun localMissInvalidOutputAndErrorFallbackToInitialPromptWithoutTrippingBreakerOrLeakingMessage() = runBlocking {
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, text, failure ->
            events += text + failure?.stackTraceToString().orEmpty()
        }
        var calls = 0
        val prompted = mutableListOf<Pair<String, SearchPromptReason>>()
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "same-bytes", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, searchPage(listOf("$calls")))
                else -> exchange.challenge("c-$calls", cookie = null)
            }
        }.use { site ->
            val client = site.client(
                diagnostics = diagnostics,
                prompt = { bytes, reason ->
                    prompted += bytes.decodeToString() to reason
                    SearchAnswer.Submit("7777")
                },
                captchaRecognizer = {
                    when (++calls) {
                        1 -> null
                        2 -> "bad!"
                        3 -> throw IllegalStateException("do-not-log-this-secret-message")
                        else -> "z9x8"
                    }
                }
            )
            repeat(4) { idx ->
                val before = site.requests.size
                client.loadSearchPage(LinovelibUrls.search(site.host, "Q$idx"))
                // Each load fetches GET search, GET captcha, POST search (no extra image request on fallback).
                assertEquals(before + 3, site.requests.size)
            }

            assertEquals(4, calls)
            assertEquals(
                listOf(
                    "same-bytes" to SearchPromptReason.INITIAL,
                    "same-bytes" to SearchPromptReason.INITIAL,
                    "same-bytes" to SearchPromptReason.INITIAL
                ),
                prompted
            )
            assertEquals(2, events.count { "SEARCH_CAPTCHA_AUTO outcome=miss elapsedMs=" in it })
            assertEquals(1, events.count {
                "SEARCH_CAPTCHA_AUTO outcome=error elapsedMs=" in it && "reason=IllegalStateException" in it
            })
            assertEquals(1, events.count { "SEARCH_CAPTCHA_AUTO outcome=matched elapsedMs=" in it })
            assertTrue(events.none { "do-not-log-this-secret-message" in it || "outcome=disabled" in it })
        }
    }

    @Test
    fun refreshAfterInitialAutoMissStaysPurelyManual() = runBlocking {
        var recognizerCalls = 0
        var prompts = 0
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> exchange.respond(200, searchPage(listOf("19")))
                else -> exchange.challenge()
            }
        }.use { site ->
            val client = site.client(
                prompt = { _, reason ->
                    assertEquals(SearchPromptReason.INITIAL, reason)
                    if (++prompts == 1) SearchAnswer.Refresh else SearchAnswer.Submit("5678")
                },
                captchaRecognizer = {
                    recognizerCalls++
                    null
                }
            )
            val page = client.loadSearchPage(LinovelibUrls.search(site.host, "Book"))
            assertEquals(searchPage(listOf("19")), page.html)
            assertEquals(1, recognizerCalls)
            assertEquals(2, prompts)
        }
    }

    @Test
    fun autoPostFailuresOn429503And307FailDirectlyWithoutReplayOrManualFallback() = runBlocking {
        for (status in listOf(429, 503, 307)) {
            val events = mutableListOf<String>()
            val diagnostics = LinovelibDiagnostics { _, _, text, failure ->
                events += text + failure?.stackTraceToString().orEmpty()
            }
            var prompted = false
            LinovelibHttpTestSite { exchange ->
                when {
                    exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                    exchange.requestMethod == "POST" -> {
                        exchange.responseHeaders.add("Location", "/again")
                        exchange.respond(status)
                    }
                    else -> exchange.challenge("hidden-challenge")
                }
            }.use { site ->
                val client = site.client(
                    diagnostics = diagnostics,
                    prompt = { _, _ ->
                        prompted = true
                        SearchAnswer.Submit("0000")
                    },
                    captchaRecognizer = { "m4n5" }
                )
                val result = runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Book")) }
                assertTrue("Auto POST $status", result.isFailure)
                assertFalse("Auto POST $status should not prompt", prompted)
                assertEquals(3, site.requests.size)
                assertFalse(client.isOffLineFlow.value)
                assertTrue(events.none { "hidden-challenge" in it || "m4n5" in it || COOKIE in it })
            }
        }
    }

    @Test
    fun autoRejectionWithNullPromptSkipsUnusedCaptchaImageFetches() = runBlocking {
        val events = mutableListOf<String>()
        val diagnostics = LinovelibDiagnostics { _, _, text, _ -> events += text }
        LinovelibHttpTestSite { exchange ->
            when {
                exchange.requestURI.path == "/checkcode.php" -> exchange.respond(200, "img", "image/png")
                exchange.requestMethod == "POST" -> exchange.challenge("second", cookie = null)
                else -> exchange.challenge("first", cookie = null)
            }
        }.use { site ->
            var recognizerCalls = 0
            val client = site.client(
                diagnostics = diagnostics,
                prompt = null,
                captchaRecognizer = {
                    recognizerCalls++
                    "a1b2"
                }
            )
            assertTrue(runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "One")) }.isFailure)
            assertEquals(1, recognizerCalls)
            assertEquals(1, site.requests.count { it.path == "/checkcode.php" })
            assertTrue(events.any { it == "SEARCH_CAPTCHA_AUTO outcome=rejected" })

            assertTrue(runCatching { client.loadSearchPage(LinovelibUrls.search(site.host, "Two")) }.isFailure)
            assertEquals(1, recognizerCalls)
            assertEquals(1, site.requests.count { it.path == "/checkcode.php" })
            assertTrue(events.any { it == "SEARCH_CAPTCHA_AUTO outcome=disabled" })
        }
    }

    private fun HttpExchange.challenge(
        id: String = "first", action: String = "", picture: String = "/checkcode.php?challenge=$id",
        cookie: String? = "pending"
    ) {
        if (cookie != null) responseHeaders.add("Set-Cookie", "$COOKIE=$cookie; Max-Age=1800; Path=/; HttpOnly")
        respond(200, """
            <main><h1>搜索验证</h1><form method="post" action="$action">
              <input type="hidden" name="searchkey" value="川原 礫&amp;+">
              <input type="hidden" name="searchtype" value="all">
              <input type="hidden" name="search_challenge" value="$id">
              <input name="search_code" maxlength="4">
              <img id="search-captcha" src="$picture">
            </form></main>
        """.trimIndent())
    }

    private fun HttpExchange.postFields() = requestBody.bufferedReader().readText().split("&").associate {
        it.substringBefore("=") to URLDecoder.decode(it.substringAfter("="), "UTF-8")
    }

    private companion object {
        const val COOKIE = "jieqiSearchVerified_article"
    }
}

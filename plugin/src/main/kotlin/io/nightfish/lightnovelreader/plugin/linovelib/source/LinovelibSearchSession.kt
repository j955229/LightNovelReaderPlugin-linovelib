package io.nightfish.lightnovelreader.plugin.linovelib.source

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.HttpCookie
import java.net.URI

internal fun URI.hasSameSearchOrigin(other: URI): Boolean =
    scheme == other.scheme && rawAuthority == other.rawAuthority

internal class VerificationCookie(val value: String, val expiresAt: Long)

private val EXPLICIT_COOKIE_EXPIRY = Regex("""(?i);\s*(?:max-age|expires)\s*=""")

internal fun parseVerificationCookie(header: String, nowMillis: Long): VerificationCookie? {
    val cookie = HttpCookie.parse(header).firstOrNull() ?: return null
    if (cookie.value.isNullOrBlank()) return null
    val age = cookie.maxAge
    val expiresAt = when {
        // Android 上过期的 Expires 也可能是负数，只有未指定期限才是会话 Cookie。
        age == -1L && !EXPLICIT_COOKIE_EXPIRY.containsMatchIn(header) -> Long.MAX_VALUE
        age <= 0 -> return null
        age > (Long.MAX_VALUE - nowMillis) / 1_000 -> Long.MAX_VALUE
        else -> nowMillis + age * 1_000
    }
    return VerificationCookie(cookie.value, expiresAt)
}

internal fun refreshedCaptchaImageUri(
    original: URI,
    timestampMillis: Long = System.currentTimeMillis()
): URI {
    val base = original.toString().substringBefore("&refresh=")
    val separator = if ('?' in base) '&' else '?'
    return URI("$base${separator}refresh=$timestampMillis")
}

internal enum class SearchPromptReason {
    INITIAL,
    RETRY,
    AUTO_REJECTED
}

internal fun interface LinovelibSearchPrompt {
    suspend fun ask(image: ByteArray, reason: SearchPromptReason): SearchAnswer
}

internal sealed interface SearchAnswer {
    class Submit(rawCode: String) : SearchAnswer {
        val code = rawCode.filterNot { it.isWhitespace() }
    }

    object Refresh : SearchAnswer
    object Cancel : SearchAnswer
}

internal class SearchVerificationCancelled : Exception()

internal enum class VerificationRequestKind {
    SEARCH,
    READER
}

internal class VerificationRequest(
    val kind: VerificationRequestKind,
    val url: String,
    val referrer: String,
    val cookies: () -> Map<String, String>,
    val form: Map<String, String>? = null,
    val image: Boolean = false,
    val removedCookies: () -> Set<String> = { emptySet() }
)

/** 只有搜索共用验证状态。等待用户输入时不占用正文、目录等请求的网络队列。 */
internal class LinovelibSearchSession(
    private val host: String,
    private val prompt: LinovelibSearchPrompt?,
    private val nowMillis: () -> Long,
    captchaRecognizer: ((ByteArray) -> String?)? = null,
    private val diagnostics: LinovelibDiagnostics = LinovelibDiagnostics { _, _, _, _ -> },
    private val request: suspend (VerificationRequest) -> LinovelibHttpResponse
) {
    private val origin = URI(host)
    private val parser = LinovelibHtmlParser(host)
    private val searches = LinovelibRequestCoordinator(refillIntervalMillis = 0)
    private class ChallengeForm(val fields: Map<String, String>, val imageUrl: URI)
    private class ChallengeSubmission(val fields: Map<String, String>, val automatic: Boolean)
    private var verified: VerificationCookie? = null
    private val auto = LinovelibCaptchaAuto(captchaRecognizer, AUTO_EVENT, diagnostics)

    suspend fun load(url: String): LinovelibHtmlResponse = searches.execute {
        val session = PageCookies()
        var response = fetch(trusted(URI(url)), session)
        var submitted = false
        var lastSubmissionAuto = false
        while (true) {
            val form = verificationForm(response) ?: break
            // 原站在展示题目时也会下发同名 Cookie，不能以它的存在判断验证通过。
            verified = null
            val page = URI(response.finalUrl)
            val challenge = parseChallenge(page, form)
            if (lastSubmissionAuto) auto.onAutoSubmissionRejected()
            val promptReason = when {
                !submitted -> SearchPromptReason.INITIAL
                lastSubmissionAuto -> SearchPromptReason.AUTO_REJECTED
                else -> SearchPromptReason.RETRY
            }
            val submission = answer(page, challenge, session, promptReason)
            response = fetch(page, session, submission.fields)
            submitted = true
            lastSubmissionAuto = submission.automatic
        }
        if (submitted && isSearchResult(response)) {
            verified = session.verification
        }
        response
    }

    private fun isSearchResult(response: LinovelibHtmlResponse): Boolean =
        parser.bookIdFromUrl(response.finalUrl) != null ||
            response.listPage(parser) != null

    private fun verificationForm(response: LinovelibHtmlResponse): Element? {
        if (!response.html.contains("search_challenge")) return null
        return Jsoup.parse(response.html, response.finalUrl)
            .selectFirst("form:has(input[name=search_challenge])")
    }

    private fun parseChallenge(page: URI, form: Element): ChallengeForm {
        require(form.attr("method").equals("post", ignoreCase = true))
        require(form.attr("action").isBlank() || page.resolve(form.attr("action")) == page)
        require(form.selectFirst("input[name=search_code]") != null)
        val fields = listOf("searchkey", "searchtype", "search_challenge").associateWith { name ->
            requireNotNull(form.selectFirst("input[type=hidden][name=$name]")).attr("value")
        }
        val source = requireNotNull(form.selectFirst("img#search-captcha[src]")).attr("src")
        val original = trusted(page.resolve(source))
        require(original.path == "/checkcode.php")
        return ChallengeForm(fields, original)
    }

    private suspend fun answer(
        page: URI,
        challenge: ChallengeForm,
        session: PageCookies,
        promptReason: SearchPromptReason
    ): ChallengeSubmission {
        val original = challenge.imageUrl
        var imageUrl = original
        val isInitial = promptReason == SearchPromptReason.INITIAL
        // 每次 load 只在首次挑战的首图尝试一次自动识别；本地失败或被拒后，
        // 同一轮的手动换图与重试都保持纯手动，直到下一次首次挑战。
        var tryAuto = isInitial && auto.isConfigured
        while (true) {
            if (prompt == null && (!tryAuto || auto.recordDisabledIfNeeded())) {
                error("Search verification unavailable")
            }
            val image = session.send(imageUrl, page.toString(), image = true).raw
            require(image.statusCode == 200 && image.contentType?.startsWith("image/", ignoreCase = true) == true)
            val imageBytes = image.bodyAsBytes()
            if (tryAuto) {
                tryAuto = false
                val recognized = auto.attempt(imageBytes)
                if (recognized != null) {
                    return ChallengeSubmission(
                        fields = challenge.fields + ("search_code" to recognized),
                        automatic = true
                    )
                }
            }

            val manualPrompt = checkNotNull(prompt) { "Search verification unavailable" }
            when (val answer = manualPrompt.ask(imageBytes, promptReason)) {
                SearchAnswer.Cancel -> throw SearchVerificationCancelled()
                SearchAnswer.Refresh -> {
                    imageUrl = refreshedCaptchaImageUri(original)
                }
                is SearchAnswer.Submit -> return ChallengeSubmission(
                    fields = challenge.fields + ("search_code" to answer.code),
                    automatic = false
                )
            }
        }
    }

    private suspend fun fetch(
        page: URI, session: PageCookies, form: Map<String, String>? = null
    ): LinovelibHtmlResponse {
        var response = session.send(page, if (form == null) "$host/" else page.toString(), form)
        // 跳转前检查目标站点。即使服务器要求保留 POST，也不重复发送用户输入。
        var redirects = 0
        while (response.raw.statusCode in 300..399) {
            val current = response.raw
            val location = current.header("Location") ?: break
            require(++redirects <= 5) { "Too many search redirects" }
            if (current.method == LinovelibHttpMethod.POST) require(current.statusCode in 301..303)
            val target = trusted(current.url.toURI().resolve(location))
            response = session.send(target, "$host/")
        }
        return LinovelibHtmlResponse(response.raw.url.toString(), response.html)
    }

    private fun trusted(uri: URI): URI {
        require(uri.hasSameSearchOrigin(origin))
        return uri
    }

    private inner class PageCookies {
        private val temporary = mutableMapOf<String, String>()
        var verification: VerificationCookie? = null
            private set

        private fun cookies(): Map<String, String> {
            val active = verified ?: verification ?: return temporary
            if (active.expiresAt <= nowMillis()) {
                verified = null
                verification = null
                return temporary
            }
            return temporary + (COOKIE to active.value)
        }

        suspend fun send(
            uri: URI, referrer: String, form: Map<String, String>? = null, image: Boolean = false
        ): LinovelibHttpResponse {
            val response = request(
                VerificationRequest(VerificationRequestKind.SEARCH, uri.toString(), referrer, ::cookies, form, image)
            )
            response.raw.applyCookiesTo(temporary, exclude = COOKIE)
            for (header in response.raw.headers("Set-Cookie")) {
                if (header.substringBefore('=').trim() != COOKIE) continue
                verification = parseVerificationCookie(header, nowMillis())
                // 已通过验证时跟随原站更新或撤销，新验证仍需等提交成功。
                if (verified != null) verified = verification
            }
            return response
        }
    }

    private companion object {
        const val COOKIE = "jieqiSearchVerified_article"
        const val AUTO_EVENT = "SEARCH_CAPTCHA_AUTO"
    }
}

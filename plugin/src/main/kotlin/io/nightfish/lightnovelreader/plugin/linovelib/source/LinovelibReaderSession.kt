package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URI
import java.util.IdentityHashMap

internal const val READER_VERIFICATION_COOKIE = "jieqiReaderVerified"

internal data class ReaderChapterKey(
    val bookId: String,
    val chapterId: String
) {
    internal fun normalized(): ReaderChapterKey {
        val normalizedChapterId = LinovelibChapterIds.forWebsite(chapterId)
        return if (normalizedChapterId == chapterId) this else copy(chapterId = normalizedChapterId)
    }
}

internal class ReaderVerificationCancelled(
    val suppressed: Boolean = false
) : Exception("Linovelib reader verification cancelled")

internal class ReaderVerificationRequiredException(url: String) :
    IllegalStateException("Linovelib reader verification required: $url")

/**
 * 处理正文章节的人机阅读验证（module=reader）。先按共享规则尝试一次本地自动识别，
 * 未命中或已停用时用同一张图走人工弹窗；等待用户输入期间不占用普通 HTTP 请求队列，
 * 多章并发撞上验证时串行复用同一份验证结果。
 */
internal class LinovelibReaderSession(
    private val host: String,
    private val prompt: LinovelibSearchPrompt?,
    private val nowMillis: () -> Long,
    captchaRecognizer: ((ByteArray) -> String?)? = null,
    private val diagnostics: LinovelibDiagnostics = LinovelibDiagnostics { _, _, _, _ -> },
    private val fetchChapter: suspend (url: String, previousAttempts: Int) -> LinovelibHttpResponse,
    private val sendVerification: suspend (VerificationRequest) -> LinovelibHttpResponse
) {
    private val origin = URI(host)
    private val verifications = LinovelibRequestCoordinator(refillIntervalMillis = 0)
    private val stateLock = Any()
    private val auto = LinovelibCaptchaAuto(captchaRecognizer, EVENT, diagnostics)

    private class Submission(val fields: Map<String, String>, val automatic: Boolean)
    private class ChallengeForm(
        val submitUrl: URI,
        val fields: Map<String, String>,
        val imageUrl: URI
    )

    private class CancelledOwnerEntry {
        val chapters = mutableSetOf<ReaderChapterKey>()
        var completionHandle: DisposableHandle? = null
    }

    private var verified: VerificationCookie? = null
    private var verificationGeneration = 0L
    private var cancelGeneration = 0L
    private var lifecycleGeneration = 0L
    private val cancelledByOwner = IdentityHashMap<Job, CancelledOwnerEntry>()

    fun activeCookie(): Map<String, String> = synchronized(stateLock) {
        val current = activeVerificationLocked() ?: return emptyMap()
        mapOf(READER_VERIFICATION_COOKIE to current.value)
    }

    fun isCancelledFor(owner: Job?, chapter: ReaderChapterKey?): Boolean {
        if (owner == null || chapter == null) return false
        val normalized = chapter.normalized()
        return synchronized(stateLock) {
            isCancelledForLocked(owner, normalized)
        }
    }

    fun clearCancelledOwners() {
        val handles = synchronized(stateLock) {
            lifecycleGeneration++
            clearCancelledOwnersLocked()
        }
        handles.forEach(DisposableHandle::dispose)
    }

    internal fun cancelledOwnerCount(): Int = synchronized(stateLock) { cancelledByOwner.size }

    internal fun hasCancelledOwner(owner: Job): Boolean = synchronized(stateLock) {
        cancelledByOwner.containsKey(owner)
    }

    suspend fun load(
        url: String,
        previousAttempts: Int = 0,
        requestOwner: Job? = null,
        chapter: ReaderChapterKey? = null
    ): LinovelibHttpResponse =
        loadInternal(
            url = url,
            previousAttempts = previousAttempts,
            allowRetryAfterRefresh = true,
            requestOwner = requestOwner,
            chapter = chapter?.normalized()
        )

    private suspend fun loadInternal(
        url: String,
        previousAttempts: Int,
        allowRetryAfterRefresh: Boolean,
        requestOwner: Job?,
        chapter: ReaderChapterKey?
    ): LinovelibHttpResponse {
        if (isCancelledFor(requestOwner, chapter)) {
            diagnostics.info(EVENT, linkedMapOf("outcome" to "suppressed"))
            throw ReaderVerificationCancelled(suppressed = true)
        }
        val (seenGeneration, seenCancelGeneration) = synchronized(stateLock) {
            verificationGeneration to cancelGeneration
        }
        val response = fetchChapter(url, previousAttempts)
        val initialForm = verificationForm(response)
        if (initialForm == null) {
            updateVerifiedFromNormalResponse(response)
            return response
        }

        val verifiedResponse = verifications.execute {
            // 取消只影响在这次取消前就已发起的请求，或同一请求拥有者对同一章节的后续重试。
            val cancelled: Boolean
            val refreshed: Boolean
            synchronized(stateLock) {
                cancelled = cancelGeneration != seenCancelGeneration ||
                    isCancelledForLocked(requestOwner, chapter)
                refreshed = allowRetryAfterRefresh &&
                    verificationGeneration != seenGeneration &&
                    activeVerificationLocked() != null
            }
            if (cancelled) {
                diagnostics.info(EVENT, linkedMapOf("outcome" to "suppressed"))
                throw ReaderVerificationCancelled(suppressed = true)
            }
            if (refreshed) return@execute null
            verifyChallenge(response, initialForm, requestOwner, chapter)
        }
        // 其他章节已完成验证，退出验证队列后再用新凭据请求本页。
        return verifiedResponse ?: loadInternal(
            url = url,
            previousAttempts = previousAttempts,
            allowRetryAfterRefresh = false,
            requestOwner = requestOwner,
            chapter = chapter
        )
    }

    private suspend fun verifyChallenge(
        initialResponse: LinovelibHttpResponse,
        initialForm: Element,
        requestOwner: Job?,
        chapter: ReaderChapterKey?
    ): LinovelibHttpResponse {
        // 原站返回验证页，说明此前缓存的凭据已不被接受。
        synchronized(stateLock) { verified = null }
        if (prompt == null && !auto.isConfigured) {
            diagnostics.info(EVENT, linkedMapOf("outcome" to "unavailable"))
            throw ReaderVerificationRequiredException(initialResponse.finalUrl)
        }

        val session = PageCookies(initialResponse)
        var currentResponse = initialResponse
        var currentForm = initialForm
        var submitted = false
        var lastSubmissionAuto = false
        while (true) {
            val page = trusted(URI(currentResponse.finalUrl))
            val challenge = parseChallenge(page, currentForm)
            if (lastSubmissionAuto) auto.onAutoSubmissionRejected()
            val reason = when {
                !submitted -> SearchPromptReason.INITIAL
                lastSubmissionAuto -> SearchPromptReason.AUTO_REJECTED
                else -> SearchPromptReason.RETRY
            }
            val submission = promptUser(prompt, page, challenge, session, reason, requestOwner, chapter)
            currentResponse = submitAndFollow(challenge.submitUrl, page, session, submission.fields)
            submitted = true
            lastSubmissionAuto = submission.automatic
            val nextForm = verificationForm(currentResponse) ?: break
            currentForm = nextForm
        }
        if (hasChapterContent(currentResponse)) {
            val handles = synchronized(stateLock) {
                verified = session.verification
                verificationGeneration++
                clearCancelledOwnersLocked()
            }
            handles.forEach(DisposableHandle::dispose)
            diagnostics.info(EVENT, linkedMapOf("outcome" to "verified"))
        }
        val totalAttempts = maxOf(initialResponse.attempts, currentResponse.attempts)
        return if (totalAttempts == currentResponse.attempts) {
            currentResponse
        } else {
            LinovelibHttpResponse(currentResponse.raw, currentResponse.html, totalAttempts)
        }
    }

    private suspend fun promptUser(
        manualPrompt: LinovelibSearchPrompt?,
        page: URI,
        challenge: ChallengeForm,
        session: PageCookies,
        reason: SearchPromptReason,
        requestOwner: Job?,
        chapter: ReaderChapterKey?
    ): Submission {
        val original = challenge.imageUrl
        var imageUrl = original
        // 每次验证只在首图尝试一次自动识别；手动换图、手动重试或自动提交被拒后的新图都保持纯手动。
        var tryAuto = reason == SearchPromptReason.INITIAL && auto.isConfigured
        while (true) {
            if (manualPrompt == null && (!tryAuto || auto.recordDisabledIfNeeded())) {
                throw ReaderVerificationRequiredException(page.toString())
            }
            val image = session.send(imageUrl, page.toString(), image = true).raw
            require(image.statusCode == 200 && image.contentType?.startsWith("image/", ignoreCase = true) == true)
            val imageBytes = image.bodyAsBytes()
            if (tryAuto) {
                tryAuto = false
                val recognized = auto.attempt(imageBytes)
                if (recognized != null) {
                    return Submission(challenge.fields + ("search_code" to recognized), automatic = true)
                }
            }
            val prompt = manualPrompt ?: throw ReaderVerificationRequiredException(page.toString())
            val seenLifecycleGeneration = synchronized(stateLock) { lifecycleGeneration }
            val answer = try {
                prompt.ask(imageBytes, reason)
            } catch (_: SearchVerificationCancelled) {
                diagnostics.info(EVENT, linkedMapOf("outcome" to "cancelled"))
                throw ReaderVerificationCancelled()
            }
            when (answer) {
                SearchAnswer.Cancel -> {
                    recordExplicitCancel(requestOwner, chapter, seenLifecycleGeneration)
                    diagnostics.info(EVENT, linkedMapOf("outcome" to "cancelled"))
                    throw ReaderVerificationCancelled()
                }
                SearchAnswer.Refresh -> {
                    imageUrl = refreshedCaptchaImageUri(original)
                }
                is SearchAnswer.Submit -> return Submission(
                    challenge.fields + ("search_code" to answer.code), automatic = false
                )
            }
        }
    }

    private fun isCancelledForLocked(owner: Job?, normalizedChapter: ReaderChapterKey?): Boolean {
        if (owner == null || normalizedChapter == null) return false
        return cancelledByOwner[owner]?.chapters?.contains(normalizedChapter) == true
    }

    private fun clearCancelledOwnersLocked(): List<DisposableHandle> {
        if (cancelledByOwner.isEmpty()) return emptyList()
        val handles = cancelledByOwner.values.mapNotNull { it.completionHandle }
        cancelledByOwner.clear()
        return handles
    }

    private fun recordExplicitCancel(
        owner: Job?,
        normalizedChapter: ReaderChapterKey?,
        seenLifecycleGeneration: Long
    ) {
        var createdEntry: CancelledOwnerEntry? = null
        synchronized(stateLock) {
            if (lifecycleGeneration != seenLifecycleGeneration) return
            cancelGeneration++
            if (owner != null && normalizedChapter != null && !owner.isCompleted) {
                val existing = cancelledByOwner[owner]
                if (existing != null) {
                    existing.chapters += normalizedChapter
                } else {
                    val entry = CancelledOwnerEntry().apply { chapters += normalizedChapter }
                    cancelledByOwner[owner] = entry
                    createdEntry = entry
                }
            }
        }
        val entry = createdEntry ?: return
        val targetOwner = owner ?: return
        val handle = targetOwner.invokeOnCompletion {
            synchronized(stateLock) {
                if (cancelledByOwner[targetOwner] === entry) {
                    cancelledByOwner.remove(targetOwner)
                }
            }
        }
        var disposeHandle = false
        synchronized(stateLock) {
            if (cancelledByOwner[targetOwner] === entry) {
                if (targetOwner.isCompleted) {
                    cancelledByOwner.remove(targetOwner)
                    disposeHandle = true
                } else {
                    entry.completionHandle = handle
                }
            } else {
                disposeHandle = true
            }
        }
        if (disposeHandle) {
            handle.dispose()
        }
    }

    private suspend fun submitAndFollow(
        submitUrl: URI,
        referrerPage: URI,
        session: PageCookies,
        form: Map<String, String>
    ): LinovelibHttpResponse {
        var response = session.send(submitUrl, referrerPage.toString(), form = form)
        var redirects = 0
        while (response.raw.statusCode in 300..399) {
            val current = response.raw
            val location = current.header("Location") ?: break
            require(++redirects <= 5) { "Too many reader verification redirects" }
            if (current.method == LinovelibHttpMethod.POST) {
                require(current.statusCode in 301..303)
            }
            val target = trusted(current.url.toURI().resolve(location))
            response = session.send(target, referrerPage.toString())
        }
        return response
    }

    private fun verificationForm(response: LinovelibHttpResponse): Element? {
        if (!response.html.contains("search_challenge")) return null
        val document = Jsoup.parse(response.html, response.finalUrl)
        if (document.selectFirst("#acontent") != null) return null
        return document.selectFirst("form:has(input[name=search_challenge])")
    }

    private fun hasChapterContent(response: LinovelibHttpResponse): Boolean =
        Jsoup.parse(response.html, response.finalUrl).selectFirst("#acontent") != null

    private fun parseChallenge(page: URI, form: Element): ChallengeForm {
        require(form.attr("method").equals("post", ignoreCase = true))
        val action = form.attr("action").trim()
        val submitUrl = trusted(if (action.isEmpty()) page else page.resolve(action))
        require(form.selectFirst("input[name=search_code]") != null)
        val fields = linkedMapOf<String, String>()
        for (input in form.select("input[type=hidden][name]")) {
            val name = input.attr("name")
            if (name.isNotEmpty()) {
                fields[name] = input.attr("value")
            }
        }
        require(!fields["search_challenge"].isNullOrBlank())
        val source = requireNotNull(form.selectFirst("img#search-captcha[src]")).attr("src")
        val original = trusted(page.resolve(source))
        require(original.path == "/checkcode.php")
        return ChallengeForm(submitUrl, fields, original)
    }

    private fun trusted(uri: URI): URI {
        require(uri.hasSameSearchOrigin(origin))
        return uri
    }

    private fun activeVerificationLocked(): VerificationCookie? {
        val current = verified ?: return null
        if (current.expiresAt <= nowMillis()) {
            verified = null
            return null
        }
        return current
    }

    private fun updateVerifiedFromNormalResponse(response: LinovelibHttpResponse) {
        val headers = response.raw.readerVerificationSetCookies
            .ifEmpty { response.raw.headers("Set-Cookie") }
        if (headers.isEmpty()) return
        synchronized(stateLock) {
            if (verified == null) return
            for (header in headers) {
                if (header.substringBefore('=').trim() != READER_VERIFICATION_COOKIE) continue
                verified = parseVerificationCookie(header, nowMillis())
            }
        }
    }

    private inner class PageCookies(initialResponse: LinovelibHttpResponse) {
        private val temporary = linkedMapOf("night" to "0")
        private val removed = mutableSetOf<String>()
        var verification: VerificationCookie? = null
            private set

        init {
            record(initialResponse)
        }

        fun cookies(): Map<String, String> {
            val active = verification ?: return temporary
            if (active.expiresAt <= nowMillis()) {
                verification = null
                return temporary
            }
            return temporary + (READER_VERIFICATION_COOKIE to active.value)
        }

        fun removedCookies(): Set<String> = removed.toSet()

        suspend fun send(
            uri: URI,
            referrer: String,
            form: Map<String, String>? = null,
            image: Boolean = false
        ): LinovelibHttpResponse {
            val response = sendVerification(
                VerificationRequest(
                    kind = VerificationRequestKind.READER,
                    url = uri.toString(),
                    referrer = referrer,
                    cookies = ::cookies,
                    form = form,
                    image = image,
                    removedCookies = ::removedCookies
                )
            )
            record(response)
            return response
        }

        private fun record(response: LinovelibHttpResponse) {
            response.raw.applyCookiesTo(
                target = temporary,
                exclude = READER_VERIFICATION_COOKIE,
                removed = removed
            )
            val setCookieHeaders = response.raw.readerVerificationSetCookies
                .ifEmpty { response.raw.headers("Set-Cookie") }
            for (header in setCookieHeaders) {
                if (header.substringBefore('=').trim() != READER_VERIFICATION_COOKIE) continue
                verification = parseVerificationCookie(header, nowMillis())
            }
        }
    }

    private companion object {
        const val EVENT = "READER_VERIFICATION"
    }
}

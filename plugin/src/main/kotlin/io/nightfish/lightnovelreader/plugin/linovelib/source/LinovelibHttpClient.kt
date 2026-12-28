package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.URL

internal const val LINOVELIB_CONTENT_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36 EdgA/135.0.0.0"

internal class LinovelibHtmlResponse(val finalUrl: String, val html: String) {
    // 确认验证成功时已解析过的书目，直接交给搜索列表。
    private var parsedList: ParsedListPage? = null

    fun listPage(parser: LinovelibHtmlParser): ParsedListPage? =
        parsedList ?: parser.parseListPage(html, finalUrl)?.also { parsedList = it }
}

internal class LinovelibHttpResponse(
    val raw: LinovelibRawHttpResponse,
    val html: String,
    val attempts: Int
) {
    val finalUrl: String get() = raw.url.toString()

    fun withFinalUrl(url: URL): LinovelibHttpResponse =
        LinovelibHttpResponse(raw.withUrl(url), html, attempts)
}

internal class LinovelibHttpStatusException(
    val statusCode: Int,
    val finalUrl: String,
    val isReaderVerification: Boolean = false,
    val actualFinalUrl: String = finalUrl,
    val cooldownExceeded: Boolean = false
) : IOException("HTTP $statusCode for $finalUrl")

internal class LinovelibHttpClient(
    private val host: String = LinovelibUrls.HOST,
    private val diagnostics: LinovelibDiagnostics = LinovelibDiagnostics(),
    private val requestCoordinator: LinovelibRequestCoordinator = LinovelibRequestCoordinator(),
    searchPrompt: LinovelibSearchPrompt? = null,
    searchNowMillis: () -> Long = System::currentTimeMillis,
    searchCaptchaRecognizer: ((ByteArray) -> String?)? = null,
    readerPrompt: LinovelibSearchPrompt? = null,
    readerCaptchaRecognizer: ((ByteArray) -> String?)? = null,
    readerNowMillis: () -> Long = searchNowMillis,
    private val requestTimeoutMillis: Long = DEFAULT_REQUEST_TIMEOUT_MILLIS
) {
    init {
        require(requestTimeoutMillis > 0L) { "requestTimeoutMillis must be positive" }
    }

    // Until a request confirms availability, let API 3 hosts show their loading state.
    private val offlineStateFlow = MutableStateFlow(false)
    val isOffLineFlow: StateFlow<Boolean> = offlineStateFlow.asStateFlow()
    private val stateLock = Any()
    private val sessionCookies = mutableMapOf<String, String>()
    private val parser = LinovelibHtmlParser(host)
    private val transport = LinovelibHttpTransport(
        host = host,
        requestTimeoutMillis = requestTimeoutMillis,
        maxCooldownWaitMillis = requestCoordinator.maxWaitMillis
    )
    private val homepage = LinovelibSharedPage<Result<List<ParsedExploreRow>>>(
        cacheMillis = LinovelibDataSourceConfiguration.exploreTabCacheMillis,
        accepts = { parsed ->
            parsed.getOrNull().orEmpty().any { it.title in LinovelibDataSourceConfiguration.recommendationTitles }
        }
    )

    suspend fun checkOffline(): Boolean = checkHomepage(allowCached = false)

    suspend fun checkStartupOffline(): Boolean = checkHomepage(allowCached = !offlineStateFlow.value)

    private fun Throwable.isLongCooldownFailure(): Boolean =
        this is LinovelibCooldownActiveException ||
            (this is LinovelibHttpStatusException && cooldownExceeded)

    private suspend fun checkHomepage(allowCached: Boolean): Boolean = withContext(Dispatchers.IO) {
        var performedProbe = false
        try {
            homepage.load(allowCached) {
                performedProbe = true
                fetchHomepageRows(availabilityCheck = true)
            }
            false
        } catch (failure: IOException) {
            if (failure.isLongCooldownFailure()) return@withContext offlineStateFlow.value
            if (performedProbe || offlineStateFlow.value) return@withContext true
            // A failed recommendation load did not publish availability. Probe normally so
            // the result is ordered with other network responses by the request coordinator.
            try {
                loadPlainHtml(host, availabilityCheck = true)
                false
            } catch (probeFailure: IOException) {
                if (probeFailure.isLongCooldownFailure()) offlineStateFlow.value else true
            }
        }
    }

    suspend fun loadHomepageRows(allowCached: Boolean = true): List<ParsedExploreRow> =
        homepage.load(allowCached = allowCached && !offlineStateFlow.value) { fetchHomepageRows() }.getOrThrow()

    private suspend fun fetchHomepageRows(availabilityCheck: Boolean = false): Result<List<ParsedExploreRow>> {
        val html = loadPlainHtml(host, availabilityCheck)
        // Availability depends on the HTTP response. The recommendation page handles parse failures.
        return try {
            Result.success(parser.parseExploreRows(html))
        } catch (failure: RuntimeException) {
            failure.rethrowIfCancellation()
            Result.failure(failure)
        }
    }

    suspend fun loadHtml(url: String): String = loadPlainHtml(url)

    private suspend fun loadPlainHtml(url: String, availabilityCheck: Boolean = false): String = executeRequest(
        url = url,
        userAgent = USER_AGENT,
        referrer = host,
        availabilityCheck = availabilityCheck
    ).html

    private val readerSession: LinovelibReaderSession = LinovelibReaderSession(
        host = host,
        prompt = readerPrompt,
        nowMillis = readerNowMillis,
        captchaRecognizer = readerCaptchaRecognizer,
        diagnostics = diagnostics,
        fetchChapter = { url, previousAttempts ->
            executeRequest(
                url = url,
                userAgent = LINOVELIB_CONTENT_USER_AGENT,
                referrer = "${host}/",
                cookies = mapOf("night" to "0"),
                extraCookies = ::activeReaderCookies,
                cacheControl = true,
                previousAttempts = previousAttempts
            )
        },
        sendVerification = { verification ->
            executeRequest(
                url = verification.url,
                userAgent = LINOVELIB_CONTENT_USER_AGENT,
                referrer = verification.referrer,
                cacheControl = true,
                verification = verification
            )
        }
    )

    private fun activeReaderCookies(): Map<String, String> = readerSession.activeCookie()

    internal fun isReaderVerificationCancelled(owner: Job?, chapter: ReaderChapterKey?): Boolean =
        readerSession.isCancelledFor(owner, chapter)

    internal fun clearCancelledReaderOwners() {
        readerSession.clearCancelledOwners()
    }

    internal fun cancelledReaderOwnerCount(): Int = readerSession.cancelledOwnerCount()

    internal fun hasCancelledReaderOwner(owner: Job): Boolean = readerSession.hasCancelledOwner(owner)

    suspend fun loadChapterPage(
        url: String,
        previousAttempts: Int = 0,
        requestOwner: Job? = null,
        chapter: ReaderChapterKey? = null
    ): LinovelibHttpResponse =
        readerSession.load(url, previousAttempts, requestOwner, chapter)

    suspend fun loadScript(url: String, referrer: String = "$host/"): String = executeRequest(
        url = url,
        userAgent = LINOVELIB_CONTENT_USER_AGENT,
        referrer = referrer,
        cookies = mapOf("night" to "0"),
        extraCookies = ::activeReaderCookies
    ).html

    private val searchSession = LinovelibSearchSession(
        host = host,
        prompt = searchPrompt,
        nowMillis = searchNowMillis,
        captchaRecognizer = searchCaptchaRecognizer,
        diagnostics = diagnostics
    ) { search ->
        executeRequest(
            url = search.url,
            userAgent = LINOVELIB_CONTENT_USER_AGENT,
            referrer = search.referrer,
            cacheControl = true,
            verification = search
        )
    }

    suspend fun loadSearchPage(url: String): LinovelibHtmlResponse = searchSession.load(url)

    private suspend fun executeRequest(
        url: String,
        userAgent: String,
        referrer: String,
        cookies: Map<String, String> = emptyMap(),
        extraCookies: (() -> Map<String, String>)? = null,
        cacheControl: Boolean = false,
        verification: VerificationRequest? = null,
        availabilityCheck: Boolean = false,
        previousAttempts: Int = 0
    ): LinovelibHttpResponse {
        // 翻页链接、验证表单与验证码图片的路径或查询串可能含有搜索词或挑战标识。
        val logUrl = when (verification?.kind) {
            VerificationRequestKind.SEARCH -> if (verification.image) "captcha" else "search"
            VerificationRequestKind.READER -> if (verification.image) "reader-captcha" else "reader-verify"
            null -> url
        }
        val sensitiveUrl = verification != null
        // 每个请求单独计次，包含首次尝试。验证码表单即使传输失败也不自动重放。
        val maxAttempts = when {
            verification?.form != null -> 1
            verification?.kind == VerificationRequestKind.SEARCH || verification?.image == true ->
                LinovelibRequestPolicy.maxSearchAttempts
            else -> LinovelibRequestPolicy.maxPageAttempts
        }
        require(previousAttempts in 0 until maxAttempts)
        val startedAt = System.nanoTime()
        try {
            var attempt = previousAttempts
            while (true) {
                currentCoroutineContext().ensureActive()
                attempt++
                val hasRemainingAttempts = attempt < maxAttempts
                val attemptResult = try {
                    executeSingleRequest(
                        url = url,
                        userAgent = userAgent,
                        referrer = referrer,
                        cookies = cookies,
                        extraCookies = extraCookies,
                        cacheControl = cacheControl,
                        verification = verification,
                        hasRemainingAttempts = hasRemainingAttempts,
                        availabilityCheck = availabilityCheck
                    )
                } catch (failure: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (!hasRemainingAttempts || !LinovelibRequestPolicy.canRetryNetwork(failure)) throw failure
                    diagnostics.info(
                        "HTTP_RETRY",
                        mapOf(
                            "requested" to logUrl,
                            "attempt" to attempt,
                            "delayMs" to 0L,
                            "reason" to failure.javaClass.simpleName
                        )
                    )
                    continue
                }

                val response = attemptResult.raw
                val retryDelay = attemptResult.retryDelayMillis
                val bodyComplete = attemptResult.bodyComplete
                val waitMs = attemptResult.waitMs
                val netMs = attemptResult.netMs
                val isImage = verification?.image == true
                val html = if (!bodyComplete || isImage) "" else response.body()
                val actualFinalUrl = response.url.toString()
                val finalUrl = if (sensitiveUrl) logUrl else actualFinalUrl
                val successful = LinovelibRequestPolicy.isSuccessfulHttpStatus(response.statusCode)
                diagnostics.info(
                    if (successful) "HTTP_OK" else "HTTP_STATUS_ERROR",
                    linkedMapOf(
                        "requested" to logUrl,
                        "final" to finalUrl,
                        "status" to response.statusCode,
                        "chars" to html.length,
                        "elapsedMs" to elapsedMilliseconds(startedAt),
                        "waitMs" to waitMs,
                        "netMs" to netMs,
                        "loadFailure" to diagnostics.hasLoadFailure(html)
                    )
                )
                if (successful) {
                    return LinovelibHttpResponse(response, html, attempt)
                }

                if (retryDelay == null) {
                    throw LinovelibHttpStatusException(
                        statusCode = response.statusCode,
                        finalUrl = finalUrl,
                        isReaderVerification = verification?.kind == VerificationRequestKind.READER,
                        actualFinalUrl = actualFinalUrl,
                        cooldownExceeded = attemptResult.cooldownExceeded
                    )
                }
                diagnostics.info(
                    "HTTP_RETRY",
                    mapOf(
                        "requested" to logUrl,
                        "status" to response.statusCode,
                        "attempt" to attempt,
                        "delayMs" to retryDelay
                    )
                )
            }
        } catch (throwable: Throwable) {
            throwable.rethrowIfCancellation()
            val fields = linkedMapOf(
                "requested" to logUrl,
                "elapsedMs" to elapsedMilliseconds(startedAt)
            )
            if (sensitiveUrl) diagnostics.searchError("HTTP_ERROR", throwable, fields)
            else diagnostics.error("HTTP_ERROR", throwable, fields)
            throw throwable
        }
    }

    private suspend fun executeSingleRequest(
        url: String,
        userAgent: String,
        referrer: String,
        cookies: Map<String, String>,
        extraCookies: (() -> Map<String, String>)?,
        cacheControl: Boolean,
        verification: VerificationRequest?,
        hasRemainingAttempts: Boolean,
        availabilityCheck: Boolean
    ): AttemptResponse {
        val queuedAt = System.nanoTime()
        return requestCoordinator.execute {
            val slotGuard = SlotGuard()
            val dispatchedAt = System.nanoTime()
            val waitMs = (dispatchedAt - queuedAt) / 1_000_000
            try {
                currentCoroutineContext().ensureActive()
                val initialUri = parseInitialUri(url)
                // 排队或重试期间，之前取得的搜索或阅读验证可能已经过期。
                val baseSessionCookies = synchronized(stateLock) { sessionCookies.toMap() }
                val requestCookies = when (verification?.kind) {
                    VerificationRequestKind.SEARCH -> verification.cookies()
                    VerificationRequestKind.READER -> {
                        val excluded = verification.removedCookies()
                        baseSessionCookies.filterKeys { it != READER_VERIFICATION_COOKIE && it !in excluded } +
                            verification.cookies()
                    }
                    null -> baseSessionCookies + cookies + extraCookies?.invoke().orEmpty()
                }
                val attemptResponse = withContext(Dispatchers.IO) {
                    val transportResult = transport.executeAttempt(
                        initialUri = initialUri,
                        userAgent = userAgent,
                        referrer = referrer,
                        initialCookies = requestCookies,
                        cacheControl = cacheControl,
                        verification = verification,
                        onCooldown = { cooldown ->
                            slotGuard.runIfActive { requestCoordinator.scheduleCooldown(cooldown) }
                        }
                    )
                    val retry = hasRemainingAttempts &&
                        !transportResult.cooldownExceeded &&
                        LinovelibRequestPolicy.canRetryHttp(
                            transportResult.raw.statusCode,
                            hasRetryAfter = transportResult.cooldownMillis != null
                        )
                    AttemptResponse(
                        raw = transportResult.raw,
                        cookieUpdates = transportResult.cookieUpdates,
                        retryDelayMillis = if (retry) transportResult.cooldownMillis ?: 0L else null,
                        cooldownExceeded = transportResult.cooldownExceeded,
                        bodyComplete = transportResult.bodyComplete,
                        waitMs = waitMs,
                        netMs = elapsedMilliseconds(dispatchedAt)
                    )
                }
                currentCoroutineContext().ensureActive()
                slotGuard.runIfActive {
                    val response = attemptResponse.raw
                    if (verification == null && attemptResponse.bodyComplete) {
                        synchronized(stateLock) {
                            applyCookieUpdates(
                                sessionCookies,
                                attemptResponse.cookieUpdates,
                                exclude = READER_VERIFICATION_COOKIE
                            )
                        }
                    }
                    // Publish while this request still owns the slot. A late outer callback
                    // must not overwrite the result of a newer request or availability check.
                    if (LinovelibRequestPolicy.isSuccessfulHttpStatus(response.statusCode)) {
                        offlineStateFlow.value = false
                    } else if (availabilityCheck &&
                        attemptResponse.retryDelayMillis == null &&
                        !attemptResponse.cooldownExceeded
                    ) {
                        offlineStateFlow.value = true
                    }
                } ?: throw CancellationException()
                attemptResponse
            } catch (throwable: Throwable) {
                throwable.rethrowIfCancellation()
                currentCoroutineContext().ensureActive()
                if (availabilityCheck && throwable is IOException &&
                    throwable !is LinovelibCooldownActiveException &&
                    (!hasRemainingAttempts || !LinovelibRequestPolicy.canRetryNetwork(throwable))
                ) {
                    slotGuard.runIfActive {
                        offlineStateFlow.value = true
                    }
                }
                throw throwable
            } finally {
                slotGuard.close()
            }
        }
    }

    private class SlotGuard {
        private val lock = Any()
        private var active = true

        fun close() {
            synchronized(lock) {
                active = false
            }
        }

        fun <T> runIfActive(block: () -> T): T? = synchronized(lock) {
            if (!active) null else block()
        }
    }

    private class AttemptResponse(
        val raw: LinovelibRawHttpResponse,
        val cookieUpdates: Map<String, String?>,
        val retryDelayMillis: Long?,
        val cooldownExceeded: Boolean,
        val bodyComplete: Boolean,
        val waitMs: Long,
        val netMs: Long
    )

    private companion object {
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/125 Mobile Safari/537.36"
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 12_000L
    }
}

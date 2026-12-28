package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.GZIPInputStream
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

internal const val LINOVELIB_CONTENT_USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36 EdgA/135.0.0.0"

internal class LinovelibHtmlResponse(val finalUrl: String, val html: String) {
    // 确认验证成功时已解析过的书目，直接交给搜索列表。
    private var parsedList: ParsedListPage? = null

    fun listPage(parser: LinovelibHtmlParser): ParsedListPage? =
        parsedList ?: parser.parseListPage(html, finalUrl)?.also { parsedList = it }
}

internal enum class LinovelibHttpMethod {
    GET,
    POST
}

internal class LinovelibRawHttpResponse(
    val statusCode: Int,
    val method: LinovelibHttpMethod,
    val url: URL,
    val contentType: String?,
    val headers: List<Pair<String, String>>,
    val cookies: Map<String, String>,
    private val bodyBytes: ByteArray,
    private val cookieUpdates: Map<String, String?> = cookies,
    val readerVerificationSetCookies: List<String> = emptyList()
) {
    fun header(name: String): String? =
        headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second

    fun headers(name: String): List<String> =
        headers.filter { it.first.equals(name, ignoreCase = true) }.map { it.second }

    fun bodyAsBytes(): ByteArray = bodyBytes.copyOf()

    fun body(): String = String(bodyBytes, resolveHttpCharset(contentType))

    fun applyCookiesTo(
        target: MutableMap<String, String>,
        exclude: String? = null,
        removed: MutableSet<String>? = null
    ) {
        applyCookieUpdates(target, cookieUpdates, exclude, removed)
    }

    fun withUrl(newUrl: URL): LinovelibRawHttpResponse = LinovelibRawHttpResponse(
        statusCode = statusCode,
        method = method,
        url = newUrl,
        contentType = contentType,
        headers = headers,
        cookies = cookies,
        bodyBytes = bodyBytes,
        cookieUpdates = cookieUpdates,
        readerVerificationSetCookies = readerVerificationSetCookies
    )

    override fun toString(): String =
        "LinovelibRawHttpResponse(statusCode=$statusCode, method=$method, bodyBytes=${bodyBytes.size})"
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

    suspend fun loadChapterPage(url: String, previousAttempts: Int = 0): LinovelibHttpResponse =
        readerSession.load(url, previousAttempts)

    suspend fun loadChapterPage(
        url: String,
        previousAttempts: Int = 0,
        requestOwner: Job?,
        chapter: ReaderChapterKey?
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
                val successful = diagnostics.isSuccessfulHttpStatus(response.statusCode)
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
                    executeNetworkAttempt(
                        initialUri = initialUri,
                        userAgent = userAgent,
                        referrer = referrer,
                        initialCookies = requestCookies,
                        cacheControl = cacheControl,
                        verification = verification,
                        hasRemainingAttempts = hasRemainingAttempts,
                        waitMs = waitMs,
                        dispatchedAt = dispatchedAt,
                        slotGuard = slotGuard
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
                    if (diagnostics.isSuccessfulHttpStatus(response.statusCode)) {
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

    private suspend fun executeNetworkAttempt(
        initialUri: URI,
        userAgent: String,
        referrer: String,
        initialCookies: Map<String, String>,
        cacheControl: Boolean,
        verification: VerificationRequest?,
        hasRemainingAttempts: Boolean,
        waitMs: Long,
        dispatchedAt: Long,
        slotGuard: SlotGuard
    ): AttemptResponse {
        val followRedirects = verification == null
        val maxBodyBytes = if (verification?.image == true) MAX_IMAGE_BODY_BYTES else MAX_HTML_BODY_BYTES
        val postBody = verification?.form?.let(::encodeFormBody)
        val method = if (postBody != null) LinovelibHttpMethod.POST else LinovelibHttpMethod.GET
        val currentCookies = LinkedHashMap<String, String>(initialCookies)
        val cookieUpdates = LinkedHashMap<String, String?>()
        val readerVerificationSetCookies = mutableListOf<String>()
        val visitedUrls = mutableSetOf(canonicalRedirectKey(initialUri))
        val attemptStartedNanos = System.nanoTime()
        val budgetNanos = TimeUnit.MILLISECONDS.toNanos(requestTimeoutMillis)
        val headerTimeoutMillis = (requestTimeoutMillis / 2L).coerceAtLeast(1L)

        var currentUri = initialUri
        var redirects = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val remainingBeforeConnect = remainingBudgetMillis(attemptStartedNanos, budgetNanos)
            if (remainingBeforeConnect <= 0L) {
                throw SocketTimeoutException("HTTP request timed out after ${requestTimeoutMillis}ms")
            }
            val timeoutInt = remainingBeforeConnect.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            val currentUrl = try {
                currentUri.toURL()
            } catch (failure: MalformedURLException) {
                throw LinovelibNonRetryableHttpException("Malformed redirect URL", failure)
            }

            val connection = (currentUrl.openConnection() as? HttpURLConnection)
                ?: throw LinovelibNonRetryableHttpException("Unsupported URL protocol")
            connection.instanceFollowRedirects = false
            connection.connectTimeout = timeoutInt
            connection.readTimeout = timeoutInt
            connection.requestMethod = if (postBody != null) "POST" else "GET"
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept", "*/*")
            connection.setRequestProperty("Accept-Language", ACCEPT_LANGUAGE)
            connection.setRequestProperty("Accept-Encoding", "gzip")
            connection.setRequestProperty("Referer", referrer)
            if (cacheControl) {
                connection.setRequestProperty("Cache-Control", "no-cache")
            }
            if (currentCookies.isNotEmpty()) {
                connection.setRequestProperty(
                    "Cookie",
                    currentCookies.entries.joinToString("; ") { (name, value) -> "$name=$value" }
                )
            }
            if (postBody != null) {
                connection.setRequestProperty("Origin", host)
                connection.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(postBody.size)
            }

            var disconnectAsync = false
            val outcome: HopOutcome = try {
                // Phase A: Connect (and write POST body if present) within remaining total budget.
                val connectDone = withTimeoutOrNull(remainingBeforeConnect) {
                    connection.runCancellableStep { _, _ ->
                        if (postBody != null) {
                            connection.outputStream.use { output ->
                                output.write(postBody)
                                output.flush()
                            }
                        } else {
                            connection.connect()
                        }
                    }
                }
                currentCoroutineContext().ensureActive()
                if (connectDone == null) {
                    disconnectAsync = true
                    throw SocketTimeoutException("HTTP connect timed out after ${requestTimeoutMillis}ms")
                }

                // Phase B: Receive status and response headers within min(requestTimeoutMillis / 2, remaining).
                val remainingBeforeHeaders = remainingBudgetMillis(attemptStartedNanos, budgetNanos)
                if (remainingBeforeHeaders <= 0L) {
                    throw SocketTimeoutException("HTTP request timed out after ${requestTimeoutMillis}ms")
                }
                val headerWaitMillis = minOf(headerTimeoutMillis, remainingBeforeHeaders)
                val head = withTimeoutOrNull(headerWaitMillis) {
                    connection.runCancellableStep { context, cancelled ->
                        val status = connection.responseCode
                        if (status == -1) {
                            throw IOException("Invalid HTTP response status")
                        }
                        if (cancelled.get()) throw CancellationException()
                        context.ensureActive()
                        val responseHeaders = readResponseHeaders(connection)
                        val contentType = responseHeaders.firstOrNull {
                            it.first.equals("Content-Type", ignoreCase = true)
                        }?.second ?: connection.contentType
                        ResponseHead(
                            statusCode = status,
                            headers = responseHeaders,
                            contentType = contentType,
                            declaredContentLength = connection.contentLengthLong
                        )
                    }
                }
                currentCoroutineContext().ensureActive()
                if (head == null) {
                    disconnectAsync = true
                    throw SocketTimeoutException("HTTP response header timed out after ${headerWaitMillis}ms")
                }

                val status = head.statusCode
                val responseHeaders = head.headers
                val cooldown = LinovelibRequestPolicy.retryAfterDelayMillis(
                    statusCode = status,
                    retryAfter = head.header("Retry-After"),
                    serverDate = head.header("Date")
                )
                if (cooldown != null) {
                    slotGuard.runIfActive { requestCoordinator.scheduleCooldown(cooldown) }
                }

                val setCookieHeaders = responseHeaders
                    .filter { it.first.equals("Set-Cookie", ignoreCase = true) }
                    .map { it.second }
                val hopCookieUpdates = parseSetCookies(setCookieHeaders, System.currentTimeMillis())
                val hopReaderVerificationSetCookies = if (followRedirects) {
                    setCookieHeaders.filter { it.substringBefore('=').trim() == READER_VERIFICATION_COOKIE }
                } else {
                    emptyList()
                }

                val redirectTarget = if (followRedirects && status in REDIRECT_STATUS_CODES) {
                    val rawLocation = responseHeaders.firstOrNull {
                        it.first.equals("Location", ignoreCase = true)
                    }?.second
                    if (rawLocation != null) {
                        val location = rawLocation.trim()
                        if (location.isEmpty()) {
                            throw LinovelibNonRetryableHttpException("Blank redirect Location header")
                        }
                        resolveAndValidateRedirect(currentUri, location)
                    } else {
                        null
                    }
                } else {
                    null
                }

                if (redirectTarget != null) {
                    HopOutcome.Redirected(
                        targetUri = redirectTarget,
                        hopCookieUpdates = hopCookieUpdates,
                        hopReaderVerificationSetCookies = hopReaderVerificationSetCookies
                    )
                } else {
                    // Phase C: Read and decompress body within the remaining total attempt budget.
                    val gzip = isGzipEncoded(responseHeaders)
                    if (!diagnostics.isSuccessfulHttpStatus(status)) {
                        if (cooldown != null && cooldown > requestCoordinator.maxWaitMillis) {
                            disconnectAsync = true
                            HopOutcome.Completed(
                                statusCode = status,
                                method = method,
                                url = currentUrl,
                                contentType = head.contentType,
                                headers = responseHeaders,
                                hopCookieUpdates = hopCookieUpdates,
                                hopReaderVerificationSetCookies = hopReaderVerificationSetCookies,
                                bodyBytes = ByteArray(0),
                                cooldownMillis = cooldown,
                                bodyComplete = false
                            )
                        } else {
                            val remainingBeforeBody = remainingBudgetMillis(attemptStartedNanos, budgetNanos)
                            val errorBodyResult = if (remainingBeforeBody <= 0L) {
                                null
                            } else {
                                withTimeoutOrNull(remainingBeforeBody) {
                                    connection.runCancellableStep { context, cancelled ->
                                        try {
                                            val errorStream = connection.errorStream
                                            if (errorStream == null) {
                                                ByteArray(0) to true
                                            } else {
                                                readResponseBody(
                                                    rawStream = errorStream,
                                                    gzip = gzip,
                                                    maxBytes = maxBodyBytes,
                                                    declaredContentLength = -1L,
                                                    enforceContentLength = false,
                                                    failEmptyGzip = false,
                                                    context = context,
                                                    cancelled = cancelled
                                                ) to true
                                            }
                                        } catch (failure: IOException) {
                                            if (cancelled.get()) throw CancellationException()
                                            context.ensureActive()
                                            // 错误页读到一半断开时仍按已收到的状态码处理，避免把 429 当作断流自动重发。
                                            ByteArray(0) to false
                                        }
                                    }
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            if (errorBodyResult == null) {
                                disconnectAsync = true
                                HopOutcome.Completed(
                                    statusCode = status,
                                    method = method,
                                    url = currentUrl,
                                    contentType = head.contentType,
                                    headers = responseHeaders,
                                    hopCookieUpdates = hopCookieUpdates,
                                    hopReaderVerificationSetCookies = hopReaderVerificationSetCookies,
                                    bodyBytes = ByteArray(0),
                                    cooldownMillis = cooldown,
                                    bodyComplete = false
                                )
                            } else {
                                HopOutcome.Completed(
                                    statusCode = status,
                                    method = method,
                                    url = currentUrl,
                                    contentType = head.contentType,
                                    headers = responseHeaders,
                                    hopCookieUpdates = hopCookieUpdates,
                                    hopReaderVerificationSetCookies = hopReaderVerificationSetCookies,
                                    bodyBytes = errorBodyResult.first,
                                    cooldownMillis = cooldown,
                                    bodyComplete = errorBodyResult.second
                                )
                            }
                        }
                    } else {
                        val isContent2xx = status in 200..299 && status != 204
                        val enforceLength = !gzip && isContent2xx && head.declaredContentLength >= 0L
                        if (enforceLength && head.declaredContentLength > maxBodyBytes) {
                            throw LinovelibNonRetryableHttpException("Response body exceeded $maxBodyBytes bytes")
                        }
                        val bodyBytes = if (status == 204 || status == 304) {
                            ByteArray(0)
                        } else {
                            val remainingBeforeBody = remainingBudgetMillis(attemptStartedNanos, budgetNanos)
                            if (remainingBeforeBody <= 0L) {
                                throw SocketTimeoutException("HTTP request timed out after ${requestTimeoutMillis}ms")
                            }
                            val readBytes = withTimeoutOrNull(remainingBeforeBody) {
                                connection.runCancellableStep { context, cancelled ->
                                    readResponseBody(
                                        rawStream = connection.inputStream,
                                        gzip = gzip,
                                        maxBytes = maxBodyBytes,
                                        declaredContentLength = head.declaredContentLength,
                                        enforceContentLength = enforceLength,
                                        failEmptyGzip = gzip && isContent2xx && head.declaredContentLength > 0L,
                                        context = context,
                                        cancelled = cancelled
                                    )
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            if (readBytes == null) {
                                disconnectAsync = true
                                throw SocketTimeoutException("HTTP request timed out after ${requestTimeoutMillis}ms")
                            }
                            readBytes
                        }
                        HopOutcome.Completed(
                            statusCode = status,
                            method = method,
                            url = currentUrl,
                            contentType = head.contentType,
                            headers = responseHeaders,
                            hopCookieUpdates = hopCookieUpdates,
                            hopReaderVerificationSetCookies = hopReaderVerificationSetCookies,
                            bodyBytes = bodyBytes,
                            cooldownMillis = cooldown,
                            bodyComplete = true
                        )
                    }
                }
            } catch (throwable: Throwable) {
                if (throwable is CancellationException) {
                    disconnectAsync = true
                }
                throw throwable
            } finally {
                if (disconnectAsync) {
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { connection.disconnect() } }
                } else {
                    runCatching { connection.disconnect() }
                }
            }

            when (outcome) {
                is HopOutcome.Redirected -> {
                    if (++redirects > MAX_REDIRECTS) {
                        throw LinovelibNonRetryableHttpException("Too many redirects")
                    }
                    val key = canonicalRedirectKey(outcome.targetUri)
                    if (!visitedUrls.add(key)) {
                        throw LinovelibNonRetryableHttpException("Redirect loop detected")
                    }
                    applyCookieUpdates(currentCookies, outcome.hopCookieUpdates)
                    cookieUpdates.putAll(outcome.hopCookieUpdates)
                    readerVerificationSetCookies += outcome.hopReaderVerificationSetCookies
                    currentUri = outcome.targetUri
                }
                is HopOutcome.Completed -> {
                    if (outcome.bodyComplete) {
                        cookieUpdates.putAll(outcome.hopCookieUpdates)
                        readerVerificationSetCookies += outcome.hopReaderVerificationSetCookies
                    }
                    val finalCookies = buildActiveCookieMap(outcome.hopCookieUpdates)
                    val raw = LinovelibRawHttpResponse(
                        statusCode = outcome.statusCode,
                        method = outcome.method,
                        url = outcome.url,
                        contentType = outcome.contentType,
                        headers = outcome.headers,
                        cookies = finalCookies,
                        bodyBytes = outcome.bodyBytes,
                        cookieUpdates = outcome.hopCookieUpdates,
                        readerVerificationSetCookies = if (outcome.bodyComplete) {
                            readerVerificationSetCookies.toList()
                        } else {
                            emptyList()
                        }
                    )
                    val cooldownExceeded = !diagnostics.isSuccessfulHttpStatus(outcome.statusCode) &&
                        outcome.cooldownMillis != null &&
                        outcome.cooldownMillis > requestCoordinator.maxWaitMillis
                    val retry = hasRemainingAttempts &&
                        !cooldownExceeded &&
                        LinovelibRequestPolicy.canRetryHttp(
                            outcome.statusCode,
                            hasRetryAfter = outcome.cooldownMillis != null
                        )
                    return AttemptResponse(
                        raw = raw,
                        cookieUpdates = if (outcome.bodyComplete) cookieUpdates else emptyMap(),
                        retryDelayMillis = if (retry) outcome.cooldownMillis ?: 0L else null,
                        cooldownExceeded = cooldownExceeded,
                        bodyComplete = outcome.bodyComplete,
                        waitMs = waitMs,
                        netMs = elapsedMilliseconds(dispatchedAt)
                    )
                }
            }
        }
    }

    private fun remainingBudgetMillis(attemptStartedNanos: Long, budgetNanos: Long): Long =
        (budgetNanos - (System.nanoTime() - attemptStartedNanos)) / 1_000_000L

    // 单阶段阻塞 I/O：取消或超时时立即在 IO 线程 disconnect()，正常完成则交由外层 finally 统一关闭。
    private suspend fun <T> HttpURLConnection.runCancellableStep(
        step: (CoroutineContext, AtomicBoolean) -> T
    ): T = suspendCancellableCoroutine { continuation ->
        val cancelled = AtomicBoolean(false)
        continuation.invokeOnCancellation {
            cancelled.set(true)
            Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { disconnect() } }
        }
        suspend {
            val context = currentCoroutineContext()
            if (cancelled.get()) throw CancellationException()
            context.ensureActive()
            step(context, cancelled)
        }.startCoroutine(continuation)
    }

    private class ResponseHead(
        val statusCode: Int,
        val headers: List<Pair<String, String>>,
        val contentType: String?,
        val declaredContentLength: Long
    ) {
        fun header(name: String): String? =
            headers.firstOrNull { it.first.equals(name, ignoreCase = true) }?.second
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

    private sealed interface HopOutcome {
        data class Redirected(
            val targetUri: URI,
            val hopCookieUpdates: Map<String, String?>,
            val hopReaderVerificationSetCookies: List<String>
        ) : HopOutcome

        class Completed(
            val statusCode: Int,
            val method: LinovelibHttpMethod,
            val url: URL,
            val contentType: String?,
            val headers: List<Pair<String, String>>,
            val hopCookieUpdates: Map<String, String?>,
            val hopReaderVerificationSetCookies: List<String>,
            val bodyBytes: ByteArray,
            val cooldownMillis: Long?,
            val bodyComplete: Boolean
        ) : HopOutcome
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
        const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9,en;q=0.7"
        const val DEFAULT_REQUEST_TIMEOUT_MILLIS = 12_000L
        const val MAX_REDIRECTS = 5
        const val MAX_IMAGE_BODY_BYTES = 256 * 1024
        const val MAX_HTML_BODY_BYTES = 2 * 1024 * 1024
        val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
    }
}

private val CONTENT_TYPE_CHARSET = Regex(
    """(?:^|;)\s*charset\s*=\s*(?:"([^"]+)"|'([^']+)'|([^;\s]+))""",
    RegexOption.IGNORE_CASE
)

private val COOKIE_EXPIRES_FORMATS = listOf(
    "EEE, dd MMM yyyy HH:mm:ss zzz",
    "EEE, dd-MMM-yyyy HH:mm:ss zzz",
    "EEE, dd-MMM-yy HH:mm:ss zzz",
    "EEE MMM d HH:mm:ss yyyy"
)

internal fun resolveHttpCharset(contentType: String?): Charset {
    val match = contentType?.let(CONTENT_TYPE_CHARSET::find) ?: return Charsets.UTF_8
    val rawName = match.groupValues[1].ifEmpty {
        match.groupValues[2].ifEmpty { match.groupValues[3] }
    }.trim()
    if (rawName.isEmpty()) return Charsets.UTF_8
    return try {
        Charset.forName(rawName)
    } catch (_: IllegalArgumentException) {
        Charsets.UTF_8
    }
}

private fun parseInitialUri(url: String): URI {
    val uri = try {
        URI(url.trim())
    } catch (failure: URISyntaxException) {
        throw IllegalArgumentException("Malformed request URL", failure)
    }
    val scheme = uri.scheme?.lowercase(Locale.ROOT)
    if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
        throw IllegalArgumentException("Malformed request URL")
    }
    try {
        uri.toURL()
    } catch (failure: MalformedURLException) {
        throw IllegalArgumentException("Malformed request URL", failure)
    }
    return uri
}

internal fun resolveAndValidateRedirect(currentUri: URI, rawLocation: String): URI {
    val location = rawLocation.trim()
    val withoutFragment = location.substringBefore('#')
    val normalizedBase = if (currentUri.rawPath.isNullOrEmpty()) {
        val authority = currentUri.rawAuthority
            ?: throw LinovelibNonRetryableHttpException("Invalid redirect base URL")
        val query = currentUri.rawQuery?.let { "?$it" }.orEmpty()
        try {
            URI("${currentUri.scheme}://$authority/$query")
        } catch (failure: URISyntaxException) {
            throw LinovelibNonRetryableHttpException("Invalid redirect base URL", failure)
        }
    } else {
        currentUri
    }
    val resolved = try {
        when {
            withoutFragment.isEmpty() -> normalizedBase
            withoutFragment.startsWith('?') -> {
                val baseWithoutQuery = normalizedBase.toString().substringBefore('#').substringBefore('?')
                URI(baseWithoutQuery + withoutFragment)
            }
            else -> normalizedBase.resolve(withoutFragment)
        }
    } catch (failure: URISyntaxException) {
        throw LinovelibNonRetryableHttpException("Invalid redirect location", failure)
    } catch (failure: IllegalArgumentException) {
        throw LinovelibNonRetryableHttpException("Invalid redirect location", failure)
    }
    val target = if (resolved.rawFragment != null) {
        try {
            URI(resolved.toString().substringBefore('#'))
        } catch (failure: URISyntaxException) {
            throw LinovelibNonRetryableHttpException("Invalid redirect location", failure)
        }
    } else {
        resolved
    }
    val originScheme = currentUri.scheme?.lowercase(Locale.ROOT)
        ?: throw LinovelibNonRetryableHttpException("Invalid redirect base scheme")
    val targetScheme = target.scheme?.lowercase(Locale.ROOT)
        ?: throw LinovelibNonRetryableHttpException("Unsupported redirect scheme")
    if (targetScheme != "http" && targetScheme != "https") {
        throw LinovelibNonRetryableHttpException("Unsupported redirect scheme")
    }
    if (originScheme == "https" && targetScheme == "http") {
        throw LinovelibNonRetryableHttpException("HTTPS to HTTP redirect downgrade rejected")
    }
    if (targetScheme != originScheme) {
        throw LinovelibNonRetryableHttpException("Cross-origin redirect scheme rejected")
    }
    if (target.rawUserInfo != null || target.userInfo != null) {
        throw LinovelibNonRetryableHttpException("Redirect with URL userinfo rejected")
    }
    val originHost = currentUri.host
    val targetHost = target.host
    if (originHost.isNullOrBlank() || targetHost.isNullOrBlank() || !targetHost.equals(originHost, ignoreCase = true)) {
        throw LinovelibNonRetryableHttpException("Cross-origin redirect host rejected")
    }
    val originPort = effectivePort(originScheme, currentUri.port)
    val targetPort = effectivePort(targetScheme, target.port)
    if (originPort <= 0 || targetPort != originPort) {
        throw LinovelibNonRetryableHttpException("Cross-origin redirect port rejected")
    }
    try {
        target.toURL()
    } catch (failure: MalformedURLException) {
        throw LinovelibNonRetryableHttpException("Malformed redirect URL", failure)
    }
    return target
}

private fun effectivePort(scheme: String, port: Int): Int = when {
    port != -1 -> port
    scheme.equals("https", ignoreCase = true) -> 443
    scheme.equals("http", ignoreCase = true) -> 80
    else -> -1
}

private fun canonicalRedirectKey(uri: URI): String {
    val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
    val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
    val port = effectivePort(scheme, uri.port)
    val defaultPort = if (scheme == "https") 443 else 80
    val portPart = if (port == defaultPort) "" else ":$port"
    val path = uri.rawPath.takeUnless { it.isNullOrEmpty() } ?: "/"
    val query = uri.rawQuery?.let { "?$it" }.orEmpty()
    return "$scheme://$host$portPart$path$query"
}

private fun encodeFormBody(form: Map<String, String>): ByteArray {
    val encoded = form.entries.joinToString("&") { (key, value) ->
        "${URLEncoder.encode(key, "UTF-8")}=${URLEncoder.encode(value, "UTF-8")}"
    }
    return encoded.toByteArray(Charsets.UTF_8)
}

private fun readResponseHeaders(connection: HttpURLConnection): List<Pair<String, String>> {
    val result = mutableListOf<Pair<String, String>>()
    var index = 0
    while (true) {
        val key = connection.getHeaderFieldKey(index)
        val value = connection.getHeaderField(index)
        if (key == null && value == null) {
            if (index > 0) break
            index++
            if (connection.getHeaderFieldKey(index) == null && connection.getHeaderField(index) == null) break
            continue
        }
        if (key != null && value != null) {
            result += key to value
        }
        index++
    }
    if (result.isEmpty()) {
        connection.headerFields?.forEach { (key, values) ->
            if (key != null && values != null) {
                for (value in values) {
                    if (value != null) result += key to value
                }
            }
        }
    }
    return result
}

private fun isGzipEncoded(headers: List<Pair<String, String>>): Boolean =
    headers.any { (name, value) ->
        name.equals("Content-Encoding", ignoreCase = true) &&
            value.split(',').any { token ->
                val normalized = token.trim().lowercase(Locale.ROOT)
                normalized == "gzip" || normalized == "x-gzip"
            }
    }

private fun parseSetCookies(headers: List<String>, nowMillis: Long): Map<String, String?> {
    if (headers.isEmpty()) return emptyMap()
    val updates = LinkedHashMap<String, String?>()
    for (header in headers) {
        val firstSemi = header.indexOf(';')
        val nameValue = if (firstSemi >= 0) header.substring(0, firstSemi) else header
        val equalsIndex = nameValue.indexOf('=')
        if (equalsIndex <= 0) continue
        val name = nameValue.substring(0, equalsIndex).trim()
        if (name.isEmpty()) continue
        val value = nameValue.substring(equalsIndex + 1).trim()
        if (value.isEmpty()) {
            updates[name] = null
            continue
        }
        var hasMaxAge = false
        var maxAgeExpired = false
        var expiresRaw: String? = null
        if (firstSemi >= 0) {
            val attrs = header.substring(firstSemi + 1).split(';')
            for (attr in attrs) {
                val trimmed = attr.trim()
                if (trimmed.isEmpty()) continue
                val eq = trimmed.indexOf('=')
                if (eq <= 0) continue
                val attrName = trimmed.substring(0, eq).trim()
                val attrValue = trimmed.substring(eq + 1).trim()
                if (attrName.equals("max-age", ignoreCase = true)) {
                    val parsedMaxAge = attrValue.toLongOrNull()
                    if (parsedMaxAge != null) {
                        hasMaxAge = true
                        maxAgeExpired = parsedMaxAge <= 0L
                    } else if (attrValue.startsWith('-')) {
                        hasMaxAge = true
                        maxAgeExpired = true
                    } else if (attrValue.isNotEmpty() && attrValue.all { it in '0'..'9' }) {
                        hasMaxAge = true
                        maxAgeExpired = false
                    }
                } else if (attrName.equals("expires", ignoreCase = true) && expiresRaw == null) {
                    expiresRaw = attrValue
                }
            }
        }
        val expired = when {
            hasMaxAge -> maxAgeExpired
            expiresRaw != null -> isCookieDateExpired(expiresRaw, nowMillis)
            else -> false
        }
        updates[name] = if (expired) null else value
    }
    return updates
}

private fun isCookieDateExpired(rawDate: String, nowMillis: Long): Boolean {
    val trimmed = rawDate.trim()
    if (trimmed.isEmpty()) return false
    val gmt = TimeZone.getTimeZone("GMT")
    for (pattern in COOKIE_EXPIRES_FORMATS) {
        val parser = SimpleDateFormat(pattern, Locale.US).apply {
            timeZone = gmt
            isLenient = false
        }
        val pos = ParsePosition(0)
        val parsed = parser.parse(trimmed, pos) ?: continue
        if (pos.index == trimmed.length) {
            return parsed.time <= nowMillis
        }
    }
    return false
}

private fun applyCookieUpdates(
    target: MutableMap<String, String>,
    updates: Map<String, String?>,
    exclude: String? = null,
    removed: MutableSet<String>? = null
) {
    for ((name, value) in updates) {
        if (exclude != null && name == exclude) continue
        if (value == null) {
            target.remove(name)
            removed?.add(name)
        } else {
            target[name] = value
            removed?.remove(name)
        }
    }
}

private fun buildActiveCookieMap(updates: Map<String, String?>): Map<String, String> {
    if (updates.isEmpty()) return emptyMap()
    val active = LinkedHashMap<String, String>()
    for ((name, value) in updates) {
        if (value != null) active[name] = value
    }
    return active
}

private fun readResponseBody(
    rawStream: InputStream,
    gzip: Boolean,
    maxBytes: Int,
    declaredContentLength: Long,
    enforceContentLength: Boolean,
    failEmptyGzip: Boolean,
    context: CoroutineContext,
    cancelled: AtomicBoolean
): ByteArray = rawStream.use { source ->
    if (!gzip) {
        val bytes = readLimited(source, maxBytes, context, cancelled)
        if (enforceContentLength && bytes.size.toLong() < declaredContentLength) {
            throw EOFException(
                "Truncated HTTP response body: expected $declaredContentLength bytes, got ${bytes.size}"
            )
        }
        bytes
    } else {
        val pushback = PushbackInputStream(source, 1)
        if (cancelled.get()) throw CancellationException()
        context.ensureActive()
        val first = pushback.read()
        if (first < 0) {
            if (failEmptyGzip) {
                throw EOFException("Truncated gzip HTTP response body: expected $declaredContentLength bytes, got 0")
            }
            ByteArray(0)
        } else {
            pushback.unread(first)
            GZIPInputStream(pushback).use { gzipInput ->
                readLimited(gzipInput, maxBytes, context, cancelled)
            }
        }
    }
}

private fun readLimited(
    input: InputStream,
    maxBytes: Int,
    context: CoroutineContext,
    cancelled: AtomicBoolean
): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        if (cancelled.get()) throw CancellationException()
        context.ensureActive()
        val remainingAllowed = (maxBytes + 1) - total
        val toRead = minOf(buffer.size, remainingAllowed)
        val count = input.read(buffer, 0, toRead)
        if (count < 0) break
        if (count == 0) continue
        total += count
        if (total > maxBytes) {
            throw LinovelibNonRetryableHttpException("Response body exceeded $maxBytes bytes")
        }
        output.write(buffer, 0, count)
    }
    return output.toByteArray()
}

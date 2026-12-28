package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.ProtocolException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

internal data class DownloadedLinovelibImage(
    val bytes: ByteArray,
    val mimeType: String
)

internal class TemporaryImageDownloadException(
    val failedCount: Int,
    cause: Throwable? = null
) : IOException("Temporary failure downloading $failedCount protected image(s)", cause)

internal class LinovelibImageStore(
    private val directory: File,
    private val downloader: (suspend (String) -> DownloadedLinovelibImage)? = null,
    private val diagnostics: LinovelibDiagnostics,
    private val currentTimeMillis: () -> Long = System::currentTimeMillis,
    private val staleTempFileAgeMillis: Long = STALE_TEMP_FILE_AGE_MILLIS
) {
    private data class LocalizedImage(val uri: String, val fromCache: Boolean)

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val cleanedTempFiles = AtomicBoolean(false)

    suspend fun localize(
        blocks: List<ParsedContentBlock>,
        failOnTemporaryFailure: Boolean = false
    ): List<ParsedContentBlock> =
        withBatch { it.localize(blocks, failOnTemporaryFailure) }

    suspend fun <T> withBatch(block: suspend (Batch) -> T): T {
        val context = currentCoroutineContext()
        val batchJob = Job(context[Job])
        val batch = Batch(CoroutineScope(context + Dispatchers.IO + batchJob))
        return try {
            block(batch)
        } finally {
            batchJob.cancel()
        }
    }

    internal inner class Batch(private val scope: CoroutineScope) {
        private val pending = ConcurrentLinkedQueue<String>()
        private val queuedUrls = ConcurrentHashMap.newKeySet<String>()
        private val localUrls = ConcurrentHashMap<String, String>()
        private val temporaryFailures = ConcurrentHashMap<String, Throwable>()
        private val workers = mutableListOf<Job>()
        private val workerLock = Any()
        private var activeWorkers = 0
        private var batchStartedAt = 0L
        private val cachedCount = AtomicInteger()
        private val downloadedCount = AtomicInteger()
        private val failedCount = AtomicInteger()
        private val prefetchedCount = AtomicInteger()

        fun prefetch(blocks: List<ParsedContentBlock>) {
            val urls = protectedImageUrls(blocks)
            if (urls.isEmpty() || !ensureDirectory(logError = false)) return
            var added = false
            urls.forEach { url ->
                if (queuedUrls.add(url)) {
                    pending.add(url)
                    prefetchedCount.incrementAndGet()
                    added = true
                }
            }
            if (added) spawnWorkersIfNeeded()
        }

        suspend fun localize(
            blocks: List<ParsedContentBlock>,
            failOnTemporaryFailure: Boolean = false
        ): List<ParsedContentBlock> {
            val protectedUrls = protectedImageUrls(blocks)
            if (protectedUrls.isEmpty()) return blocks
            if (!ensureDirectory(logError = true)) {
                return blocks.filterNot { it is ParsedContentBlock.Image && it.url in protectedUrls }
            }

            val localizeStartedAt = System.nanoTime()
            protectedUrls.forEach { url ->
                if (queuedUrls.add(url)) pending.add(url)
            }
            spawnWorkersIfNeeded()
            val startedAt = synchronized(workerLock) {
                if (batchStartedAt == 0L) localizeStartedAt else batchStartedAt
            }
            try {
                // 等待当前批次全部已启动的图片任务完成；读完末页后不会再新增 URL。
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val running = synchronized(workerLock) { workers.filter(Job::isActive) }
                    if (running.isEmpty()) break
                    running.forEach { it.join() }
                }
                currentCoroutineContext().ensureActive()
            } catch (cancelled: CancellationException) {
                diagnostics.info(
                    "IMAGE_LOCALIZE_CANCEL",
                    linkedMapOf(
                        "total" to protectedUrls.size,
                        "completed" to localUrls.size,
                        "failed" to failedCount.get(),
                        "elapsedMs" to elapsedMilliseconds(localizeStartedAt)
                    )
                )
                throw cancelled
            }
            val chapterTemporaryFailures = protectedUrls.mapNotNull { url -> temporaryFailures[url] }
            val fields = linkedMapOf<String, Any?>(
                "total" to protectedUrls.size,
                "cached" to cachedCount.get(),
                "downloaded" to downloadedCount.get(),
                "failed" to failedCount.get(),
                "elapsedMs" to elapsedMilliseconds(localizeStartedAt)
            )
            if (chapterTemporaryFailures.isNotEmpty()) {
                fields["temporaryFailed"] = chapterTemporaryFailures.size
            }
            val prefetched = prefetchedCount.get()
            if (prefetched > 0) {
                fields["prefetched"] = prefetched
                fields["totalElapsedMs"] = elapsedMilliseconds(startedAt)
            }
            diagnostics.info("IMAGE_LOCALIZE_DONE", fields)

            if (failOnTemporaryFailure && chapterTemporaryFailures.isNotEmpty()) {
                // 仅临时网络/图床失败时中止交付，避免把缺图残章固化进宿主缓存或 EPUB；
                // 已成功下载的图片均已落盘，重进本章可直接复用。
                throw TemporaryImageDownloadException(
                    failedCount = chapterTemporaryFailures.size,
                    cause = chapterTemporaryFailures.first()
                )
            }

            return blocks.mapNotNull { block ->
                if (block is ParsedContentBlock.Image) {
                    localUrls[block.url]?.let { ParsedContentBlock.Image(it) }
                        ?: block.takeUnless { it.url in protectedUrls }
                } else {
                    block
                }
            }
        }

        private fun spawnWorkersIfNeeded() {
            synchronized(workerLock) {
                if (batchStartedAt == 0L) batchStartedAt = System.nanoTime()
                while (activeWorkers < MAX_CONCURRENT_DOWNLOADS) {
                    val first = pending.poll() ?: break
                    activeWorkers++
                    workers += scope.launch {
                        var current: String? = first
                        var exitedNormally = false
                        try {
                            while (current != null) {
                                currentCoroutineContext().ensureActive()
                                processUrl(current)
                                current = nextWorkOrExit()
                            }
                            exitedNormally = true
                        } finally {
                            if (!exitedNormally) {
                                synchronized(workerLock) { activeWorkers-- }
                            }
                        }
                    }
                }
            }
        }

        private fun nextWorkOrExit(): String? = synchronized(workerLock) {
            val next = pending.poll()
            if (next == null) activeWorkers--
            next
        }

        private suspend fun processUrl(url: String) {
            val itemStartedAt = System.nanoTime()
            try {
                val resolved = localUri(url)
                localUrls[url] = resolved.uri
                if (resolved.fromCache) cachedCount.incrementAndGet()
                else downloadedCount.incrementAndGet()
            } catch (error: Throwable) {
                error.rethrowIfCancellation()
                failedCount.incrementAndGet()
                if (isTemporaryImageFailure(error)) {
                    temporaryFailures[url] = error
                }
                diagnostics.error(
                    "IMAGE_STORE_ERROR",
                    error,
                    linkedMapOf(
                        "url" to url,
                        "elapsedMs" to elapsedMilliseconds(itemStartedAt)
                    )
                )
            }
        }
    }

    private fun protectedImageUrls(blocks: List<ParsedContentBlock>): Set<String> =
        blocks.filterIsInstance<ParsedContentBlock.Image>()
            .map(ParsedContentBlock.Image::url)
            .filter(LinovelibImageRules::isProtectedRemoteUrl)
            .toSet()

    private fun ensureDirectory(logError: Boolean): Boolean {
        if (directory.isDirectory || directory.mkdirs() || directory.isDirectory) {
            if (cleanedTempFiles.compareAndSet(false, true)) {
                cleanupStaleTempFiles()
            }
            return true
        }
        if (logError) {
            diagnostics.error(
                "IMAGE_DIRECTORY_ERROR",
                IOException("Unable to create image directory"),
                mapOf("directory" to directory.absolutePath)
            )
        }
        return false
    }

    private fun cleanupStaleTempFiles() {
        if (staleTempFileAgeMillis < 0L) return
        val cutoff = currentTimeMillis() - staleTempFileAgeMillis
        runCatching {
            directory.listFiles { _, name ->
                name.startsWith(TEMP_FILE_PREFIX) && name.endsWith(TEMP_FILE_SUFFIX)
            }?.forEach { file ->
                if (file.isFile) {
                    val modified = file.lastModified()
                    if (modified in 1L..cutoff) {
                        file.delete()
                    }
                }
            }
        }
    }

    private suspend fun localUri(url: String): LocalizedImage {
        while (true) {
            currentCoroutineContext().ensureActive()
            val result = CompletableDeferred<String>()
            val pending = inFlight.putIfAbsent(url, result)
            if (pending != null) {
                try {
                    return LocalizedImage(pending.await(), fromCache = true)
                } catch (_: CancellationException) {
                    // The next iteration lets an active waiter take over.
                    continue
                }
            }

            val outcome = runCatching { loadOrDownload(url) }
            inFlight.remove(url, result)
            outcome.fold(
                onSuccess = { result.complete(it.uri) },
                onFailure = result::completeExceptionally
            )
            return outcome.getOrThrow()
        }
    }

    private suspend fun loadOrDownload(url: String): LocalizedImage {
        val target = directory.resolve(cacheKey(url))
        if (isValidStoredFile(target)) return LocalizedImage(target.toURI().toString(), fromCache = true)
        target.delete()

        val image = downloader?.invoke(url) ?: downloadImage(url, diagnostics)
        currentCoroutineContext().ensureActive()
        require(LinovelibImageValidation.isValid(image.bytes, image.mimeType)) {
            "Image response did not contain a supported image"
        }

        val temporary = try {
            File.createTempFile(TEMP_FILE_PREFIX, TEMP_FILE_SUFFIX, directory)
        } catch (error: IOException) {
            throw ImageStorageException("Unable to create temporary image file", error)
        }
        try {
            temporary.writeBytes(image.bytes)
            if (!temporary.renameTo(target)) {
                if (!isValidStoredFile(target)) {
                    throw ImageStorageException("Unable to atomically store image")
                }
                temporary.delete()
            }
        } catch (throwable: Throwable) {
            temporary.delete()
            if (throwable is IOException && throwable !is ImageStorageException) {
                throw ImageStorageException("Unable to write temporary image file", throwable)
            }
            throw throwable
        }
        return LocalizedImage(target.toURI().toString(), fromCache = false)
    }

    private fun isValidStoredFile(file: File): Boolean = runCatching {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_IMAGE_BYTES) return@runCatching false
        val header = file.inputStream().use { input ->
            ByteArray(16).let { buffer -> buffer.copyOf(input.read(buffer).coerceAtLeast(0)) }
        }
        LinovelibImageValidation.hasSupportedSignature(header)
    }.getOrDefault(false)

    private fun cacheKey(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray(Charsets.UTF_8))
        .joinToString("") { byte -> HEX_DIGITS[(byte.toInt() and 0xff) ushr 4].toString() + HEX_DIGITS[byte.toInt() and 0x0f] }

    internal companion object {
        internal const val MAX_CONCURRENT_DOWNLOADS = 4
        private const val MAX_ATTEMPTS = 2
        private const val FIRST_ATTEMPT_CONNECT_TIMEOUT_MS = 5_000
        private const val FIRST_ATTEMPT_READ_TIMEOUT_MS = 8_000
        private const val FIRST_ATTEMPT_TOTAL_TIMEOUT_MS = 12_000L
        private const val FINAL_ATTEMPT_CONNECT_TIMEOUT_MS = 8_000
        private const val FINAL_ATTEMPT_READ_TIMEOUT_MS = 12_000
        private const val FINAL_ATTEMPT_TOTAL_TIMEOUT_MS = 30_000L
        private const val MAX_IMAGE_BYTES = 15 * 1024 * 1024
        private const val MAX_REDIRECTS = 20
        private const val TEMP_FILE_PREFIX = "download-"
        private const val TEMP_FILE_SUFFIX = ".tmp"
        private const val STALE_TEMP_FILE_AGE_MILLIS = 10 * 60 * 1_000L
        private const val HEX_DIGITS = "0123456789abcdef"
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/135.0.0.0 Mobile Safari/537.36"

        private val redirectStatuses = setOf(300, 301, 302, 303, 307, 308)
        internal val hostCooldowns = LinovelibImageCooldown()

        private data class DownloadAttemptResult(
            val image: DownloadedLinovelibImage,
            val statusCode: Int,
            val headersMs: Long,
            val readMs: Long,
            val cooldownMs: Long,
            val redirects: Int
        )

        private sealed interface HopOutcome {
            data class Completed(val result: DownloadAttemptResult) : HopOutcome
            data object Redirected : HopOutcome
        }

        private class ImageHttpException(val statusCode: Int, val cooldownHost: String?) :
            IOException("Image server returned HTTP $statusCode")

        private class ImageTooLargeException : IOException("Image response was too large")

        private class ImageRedirectException(message: String) : ProtocolException(message)

        private class ImageStorageException(message: String, cause: Throwable? = null) :
            IOException(message, cause)

        internal fun isTemporaryImageFailure(error: Throwable): Boolean = when (error) {
            is ImageTooLargeException,
            is ImageRedirectException,
            is ImageStorageException,
            is MalformedURLException -> false
            is LinovelibCooldownActiveException -> true
            is ImageHttpException -> LinovelibRequestPolicy.isTemporaryHttpFailure(error.statusCode)
            is IOException -> true
            else -> false
        }

        internal suspend fun downloadImage(
            url: String,
            diagnostics: LinovelibDiagnostics? = null,
            firstAttemptTimeoutMillis: Long = FIRST_ATTEMPT_TOTAL_TIMEOUT_MS,
            finalAttemptTimeoutMillis: Long = FINAL_ATTEMPT_TOTAL_TIMEOUT_MS,
            cooldowns: LinovelibImageCooldown = hostCooldowns
        ): DownloadedLinovelibImage {
            val startedAt = System.nanoTime()
            var totalCooldownMs = 0L
            var attempt = 0
            while (true) {
                val isFinalAttempt = attempt == MAX_ATTEMPTS - 1
                val connectTimeoutMs = if (isFinalAttempt) FINAL_ATTEMPT_CONNECT_TIMEOUT_MS else FIRST_ATTEMPT_CONNECT_TIMEOUT_MS
                val readTimeoutMs = if (isFinalAttempt) FINAL_ATTEMPT_READ_TIMEOUT_MS else FIRST_ATTEMPT_READ_TIMEOUT_MS
                val attemptTimeoutMs = if (isFinalAttempt) finalAttemptTimeoutMillis else firstAttemptTimeoutMillis
                try {
                    val outcome = withContext(Dispatchers.IO) {
                        executeDownload(url, connectTimeoutMs, readTimeoutMs, attemptTimeoutMs, cooldowns)
                    }
                    diagnostics?.info(
                        "IMAGE_DOWNLOAD_OK",
                        linkedMapOf(
                            "url" to url,
                            "status" to outcome.statusCode,
                            "bytes" to outcome.image.bytes.size,
                            "attempts" to attempt + 1,
                            "elapsedMs" to elapsedMilliseconds(startedAt),
                            "headersMs" to outcome.headersMs,
                            "readMs" to outcome.readMs,
                            "cooldownMs" to totalCooldownMs + outcome.cooldownMs,
                            "redirects" to outcome.redirects
                        )
                    )
                    return outcome.image
                } catch (throwable: IOException) {
                    currentCoroutineContext().ensureActive()
                    if (isFinalAttempt) throw throwable
                    val cooldownHost = (throwable as? ImageHttpException)?.cooldownHost
                    val cooldownRemaining = cooldownHost?.let(cooldowns::remainingMillis)
                    val retry = when (throwable) {
                        is ImageTooLargeException, is ImageRedirectException, is LinovelibCooldownActiveException -> false
                        is ImageHttpException -> LinovelibRequestPolicy.canRetryHttp(
                            throwable.statusCode, hasRetryAfter = cooldownHost != null
                        ) && (cooldownRemaining == null || cooldownRemaining <= cooldowns.maxWaitMillis)
                        else -> LinovelibRequestPolicy.canRetryNetwork(throwable)
                    }
                    if (!retry) throw throwable
                    val retryDelayMs = cooldownRemaining ?: 500L
                    val retryFields = linkedMapOf<String, Any?>(
                        "url" to url,
                        "attempt" to attempt + 1,
                        "delayMs" to retryDelayMs,
                        "elapsedMs" to elapsedMilliseconds(startedAt)
                    )
                    if (throwable is ImageHttpException) {
                        retryFields["status"] = throwable.statusCode
                    } else {
                        retryFields["reason"] = throwable.javaClass.simpleName
                    }
                    diagnostics?.info("IMAGE_DOWNLOAD_RETRY", retryFields)
                    if (cooldownHost != null) {
                        val waitStartedAt = System.nanoTime()
                        cooldowns.await(cooldownHost)
                        totalCooldownMs += elapsedMilliseconds(waitStartedAt)
                    } else {
                        delay(500L)
                    }
                    attempt++
                }
            }
        }

        private suspend fun executeDownload(
            initialUrl: String,
            connectTimeoutMillis: Int,
            readTimeoutMillis: Int,
            totalTimeoutMillis: Long,
            cooldowns: LinovelibImageCooldown
        ): DownloadAttemptResult {
            var url = URL(initialUrl)
            val visitedUrls = mutableSetOf(url.redirectKey())
            var headersMs = 0L
            var cooldownMs = 0L
            var redirects = 0
            // 总超时仅统计网络传输时间，不把图床冷却等待算作下载超时。
            var remainingBudgetMillis = totalTimeoutMillis
            repeat(MAX_REDIRECTS + 1) {
                val waitStartedAt = System.nanoTime()
                cooldowns.await(url.host)
                cooldownMs += elapsedMilliseconds(waitStartedAt)
                if (remainingBudgetMillis <= 0L) {
                    throw SocketTimeoutException("Image download timed out after ${totalTimeoutMillis}ms")
                }
                val budgetInt = remainingBudgetMillis.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                val connection = url.openConnection() as HttpURLConnection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = minOf(connectTimeoutMillis, budgetInt)
                connection.readTimeout = minOf(readTimeoutMillis, budgetInt)
                connection.setRequestProperty("User-Agent", USER_AGENT)
                connection.setRequestProperty("Referer", "${LinovelibUrls.HOST}/")
                connection.setRequestProperty("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
                val hopStartedAt = System.nanoTime()
                val outcome = withTimeoutOrNull(remainingBudgetMillis) {
                    connection.readCancellable {
                        val headerStartedAt = System.nanoTime()
                        val status = connection.responseCode
                        headersMs += elapsedMilliseconds(headerStartedAt)
                        if (status in 200..299) {
                            if (connection.contentLengthLong > MAX_IMAGE_BYTES) throw ImageTooLargeException()
                            val readStartedAt = System.nanoTime()
                            val bytes = connection.inputStream.buffered().use { readLimited(it, currentCoroutineContext()) }
                            val readMs = elapsedMilliseconds(readStartedAt)
                            return@readCancellable HopOutcome.Completed(
                                DownloadAttemptResult(
                                    image = DownloadedLinovelibImage(bytes, connection.contentType.orEmpty()),
                                    statusCode = status,
                                    headersMs = headersMs,
                                    readMs = readMs,
                                    cooldownMs = cooldownMs,
                                    redirects = redirects
                                )
                            )
                        }
                        val location = if (status in redirectStatuses) connection.getHeaderField("Location") else null
                        if (location != null) {
                            val target = URL(url, location)
                            if (target.protocol == url.protocol) {
                                if (!visitedUrls.add(target.redirectKey())) throw ImageRedirectException("Image redirect loop")
                                // Check the actual target hostname before issuing the next GET.
                                url = target
                                redirects++
                                return@readCancellable HopOutcome.Redirected
                            }
                        }
                        val retryAfter = connection.getHeaderField("Retry-After")
                        val serverDate = connection.getHeaderField("Date")
                        val cooldown = LinovelibRequestPolicy.retryAfterDelayMillis(
                            statusCode = status,
                            retryAfter = retryAfter,
                            serverDate = serverDate
                        )
                        // 最后一次失败仍约束同一图床。有效的 0 秒也应跳过默认的半秒等待。
                        val cooldownHost = cooldown?.let {
                            cooldowns.postpone(url.host, it)
                            url.host
                        }
                        throw ImageHttpException(status, cooldownHost)
                    }
                }
                remainingBudgetMillis -= elapsedMilliseconds(hopStartedAt)
                when (outcome) {
                    is HopOutcome.Completed -> return outcome.result
                    HopOutcome.Redirected -> Unit
                    null -> throw SocketTimeoutException("Image download timed out after ${totalTimeoutMillis}ms")
                }
            }
            throw ImageRedirectException("Too many image redirects")
        }

        // 读取响应头和图片流都可能阻塞，部分实现的 disconnect 还会等待读锁。
        // 取消时让取章协程立即退出，关闭连接也交给 IO 线程，避免卡住宿主的调用线程。
        private suspend fun <T> HttpURLConnection.readCancellable(read: suspend () -> T): T =
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation {
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { disconnect() } }
                }
                // 沿用调用方的 IO 调度器和取消信号，读取响应头与正文流期间可随时感知取消。
                suspend {
                    try {
                        currentCoroutineContext().ensureActive()
                        read()
                    } finally {
                        runCatching { disconnect() }
                    }
                }.startCoroutine(continuation)
            }

        private fun URL.redirectKey(): String = toExternalForm().substringBefore('#')

        private fun readLimited(input: java.io.InputStream, context: CoroutineContext): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                context.ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_IMAGE_BYTES) {
                    throw ImageTooLargeException()
                }
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}

internal object LinovelibImageValidation {
    fun isValid(bytes: ByteArray, mimeType: String): Boolean =
        mimeType.trim().startsWith("image/", ignoreCase = true) &&
            hasSupportedSignature(bytes)

    fun hasSupportedSignature(bytes: ByteArray): Boolean =
        bytes.startsWith(0xff, 0xd8, 0xff) ||
            bytes.startsWith(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a) ||
            bytes.startsWithAscii("GIF87a") || bytes.startsWithAscii("GIF89a") ||
            (bytes.startsWithAscii("RIFF") && bytes.hasAsciiAt(8, "WEBP")) ||
            bytes.startsWithAscii("BM") ||
            (bytes.hasAsciiAt(4, "ftyp") && (bytes.hasAsciiAt(8, "avif") || bytes.hasAsciiAt(8, "avis")))

    private fun ByteArray.startsWith(vararg expected: Int): Boolean =
        size >= expected.size && expected.indices.all { index -> this[index].toInt() and 0xff == expected[index] }

    private fun ByteArray.startsWithAscii(expected: String): Boolean = hasAsciiAt(0, expected)

    private fun ByteArray.hasAsciiAt(offset: Int, expected: String): Boolean =
        size >= offset + expected.length && expected.indices.all { index ->
            this[offset + index].toInt() and 0xff == expected[index].code
        }
}

internal object LinovelibImageRules {
    fun isProtectedRemoteUrl(url: String): Boolean = runCatching {
        val uri = java.net.URI.create(url)
        val host = uri.host?.lowercase().orEmpty()
        uri.scheme.equals("https", ignoreCase = true) && (
            host == "readpai.com" || host.endsWith(".readpai.com") ||
                host == "linovelib.com" || host.endsWith(".linovelib.com") ||
                host == "bilinovel.com" || host.endsWith(".bilinovel.com") ||
                host == "bilinovel.net" || host.endsWith(".bilinovel.net")
            )
    }.getOrDefault(false)
}

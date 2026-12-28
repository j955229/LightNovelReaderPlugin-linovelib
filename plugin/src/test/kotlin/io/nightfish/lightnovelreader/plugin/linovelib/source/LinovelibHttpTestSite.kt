package io.nightfish.lightnovelreader.plugin.linovelib.source

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.Closeable
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

internal data class RecordedLinovelibRequest(
    val path: String,
    val query: String?,
    val headers: Map<String, String>
) {
    val cookies: Map<String, String> get() = headers["cookie"].orEmpty().split(';')
        .mapNotNull { part ->
            val value = part.trim().split('=', limit = 2)
            if (value.size == 2) value[0] to value[1] else null
        }.toMap()
}

internal class LinovelibHttpTestSite(handler: (HttpExchange) -> Unit) : Closeable {
    val requests = CopyOnWriteArrayList<RecordedLinovelibRequest>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            requests += RecordedLinovelibRequest(
                exchange.requestURI.path, exchange.requestURI.rawQuery,
                exchange.requestHeaders.entries.associate { it.key.lowercase() to it.value.joinToString("; ") }
            )
            exchange.use { handler(it) }
        }
        start()
    }
    val host = "http://127.0.0.1:${server.address.port}"

    fun client(
        diagnostics: LinovelibDiagnostics = LinovelibDiagnostics { _, _, _, _ -> },
        prompt: LinovelibSearchPrompt? = null,
        nowMillis: () -> Long = System::currentTimeMillis,
        captchaRecognizer: ((ByteArray) -> String?)? = null,
        readerPrompt: LinovelibSearchPrompt? = null,
        readerCaptchaRecognizer: ((ByteArray) -> String?)? = null
    ): LinovelibHttpClient {
        // Advance the existing coordinator's clock rather than waiting through retry delays.
        // Its timing, cooldown and fairness guarantees have their own behavioural tests.
        val clock = AtomicLong(1_000_000)
        return LinovelibHttpClient(
            host = host,
            diagnostics = diagnostics,
            searchPrompt = prompt,
            searchNowMillis = nowMillis,
            searchCaptchaRecognizer = captchaRecognizer,
            readerPrompt = readerPrompt,
            readerCaptchaRecognizer = readerCaptchaRecognizer,
            readerNowMillis = nowMillis,
            requestCoordinator = LinovelibRequestCoordinator(0) { clock.addAndGet(60_001) }
        )
    }

    override fun close() = server.stop(0)
}

// 保留正式请求额度，用同一只时钟观察重试、冷却和下一页的实际发出顺序。
internal fun clientWithVirtualClock(
    host: String,
    time: AtomicLong,
    prompt: LinovelibSearchPrompt? = null
) = LinovelibHttpClient(
    host = host,
    diagnostics = LinovelibDiagnostics { _, _, _, _ -> },
    searchPrompt = prompt,
    requestCoordinator = LinovelibRequestCoordinator(
        waitForWindow = { time.addAndGet(it) }, clock = time::get
    )
)

internal fun HttpExchange.respond(status: Int, body: String = "Response", contentType: String = "text/html; charset=UTF-8") {
    responseHeaders.add("Content-Type", contentType)
    val bytes = body.toByteArray()
    sendResponseHeaders(status, bytes.size.toLong())
    responseBody.use { it.write(bytes) }
}

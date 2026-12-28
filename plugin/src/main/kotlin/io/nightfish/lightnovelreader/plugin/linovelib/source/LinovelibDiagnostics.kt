package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.util.Log
import kotlin.coroutines.cancellation.CancellationException

internal class LinovelibDiagnostics(
    private val sink: (Int, String, String, Throwable?) -> Unit = ::writeAndroidLog
) {
    fun info(event: String, fields: Map<String, Any?>) {
        sink(Log.INFO, TAG, format(event, fields), null)
    }

    fun error(
        event: String,
        throwable: Throwable,
        fields: Map<String, Any?>
    ) {
        sink(Log.ERROR, TAG, format(event, fields), throwable)
    }

    // 验证图片的查询串可能出现在异常消息中。只保留异常类型和调用方筛选过的字段。
    fun searchError(event: String, failure: Throwable, fields: Map<String, Any?>) {
        sink(Log.ERROR, TAG, format(event, fields + ("reason" to failure.javaClass.simpleName)), null)
    }

    fun hasLoadFailure(html: String): Boolean = LOAD_FAILURE_MARKERS.any(html::contains)

    fun isSuccessfulHttpStatus(status: Int): Boolean = status in 200..399

    private fun format(event: String, fields: Map<String, Any?>): String = buildString {
        append(event)
        fields.forEach { (key, value) ->
            append(' ')
            append(key)
            append('=')
            append(value.toString().replace("\r", "\\r").replace("\n", "\\n"))
        }
    }

    private companion object {
        const val TAG = "LinovelibDiagnostic"
        val LOAD_FAILURE_MARKERS = listOf("內容加載失敗", "内容加载失败")
    }
}

internal fun Throwable.rethrowIfCancellation() {
    if (this is CancellationException) throw this
}

internal fun elapsedMilliseconds(startedAtNanos: Long): Long =
    (System.nanoTime() - startedAtNanos) / 1_000_000

private fun writeAndroidLog(level: Int, tag: String, message: String, throwable: Throwable?) {
    if (throwable == null) {
        Log.println(level, tag, message)
    } else {
        Log.e(tag, message, throwable)
    }
}

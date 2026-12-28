package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val CAPTCHA_CODE = Regex("[A-Za-z0-9]{4}")

/**
 * 搜索与阅读验证共用的自动识别规则：只尝试一次、严格校验 4 位结果、脱敏记录耗时与异常，
 * 并在自动提交被原站退回新的验证表单后关闭本会话的自动识别。
 * 不持有 Cookie、提交、弹窗或取消状态，这些由各自的验证会话处理。
 */
internal class LinovelibCaptchaAuto(
    private val recognizer: ((ByteArray) -> String?)?,
    private val event: String,
    private val diagnostics: LinovelibDiagnostics
) {
    @Volatile
    private var disabled = false

    /** 是否配置了本地识别能力；未配置时保持纯手动流程，不记录自动识别事件。 */
    val isConfigured: Boolean get() = recognizer != null

    /** 已熔断时记录一次 disabled 事件并返回 true，供无手动弹窗路径在取图前直接退出。 */
    fun recordDisabledIfNeeded(): Boolean {
        if (recognizer == null || !disabled) return false
        diagnostics.info(event, linkedMapOf("outcome" to "disabled"))
        return true
    }

    /** 对同一份验证码图片最多调用一次识别器；命中合法 4 位码返回结果，否则返回 null。 */
    suspend fun attempt(image: ByteArray): String? {
        val recognizer = recognizer ?: return null
        if (disabled) {
            diagnostics.info(event, linkedMapOf("outcome" to "disabled"))
            return null
        }
        val startedAt = System.nanoTime()
        val recognized = try {
            withContext(Dispatchers.Default) {
                recognizer(image)
            }
        } catch (failure: RuntimeException) {
            failure.rethrowIfCancellation()
            diagnostics.searchError(
                event,
                failure,
                linkedMapOf("outcome" to "error", "elapsedMs" to elapsedMilliseconds(startedAt))
            )
            return null
        }
        val elapsedMs = elapsedMilliseconds(startedAt)
        return if (recognized != null && CAPTCHA_CODE.matches(recognized)) {
            diagnostics.info(event, linkedMapOf("outcome" to "matched", "elapsedMs" to elapsedMs))
            recognized
        } else {
            diagnostics.info(event, linkedMapOf("outcome" to "miss", "elapsedMs" to elapsedMs))
            null
        }
    }

    /** 自动提交后原站仍返回验证表单：本会话停用自动识别，用新图走手动验证，直至重启或重载。 */
    fun onAutoSubmissionRejected() {
        disabled = true
        diagnostics.info(event, linkedMapOf("outcome" to "rejected"))
    }
}

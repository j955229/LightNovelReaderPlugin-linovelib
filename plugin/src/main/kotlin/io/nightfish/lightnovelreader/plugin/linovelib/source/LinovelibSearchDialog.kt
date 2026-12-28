package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.Selection
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inspector.WindowInspector
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class VerificationPromptKind {
    SEARCH,
    READER
}

/** API 3 只注入 Application。弹窗借用当前阅读器窗口，不启动插件自己的 Activity。 */
internal class LinovelibSearchDialog(private val context: Context) :
    LinovelibSearchPrompt, Application.ActivityLifecycleCallbacks {
    private class ActiveDialog(
        val dialog: AlertDialog,
        val preview: ImageView,
        val input: EditText
    )

    private val application get() = context.applicationContext as Application
    private val promptQueue = LinovelibRequestCoordinator(refillIntervalMillis = 0)
    @Volatile private var windows: LinovelibSearchWindow<Activity>? = null
    private var dialog: AlertDialog? = null
    private var dialogOwner: LinovelibSearchWindow<Activity>? = null
    @Volatile var onUnloadListener: (() -> Unit)? = null

    val readerPrompt: LinovelibSearchPrompt = LinovelibSearchPrompt { image, reason ->
        ask(VerificationPromptKind.READER, image, reason)
    }

    fun onLoad() {
        windows = LinovelibSearchWindow(::initialWindow, { !it.isFinishing && !it.isDestroyed }) {
            Toast.makeText(application, "请切到桌面再返回阅读器，验证会自动继续", Toast.LENGTH_LONG).show()
        }
        application.registerActivityLifecycleCallbacks(this)
    }

    fun onUnload() {
        onUnloadListener?.invoke()
        val previous = windows ?: return
        windows = null
        application.unregisterActivityLifecycleCallbacks(this)
        Handler(Looper.getMainLooper()).post {
            previous.close()
            if (dialogOwner === previous) {
                dialog?.dismiss()
            }
        }
    }

    override fun onActivityResumed(activity: Activity) {
        windows?.resume(activity)
    }

    override fun onActivityPaused(activity: Activity) {
        windows?.pause(activity)
    }

    override fun onActivityDestroyed(activity: Activity) {
        windows?.pause(activity)
        if (dialog?.ownerActivity === activity) dialog?.dismiss()
    }

    override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
    override fun onActivityStarted(activity: Activity) = Unit
    override fun onActivityStopped(activity: Activity) = Unit

    private fun initialWindow(): Activity? {
        // 在设置中刚启用插件时，当前窗口可能已经完成 onResume。
        if (Build.VERSION.SDK_INT >= 29) {
            val root = WindowInspector.getGlobalWindowViews().firstOrNull { it.hasWindowFocus() }
            var owner = root?.findViewById<View>(android.R.id.content)?.context
            while (owner is ContextWrapper) {
                if (owner is Activity) return owner
                owner = owner.baseContext
            }
        }
        return null
    }

    override suspend fun ask(image: ByteArray, reason: SearchPromptReason): SearchAnswer =
        ask(VerificationPromptKind.SEARCH, image, reason)

    suspend fun ask(
        kind: VerificationPromptKind,
        image: ByteArray,
        reason: SearchPromptReason
    ): SearchAnswer = promptQueue.execute {
        val picture = withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(image, 0, image.size, bounds)
            require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..1024)
            requireNotNull(BitmapFactory.decodeByteArray(image, 0, image.size))
        }
        try {
            withContext(Dispatchers.Main) {
                val owner = windows ?: throw SearchVerificationCancelled()
                var draft = CaptchaInputDraft()
                var result: SearchAnswer?
                do {
                    // 旋转屏幕只替换窗口，继续用原图和原来的验证请求。
                    val answer = CaptchaDialogAnswer()
                    val active = createDialog(kind, owner.await(), picture, reason, draft, answer)
                    dialog = active.dialog
                    dialogOwner = owner
                    try {
                        active.dialog.show()
                        result = when (val outcome = answer.await()) {
                            is CaptchaDialogOutcome.Answered -> outcome.answer
                            CaptchaDialogOutcome.RebuildForConfigChange -> {
                                draft = captureCaptchaInputDraft(active.input)
                                null
                            }
                            CaptchaDialogOutcome.PassiveDismiss -> {
                                throw SearchVerificationCancelled()
                            }
                        }
                    } finally {
                        if (dialog === active.dialog) {
                            dialog = null
                            dialogOwner = null
                        }
                        active.dialog.dismiss()
                        active.preview.setImageDrawable(null)
                    }
                } while (result == null)
                result
            }
        } finally {
            picture.recycle()
        }
    }

    private fun createDialog(
        kind: VerificationPromptKind,
        activity: Activity,
        bitmap: Bitmap,
        reason: SearchPromptReason,
        draft: CaptchaInputDraft,
        answer: CaptchaDialogAnswer
    ): ActiveDialog {
        val builder = AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
        val ui = builder.context
        fun dp(value: Int) = (value * ui.resources.displayMetrics.density + 0.5f).toInt()
        val input = createSearchCodeInput(ui).apply {
            restoreCaptchaInputDraft(this, draft)
        }
        val preview = ImageView(ui).apply {
            setImageDrawable(createCaptchaPreviewDrawable(ui.resources, bitmap))
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "原站验证码，点击换一张"
            setPadding(0, dp(8), 0, dp(8))
            setOnClickListener { answer.refresh() }
        }
        val content = LinearLayout(ui).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(12), dp(24), 0)
            addView(TextView(ui).apply {
                text = when (kind) {
                    VerificationPromptKind.SEARCH -> searchPromptMessage(reason)
                    VerificationPromptKind.READER -> readerPromptMessage(reason)
                }
            })
            addView(preview, LinearLayout.LayoutParams.MATCH_PARENT, dp(88))
            addView(input)
        }
        fun submit() {
            answer.submit(input.text.toString())
        }
        input.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                submit()
                true
            }
        }
        val title = when (kind) {
            VerificationPromptKind.SEARCH -> "Linovelib 搜索验证"
            VerificationPromptKind.READER -> "Linovelib 阅读验证"
        }
        val positiveLabel = when (kind) {
            VerificationPromptKind.SEARCH -> "验证并搜索"
            VerificationPromptKind.READER -> "继续阅读"
        }
        val alert = builder.setTitle(title)
            .setView(content)
            .setNeutralButton("换一张") { _, _ -> answer.refresh() }
            .setNegativeButton("取消") { _, _ -> answer.cancel() }
            .setPositiveButton(positiveLabel, null)
            .setOnCancelListener { answer.cancel() }
            .setOnDismissListener { answer.dismiss(activity.isChangingConfigurations) }
            .create().apply {
                setOwnerActivity(activity)
                setCanceledOnTouchOutside(false)
                window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
                setOnShowListener {
                    input.requestFocus()
                    restoreCaptchaInputSelection(input, draft)
                    getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() }
                }
            }
        return ActiveDialog(alert, preview, input)
    }
}

internal sealed interface CaptchaDialogOutcome {
    data class Answered(val answer: SearchAnswer) : CaptchaDialogOutcome
    object RebuildForConfigChange : CaptchaDialogOutcome
    object PassiveDismiss : CaptchaDialogOutcome
}

internal class CaptchaDialogAnswer {
    private val deferred = CompletableDeferred<CaptchaDialogOutcome>()

    fun submit(rawCode: String): Boolean =
        deferred.complete(CaptchaDialogOutcome.Answered(SearchAnswer.Submit(rawCode)))

    fun refresh(): Boolean =
        deferred.complete(CaptchaDialogOutcome.Answered(SearchAnswer.Refresh))

    fun cancel(): Boolean =
        deferred.complete(CaptchaDialogOutcome.Answered(SearchAnswer.Cancel))

    fun dismiss(isChangingConfigurations: Boolean): Boolean = deferred.complete(
        if (isChangingConfigurations) {
            CaptchaDialogOutcome.RebuildForConfigChange
        } else {
            CaptchaDialogOutcome.PassiveDismiss
        }
    )

    suspend fun await(): CaptchaDialogOutcome = deferred.await()
}

internal data class CaptchaInputDraft(
    val text: String = "",
    val selectionStart: Int = 0,
    val selectionEnd: Int = 0
)

internal fun clampSelection(textLength: Int, start: Int, end: Int): Pair<Int, Int> {
    val max = textLength.coerceAtLeast(0)
    val clampedStart = if (start < 0) max else start.coerceIn(0, max)
    val clampedEnd = if (end < 0) max else end.coerceIn(0, max)
    return clampedStart to clampedEnd
}

internal fun captureCaptchaInputDraft(input: EditText): CaptchaInputDraft = CaptchaInputDraft(
    text = input.text?.toString().orEmpty(),
    selectionStart = input.selectionStart,
    selectionEnd = input.selectionEnd
)

internal fun restoreCaptchaInputDraft(input: EditText, draft: CaptchaInputDraft) {
    if (draft.text.isEmpty()) return
    input.setText(draft.text)
    restoreCaptchaInputSelection(input, draft)
}

internal fun restoreCaptchaInputSelection(input: EditText, draft: CaptchaInputDraft) {
    if (draft.text.isEmpty()) return
    val text = input.text ?: return
    val (start, end) = clampSelection(text.length, draft.selectionStart, draft.selectionEnd)
    Selection.setSelection(text, start, end)
}

internal fun searchPromptMessage(reason: SearchPromptReason): String = when (reason) {
    SearchPromptReason.INITIAL -> "验证通过后自动继续搜索，免验证时长由原站决定。"
    SearchPromptReason.RETRY -> "验证未通过，请按新图重新输入。"
    SearchPromptReason.AUTO_REJECTED -> "自动识别未通过，请按新图手动输入。"
}

internal fun readerPromptMessage(reason: SearchPromptReason): String = when (reason) {
    SearchPromptReason.INITIAL -> "原站触发人机阅读验证，验证通过后自动继续加载章节，免验证时长由原站决定。"
    SearchPromptReason.RETRY -> "验证未通过，请按新图重新输入。"
    SearchPromptReason.AUTO_REJECTED -> "自动识别未通过，请按新图手动输入。"
}

internal fun createCaptchaPreviewDrawable(resources: Resources, bitmap: Bitmap): BitmapDrawable =
    BitmapDrawable(resources, bitmap).apply {
        isFilterBitmap = false
    }

internal fun createSearchCodeInput(context: Context) = EditText(context).apply {
    hint = "输入图片中的验证码"
    isSingleLine = true
    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_FORCE_ASCII
    isSaveEnabled = false
    if (Build.VERSION.SDK_INT >= 26) {
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }
}

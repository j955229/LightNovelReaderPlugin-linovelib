package io.nightfish.lightnovelreader.plugin.linovelib.source

import android.graphics.Bitmap
import android.os.Build
import android.text.InputType
import android.text.Selection
import android.view.View
import android.view.inputmethod.EditorInfo
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinovelibSearchDialogTest {
    @Test
    fun captchaIsPlainTextWithoutPasswordHints() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val input = createSearchCodeInput(instrumentation.targetContext)
            val editor = EditorInfo()
            input.onCreateInputConnection(editor)
            val mask = InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION
            assertEquals(InputType.TYPE_CLASS_TEXT, input.inputType and mask)
            assertEquals(InputType.TYPE_CLASS_TEXT, editor.inputType and mask)
            assertTrue(editor.imeOptions and EditorInfo.IME_FLAG_FORCE_ASCII != 0)
            assertFalse(input.isSaveEnabled)
            if (Build.VERSION.SDK_INT >= 26) {
                assertEquals(View.IMPORTANT_FOR_AUTOFILL_NO, input.importantForAutofill)
                assertTrue(input.autofillHints.isNullOrEmpty())
                assertTrue(editor.imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
            }

            val bitmap = Bitmap.createBitmap(61, 22, Bitmap.Config.ARGB_8888)
            try {
                val drawable = createCaptchaPreviewDrawable(instrumentation.targetContext.resources, bitmap)
                assertFalse(drawable.paint.isFilterBitmap)
            } finally {
                bitmap.recycle()
            }
        }
    }

    @Test
    fun manualCodeKeepsInputIntactAndRemovesWhitespaceOnlyOnSubmission() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val input = createSearchCodeInput(instrumentation.targetContext)
            for ((typed, expected) in listOf(
                "Ab12" to "Ab12",
                " Ab12 " to "Ab12",
                "A b 1 2" to "Ab12",
                "abc" to "abc",
                "abcdef" to "abcdef"
            )) {
                input.setText(typed)
                assertEquals(typed, input.text.toString())
                assertEquals(expected, SearchAnswer.Submit(input.text.toString()).code)
            }
        }
    }

    @Test
    fun captchaDraftHelpersRestoreTextAndSelectionAcrossRebuiltInputs() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val context = instrumentation.targetContext

            val firstInput = createSearchCodeInput(context)
            firstInput.setText("Ab12")
            firstInput.setSelection(2, 2)
            val firstDraft = captureCaptchaInputDraft(firstInput)
            assertEquals(CaptchaInputDraft("Ab12", 2, 2), firstDraft)

            val secondInput = createSearchCodeInput(context)
            restoreCaptchaInputDraft(secondInput, firstDraft)
            secondInput.requestFocus()
            restoreCaptchaInputSelection(secondInput, firstDraft)
            assertEquals("Ab12", secondInput.text.toString())
            assertEquals(2, secondInput.selectionStart)
            assertEquals(2, secondInput.selectionEnd)

            secondInput.text.insert(2, "X")
            val secondDraft = captureCaptchaInputDraft(secondInput)
            assertEquals(CaptchaInputDraft("AbX12", 3, 3), secondDraft)

            val thirdInput = createSearchCodeInput(context)
            restoreCaptchaInputDraft(thirdInput, secondDraft)
            assertEquals("AbX12", thirdInput.text.toString())
            assertEquals(3, thirdInput.selectionStart)
            assertEquals(3, thirdInput.selectionEnd)

            val rangeDraft = CaptchaInputDraft("Ab12", 1, 3)
            val rangeInput = createSearchCodeInput(context)
            restoreCaptchaInputDraft(rangeInput, rangeDraft)
            assertEquals("Ab12", rangeInput.text.toString())
            assertEquals(1, rangeInput.selectionStart)
            assertEquals(3, rangeInput.selectionEnd)

            val reversedDraft = CaptchaInputDraft("Ab12", 3, 1)
            val reversedInput = createSearchCodeInput(context)
            restoreCaptchaInputDraft(reversedInput, reversedDraft)
            assertEquals("Ab12", reversedInput.text.toString())
            assertEquals(3, reversedInput.selectionStart)
            assertEquals(1, reversedInput.selectionEnd)

            val clampedInput = createSearchCodeInput(context)
            restoreCaptchaInputDraft(clampedInput, CaptchaInputDraft("Ab12", 10, 1))
            assertEquals("Ab12", clampedInput.text.toString())
            assertEquals(4, clampedInput.selectionStart)
            assertEquals(1, clampedInput.selectionEnd)

            val noSelectionSource = createSearchCodeInput(context)
            noSelectionSource.setText("Ab12")
            Selection.removeSelection(noSelectionSource.text)
            val noSelectionDraft = captureCaptchaInputDraft(noSelectionSource)
            assertEquals(CaptchaInputDraft("Ab12", -1, -1), noSelectionDraft)

            val restoredFromNegative = createSearchCodeInput(context)
            restoreCaptchaInputDraft(restoredFromNegative, noSelectionDraft)
            assertEquals("Ab12", restoredFromNegative.text.toString())
            assertEquals(4, restoredFromNegative.selectionStart)
            assertEquals(4, restoredFromNegative.selectionEnd)

            val emptyInput = createSearchCodeInput(context)
            restoreCaptchaInputDraft(emptyInput, CaptchaInputDraft())
            restoreCaptchaInputDraft(emptyInput, CaptchaInputDraft("", -1, 5))
            assertEquals("", emptyInput.text.toString())
        }
    }
}

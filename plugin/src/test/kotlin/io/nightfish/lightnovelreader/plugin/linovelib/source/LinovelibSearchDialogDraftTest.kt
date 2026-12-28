package io.nightfish.lightnovelreader.plugin.linovelib.source

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinovelibSearchDialogDraftTest {
    @Test
    fun defaultDraftStartsEmptyAtOrigin() {
        assertEquals(CaptchaInputDraft("", 0, 0), CaptchaInputDraft())
    }

    @Test
    fun clampSelectionHandlesEmptyAndNegativeTextLengths() {
        assertEquals(0 to 0, clampSelection(0, 0, 0))
        assertEquals(0 to 0, clampSelection(0, -1, -1))
        assertEquals(0 to 0, clampSelection(0, 5, 2))
        assertEquals(0 to 0, clampSelection(-3, 1, 2))
        assertEquals(0 to 0, clampSelection(-3, -1, -1))
    }

    @Test
    fun clampSelectionFallsBackNegativeIndicesToTextLength() {
        assertEquals(4 to 4, clampSelection(4, -1, -1))
        assertEquals(4 to 2, clampSelection(4, -1, 2))
        assertEquals(2 to 4, clampSelection(4, 2, -1))
        assertEquals(4 to 4, clampSelection(4, -10, -5))
    }

    @Test
    fun clampSelectionPreservesNormalAndReversedRangesAndClampsOutOfBounds() {
        assertEquals(0 to 0, clampSelection(4, 0, 0))
        assertEquals(2 to 2, clampSelection(4, 2, 2))
        assertEquals(4 to 4, clampSelection(4, 4, 4))
        assertEquals(1 to 3, clampSelection(4, 1, 3))
        assertEquals(0 to 4, clampSelection(4, 0, 4))
        assertEquals(3 to 1, clampSelection(4, 3, 1))
        assertEquals(4 to 0, clampSelection(4, 4, 0))
        assertEquals(4 to 4, clampSelection(4, 10, 10))
        assertEquals(1 to 4, clampSelection(4, 1, 10))
        assertEquals(4 to 1, clampSelection(4, 10, 1))
        assertEquals(4 to 4, clampSelection(4, 99, 100))
    }

    @Test
    fun explicitCancelSubmitAndRefreshWinOverDismiss() = runBlocking {
        val cancelledBeforeConfigChange = CaptchaDialogAnswer()
        assertTrue(cancelledBeforeConfigChange.cancel())
        assertFalse(cancelledBeforeConfigChange.dismiss(isChangingConfigurations = true))
        assertEquals(
            CaptchaDialogOutcome.Answered(SearchAnswer.Cancel),
            cancelledBeforeConfigChange.await()
        )

        val cancelledBeforePassiveDismiss = CaptchaDialogAnswer()
        assertTrue(cancelledBeforePassiveDismiss.cancel())
        assertFalse(cancelledBeforePassiveDismiss.dismiss(isChangingConfigurations = false))
        assertEquals(
            CaptchaDialogOutcome.Answered(SearchAnswer.Cancel),
            cancelledBeforePassiveDismiss.await()
        )

        val submittedBeforeConfigChange = CaptchaDialogAnswer()
        assertTrue(submittedBeforeConfigChange.submit(" Ab12 "))
        assertFalse(submittedBeforeConfigChange.dismiss(isChangingConfigurations = true))
        val submitted = submittedBeforeConfigChange.await()
        assertTrue(submitted is CaptchaDialogOutcome.Answered)
        val submitAnswer = (submitted as CaptchaDialogOutcome.Answered).answer
        assertTrue(submitAnswer is SearchAnswer.Submit)
        assertEquals("Ab12", (submitAnswer as SearchAnswer.Submit).code)

        val refreshedBeforeConfigChange = CaptchaDialogAnswer()
        assertTrue(refreshedBeforeConfigChange.refresh())
        assertFalse(refreshedBeforeConfigChange.dismiss(isChangingConfigurations = true))
        assertEquals(
            CaptchaDialogOutcome.Answered(SearchAnswer.Refresh),
            refreshedBeforeConfigChange.await()
        )
    }

    @Test
    fun dismissDistinguishesConfigChangeRebuildFromPassiveCloseAndExplicitCancel() = runBlocking {
        val configChangeDismiss = CaptchaDialogAnswer()
        assertTrue(configChangeDismiss.dismiss(isChangingConfigurations = true))
        assertFalse(configChangeDismiss.cancel())
        assertFalse(configChangeDismiss.submit("Ab12"))
        assertEquals(CaptchaDialogOutcome.RebuildForConfigChange, configChangeDismiss.await())

        val passiveDismiss = CaptchaDialogAnswer()
        assertTrue(passiveDismiss.dismiss(isChangingConfigurations = false))
        assertFalse(passiveDismiss.cancel())
        assertFalse(passiveDismiss.submit("Ab12"))
        val passiveOutcome = passiveDismiss.await()
        assertEquals(CaptchaDialogOutcome.PassiveDismiss, passiveOutcome)
        assertNotEquals(CaptchaDialogOutcome.Answered(SearchAnswer.Cancel), passiveOutcome)
    }
}

package com.phoenix.droidvault

import com.phoenix.droidvault.models.AppInstallInfo
import com.phoenix.droidvault.models.BatchInstallUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchInstallUiTest {

    private fun app(status: String, selected: Boolean = true, analyzed: Boolean = true) =
        AppInstallInfo(
            label = "Demo",
            packageName = "com.example.demo",
            status = status,
            isSelected = selected,
            isAnalysisComplete = analyzed
        )

    @Test
    fun `a completed sub-second run still reports a non-zero duration`() {
        // The dialogs use totalTime > 0 as the "finished" sentinel. Reporting 0
        // for 0.2s dropped a finished run back to the selection screen.
        assertEquals(1L, BatchInstallUi.durationSeconds(0L))
        assertEquals(1L, BatchInstallUi.durationSeconds(999L))
        assertEquals(1L, BatchInstallUi.durationSeconds(1_000L))
        assertEquals(1L, BatchInstallUi.durationSeconds(1_999L))
        assertEquals(2L, BatchInstallUi.durationSeconds(2_000L))
        assertEquals(60L, BatchInstallUi.durationSeconds(60_000L))
        assertEquals(1L, BatchInstallUi.durationSeconds(-500L))
    }

    @Test
    fun `an errored selected app marks a finished run as having errors`() {
        val apps = listOf(app("Done"), app("Error"))
        assertTrue(BatchInstallUi.hasErrors(apps, false, false, 12L))
        assertFalse("still running is not a finished run", BatchInstallUi.hasErrors(apps, true, false, 12L))
        assertFalse("still analyzing is not a finished run", BatchInstallUi.hasErrors(apps, false, true, 12L))
        assertFalse("selection phase has no result yet", BatchInstallUi.hasErrors(apps, false, false, 0L))
    }

    @Test
    fun `unselected, unanalyzed and clean runs are not reported as errored`() {
        assertFalse(
            "an unselected app's old error is irrelevant",
            BatchInstallUi.hasErrors(listOf(app("Error", selected = false)), false, false, 12L)
        )
        assertFalse(
            "an app still being analyzed has no install result",
            BatchInstallUi.hasErrors(listOf(app("Error", analyzed = false)), false, false, 12L)
        )
        assertFalse(
            BatchInstallUi.hasErrors(listOf(app("Done")), false, false, 12L)
        )
    }

    @Test
    fun `the heading matches the body's state`() {
        assertEquals("Batch Installer", BatchInstallUi.headerTitle(false, false, 0L, false))
        assertEquals("Analyzing Apps...", BatchInstallUi.headerTitle(false, true, 0L, false))
        assertEquals("Installing...", BatchInstallUi.headerTitle(true, false, 0L, false))
        assertEquals("Installation Complete", BatchInstallUi.headerTitle(false, false, 5L, false))
        assertEquals(
            "Installation Finished with Errors",
            BatchInstallUi.headerTitle(false, false, 5L, true)
        )
        assertEquals(
            "a running batch is never titled complete even with an earlier error",
            "Installing...",
            BatchInstallUi.headerTitle(true, false, 5L, true)
        )
    }
}

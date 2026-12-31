package com.phoenix.droidvault.models

/**
 * Pure presentation rules for the batch installer.
 *
 * The dialog uses `totalTime > 0` as "a run happened", so a completed
 * sub-second install must still report a non-zero duration or the UI drops
 * back to the selection state after the work already finished.
 */
object BatchInstallUi {
    /** Floor-to-seconds, with a completed run never reported as zero seconds. */
    fun durationSeconds(elapsedMs: Long): Long = maxOf(1L, elapsedMs / 1000L)

    /**
     * True only for a finished run that still has a failed selected app.
     * A running or analyzing batch is never labelled as finished.
     */
    fun hasErrors(
        apps: List<AppInstallInfo>,
        isRunning: Boolean,
        isAnalyzing: Boolean,
        totalTime: Long
    ): Boolean =
        !isRunning && !isAnalyzing && totalTime > 0L &&
            apps.any { it.isSelected && it.isAnalysisComplete && it.status == "Error" }

    /** The heading that matches the body's actual state. */
    fun headerTitle(
        isRunning: Boolean,
        isAnalyzing: Boolean,
        totalTime: Long,
        hasErrors: Boolean
    ): String = when {
        isRunning -> "Installing..."
        isAnalyzing -> "Analyzing Apps..."
        totalTime > 0L && hasErrors -> "Installation Finished with Errors"
        totalTime > 0L -> "Installation Complete"
        else -> "Batch Installer"
    }
}

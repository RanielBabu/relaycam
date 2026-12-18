package com.relaycam

/** Resolves the configured source's current OBS tally from a fresh state snapshot. */
object ObsTallyState {
    fun resolve(
        videoActive: Boolean,
        studioModeEnabled: Boolean,
        sourceEnabledInPreview: Boolean?
    ): String = when {
        videoActive -> "Program"
        !studioModeEnabled -> "Idle"
        sourceEnabledInPreview == null -> "Unknown"
        sourceEnabledInPreview -> "Preview"
        else -> "Idle"
    }
}

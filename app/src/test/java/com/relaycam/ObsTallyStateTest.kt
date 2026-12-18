package com.relaycam

import org.junit.Assert.assertEquals
import org.junit.Test

class ObsTallyStateTest {
    @Test
    fun `source active in program takes precedence over preview`() {
        assertEquals("Program", ObsTallyState.resolve(
            videoActive = true,
            studioModeEnabled = true,
            sourceEnabledInPreview = true
        ))
    }

    @Test
    fun `enabled source in active preview is preview`() {
        assertEquals("Preview", ObsTallyState.resolve(
            videoActive = false,
            studioModeEnabled = true,
            sourceEnabledInPreview = true
        ))
    }

    @Test
    fun `non program source is idle when studio mode is off`() {
        assertEquals("Idle", ObsTallyState.resolve(
            videoActive = false,
            studioModeEnabled = false,
            sourceEnabledInPreview = null
        ))
    }

    @Test
    fun `missing preview state remains unknown`() {
        assertEquals("Unknown", ObsTallyState.resolve(
            videoActive = false,
            studioModeEnabled = true,
            sourceEnabledInPreview = null
        ))
    }
}

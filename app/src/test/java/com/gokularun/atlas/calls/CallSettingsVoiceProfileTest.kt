package com.gokularun.atlas.calls

import com.gokularun.atlas.settings.FeatureFlagsCapsuleTest.MemoryPrefs
import org.junit.Assert.assertEquals
import org.junit.Test

class CallSettingsVoiceProfileTest {
    @Test fun activeProfileSurvivesReopeningSettings() {
        val prefs = MemoryPrefs()
        val settings = CallSettings(prefs)
        settings.save(settings.state.value.copy(activeVoiceProfileId = "work"))

        val reopened = CallSettings(prefs).state.value
        assertEquals("work", reopened.activeVoiceProfileId)
    }
}

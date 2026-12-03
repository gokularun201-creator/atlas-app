package com.gokularun.atlas.about.ui

import org.junit.Rule
import com.gokularun.atlas.i18n.ChineseTexts
import com.gokularun.atlas.about.CheckStatus
import com.gokularun.atlas.about.ReleaseInfo
import com.gokularun.atlas.about.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutCopyTest {
    @get:Rule val texts = ChineseTexts()

    private val r020 = ReleaseInfo("0.2.0", "Atlas 0.2.0", "- 新", "2026-11-05", "https://github.com/gokularun201-creator/atlas-app/releases/tag/v0.2.0", null)
    private val r010 = r020.copy(version = "0.1.0")

    @Test
    fun checkRowStates() {
        assertEquals(AboutCopy.CheckValue(null), AboutCopy.checkValue(UpdateState()))
        assertTrue(AboutCopy.checkValue(UpdateState(status = CheckStatus.Checking)).spinner)
        // 连不上但早先查到过新版:照样提示有新版
        assertTrue(AboutCopy.checkValue(UpdateState(latest = r020, update = r020, status = CheckStatus.Failed)).dot)
    }
}

package com.gokularun.atlas.core.device.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibilityListTest {
    private val atlas = PermissionCommands.accessibilityService("com.gokularun.atlas")
    private val atlasLong = "com.gokularun.atlas/com.gokularun.atlas.a11y.AtlasAccessibilityService"
    private val other = "com.example.reader/.ReaderService"
    private val other2 = "org.sample.keys/org.sample.keys.KeyService"

    @Test
    fun emptyOrUnsetValues() {
        listOf(null, "", "   ", "null", "null\n", ":", " : ").forEach { raw ->
            assertEquals("raw=$raw", emptyList<String>(), AccessibilityList.entries(raw))
            assertFalse(AccessibilityList.contains(raw, atlas))
            assertEquals(atlas, AccessibilityList.with(raw, atlas))
            assertEquals("", AccessibilityList.without(raw, atlas))
        }
    }

    @Test
    fun appendKeepsOtherServicesInOrder() {
        assertEquals("$other:$atlas", AccessibilityList.with(other, atlas))
        assertEquals("$other:$other2:$atlas", AccessibilityList.with("$other:$other2\n", atlas))
    }

    @Test
    fun alreadyPresentIsNotDuplicated() {
        assertEquals("$other:$atlas", AccessibilityList.with("$other:$atlas", atlas))
        // 系统里存的是完整类名写法,也算已经有了
        assertEquals("$atlasLong:$other", AccessibilityList.with("$atlasLong:$other", atlas))
        assertTrue(AccessibilityList.contains(atlasLong, atlas))
    }

    @Test
    fun removeKeepsOthersAndHandlesBothSpellings() {
        assertEquals("$other:$other2", AccessibilityList.without("$other:$atlas:$other2", atlas))
        assertEquals(other, AccessibilityList.without("$atlasLong:$other", atlas))
        assertEquals(other, AccessibilityList.without(other, atlas))
        assertEquals("", AccessibilityList.without(atlas, atlas))
    }

    @Test
    fun strayColonsAndSpacesAreCleanedUp() {
        assertEquals("$other:$other2:$atlas", AccessibilityList.with(":$other:: $other2 :", atlas))
        assertEquals("$other:$other2", AccessibilityList.without("$other::$atlas:$other2:", atlas))
    }

    @Test
    fun differentServiceOfSamePackageIsNotConfused() {
        val sibling = "com.gokularun.atlas/.a11y.OtherService"
        assertFalse(AccessibilityList.contains(sibling, atlas))
        assertEquals(sibling, AccessibilityList.without("$sibling:$atlas", atlas))
    }
}

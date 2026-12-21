package com.resomi.chareditor.domain.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TagCategoryTest {
    @Test
    fun toggle_scriptStyle_replacesAndNeverClearsToEmpty() {
        val start = listOf("楷")
        assertEquals(listOf("行"), GlyphTag.toggle(start, GlyphTag.XING))
        assertEquals(listOf("草"), GlyphTag.toggle(listOf("行"), GlyphTag.CAO))
        // Tapping active script style keeps it active.
        assertEquals(listOf("草"), GlyphTag.toggle(listOf("草"), GlyphTag.CAO))
    }

    @Test
    fun toggle_variantAndQuality_areMutuallyExclusiveAndToggleableOff() {
        var tags = listOf("楷")
        tags = GlyphTag.toggle(tags, GlyphTag.YI)
        assertEquals(listOf("楷", "異"), tags)

        tags = GlyphTag.toggle(tags, GlyphTag.RI)
        assertEquals(listOf("楷", "日"), tags)

        tags = GlyphTag.toggle(tags, GlyphTag.RI)
        assertEquals(listOf("楷"), tags)

        tags = GlyphTag.toggle(tags, GlyphTag.GAI)
        assertEquals(listOf("楷", "改"), tags)

        tags = GlyphTag.toggle(tags, GlyphTag.YOU)
        assertEquals(listOf("楷", "優"), tags)

        tags = GlyphTag.toggle(tags, GlyphTag.YOU)
        assertEquals(listOf("楷"), tags)
    }

    @Test
    fun toggle_fromEmptyTags_restoresDefaultScriptStyle() {
        assertEquals(listOf("楷", "異"), GlyphTag.toggle(emptyList(), GlyphTag.YI))
    }

    @Test
    fun activeIn_matchesFirstSeenPrecedenceWithToggle() {
        val legacy = listOf("異", "簡", "自訂", "行", "楷")
        assertEquals(GlyphTag.XING, GlyphTag.activeIn(legacy, TagCategory.SCRIPT_STYLE))
        assertEquals(GlyphTag.YI, GlyphTag.activeIn(legacy, TagCategory.VARIANT))
        assertNull(GlyphTag.activeIn(legacy, TagCategory.QUALITY))

        val updated = GlyphTag.toggle(legacy, GlyphTag.GAI)
        assertEquals(listOf("行", "異", "改", "自訂"), updated)
    }

    @Test
    fun ptClamped_andDeduplicateAdjacent_returnIndependentSnapshots() {
        assertEquals(Pt(0, 511), Pt(-10, 600).clamped())
        assertEquals(Pt(128, 256), Pt(128, 256).clamped())

        val mutable = mutableListOf(Pt(10, 20))
        val snapshot = Stroke(mutable).deduplicatedDots()
        mutable[0] = Pt(99, 99)
        assertEquals(listOf(Pt(10, 20)), snapshot)
    }

    @Test
    fun characterHelpers_validateBmpCjkRangeAndInvariants() {
        assertEquals("4E8C", Character.codeFor("二"))
        assertTrue(Character.isValidBmpCjk("二"))
        assertTrue(Character.isValidBmpCjk("\u4000"))
        assertTrue(Character.isValidBmpCjk("\u9FFF"))
        assertFalse(Character.isValidBmpCjk("A"))
        assertFalse(Character.isValidBmpCjk("一二"))
        assertFalse(Character.isValidBmpCjk("\uD800"))
        assertFalse(Character.isValidBmpCjk("\uD840\uDC00"))
        assertNull(GlyphTag.fromLabel("unknown"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun character_rejectsEmptyGlyphs() {
        Character(code = "4E8C", text = "二", glyphs = emptyList())
    }

    @Test(expected = IllegalArgumentException::class)
    fun character_rejectsLoneSurrogate() {
        Character.createEmpty("\uD800")
    }

    @Test(expected = IllegalArgumentException::class)
    fun character_rejectsNonBmpAndAscii() {
        Character.createEmpty("A")
    }
}

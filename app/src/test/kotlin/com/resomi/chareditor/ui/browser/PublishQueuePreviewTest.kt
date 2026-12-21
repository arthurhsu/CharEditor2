package com.resomi.chareditor.ui.browser

import com.resomi.chareditor.data.local.DraftEntity
import com.resomi.chareditor.domain.codec.CharacterJsonCodec
import com.resomi.chareditor.domain.model.CharStatus
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublishQueuePreviewTest {
    @Test
    fun buildQueuedCharPreviews_computesCountsAndHandlesCorruptedJsonGracefully() {
        val validChar =
            Character(
                code = "4E8C",
                text = "二",
                glyphs =
                    listOf(
                        Glyph(
                            tags = listOf("楷"),
                            strokes =
                                listOf(
                                    Stroke(listOf(Pt(100, 150), Pt(400, 150))),
                                    Stroke(listOf(Pt(80, 350), Pt(250, 340), Pt(430, 350))),
                                ),
                        ),
                        Glyph(
                            tags = listOf("行"),
                            strokes = listOf(Stroke(listOf(Pt(100, 200), Pt(400, 200)))),
                        ),
                    ),
            )
        val validDraft =
            DraftEntity(
                code = "4E8C",
                text = "二",
                jsonBody = CharacterJsonCodec.encode(validChar),
                tagsCsv = "楷,行",
                status = CharStatus.READY_TO_PUBLISH,
                localContentSha256 = "sha1",
                dirty = true,
                updatedAt = 10L,
            )
        val corruptDraft =
            DraftEntity(
                code = "4E00",
                text = "一",
                jsonBody = "{not-valid-json",
                tagsCsv = "",
                status = CharStatus.READY_TO_PUBLISH,
                localContentSha256 = "sha2",
                dirty = true,
                updatedAt = 20L,
            )

        val previews = buildQueuedCharPreviews(listOf(validDraft, corruptDraft))
        assertEquals(2, previews.size)

        val first = previews[0]
        assertFalse(first.isCorrupted)
        assertEquals(2, first.glyphCount)
        assertEquals(3, first.strokeCount)
        assertEquals(7, first.pointCount)
        assertEquals(2, first.primaryStrokes.size)
        assertEquals("楷,行", first.tagsLabel)

        val second = previews[1]
        assertTrue(second.isCorrupted)
        assertEquals(0, second.strokeCount)
    }

    @Test
    fun buildQueuedCharPreviews_usesFirstNonEmptyGlyphAndFlagsCodeMismatch() {
        val secondGlyphChar =
            Character(
                code = "6C38",
                text = "永",
                glyphs =
                    listOf(
                        Glyph(tags = listOf("楷"), strokes = emptyList()),
                        Glyph(tags = listOf("行"), strokes = listOf(Stroke(listOf(Pt(10, 10), Pt(200, 200))))),
                    ),
            )
        val validDraft =
            DraftEntity(
                code = "6C38",
                text = "永",
                jsonBody = CharacterJsonCodec.encode(secondGlyphChar),
                tagsCsv = "楷,行",
                status = CharStatus.READY_TO_PUBLISH,
                localContentSha256 = "sha3",
                dirty = true,
                updatedAt = 30L,
            )
        val mismatchedDraft =
            DraftEntity(
                code = "4E8C",
                text = "二",
                jsonBody = CharacterJsonCodec.encode(secondGlyphChar),
                tagsCsv = "楷",
                status = CharStatus.READY_TO_PUBLISH,
                localContentSha256 = "sha4",
                dirty = true,
                updatedAt = 40L,
            )

        val previews = buildQueuedCharPreviews(listOf(validDraft, mismatchedDraft))
        assertFalse(previews[0].isCorrupted)
        assertEquals(1, previews[0].primaryStrokes.size)
        assertTrue(previews[1].isCorrupted)
    }
}

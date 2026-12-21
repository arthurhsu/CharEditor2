package com.resomi.chareditor.domain.codec

import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CharacterJsonCodecTest {
    private fun loadFixture(name: String): String {
        val stream =
            requireNotNull(javaClass.classLoader?.getResourceAsStream("fixtures/$name")) {
                "Missing test fixture: fixtures/$name"
            }
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    @Test
    fun decodeAndEncode_goldenFixture4E8C_preservesSchemaAndExactNumericParity() {
        val raw = loadFixture("4E8C.json")
        val decoded = CharacterJsonCodec.decode(raw)

        assertEquals("4E8C", decoded.code)
        assertEquals("二", decoded.text)
        assertEquals(1, decoded.glyphs.size)
        assertEquals(listOf("楷"), decoded.glyphs[0].tags)
        assertEquals(2, decoded.glyphs[0].strokes.size)

        val encoded = CharacterJsonCodec.encode(decoded)
        assertEquals(decoded, CharacterJsonCodec.decode(encoded))

        val upstreamStrokes =
            Json
                .parseToJsonElement(raw)
                .jsonObject["glyphs"]!!
                .jsonArray[0]
                .jsonObject["strokes"]!!
                .jsonArray
        val encodedStrokes =
            Json
                .parseToJsonElement(encoded)
                .jsonObject["glyphs"]!!
                .jsonArray[0]
                .jsonObject["strokes"]!!
                .jsonArray
        assertEquals(upstreamStrokes.size, encodedStrokes.size)

        for (s in 0 until upstreamStrokes.size) {
            val expectedSplines = upstreamStrokes[s].jsonObject["splines"]!!.jsonArray
            val actualSplines = encodedStrokes[s].jsonObject["splines"]!!.jsonArray
            assertEquals(expectedSplines.size, actualSplines.size)
            for (k in 0 until expectedSplines.size) {
                val expTokens = expectedSplines[k].jsonPrimitive.content.split(" ")
                val actTokens = actualSplines[k].jsonPrimitive.content.split(" ")
                assertEquals(expTokens.size, actTokens.size)
                for (t in expTokens.indices) {
                    val expNum = expTokens[t].toDoubleOrNull()
                    if (expNum != null) {
                        assertEquals(expNum, actTokens[t].toDouble(), 1e-9)
                    } else {
                        assertEquals(expTokens[t], actTokens[t])
                    }
                }
            }
        }
    }

    @Test
    fun decode_goldenFixture6C38_handlesLegacyFloatDotsCleanly() {
        val raw = loadFixture("6C38.json")
        val decoded = CharacterJsonCodec.decode(raw)

        assertEquals("6C38", decoded.code)
        assertEquals("永", decoded.text)
        assertEquals(1, decoded.glyphs.size)
        assertEquals(5, decoded.glyphs[0].strokes.size)
        // First dot in 6C38.json is [219.2, 68.55] -> rounds to Pt(219, 69).
        assertEquals(
            Pt(219, 69),
            decoded.glyphs[0]
                .strokes[0]
                .dots
                .first(),
        )

        val reEncoded = CharacterJsonCodec.encode(decoded)
        assertEquals(decoded, CharacterJsonCodec.decode(reEncoded))
    }

    @Test
    fun encode_emitsDefaultsAndCanonicalKeyOrderAtAllLevels() {
        val emptyGlyph = Character(code = "4E00", text = "一", glyphs = listOf(Glyph(tags = emptyList(), strokes = emptyList())))
        assertEquals(
            """{"code":"4E00","text":"一","glyphs":[{"tags":[],"strokes":[]}]}""",
            CharacterJsonCodec.encode(emptyGlyph),
        )

        // Single-point stroke emits empty splines array with dots before splines.
        val oneDot =
            Character(
                code = "4E00",
                text = "一",
                glyphs = listOf(Glyph(tags = listOf("楷"), strokes = listOf(Stroke(listOf(Pt(10, 20)))))),
            )
        assertEquals(
            """{"code":"4E00","text":"一","glyphs":[{"tags":["楷"],"strokes":[{"dots":[10,20],"splines":[]}]}]}""",
            CharacterJsonCodec.encode(oneDot),
        )
    }

    @Test
    fun decode_deduplicatesAdjacentFloatDotsClampsEdgesAndRecomputesStaleSplines() {
        val input =
            """{"code":"4E00","text":"一","glyphs":[{"tags":["楷","楷"],"strokes":[""" +
                """{"dots":[-0.6,200.1,0.2,200.4,511.6,300.0],"splines":null}]}]}"""
        val decoded = CharacterJsonCodec.decode(input)
        assertEquals(listOf("楷"), decoded.glyphs[0].tags)
        assertEquals(listOf(Pt(0, 200), Pt(511, 300)), decoded.glyphs[0].strokes[0].dots)

        // Round-trip is strictly idempotent and recomputes splines from dots.
        val encoded = CharacterJsonCodec.encode(decoded)
        assertEquals(decoded, CharacterJsonCodec.decode(encoded))
        assertTrue(encoded.contains(""""splines":["M 0 200 C 0 200 511 300 511 300"]"""))
    }

    @Test
    fun decode_ignoresUnknownKeysAndNormalizesEmptyGlyphs() {
        val input = """{"code":"4e00","text":"一","extraField":123,"glyphs":[]}"""
        val decoded = CharacterJsonCodec.decode(input)
        assertEquals("4E00", decoded.code)
        assertEquals(1, decoded.glyphs.size)
        assertEquals(listOf("楷"), decoded.glyphs[0].tags)
        assertTrue(decoded.glyphs[0].strokes.isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun decode_rejectsMismatchedCodeAndText() {
        CharacterJsonCodec.decode("""{"code":"4E00","text":"二","glyphs":[]}""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun decode_rejectsOddLengthDots() {
        CharacterJsonCodec.decode(
            """{"code":"4E00","text":"一","glyphs":[{"tags":["楷"],"strokes":[{"dots":[10,20,30]}]}]}""",
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun decode_rejectsWildlyOutOfRangeCoordinate() {
        CharacterJsonCodec.decode(
            """{"code":"4E00","text":"一","glyphs":[{"tags":["楷"],"strokes":[{"dots":[1e20,100]}]}]}""",
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun decode_rejectsOverflowingFloatCoordinate() {
        CharacterJsonCodec.decode(
            """{"code":"4E00","text":"一","glyphs":[{"tags":["楷"],"strokes":[{"dots":[1e309,100]}]}]}""",
        )
    }

    @Test
    fun sha256Hex_matchesNistVectorAndCanonicalHashIsDeterministic() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            CharacterJsonCodec.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )

        val base = Character.createEmpty("一")
        val edited = base.copy(glyphs = listOf(Glyph(strokes = listOf(Stroke(listOf(Pt(10, 20), Pt(300, 20)))))))
        val hash1 = CharacterJsonCodec.canonicalSha256(base)
        val hash2 = CharacterJsonCodec.canonicalSha256(base)
        val hashEdited = CharacterJsonCodec.canonicalSha256(edited)

        assertEquals(hash1, hash2)
        assertTrue(hash1 != hashEdited)
    }
}

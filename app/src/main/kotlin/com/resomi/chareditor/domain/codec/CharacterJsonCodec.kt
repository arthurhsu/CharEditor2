package com.resomi.chareditor.domain.codec

import com.resomi.chareditor.domain.math.SplineMath
import com.resomi.chareditor.domain.model.CanvasSpec
import com.resomi.chareditor.domain.model.Character
import com.resomi.chareditor.domain.model.Glyph
import com.resomi.chareditor.domain.model.Pt
import com.resomi.chareditor.domain.model.Stroke
import com.resomi.chareditor.domain.model.deduplicateAdjacent
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * Strict v1 JSON codec for arthurhsu/calligraphy character files.
 */
object CharacterJsonCodec {
    // Allow modest legacy edge overshoot (e.g., v1 +30px nudges) before clamping to 0..511,
    // while rejecting corrupt/overflowing values such as 1e20.
    private const val MIN_DECODE_COORD = CanvasSpec.MIN_COORD - 64.0
    private const val MAX_DECODE_COORD = CanvasSpec.MAX_COORD + 64.0
    private const val HEX_CHARS = "0123456789abcdef"

    private val json =
        Json {
            encodeDefaults = true
            ignoreUnknownKeys = true
            prettyPrint = false
        }

    fun encode(character: Character): String {
        val dto =
            CharacterDto(
                code = character.code,
                text = character.text,
                glyphs =
                    character.glyphs.map { glyph ->
                        GlyphDto(
                            tags = glyph.tags,
                            strokes =
                                glyph.strokes.map { stroke ->
                                    val cleanDots = stroke.deduplicatedDots()
                                    val flatDots = ArrayList<Int>(cleanDots.size * 2)
                                    for (pt in cleanDots) {
                                        flatDots.add(pt.x)
                                        flatDots.add(pt.y)
                                    }
                                    StrokeEncodeDto(
                                        dots = flatDots,
                                        splines = SplineMath.computeSvgSplines(cleanDots),
                                    )
                                },
                        )
                    },
            )
        return json.encodeToString(dto)
    }

    fun decode(rawJson: String): Character {
        val dto = json.decodeFromString<CharacterDecodeDto>(rawJson)
        val normalizedCode = dto.code.trim().uppercase()
        val expectedCode = Character.codeFor(dto.text)
        require(normalizedCode == expectedCode) {
            "Corrupted character JSON: code '${dto.code}' does not match text '${dto.text}' ($expectedCode)"
        }

        val parsedGlyphs =
            dto.glyphs.map { glyphDto ->
                Glyph(
                    tags = glyphDto.tags.distinct(),
                    strokes =
                        glyphDto.strokes.map { strokeDto ->
                            require(strokeDto.dots.size % 2 == 0) {
                                "Stroke dots array must have even length, got ${strokeDto.dots.size}"
                            }
                            val rawPts = ArrayList<Pt>(strokeDto.dots.size / 2)
                            var i = 0
                            while (i < strokeDto.dots.size) {
                                val x = strokeDto.dots[i]
                                val y = strokeDto.dots[i + 1]
                                require(x.isFinite() && y.isFinite()) {
                                    "Stroke coordinates must be finite numbers"
                                }
                                require(x in MIN_DECODE_COORD..MAX_DECODE_COORD && y in MIN_DECODE_COORD..MAX_DECODE_COORD) {
                                    "Stroke coordinate out of valid range: ($x, $y)"
                                }
                                rawPts.add(Pt(x.roundToInt(), y.roundToInt()).clamped())
                                i += 2
                            }
                            Stroke(dots = rawPts.deduplicateAdjacent())
                        },
                )
            }

        val finalGlyphs = parsedGlyphs.ifEmpty { listOf(Glyph()) }
        return Character(
            code = expectedCode,
            text = dto.text,
            glyphs = finalGlyphs,
        )
    }

    fun canonicalSha256(character: Character): String = sha256Hex(encode(character).toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xFF
            sb.append(HEX_CHARS[v ushr 4])
            sb.append(HEX_CHARS[v and 0x0F])
        }
        return sb.toString()
    }

    @Serializable
    private data class CharacterDto(
        val code: String,
        val text: String,
        val glyphs: List<GlyphDto>,
    )

    @Serializable
    private data class GlyphDto(
        val tags: List<String> = emptyList(),
        val strokes: List<StrokeEncodeDto> = emptyList(),
    )

    @Serializable
    private data class StrokeEncodeDto(
        val dots: List<Int> = emptyList(),
        val splines: List<String> = emptyList(),
    )

    @Serializable
    private data class CharacterDecodeDto(
        val code: String,
        val text: String,
        val glyphs: List<GlyphDecodeDto> = emptyList(),
    )

    @Serializable
    private data class GlyphDecodeDto(
        val tags: List<String> = emptyList(),
        val strokes: List<StrokeDecodeDto> = emptyList(),
    )

    @Serializable
    private data class StrokeDecodeDto(
        // Accepts legacy float dots (e.g., 219.2 in calligraphy web-edited JSONs);
        // splines are intentionally ignored on decode and always recomputed from dots.
        val dots: List<Double> = emptyList(),
    )
}

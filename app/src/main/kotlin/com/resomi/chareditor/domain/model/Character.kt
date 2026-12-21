package com.resomi.chareditor.domain.model

data class Character(
    val code: String,
    val text: String,
    val glyphs: List<Glyph>,
) {
    init {
        require(isValidBmpCjk(text)) {
            "Character text must be a single BMP CJK character (U+4000..U+9FFF), got: '$text'"
        }
        val expected = codeFor(text)
        require(code == expected) {
            "Character code '$code' does not match text '$text' (expected '$expected')"
        }
        require(glyphs.isNotEmpty()) {
            "Character must contain at least one glyph"
        }
    }

    companion object {
        const val MIN_CJK_CODEPOINT: Int = 0x4000
        const val MAX_CJK_CODEPOINT: Int = 0x9FFF

        fun codeFor(text: String): String {
            require(isValidBmpCjk(text)) {
                "Expected a single BMP CJK character (U+4000..U+9FFF), got: '$text'"
            }
            return text
                .codePointAt(0)
                .toString(16)
                .uppercase()
                .padStart(4, '0')
        }

        fun isValidBmpCjk(text: String): Boolean {
            if (text.length != 1) return false
            val ch = text[0]
            if (ch.isSurrogate()) return false
            return ch.code in MIN_CJK_CODEPOINT..MAX_CJK_CODEPOINT
        }

        fun createEmpty(text: String): Character =
            Character(
                code = codeFor(text),
                text = text,
                glyphs = listOf(Glyph()),
            )
    }
}

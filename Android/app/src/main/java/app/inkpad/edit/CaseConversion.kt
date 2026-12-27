package app.inkpad.edit

import java.io.ByteArrayOutputStream
import kotlin.random.Random

/**
 * upstream's Convert Case to (ScintillaEditView::changeCase), per character. The order is the menu's and the tags of
 * recorded macros. Bytes that are not UTF-8 pass through unchanged.
 */
enum class CaseConversion {
    UPPER, LOWER, PROPER, PROPER_BLEND, SENTENCE, SENTENCE_BLEND, INVERT, RANDOM;

    fun apply(text: String, random: Random = Random.Default): String = String(apply(text.toByteArray(), random), Charsets.UTF_8)

    fun apply(bytes: ByteArray, random: Random = Random.Default): ByteArray {
        val c = decode(bytes)
        when (this) {
            UPPER -> c.indices.forEach { c[it] = upper(c[it]) }
            LOWER -> c.indices.forEach { c[it] = lower(c[it]) }
            INVERT -> c.indices.forEach { c[it] = if (c[it] >= 0 && Character.isLowerCase(c[it])) upper(c[it]) else lower(c[it]) }
            RANDOM -> c.indices.forEach { if (isAlpha(c[it])) c[it] = if (random.nextBoolean()) upper(c[it]) else lower(c[it]) }
            PROPER, PROPER_BLEND -> proper(c, force = this == PROPER)
            SENTENCE, SENTENCE_BLEND -> sentence(c, force = this == SENTENCE)
        }
        return encode(c)
    }

    private fun proper(c: IntArray, force: Boolean) {
        for (i in c.indices) {
            if (!isAlpha(c[i])) continue
            if (i >= 2 && isQuote(c[i - 1]) && isAlnum(c[i - 2])) {
                if (force) c[i] = lower(c[i])   // don't, O'neil
            } else if (i == 0 || !isAlnum(c[i - 1])) {
                c[i] = upper(c[i])
            } else if (force) {
                c[i] = lower(c[i])
            }
        }
    }

    private fun sentence(c: IntArray, force: Boolean) {
        var newSentence = true
        var wasR = false
        var wasN = false
        for (i in c.indices) {
            val s = c[i]
            if (isAlpha(s)) {
                if (newSentence) {
                    c[i] = upper(s)
                    newSentence = false
                } else if (force) {
                    c[i] = lower(s)
                }
                wasR = false
                wasN = false
                // The pronoun "i", standing alone.
                if (s == 'i'.code && i >= 1 && (isSpace(c[i - 1]) || c[i - 1] == '('.code || c[i - 1] == '"'.code) &&
                    i + 1 < c.size && (isSpace(c[i + 1]) || c[i + 1] == '\''.code)
                ) {
                    c[i] = 'I'.code
                }
            } else if (s == '.'.code || s == '!'.code || s == '?'.code) {
                newSentence = !(i + 1 == c.size || isAlnum(c[i + 1]))
            } else if (s == '\r'.code) {
                if (wasR) newSentence = true else wasR = true
            } else if (s == '\n'.code) {
                if (wasN) newSentence = true else wasN = true
            }
        }
    }

    private companion object {
        // A byte that is not UTF-8 is kept as -1 - byte: no letter, no space, written back as it was.
        fun isAlpha(c: Int) = c >= 0 && Character.isAlphabetic(c)

        fun isAlnum(c: Int): Boolean {
            if (c < 0) return false
            val type = Character.getType(c).toByte()
            return Character.isAlphabetic(c) || type == Character.DECIMAL_DIGIT_NUMBER || type == Character.LETTER_NUMBER ||
                type == Character.OTHER_NUMBER
        }

        fun isQuote(c: Int) = c == '\''.code || c == 0x2019 || c == 0x2018
        fun isSpace(c: Int) = c >= 0 && (Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85)

        /** One character to one character (ß stays ß). */
        fun upper(c: Int) = if (c < 0) c else Character.toUpperCase(c)
        fun lower(c: Int) = if (c < 0) c else Character.toLowerCase(c)

        fun decode(bytes: ByteArray): IntArray {
            val out = IntArray(bytes.size)
            var count = 0
            var i = 0
            while (i < bytes.size) {
                val lead = bytes[i].toInt() and 0xFF
                val length = when {
                    lead < 0x80 -> 1
                    lead in 0xC2..0xDF -> 2
                    lead in 0xE0..0xEF -> 3
                    lead in 0xF0..0xF4 -> 4
                    else -> 0
                }
                var code = if (length == 1) lead else lead and (0xFF shr (length + 1))
                var valid = length > 0 && i + length <= bytes.size
                var k = 1
                while (valid && k < length) {
                    val next = bytes[i + k].toInt() and 0xFF
                    if (next and 0xC0 != 0x80) valid = false else code = (code shl 6) or (next and 0x3F)
                    k++
                }
                // Overlong forms and surrogates are not UTF-8 either.
                if (valid && (length == 3 && (code < 0x800 || code in 0xD800..0xDFFF) || length == 4 && code !in 0x10000..0x10FFFF)) valid = false
                if (valid) {
                    out[count++] = code
                    i += length
                } else {
                    out[count++] = -1 - lead
                    i++
                }
            }
            return out.copyOf(count)
        }

        fun encode(codes: IntArray): ByteArray {
            val out = ByteArrayOutputStream(codes.size)
            for (c in codes) {
                when {
                    c < 0 -> out.write(-1 - c)
                    c < 0x80 -> out.write(c)
                    c < 0x800 -> {
                        out.write(0xC0 or (c shr 6))
                        out.write(0x80 or (c and 0x3F))
                    }
                    c < 0x10000 -> {
                        out.write(0xE0 or (c shr 12))
                        out.write(0x80 or ((c shr 6) and 0x3F))
                        out.write(0x80 or (c and 0x3F))
                    }
                    else -> {
                        out.write(0xF0 or (c shr 18))
                        out.write(0x80 or ((c shr 12) and 0x3F))
                        out.write(0x80 or ((c shr 6) and 0x3F))
                        out.write(0x80 or (c and 0x3F))
                    }
                }
            }
            return out.toByteArray()
        }
    }
}

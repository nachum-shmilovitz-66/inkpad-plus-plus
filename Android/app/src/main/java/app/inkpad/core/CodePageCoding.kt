package app.inkpad.core

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.nio.charset.CharsetEncoder
import java.nio.charset.CoderResult
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Converting text to and from upstream's legacy code pages through java.nio.charset. Both
 * directions refuse what they cannot convert exactly, so a save never loses text.
 */
object CodePageCoding {
    private val cache = ConcurrentHashMap<Int, Optional<Charset>>()

    /** The code page's text, or null if this system cannot convert it or the bytes are invalid. */
    fun decode(data: ByteArray, codePage: Int): String? = toUtf8(data, codePage)?.decodeToString()

    /** The text in the code page, or null if a character cannot be represented (or the code page cannot be converted here). */
    fun encode(text: String, codePage: Int): ByteArray? {
        val utf8 = try {
            Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(text))
        } catch (_: CharacterCodingException) {
            return null  // an unpaired surrogate
        }
        return fromUtf8(ByteArray(utf8.remaining()).also { utf8.get(it) }, codePage)
    }

    fun isAvailable(codePage: Int): Boolean = charset(codePage) != null

    internal fun toUtf8(data: ByteArray, codePage: Int): ByteArray? =
        charset(codePage)?.let { transcodeExactly(data, it, Charsets.UTF_8) }

    internal fun fromUtf8(utf8: ByteArray, codePage: Int): ByteArray? =
        charset(codePage)?.let { transcodeExactly(utf8, Charsets.UTF_8, it) }

    /** The first of the code page's names that this system knows; null when it knows none. */
    fun charset(codePage: Int): Charset? {
        if (codePage == 1252) return Windows1252
        return cache.getOrPut(codePage) { Optional.ofNullable(names(codePage).firstNotNullOfOrNull(::lookUp)) }.orElse(null)
    }

    private fun lookUp(name: String): Charset? = try {
        Charset.forName(name)
    } catch (_: IllegalArgumentException) {  // unknown or ill-formed name
        null
    }

    /** The desktop JVM and Android's ICU name some of these differently, so each has its alternatives. */
    private fun names(codePage: Int): List<String> = when (codePage) {
        in 1250..1258 -> listOf("windows-$codePage", "cp$codePage")
        in 28591..28599 -> listOf("ISO-8859-${codePage - 28590}")
        in 28603..28605 -> listOf("ISO-8859-${codePage - 28590}")
        437, 775, 850, 852, 855, 857, 860, 861, 862, 863, 865, 866, 869 -> listOf("IBM$codePage", "cp$codePage")
        720 -> listOf("IBM720", "x-IBM720", "cp720", "ibm-720")
        737 -> listOf("x-IBM737", "IBM737", "cp737", "ibm-737")
        858 -> listOf("IBM00858", "cp858", "IBM858")
        874 -> listOf("x-windows-874", "windows-874", "x-IBM874", "TIS-620")
        932 -> listOf("windows-31j", "x-windows-932", "Shift_JIS")
        936 -> listOf("x-mswin-936", "windows-936", "GBK")
        949 -> listOf("x-windows-949", "windows-949", "MS949")
        950 -> listOf("x-windows-950", "windows-950", "Big5")
        51949 -> listOf("EUC-KR")
        10007 -> listOf("x-MacCyrillic", "x-mac-cyrillic", "MacCyrillic")
        20866 -> listOf("KOI8-R")
        21866 -> listOf("KOI8-U")
        else -> emptyList()
    }
}

/**
 * Windows-1252, "ANSI". Our own because the platforms disagree on its five undefined bytes (81,
 * 8D, 8F, 90, 9D): as Windows does, each stands for the control character of the same number,
 * so that every file saves back byte for byte.
 */
internal object Windows1252 : Charset("x-inkpad-windows-1252", null) {
    /** The characters of bytes 80 to 9F; all other bytes are their own code point. */
    private const val HIGH = "€\u0081‚ƒ„…†‡ˆ‰Š‹Œ\u008DŽ\u008F\u0090‘’“”•–—˜™š›œ\u009DžŸ"

    override fun contains(cs: Charset): Boolean = cs == this

    override fun newDecoder(): CharsetDecoder = object : CharsetDecoder(this, 1f, 1f) {
        override fun decodeLoop(input: ByteBuffer, output: CharBuffer): CoderResult {
            while (input.hasRemaining()) {
                if (!output.hasRemaining()) return CoderResult.OVERFLOW
                val byte = input.get().toInt() and 0xFF
                output.put(if (byte in 0x80..0x9F) HIGH[byte - 0x80] else byte.toChar())
            }
            return CoderResult.UNDERFLOW
        }
    }

    override fun newEncoder(): CharsetEncoder = object : CharsetEncoder(this, 1f, 1f) {
        override fun encodeLoop(input: CharBuffer, output: ByteBuffer): CoderResult {
            while (input.hasRemaining()) {
                if (!output.hasRemaining()) return CoderResult.OVERFLOW
                val char = input.get(input.position())
                val byte = if (char.code < 0x80 || char.code in 0xA0..0xFF) {
                    char.code
                } else {
                    val index = HIGH.indexOf(char)
                    if (index < 0) return CoderResult.unmappableForLength(1)
                    0x80 + index
                }
                input.position(input.position() + 1)
                output.put(byte.toByte())
            }
            return CoderResult.UNDERFLOW
        }
    }
}

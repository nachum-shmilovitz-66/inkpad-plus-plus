package app.inkpad.core

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/*
 * Strict conversion between byte encodings in small chunks: a large file never exists as a String
 * or CharArray besides its bytes, which matters on Android's small heaps.
 */

private const val CHUNK = 8192

/** `input` from `offset`, converted and put after `prefix`; null on any invalid or unrepresentable sequence. */
internal fun transcode(input: ByteArray, from: Charset, to: Charset, offset: Int = 0, prefix: ByteArray = ByteArray(0)): ByteArray? {
    // One pass to measure and one to fill, so that the result is allocated once.
    var size = prefix.size
    if (!convert(input, offset, from, to) { _, count -> size = Math.addExact(size, count) }) return null
    val out = prefix.copyOf(size)
    var at = prefix.size
    convert(input, offset, from, to) { chunk, count ->
        chunk.copyInto(out, at, 0, count)
        at += count
    }
    return out
}

internal fun isValidUtf8(input: ByteArray): Boolean = convert(input, 0, Charsets.UTF_8, Charsets.UTF_8) { _, _ -> }

/**
 * `input` converted, only if converting the result back gives `input` again; otherwise null.
 * Guards against codecs that map two sequences to one character, or best-fit a character.
 */
internal fun transcodeExactly(input: ByteArray, from: Charset, to: Charset): ByteArray? {
    val out = transcode(input, from, to) ?: return null
    var at = 0
    var same = true
    val converted = convert(out, 0, to, from) { chunk, count ->
        var i = 0
        while (same && i < count) {
            same = at < input.size && input[at] == chunk[i]
            at++
            i++
        }
    }
    return out.takeIf { converted && same && at == input.size }
}

/** Feeds the converted bytes to `sink` chunk by chunk; false as soon as something cannot be converted. */
private fun convert(input: ByteArray, offset: Int, from: Charset, to: Charset, sink: (ByteArray, Int) -> Unit): Boolean {
    val decoder = from.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    val encoder = to.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
    val source = ByteBuffer.wrap(input, offset, input.size - offset)
    val chars = CharBuffer.allocate(CHUNK)
    val target = ByteBuffer.allocate(CHUNK * 6)

    fun drain() {
        sink(target.array(), target.position())
        target.clear()
    }

    fun encodeChars(endOfInput: Boolean): Boolean {
        chars.flip()
        do {
            val result = encoder.encode(chars, target, endOfInput)
            if (result.isError) return false
            drain()
        } while (result.isOverflow)
        chars.compact()
        return true
    }

    do {
        val result = decoder.decode(source, chars, true)
        if (result.isError || !encodeChars(false)) return false
    } while (result.isOverflow)
    if (!decoder.flush(chars).isUnderflow || !encodeChars(true)) return false
    do {
        val result = encoder.flush(target)
        if (result.isError) return false
        drain()
    } while (result.isOverflow)
    return true
}

package app.inkpad.parquet

import app.inkpad.parquet.ParquetCodecs.Damaged
import app.inkpad.parquet.ParquetCodecs.TooLarge
import java.util.zip.Adler32
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** GZIPInputStream would take data after the last member for its end, and doesn't know zlib streams; so only deflate itself is Java's. */
internal fun gzipMembers(source: Input, out: Output) {
    val inflater = Inflater(true)
    try {
        if (startsZlib(source)) {
            if (u8(source.bytes, 1) and 0x20 != 0) throw Damaged("uses a dictionary")
            source.take(2)
            inflate(inflater, source, out)
            val sum = Adler32().apply { update(out.bytes, 0, out.count) }.value
            if (source.bigEndian32() != sum) throw Damaged("has a wrong checksum")
            if (!source.isAtEnd) throw Damaged("has data after its end")
            return
        }
        do {
            gzipHeader(source)
            val start = out.count
            inflate(inflater, source, out)
            if (source.number(4) != crc32(out.bytes, start, out.count)) throw Damaged("has a wrong checksum")
            if (source.number(4) != (out.count - start).toLong()) throw Damaged("has a wrong size")
        } while (!source.isAtEnd)
    } catch (_: DataFormatException) {
        throw Damaged("has a broken block")
    } finally {
        inflater.end()
    }
}

private fun startsZlib(source: Input): Boolean {
    if (source.left < 2) return false
    val first = u8(source.bytes, 0)
    return first and 0x0F == 8 && first shr 4 <= 7 && (first shl 8 or u8(source.bytes, 1)) % 31 == 0
}

private fun crc32(bytes: ByteArray, start: Int, end: Int): Long = CRC32().apply { update(bytes, start, end - start) }.value

private fun gzipHeader(source: Input) {
    val start = source.position
    if (source.number(3) != 0x08_8B1FL) throw Damaged("isn't gzip")
    val flags = source.byte()
    if (flags and 0xE0 != 0) throw Damaged("has a broken header")
    source.take(6) // time, extra flags, system
    if (flags and 4 != 0) source.take(source.number(2))
    if (flags and 8 != 0) skipName(source)
    if (flags and 16 != 0) skipName(source) // the comment
    if (flags and 2 != 0) {
        val sum = crc32(source.bytes, start, source.position) and 0xFFFF
        if (source.number(2) != sum) throw Damaged("has a wrong checksum")
    }
}

private fun skipName(source: Input) {
    do {
        val byte = source.byte()
    } while (byte != 0)
}

/** One deflate stream; leaves `source` after its last byte. */
private fun inflate(inflater: Inflater, source: Input, out: Output) {
    inflater.reset()
    inflater.setInput(source.bytes, source.position, source.left)
    while (!inflater.finished()) {
        val room = out.room()
        // At the limit, one more byte tells a stream that ends there from one that goes on.
        val made = if (room > 0) inflater.inflate(out.bytes, out.count, room) else inflater.inflate(ByteArray(1))
        if (made > room) throw TooLarge()
        if (made == 0 && !inflater.finished()) throw Damaged("ends too early")
        out.reserve(made)
    }
    source.position = source.end - inflater.remaining
}

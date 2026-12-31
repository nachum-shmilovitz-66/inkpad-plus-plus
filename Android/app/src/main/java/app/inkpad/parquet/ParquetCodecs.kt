package app.inkpad.parquet

import app.inkpad.parquet.ParquetCodecs.Damaged
import app.inkpad.parquet.ParquetCodecs.TooLarge

/**
 * The decompressors a Parquet file's pages need, in plain Kotlin (the Mac's ParquetCodecs.swift). The files are
 * untrusted, so a decoder either makes exactly the bytes the page declares or throws one of the two exceptions here.
 * Two rules keep it so: every read goes through `Input` or a bit reader that knows its end, and every write through
 * `Output`, which never holds more than the declared size and grows only as bytes are made.
 */
object ParquetCodecs {
    class Damaged(message: String) : Exception(message)

    /** More bytes than the page declares, or than this device has memory for. */
    class TooLarge : Exception("is too large")

    /** Raw Snappy: the size as a varint, then literals and copies. */
    fun snappy(input: ByteArray, size: Int): ByteArray = decode(input, size) { source, out -> snappyBlock(source, out) }

    /** Gzip members one after the other, or a zlib stream (some writers use it for the same codec). */
    fun gzip(input: ByteArray, size: Int): ByteArray = decode(input, size) { source, out -> gzipMembers(source, out) }

    /** One LZ4 block without a frame. */
    fun lz4Raw(input: ByteArray, size: Int): ByteArray = decode(input, size) { source, out -> lz4Block(source, out, 0) }

    /**
     * Parquet's deprecated LZ4 codec never said which framing it meant, so files have Hadoop's, LZ4's own or none.
     * As Arrow does, Hadoop's is tried first: its sizes have to fit exactly, so nothing else passes for it.
     */
    fun lz4Hadoop(input: ByteArray, size: Int): ByteArray =
        hadoop(input, size, ::lz4Block) ?: decode(input, size) { source, out ->
            // A raw block can't begin like a frame does: that would be a match before any output.
            if (startsLz4Frame(input)) lz4Frames(source, out) else lz4Block(source, out, 0)
        }

    /** Zstandard frames (RFC 8878) one after the other. */
    fun zstd(input: ByteArray, size: Int): ByteArray = decode(input, size) { source, out ->
        val decoder = Zstd()
        while (!source.isAtEnd) decoder.frame(source, out)
    }

    /** One Brotli stream (RFC 7932). */
    fun brotli(input: ByteArray, size: Int): ByteArray = decode(input, size) { source, out -> Brotli(source, out).stream() }

    /** LZO1X, in Hadoop's framing as Parquet's writers make it, or one block without any. */
    fun lzo(input: ByteArray, size: Int): ByteArray =
        hadoop(input, size, ::lzoBlock) ?: decode(input, size) { source, out -> lzoBlock(source, out, 0) }

    /** Null when the input isn't in Hadoop's framing. */
    private inline fun hadoop(input: ByteArray, size: Int, block: (Input, Output, Int) -> Unit): ByteArray? = try {
        decode(input, size) { source, out -> hadoopBlocks(source, out, block) }
    } catch (_: Damaged) {
        null
    } catch (_: TooLarge) {
        null
    }

    /**
     * Runs one decoder and checks that it made the declared size. A page without values may have no bytes at all,
     * not even the codec's own header, so nothing for nothing is fine.
     */
    private inline fun decode(input: ByteArray, size: Int, body: (Input, Output) -> Unit): ByteArray {
        if (size < 0) throw TooLarge()
        if (input.isEmpty()) return if (size == 0) input else throw Damaged("ends too early")
        try {
            val out = Output(size)
            body(Input(input, 0, input.size), out)
            if (out.count != size) throw Damaged("ends too early")
            return out.toByteArray()
        } catch (_: OutOfMemoryError) {
            throw TooLarge()
        }
    }
}

// MARK: Reading and writing

/** A position in the input. Only `take` and a bit reader move it, and never past the end. */
internal class Input(val bytes: ByteArray, var position: Int, val end: Int) {
    val isAtEnd get() = position == end
    val left get() = end - position

    /** The index of the next `count` bytes. */
    fun take(count: Long): Int {
        if (count > end - position) throw Damaged("ends too early")
        val at = position
        position = at + count.toInt()
        return at
    }

    /** The next `count` bytes as an input of their own. */
    fun part(count: Long): Input = take(count).let { Input(bytes, it, it + count.toInt()) }

    fun byte(): Int {
        if (position == end) throw Damaged("ends too early")
        return bytes[position++].toInt() and 0xFF
    }

    fun int16(): Int = take(2).let { u8(bytes, it) or (u8(bytes, it + 1) shl 8) }

    /** An unsigned number of 1 to 4 bytes, the lowest first. */
    fun number(count: Int): Long {
        val at = take(count.toLong())
        var value = 0L
        for (i in 0 until count) value = value or (u8(bytes, at + i).toLong() shl (8 * i))
        return value
    }

    fun bigEndian32(): Long = Integer.reverseBytes(number(4).toInt()).toLong() and 0xFFFF_FFFFL

    /** An unsigned number of 8 bytes; one that doesn't fit a Long can't be the size of anything here. */
    fun size64(): Long = load64(bytes, take(8)).also { if (it < 0) throw TooLarge() }
}

internal fun u8(bytes: ByteArray, at: Int): Int = bytes[at].toInt() and 0xFF

internal fun load32(bytes: ByteArray, at: Int): Int =
    (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8) or
        ((bytes[at + 2].toInt() and 0xFF) shl 16) or (bytes[at + 3].toInt() shl 24)

internal fun load64(bytes: ByteArray, at: Int): Long =
    (load32(bytes, at).toLong() and 0xFFFF_FFFFL) or (load32(bytes, at + 4).toLong() shl 32)

/** The bytes made so far. The memory follows them (doubling, from at most 1 MB), not the declared size. */
internal class Output(val limit: Int) {
    var bytes = ByteArray(minOf(limit, 1 shl 20))
        private set
    var count = 0
        private set

    /** Every write asks here first. */
    private fun makeRoom(length: Long) {
        if (length > bytes.size - count) grow(length)
    }

    private fun grow(length: Long) {
        if (length > limit - count) throw TooLarge()
        bytes = bytes.copyOf(minOf(limit.toLong(), maxOf(bytes.size * 2L, count + length)).toInt())
    }

    /** Counts `length` more bytes, which the caller then writes from the index this returns. */
    fun reserve(length: Int): Int {
        makeRoom(length.toLong())
        val at = count
        count = at + length
        return at
    }

    /** How many bytes fit without growing: 0 only at the limit. */
    fun room(): Int {
        if (count == bytes.size && count < limit) grow(1)
        return bytes.size - count
    }

    fun append(source: ByteArray, from: Int, length: Int) {
        val at = reserve(length)
        if (length > 16) {
            System.arraycopy(source, from, bytes, at, length)
        } else {
            val target = bytes
            for (i in 0 until length) target[at + i] = source[from + i]
        }
    }

    fun append(source: Input, length: Long) = append(source.bytes, source.take(length), length.toInt())

    fun fill(byte: Int, length: Int) {
        val at = reserve(length)
        bytes.fill(byte.toByte(), at, count)
    }

    /**
     * Repeats `length` bytes from `distance` back, not from before `start`. The two may overlap: then the bytes
     * repeat themselves.
     */
    fun copy(distance: Long, length: Long, start: Int) {
        if (distance <= 0 || distance > count - start) throw Damaged("refers to data before its start")
        makeRoom(length)
        val target = bytes
        val at = count
        val from = at - distance.toInt()
        val size = length.toInt()
        count = at + size
        if (size <= 16) {
            for (i in 0 until size) target[at + i] = target[from + i]
            return
        }
        // From `from` to `at + done` the pattern is complete, so each round can copy twice as much.
        var done = 0
        while (done < size) {
            val piece = minOf(at + done - from, size - done)
            System.arraycopy(target, from, target, at + done, piece)
            done += piece
        }
    }

    fun toByteArray(): ByteArray = if (count == bytes.size) bytes else bytes.copyOf(count)
}

/**
 * Bits from the lowest of the first byte on. `bits` holds `count` of them, and above those either zeros or the true
 * bits that follow, so filling up may read the same byte twice. The input's position is after the last whole byte in `bits`.
 */
internal class ForwardBits(private val source: Input) {
    var bits = 0L
        private set
    var count = 0
        private set

    /** At least 56 bits, or all that are left. */
    fun refill() {
        val at = source.position
        if (source.end - at >= 8) {
            bits = bits or (load64(source.bytes, at) shl count)
            source.position = at + ((63 - count) ushr 3)
            count = count or 56
        } else {
            while (count <= 56 && !source.isAtEnd) {
                bits = bits or (source.byte().toLong() shl count)
                count += 8
            }
        }
    }

    fun skip(length: Int) {
        if (length > count) throw Damaged("ends too early")
        bits = bits ushr length
        count -= length
    }

    /** Up to 24 bits as a number. */
    fun take(length: Int): Int {
        if (length > count) refill()
        val value = bits.toInt() and ((1 shl length) - 1)
        skip(length)
        return value
    }

    /** The input from the first byte of which no bit was read. More bits may be taken after what is read there. */
    fun toBytes(): Input {
        source.position -= count / 8
        bits = 0
        count = 0
        return source
    }
}

/** Hadoop's framing: the size of some output, then one or more blocks that make it, each after its own size. */
internal inline fun hadoopBlocks(source: Input, out: Output, block: (Input, Output, Int) -> Unit) {
    while (!source.isAtEnd) {
        val goal = out.count + source.bigEndian32()
        if (goal == out.count.toLong() && source.isAtEnd) return
        do block(source.part(source.bigEndian32()), out, out.count) while (out.count < goal)
        if (out.count.toLong() != goal) throw Damaged("has a wrong size")
    }
}

// MARK: Snappy

private fun snappyBlock(source: Input, out: Output) {
    var declared = 0L
    var shift = 0
    while (true) {
        val byte = source.byte()
        declared = declared or ((byte and 0x7F).toLong() shl shift)
        if (byte < 0x80) break
        shift += 7
        if (shift >= 35) throw Damaged("has a broken size")
    }
    if (declared != out.limit.toLong()) throw Damaged("declares another size")
    while (!source.isAtEnd) {
        val tag = source.byte()
        val length = tag ushr 2
        when (tag and 3) {
            0 -> out.append(source, (if (length < 60) length.toLong() else source.number(length - 59)) + 1)
            1 -> out.copy((tag shr 5 shl 8 or source.byte()).toLong(), (length and 7) + 4L, 0)
            2 -> out.copy(source.int16().toLong(), length + 1L, 0)
            else -> out.copy(source.number(4), length + 1L, 0)
        }
    }
}

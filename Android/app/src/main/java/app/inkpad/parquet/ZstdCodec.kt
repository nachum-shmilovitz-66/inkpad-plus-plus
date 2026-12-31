package app.inkpad.parquet

import app.inkpad.parquet.ParquetCodecs.Damaged
import app.inkpad.parquet.ParquetCodecs.TooLarge

private const val LARGEST_BLOCK = 128 * 1024
private const val HUFFMAN_MAX_LOG = 11

/** Decodes Zstandard frames. The memory for tables and literals is used again for every block. */
internal class Zstd {
    private val literalLengths = Table(Table.LITERAL_LENGTHS)
    private val offsets = Table(Table.OFFSETS)
    private val matchLengths = Table(Table.MATCH_LENGTHS)
    private val weights = Table(Table.WEIGHTS)

    /** By the next `huffmanLog` bits: symbol << 8 | length. A log of 0 means that there is no code yet. */
    private val huffman = ShortArray(1 shl HUFFMAN_MAX_LOG)
    private var huffmanLog = 0
    private val weightList = IntArray(257)

    /** The block's literals that are still to come: in the input, or in `buffer`. */
    private var literals = ByteArray(0)
    private var literalsAt = 0
    private var literalsLeft = 0
    private var buffer = ByteArray(0)

    private var first = 1L
    private var second = 4L
    private var third = 8L

    /** One frame, or one to skip. */
    fun frame(source: Input, out: Output) {
        val magic = source.number(4)
        if (magic and 15L.inv() == 0x184D_2A50L) {
            source.take(source.number(4))
            return
        }
        if (magic != 0xFD2F_B528L) throw Damaged("isn't Zstandard")
        val descriptor = source.byte()
        if (descriptor and 8 != 0) throw Damaged("has a broken header")
        val isSingleSegment = descriptor and 0x20 != 0
        // The window takes no memory of its own here (all output stays), so any size will do.
        var window = 0L
        if (!isSingleSegment) {
            val byte = source.byte()
            window = 1L shl (10 + (byte shr 3))
            window += window / 8 * (byte and 7)
        }
        if (descriptor and 3 != 0 && source.number(1 shl (descriptor and 3) shr 1) != 0L) throw Damaged("uses a dictionary")
        val contentSize = when (descriptor shr 6) {
            0 -> if (isSingleSegment) source.number(1) else -1
            1 -> source.number(2) + 256
            2 -> source.number(4)
            else -> source.size64()
        }
        if (contentSize > out.limit - out.count) throw TooLarge()
        if (isSingleSegment) window = contentSize

        literalLengths.log = -1
        offsets.log = -1
        matchLengths.log = -1
        huffmanLog = 0
        first = 1
        second = 4
        third = 8
        val start = out.count
        val largest = minOf(window, LARGEST_BLOCK.toLong()).toInt()
        do {
            val header = source.number(3).toInt()
            val size = header shr 3
            if (size > largest) throw Damaged("has a block that is too large")
            when (header shr 1 and 3) {
                0 -> out.append(source, size.toLong())
                1 -> out.fill(source.byte(), size)
                2 -> compressedBlock(source.part(size.toLong()), largest, window, start, out)
                else -> throw Damaged("has a broken block")
            }
        } while (header and 1 == 0)
        if (contentSize >= 0 && contentSize != (out.count - start).toLong()) throw Damaged("has a wrong size")
        if (descriptor and 4 != 0 && source.number(4) != xxh64(out.bytes, start, out.count) and 0xFFFF_FFFFL) {
            throw Damaged("has a wrong checksum")
        }
    }

    // MARK: Literals

    private fun readLiterals(block: Input, largest: Int) {
        val head = block.byte()
        val type = head and 3
        val format = head shr 2 and 3
        if (type < 2) {
            val size = when (format) {
                1 -> head shr 4 or (block.byte() shl 4)
                3 -> head shr 4 or (block.int16() shl 4)
                else -> head shr 3
            }
            if (size > largest) throw Damaged("has a block that is too large")
            literalsLeft = size
            if (type == 0) {
                literals = block.bytes
                literalsAt = block.take(size.toLong())
            } else {
                val byte = block.byte()
                useBuffer(size)
                buffer.fill(byte.toByte(), 0, size)
            }
            return
        }

        // Two numbers of 10, 10, 14 or 18 bits, after the first 4 bits.
        val bits = if (format < 2) 10 else 6 + 4 * format
        val sizes = (head shr 4).toLong() or (block.number(if (format < 2) 2 else format + 1) shl 4)
        val size = sizes.toInt() and ((1 shl bits) - 1)
        if (size > largest) throw Damaged("has a block that is too large")
        val streams = block.part(sizes shr bits)
        if (type == 2) readHuffmanCode(streams)
        if (huffmanLog == 0) throw Damaged("has no code for its text")
        useBuffer(size)
        literalsLeft = size
        if (format == 0) {
            huffmanStream(streams, 0, size)
            return
        }
        if (size < 6) throw Damaged("has broken text")
        val lengths = IntArray(3) { streams.int16() }
        val piece = (size + 3) / 4
        for (i in 0..2) huffmanStream(streams.part(lengths[i].toLong()), i * piece, piece)
        huffmanStream(streams, 3 * piece, size - 3 * piece)
    }

    private fun useBuffer(size: Int) {
        if (buffer.size < size) buffer = ByteArray(maxOf(size, minOf(LARGEST_BLOCK, buffer.size * 2)))
        literals = buffer
        literalsAt = 0
    }

    /** `count` symbols into `buffer`, which have to use up the stream exactly. As `BackwardBits`, but in locals: this loop makes most text. */
    private fun huffmanStream(stream: Input, target: Int, count: Int) {
        val input = stream.bytes
        val start = stream.position
        if (stream.isAtEnd) throw Damaged("ends too early")
        var left = stream.end - 1
        val last = u8(input, left)
        if (last == 0) throw Damaged("has a broken end")
        var have = 31 - last.countLeadingZeroBits()
        var bits = last.toLong() shl 56 shl (8 - have)

        val table = huffman
        val shift = 64 - huffmanLog
        val made = buffer
        var at = target
        val end = target + count
        while (end - at >= 5 && left - start >= 8) {
            bits = bits or (load64(input, left - 8) ushr have)
            left -= (63 - have) ushr 3
            have = have or 56 // enough for five codes of 11
            repeat(5) {
                val entry = table[(bits ushr shift).toInt()].toInt()
                made[at++] = (entry shr 8).toByte()
                bits = bits shl (entry and 0xFF)
                have -= entry and 0xFF
            }
        }
        while (at < end) {
            while (have <= 56 && left > start) {
                bits = bits or (u8(input, --left).toLong() shl (56 - have))
                have += 8
            }
            val entry = table[(bits ushr shift).toInt()].toInt()
            made[at++] = (entry shr 8).toByte()
            bits = bits shl (entry and 0xFF)
            have -= entry and 0xFF
            if (have < 0) throw Damaged("ends too early")
        }
        if (have != 0 || left != start) throw Damaged("has broken text")
    }

    /** The code's description: a weight for every symbol but the last, whose weight follows from the others. */
    private fun readHuffmanCode(source: Input) {
        huffmanLog = 0
        val list = weightList
        var count: Int
        val header = source.byte()
        if (header >= 128) {
            count = header - 127
            for (i in 0 until count step 2) {
                val byte = source.byte()
                list[i] = byte shr 4
                list[i + 1] = byte and 15
            }
        } else {
            val part = source.part(header.toLong())
            weights.read(part)
            count = weights.interleavedSymbols(part, list, 255)
        }

        var total = 0
        for (i in 0 until count) {
            if (list[i] > HUFFMAN_MAX_LOG) throw Damaged("has a broken code")
            total += 1 shl list[i] shr 1
        }
        if (total == 0) throw Damaged("has a broken code")
        val log = highestBit(total) + 1
        val missing = (1 shl log) - total
        if (log > HUFFMAN_MAX_LOG || missing and (missing - 1) != 0) throw Damaged("has a broken code")
        list[count++] = highestBit(missing) + 1

        // The weights add up to the whole table, so this fills it exactly, the longest codes first.
        val starts = IntArray(HUFFMAN_MAX_LOG + 2)
        for (i in 0 until count) starts[list[i] + 1] += 1 shl list[i] shr 1
        // The two longest codes differ in their last bit only.
        if (starts[2] == 0) throw Damaged("has a broken code")
        for (weight in 1..log) starts[weight + 1] += starts[weight]
        for (symbol in 0 until count) {
            val weight = list[symbol]
            if (weight == 0) continue
            val from = starts[weight]
            starts[weight] = from + (1 shl (weight - 1))
            huffman.fill((symbol shl 8 or (log + 1 - weight)).toShort(), from, starts[weight])
        }
        huffmanLog = log
    }

    // MARK: Sequences

    private fun compressedBlock(block: Input, largest: Int, window: Long, start: Int, out: Output) {
        readLiterals(block, largest)
        var count = block.byte()
        if (count == 255) {
            count = block.int16() + 0x7F00
        } else if (count >= 128) {
            count = (count - 128 shl 8) or block.byte()
        }
        var room = largest
        if (count > 0) {
            val modes = block.byte()
            if (modes and 3 != 0) throw Damaged("has a broken block")
            literalLengths.prepare(modes shr 6, block)
            offsets.prepare(modes shr 4 and 3, block)
            matchLengths.prepare(modes shr 2 and 3, block)
            room = sequences(block, count, room, window, start, out)
        } else if (!block.isAtEnd) {
            throw Damaged("has a broken block")
        }
        if (literalsLeft > room) throw Damaged("has a block that is too large")
        out.append(literals, literalsAt, literalsLeft)
    }

    /**
     * Each sequence copies some literals, then a match. It makes at least 3 bytes, so their number is limited by the
     * output even when they need no bits. `room` is what the block may still make; returns what is left of it.
     */
    private fun sequences(stream: Input, count: Int, room: Int, window: Long, start: Int, out: Output): Int {
        val bits = BackwardBits(stream)
        val literalCells = literalLengths.cells
        val offsetCells = offsets.cells
        val matchCells = matchLengths.cells
        var left = room
        bits.refill()
        var literalState = bits.take(literalLengths.log)
        var offsetState = bits.take(offsets.log)
        var matchState = bits.take(matchLengths.log)

        for (remaining in count downTo 1) {
            bits.refill()
            val literalCell = literalCells[literalState]
            val offsetCell = offsetCells[offsetState]
            val matchCell = matchCells[matchState]
            val offsetValue = base(offsetCell) + bits.take(extraBits(offsetCell)) // up to 31 bits
            if (bits.count < 32) bits.refill()
            val matchLength = base(matchCell).toInt() + bits.take(extraBits(matchCell))
            val literalLength = base(literalCell).toInt() + bits.take(extraBits(literalCell))
            if (remaining > 1) {
                if (bits.count < 26) bits.refill()
                literalState = nextState(literalCell) + bits.take(stateBits(literalCell))
                matchState = nextState(matchCell) + bits.take(stateBits(matchCell))
                offsetState = nextState(offsetCell) + bits.take(stateBits(offsetCell))
            }

            // 1 to 3 name a recent offset, one further on when there are no literals.
            val offset: Long
            if (offsetValue > 3) {
                offset = offsetValue - 3
                third = second
                second = first
            } else {
                val which = offsetValue.toInt() + (if (literalLength == 0) 1 else 0)
                offset = when (which) {
                    1 -> first
                    2 -> second
                    3 -> third
                    else -> first - 1 // 0 is refused by `copy`
                }
                if (which > 2) third = second
                if (which > 1) second = first
            }
            first = offset

            if (literalLength > literalsLeft || literalLength + matchLength > left) throw Damaged("has a broken block")
            left -= literalLength + matchLength
            out.append(literals, literalsAt, literalLength)
            literalsAt += literalLength
            literalsLeft -= literalLength
            if (offset > window) throw Damaged("refers to data before its window")
            out.copy(offset, matchLength.toLong(), start)
        }
        if (!bits.isAtEnd) throw Damaged("has a broken block")
        return left
    }
}

/**
 * Bits from the end of the stream to its position. The highest set bit of the last byte only marks where they begin.
 * `bits` has the next one on top; below its `count` bits are zeros or the true bits that follow. Reading too many gives
 * zeros and a negative `count`, so that one check, in the next `refill` or `isAtEnd`, does for several reads.
 */
private class BackwardBits(stream: Input) {
    private val bytes = stream.bytes
    private val start = stream.position
    private var left = stream.end - 1
    private var bits: Long
    var count: Int
        private set

    init {
        if (stream.isAtEnd) throw Damaged("ends too early")
        val last = u8(bytes, left)
        if (last == 0) throw Damaged("has a broken end")
        count = 31 - last.countLeadingZeroBits()
        bits = last.toLong() shl 56 shl (8 - count)
    }

    val isAtEnd get() = count == 0 && left == start

    /** At least 56 bits, or all that are left. */
    fun refill() {
        if (count < 0) throw Damaged("ends too early")
        if (left - start >= 8) {
            bits = bits or (load64(bytes, left - 8) ushr count)
            left -= (63 - count) ushr 3
            count = count or 56
        } else {
            while (count <= 56 && left > start) {
                bits = bits or (u8(bytes, --left).toLong() shl (56 - count))
                count += 8
            }
        }
    }

    /** The next `length` bits (0 to 31) as a number. */
    fun take(length: Int): Int {
        val value = (bits ushr 1 ushr (63 - length)).toInt()
        bits = bits shl length
        count -= length
        return value
    }
}

/*
 * A cell of a decoding table, in one Long: what its symbol stands for (32 bits for the base, 8 for the number of bits
 * to add) and where to go next (16 bits, and 8 for the number of bits to add).
 */
private fun base(cell: Long): Long = cell ushr 32
private fun nextState(cell: Long): Int = (cell ushr 16).toInt() and 0xFFFF
private fun stateBits(cell: Long): Int = (cell ushr 8).toInt() and 0xFF
private fun extraBits(cell: Long): Int = cell.toInt() and 0xFF

/** An FSE decoding table (RFC 8878, section 4.1): each state gives a symbol and where to go next. */
private class Table(private val kind: Kind) {
    /** What a table is for: its limits, its symbols' meaning (as in a cell) and the distribution used when a block brings none. */
    class Kind(val maxLog: Int, val symbols: LongArray, val predefined: IntArray, val predefinedLog: Int)

    /** 2^maxLog cells; the first 2^log of them are in use. A log of -1: there is no table yet. */
    val cells = LongArray(1 shl kind.maxLog)
    var log = -1
    private val places = IntArray(1 shl kind.maxLog)

    /** A run of zeros may go up to 2 past the last symbol before that is noticed. */
    private val distribution = IntArray(kind.symbols.size + 3)

    /** The table for a block's sequences, as its mode says. */
    fun prepare(mode: Int, source: Input) {
        when (mode) {
            0 -> {
                kind.predefined.copyInto(distribution)
                build(kind.predefined.size, kind.predefinedLog)
            }
            1 -> {
                val symbol = source.byte()
                if (symbol >= kind.symbols.size) throw Damaged("has a broken table")
                cells[0] = kind.symbols[symbol]
                log = 0
            }
            2 -> read(source)
            else -> if (log < 0) throw Damaged("has no table to repeat")
        }
    }

    /** A table's description: how many states each symbol has, in as few bits as the states still left allow. */
    fun read(source: Input) {
        val bits = ForwardBits(source)
        val log = bits.take(4) + 5
        if (log > kind.maxLog) throw Damaged("has a broken table")
        val limit = kind.symbols.size
        var left = 1 shl log
        var count = 0
        while (left > 0) {
            if (count >= limit) throw Damaged("has a broken table")
            // The numbers 0 to left + 1: the lowest ones have a bit less.
            val length = highestBit(left + 1)
            val short = (2 shl length) - 1 - (left + 1)
            var value = bits.take(length)
            if (value >= short) {
                value = value or (bits.take(1) shl length)
                if (value shr length == 1) value -= short
            }
            val probability = value - 1 // -1: less than one state, but it gets one
            distribution[count++] = probability
            left -= if (probability < 0) 1 else probability
            if (probability != 0) continue
            do {
                val zeros = bits.take(2)
                repeat(zeros) { distribution[count++] = 0 }
            } while (zeros == 3 && count < limit)
        }
        if (count > limit) throw Damaged("has a broken table")
        bits.toBytes()
        build(count, log)
    }

    /** The first `count` numbers of `distribution` add up to 2^log, with -1 counting as 1. */
    private fun build(count: Int, log: Int) {
        val size = 1 shl log
        var end = size
        for (symbol in 0 until count) if (distribution[symbol] == -1) places[--end] = symbol
        // The step has no divisor in common with the size, so it comes to each place once.
        val step = (size shr 1) + (size shr 3) + 3
        var place = 0
        for (symbol in 0 until count) {
            repeat(maxOf(distribution[symbol], 0)) {
                places[place] = symbol
                do place = (place + step) and (size - 1) while (place >= end)
            }
            if (distribution[symbol] == -1) distribution[symbol] = 1
        }
        for (state in 0 until size) {
            val symbol = places[state]
            val next = distribution[symbol]++
            val stateBits = log - highestBit(next)
            cells[state] = kind.symbols[symbol] or (((next shl stateBits) - size).toLong() shl 16) or (stateBits.toLong() shl 8)
        }
        this.log = log
    }

    /** Symbols from two states that take turns, until the bits run out in the middle of a step. Returns their number. */
    fun interleavedSymbols(stream: Input, into: IntArray, limit: Int): Int {
        val bits = BackwardBits(stream)
        bits.refill()
        var state = bits.take(log)
        var other = bits.take(log)
        if (bits.count < 0) throw Damaged("ends too early")
        var count = 0
        while (count < limit) {
            val cell = cells[state]
            into[count++] = base(cell).toInt()
            bits.refill()
            state = other
            other = nextState(cell) + bits.take(stateBits(cell))
            if (bits.count < 0) {
                if (count == limit) break
                into[count++] = base(cells[state]).toInt()
                return count
            }
        }
        throw Damaged("has a broken code")
    }

    companion object {
        val LITERAL_LENGTHS = Kind(
            9, symbols(0, IntArray(16) + intArrayOf(1, 1, 1, 1, 2, 2, 3, 3, 4) + IntArray(11) { it + 6 }),
            intArrayOf(4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1), 6,
        )
        val OFFSETS = Kind(
            8, symbols(1, IntArray(32) { it }),
            intArrayOf(1, 1, 1, 1, 1, 1, 2, 2, 2) + IntArray(15) { 1 } + IntArray(5) { -1 }, 5,
        )
        val MATCH_LENGTHS = Kind(
            9, symbols(3, IntArray(32) + intArrayOf(1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5) + IntArray(10) { it + 7 }),
            intArrayOf(1, 4, 3, 2, 2, 2, 2, 2, 2) + IntArray(37) { 1 } + IntArray(7) { -1 }, 6,
        )

        /** The weights of a Huffman code: they stand for themselves and are never predefined. */
        val WEIGHTS = Kind(6, symbols(0, IntArray(13)), IntArray(0), 0)

        /** Bases that follow each other without a gap, each with its number of bits to add. */
        private fun symbols(first: Long, extra: IntArray): LongArray {
            var next = first
            return LongArray(extra.size) { i -> (next shl 32 or extra[i].toLong()).also { next += 1L shl extra[i] } }
        }
    }
}

/** The place of the highest set bit of a positive number. */
private fun highestBit(value: Int): Int = 31 - value.countLeadingZeroBits()

private const val P1 = 0x9E37_79B1_85EB_CA87uL
private const val P2 = 0xC2B2_AE3D_27D4_EB4FuL
private const val P3 = 0x1656_67B1_9E37_79F9L
private const val P4 = 0x85EB_CA77_C2B2_AE63uL
private const val P5 = 0x27D4_EB2F_1656_67C5L

private fun xxh64(bytes: ByteArray, start: Int, end: Int): Long {
    val p1 = P1.toLong()
    val p2 = P2.toLong()
    val p4 = P4.toLong()
    fun round(lane: Long, value: Long) = (lane + value * p2).rotateLeft(31) * p1
    var h = P5
    var i = start
    if (end - start >= 32) {
        var a = p1 + p2
        var b = p2
        var c = 0L
        var d = -p1
        while (end - i >= 32) {
            a = round(a, load64(bytes, i))
            b = round(b, load64(bytes, i + 8))
            c = round(c, load64(bytes, i + 16))
            d = round(d, load64(bytes, i + 24))
            i += 32
        }
        h = a.rotateLeft(1) + b.rotateLeft(7) + c.rotateLeft(12) + d.rotateLeft(18)
        for (lane in longArrayOf(a, b, c, d)) h = (h xor round(0, lane)) * p1 + p4
    }
    h += end - start
    while (end - i >= 8) {
        h = (h xor round(0, load64(bytes, i))).rotateLeft(27) * p1 + p4
        i += 8
    }
    if (end - i >= 4) {
        h = (h xor ((load32(bytes, i).toLong() and 0xFFFF_FFFFL) * p1)).rotateLeft(23) * p2 + P3
        i += 4
    }
    while (i < end) h = (h xor (u8(bytes, i++) * P5)).rotateLeft(11) * p1
    h = (h xor (h ushr 33)) * p2
    h = (h xor (h ushr 29)) * P3
    return h xor (h ushr 32)
}

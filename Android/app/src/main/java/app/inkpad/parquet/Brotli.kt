package app.inkpad.parquet

import app.inkpad.parquet.ParquetCodecs.Damaged
import app.inkpad.parquet.ParquetCodecs.TooLarge

/** Decodes one Brotli stream (RFC 7932, whose names are in brackets below). The window takes no memory of its own: all output stays. */
internal class Brotli(source: Input, private val out: Output) {
    private val bits = ForwardBits(source)
    private var window = 0

    /** The last four distances; the newest is before `ringAt`. */
    private val ring = intArrayOf(16, 15, 11, 4)
    private var ringAt = 0

    private var literalBlocks = Blocks(1)
    private var literalModes = IntArray(1)
    private var literalMap = ByteArray(64)
    private var literalCodes = emptyArray<PrefixCode>()

    /** The code of a block type whose contexts all have the same one, which is so for most data. */
    private var singleCodes = emptyArray<PrefixCode?>()

    fun stream() {
        window = readWindow()
        do {
            val isLast = bits.take(1) == 1
            if (isLast && bits.take(1) == 1) break
            metaBlock(isLast)
        } while (!isLast)
        if (!alignedInput("has a broken end").isAtEnd) throw Damaged("has data after its end")
    }

    /** [WBITS] */
    private fun readWindow(): Int {
        var log = 16
        if (bits.take(1) == 1) {
            log = 17 + bits.take(3)
            if (log == 17) {
                log = 8 + bits.take(3)
                if (log == 8) log = 17
                if (log == 9) throw Damaged("has an unknown window") // an extension the RFC doesn't have
            }
        }
        return (1 shl log) - 16
    }

    /** The input from the next whole byte on; the bits before it have to be 0. */
    private fun alignedInput(problem: String = "has a broken block"): Input {
        if (bits.take(bits.count and 7) != 0) throw Damaged(problem)
        return bits.toBytes()
    }

    private fun metaBlock(isLast: Boolean) {
        val nibbles = bits.take(2) + 4
        if (nibbles == 7) { // no output, only data of the writer's own
            if (bits.take(1) != 0) throw Damaged("has a broken block")
            val length = number(bits.take(2), 8)
            alignedInput().take(length.toLong())
            return
        }
        val size = number(nibbles, 4, 4)
        if (!isLast && bits.take(1) == 1) { // not compressed
            out.append(alignedInput(), size.toLong())
            return
        }
        if (size > out.limit - out.count) throw TooLarge()

        literalBlocks = readBlocks()
        val commandBlocks = readBlocks()
        val distanceBlocks = readBlocks()
        val postfix = bits.take(2) // [NPOSTFIX]
        val direct = bits.take(4) shl postfix // [NDIRECT]
        literalModes = IntArray(literalBlocks.types) { bits.take(2) }
        var codes = readCount()
        literalMap = readContextMap(64 * literalBlocks.types, codes)
        val literalCodeCount = codes
        codes = readCount()
        val distanceMap = readContextMap(4 * distanceBlocks.types, codes)
        val lengths = IntArray(COMMANDS)
        literalCodes = Array(literalCodeCount) { readCode(256, lengths) }
        val commandCodes = Array(commandBlocks.types) { readCode(COMMANDS, lengths) }
        val distanceCodes = Array(codes) { readCode(16 + direct + (48 shl postfix), lengths) }
        singleCodes = Array(literalBlocks.types) { type ->
            val first = literalMap[64 * type]
            if ((1..63).all { literalMap[64 * type + it] == first }) literalCodes[first.toInt() and 0xFF] else null
        }

        var left = size
        while (left > 0) {
            commandBlocks.count(bits)
            val command = commandCodes[commandBlocks.type].read(bits)
            val cell = command shr 6
            val insertCode = INSERT_CELLS[cell] + (command shr 3 and 7)
            val copyCode = COPY_CELLS[cell] + (command and 7)
            val insert = INSERT_BASES[insertCode] + bits.take(INSERT_EXTRA[insertCode])
            val copy = COPY_BASES[copyCode] + bits.take(COPY_EXTRA[copyCode])
            if (insert > left) throw Damaged("has a block that is too large")
            literals(insert)
            left -= insert
            if (left == 0) break // the last command may have no copy

            var code = 0
            if (command >= 128) {
                distanceBlocks.count(bits)
                val context = 4 * distanceBlocks.type + minOf(copy - 2, 3)
                code = distanceCodes[u8(distanceMap, context)].read(bits)
            }
            val distance = distance(code, postfix, direct)
            val farthest = minOf(window, out.count)
            if (distance > farthest) {
                left -= dictionaryWord(distance - farthest - 1, copy, left)
                continue
            }
            if (copy > left) throw Damaged("has a block that is too large")
            out.copy(distance.toLong(), copy.toLong(), 0)
            left -= copy
            if (code != 0) ring[ringAt++ and 3] = distance
        }
    }

    /** `count` digits of `width` bits, the lowest first, plus 1; or 0 without any. The last digit past `least` may not be 0. */
    private fun number(count: Int, width: Int, least: Int = 1): Int {
        if (count == 0) return 0
        var value = 0
        for (i in 0 until count) {
            val digit = bits.take(width)
            if (digit == 0 && i == count - 1 && count > least) throw Damaged("has a broken block")
            value = value or (digit shl (width * i))
        }
        return value + 1
    }

    /** 1 to 256. */
    private fun readCount(): Int {
        if (bits.take(1) == 0) return 1
        val length = bits.take(3)
        return (1 shl length) + bits.take(length) + 1
    }

    private fun literals(count: Int) {
        val blocks = literalBlocks
        var left = count
        while (left > 0) {
            if (blocks.left == 0) blocks.next(bits)
            // In pieces, so that the memory follows what is really there.
            val piece = minOf(left, blocks.left, 1 shl 16)
            var at = out.reserve(piece)
            val end = at + piece
            val bytes = out.bytes
            val single = singleCodes[blocks.type]
            if (single != null) {
                while (at < end) bytes[at++] = single.read(bits).toByte()
            } else {
                val map = literalMap
                val contexts = 64 * blocks.type
                val table = CONTEXTS
                val mode = 512 * literalModes[blocks.type]
                var last = if (at > 0) u8(bytes, at - 1) else 0
                var before = if (at > 1) u8(bytes, at - 2) else 0
                while (at < end) {
                    val context = table[mode + last].toInt() or table[mode + 256 + before].toInt()
                    before = last
                    last = literalCodes[u8(map, contexts + context)].read(bits)
                    bytes[at++] = last.toByte()
                }
            }
            blocks.left -= piece
            left -= piece
        }
    }

    private fun distance(code: Int, postfix: Int, direct: Int): Int {
        if (code < 4) return ring[ringAt - 1 - code and 3]
        if (code < 16) { // the last distance, or the one before, less or more by 1 to 3
            val step = (code - 4) % 6
            val change = step / 2 + 1
            val distance = ring[ringAt - (if (code < 10) 1 else 2) and 3] + (if (step and 1 == 0) -change else change)
            if (distance <= 0) throw Damaged("has a broken distance")
            return distance
        }
        val rest = code - 16 - direct
        if (rest < 0) return code - 15
        val length = 1 + (rest shr (postfix + 1))
        val offset = (2 + (rest shr postfix and 1) shl length) - 4 + bits.take(length)
        return (offset shl postfix) + (rest and ((1 shl postfix) - 1)) + direct + 1
    }

    /** A word of the dictionary every decoder has, often changed a little. Returns the number of bytes it made. */
    private fun dictionaryWord(id: Int, length: Int, left: Int): Int {
        if (length !in 4..24) throw Damaged("refers to data before its start")
        val log = WORD_LOGS[length]
        val transform = 3 * (id ushr log)
        if (transform >= TRANSFORMS.size) throw Damaged("refers to data before its start")
        val prefix = AFFIXES[TRANSFORMS[transform]]
        val change = TRANSFORMS[transform + 1]
        val suffix = AFFIXES[TRANSFORMS[transform + 2]]

        var from = WORD_OFFSETS[length] + (id and ((1 shl log) - 1)) * length
        var size = length
        if (change in 1..9) {
            size = maxOf(size - change, 0)
        } else if (change >= OMIT_FIRST) {
            val omitted = minOf(change - OMIT_FIRST + 1, size)
            from += omitted
            size -= omitted
        }
        val total = prefix.size + size + suffix.size
        if (total > left) throw Damaged("has a block that is too large")
        out.append(prefix, 0, prefix.size)
        val word = out.count
        out.append(DICTIONARY, from, size)
        if (change == UPPER_FIRST && size > 0) toUpper(word)
        if (change == UPPER_ALL) {
            var at = word
            while (at < out.count) at += toUpper(at)
        }
        out.append(suffix, 0, suffix.size)
        return total
    }

    /** Brotli's own idea of an upper case, for the UTF-8 character at `at`. Returns the character's length. */
    private fun toUpper(at: Int): Int {
        val bytes = out.bytes
        val first = u8(bytes, at)
        if (first < 0xC0) {
            if (first in 0x61..0x7A) bytes[at] = (first xor 32).toByte()
            return 1
        }
        val length = if (first < 0xE0) 2 else 3
        val last = at + length - 1
        if (last < out.count) bytes[last] = (u8(bytes, last) xor (if (length == 2) 32 else 5)).toByte()
        return length
    }

    // MARK: Codes

    /** The blocks of one kind of symbol: each says which codes are used, and for how many symbols. */
    private inner class Blocks(val types: Int) {
        private val typeCode: PrefixCode?
        private val lengthCode: PrefixCode?
        var type = 0
        private var previous = 1

        /** How many symbols the block still has. A single block never ends. */
        var left = Int.MAX_VALUE

        init {
            if (types > 1) {
                val lengths = IntArray(types + 2)
                typeCode = readCode(types + 2, lengths)
                lengthCode = readCode(26, lengths.copyOf(maxOf(lengths.size, 26)))
                left = readLength(lengthCode)
            } else {
                typeCode = null
                lengthCode = null
            }
        }

        fun next(bits: ForwardBits) {
            if (typeCode == null || lengthCode == null) throw Damaged("has a broken block")
            val next = when (val code = typeCode.read(bits)) {
                0 -> previous
                1 -> if (type + 1 == types) 0 else type + 1
                else -> code - 2
            }
            previous = type
            type = next
            left = readLength(lengthCode)
        }

        /** One symbol more. */
        fun count(bits: ForwardBits) {
            if (left == 0) next(bits)
            left--
        }

        private fun readLength(code: PrefixCode): Int = code.read(bits).let { BLOCK_BASES[it] + bits.take(BLOCK_EXTRA[it]) }
    }

    private fun readBlocks() = Blocks(readCount())

    /** Which of `codes` codes each context uses. */
    private fun readContextMap(size: Int, codes: Int): ByteArray {
        val map = ByteArray(size)
        if (codes == 1) return map
        val longest = if (bits.take(1) == 1) bits.take(4) + 1 else 0 // [RLEMAX]
        val code = readCode(codes + longest, IntArray(codes + longest))
        var at = 0
        while (at < size) {
            val symbol = code.read(bits)
            if (symbol == 0 || symbol > longest) {
                map[at++] = (if (symbol == 0) 0 else symbol - longest).toByte()
            } else {
                val zeros = (1 shl symbol) + bits.take(symbol)
                if (zeros > size - at) throw Damaged("has a broken code")
                at += zeros
            }
        }
        if (bits.take(1) == 1) { // each number is a place in a list whose used entries move to the front
            val list = ByteArray(256) { it.toByte() }
            for (i in 0 until size) {
                val place = u8(map, i)
                val value = list[place]
                if (place > 0) System.arraycopy(list, 0, list, 1, place)
                list[0] = value
                map[i] = value
            }
        }
        return map
    }

    /** The code of an alphabet; `lengths` has room for it. */
    private fun readCode(alphabet: Int, lengths: IntArray): PrefixCode {
        lengths.fill(0, 0, alphabet)
        val skipped = bits.take(2) // [HSKIP]
        if (skipped == 1) return readSimpleCode(alphabet, lengths)

        val lengthLengths = IntArray(18)
        var space = 32
        var used = 0
        for (i in skipped until 18) {
            if (space <= 0) break
            // At most 4 bits, of a code that is always the same.
            if (bits.count < 4) bits.refill()
            val next = bits.bits.toInt() and 15
            bits.skip(LENGTH_CODE_LENGTHS[next])
            val length = LENGTH_CODE_SYMBOLS[next]
            if (length == 0) continue
            lengthLengths[LENGTH_ORDER[i]] = length
            space -= 32 shr length
            used++
        }
        if (space != 0 && used != 1) throw Damaged("has a broken code")
        val lengthCode = PrefixCode(lengthLengths, 18)

        space = 1 shl 15
        var symbol = 0
        var last = 8
        var run = 0
        var runLength = 0
        while (symbol < alphabet && space > 0) {
            val length = lengthCode.read(bits)
            if (length < 16) {
                lengths[symbol++] = length
                run = 0
                if (length > 0) {
                    last = length
                    space -= (1 shl 15) shr length
                }
                continue
            }
            // A run right after another of the same length makes that one longer.
            val repeated = if (length == 16) last else 0
            if (repeated != runLength) run = 0
            runLength = repeated
            val old = run
            if (run > 0) run = run - 2 shl (length - 14)
            run += bits.take(length - 14) + 3
            val added = run - old
            if (added > alphabet - symbol) throw Damaged("has a broken code")
            if (repeated > 0) {
                lengths.fill(repeated, symbol, symbol + added)
                space -= added shl (15 - repeated)
            }
            symbol += added
        }
        if (space != 0) throw Damaged("has a broken code")
        return PrefixCode(lengths, alphabet)
    }

    /** One to four symbols by name. */
    private fun readSimpleCode(alphabet: Int, lengths: IntArray): PrefixCode {
        val count = bits.take(2) + 1
        val width = 32 - (alphabet - 1).countLeadingZeroBits()
        val symbols = IntArray(count) { bits.take(width) }
        val shape = SIMPLE_SHAPES[if (count == 4) 3 + bits.take(1) else count - 1]
        for (i in 0 until count) {
            if (symbols[i] >= alphabet || lengths[symbols[i]] != 0) throw Damaged("has a broken code")
            lengths[symbols[i]] = shape[i]
        }
        return PrefixCode(lengths, alphabet)
    }

    /** A canonical Huffman code, complete or of one symbol. Codes of up to 9 bits come from a table; the rare longer ones are found bit by bit. */
    private class PrefixCode(lengths: IntArray, alphabet: Int) {
        /** By the next bits: symbol << 4 | length, or -1 for a longer code. */
        private val fast: ShortArray
        private val mask: Int

        /** How many codes have each length, and the symbols in the order of their codes. */
        private val counts = IntArray(16)
        private val symbols: ShortArray

        init {
            for (symbol in 0 until alphabet) counts[lengths[symbol]]++
            val used = alphabet - counts[0]
            counts[0] = 0
            var longest = 15
            while (longest > 0 && counts[longest] == 0) longest--
            symbols = ShortArray(used)
            // A single symbol needs no bits, whatever its length says.
            fast = ShortArray(if (used == 1) 1 else 1 shl minOf(longest, FAST_BITS)) { -1 }
            mask = fast.size - 1

            val nextCode = IntArray(16)
            val nextIndex = IntArray(16)
            for (length in 1..15) {
                nextCode[length] = nextCode[length - 1] + counts[length - 1] shl 1
                nextIndex[length] = nextIndex[length - 1] + counts[length - 1]
            }
            for (symbol in 0 until alphabet) {
                val length = lengths[symbol]
                if (length == 0) continue
                symbols[nextIndex[length]++] = symbol.toShort()
                val code = nextCode[length]++
                if (used == 1) {
                    fast[0] = (symbol shl 4).toShort()
                } else if (length <= FAST_BITS) {
                    val entry = (symbol shl 4 or length).toShort()
                    for (index in (Integer.reverse(code) ushr (32 - length))..mask step (1 shl length)) fast[index] = entry
                }
            }
        }

        fun read(bits: ForwardBits): Int {
            if (bits.count < 15) bits.refill()
            val entry = fast[bits.bits.toInt() and mask].toInt()
            if (entry < 0) return readLong(bits)
            bits.skip(entry and 15)
            return entry shr 4
        }

        private fun readLong(bits: ForwardBits): Int {
            var code = 0
            var first = 0
            var index = 0
            for (length in 1..15) {
                code = code or bits.take(1)
                val count = counts[length]
                if (code - first < count) return symbols[index + code - first].toInt()
                index += count
                first = first + count shl 1
                code = code shl 1
            }
            throw Damaged("has a broken code")
        }
    }
}

private const val FAST_BITS = 9
private const val COMMANDS = 704

/** By the number of symbols (four have two shapes): their lengths, in the order they are named. One symbol gets no bits. */
private val SIMPLE_SHAPES = arrayOf(intArrayOf(1), intArrayOf(1, 1), intArrayOf(1, 2, 2), intArrayOf(2, 2, 2, 2), intArrayOf(1, 2, 3, 3))

private val LENGTH_ORDER = intArrayOf(1, 2, 3, 4, 0, 5, 17, 6, 16, 7, 8, 9, 10, 11, 12, 13, 14, 15)
private val LENGTH_CODE_LENGTHS = intArrayOf(2, 2, 2, 3, 2, 2, 2, 4, 2, 2, 2, 3, 2, 2, 2, 4)
private val LENGTH_CODE_SYMBOLS = intArrayOf(0, 4, 3, 2, 0, 4, 3, 1, 0, 4, 3, 2, 0, 4, 3, 5)

/** By the upper bits of a command: where its codes for the two lengths begin. */
private val INSERT_CELLS = intArrayOf(0, 0, 0, 0, 8, 8, 0, 16, 8, 16, 16)
private val COPY_CELLS = intArrayOf(0, 8, 0, 8, 0, 8, 16, 0, 16, 8, 16)

private val INSERT_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 12, 14, 24)
private val COPY_EXTRA = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 7, 8, 9, 10, 24)
private val BLOCK_EXTRA = intArrayOf(2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 6, 6, 7, 8, 9, 10, 11, 12, 13, 24)
private val INSERT_BASES = bases(0, INSERT_EXTRA)
private val COPY_BASES = bases(2, COPY_EXTRA)
private val BLOCK_BASES = bases(1, BLOCK_EXTRA)

/** Bases that follow each other without a gap. */
private fun bases(first: Int, extra: IntArray): IntArray {
    var next = first
    return IntArray(extra.size) { i -> next.also { next += 1 shl extra[i] } }
}

/** For each of the four modes, the share of the last byte and of the one before in a literal's context (RFC 7932, 7.1). */
private val CONTEXTS: ByteArray = ByteArray(4 * 512).also {
    fun kind(byte: Int) = when (byte) { // in a text, the byte before
        in 0x30..0x39, in 0x41..0x5A, in 0xE0..0xFF -> 2
        in 0x61..0x7A -> 3
        in 0..0x20, in 0x7F..0xDF -> 0
        else -> 1
    }
    fun size(byte: Int) = when (byte) { // as a signed number
        0 -> 0
        in 1..15 -> 1
        in 16..63 -> 2
        in 64..127 -> 3
        in 128..191 -> 4
        in 192..239 -> 5
        in 240..254 -> 6
        else -> 7
    }
    for (byte in 0..255) {
        it[byte] = (byte and 63).toByte()
        it[512 + byte] = (byte shr 2).toByte()
        it[1024 + byte] = (if (byte < 128) TEXT_CONTEXTS[byte].digitToInt(16) * 4 else (byte shr 6 and 1) * 2 + (byte and 1)).toByte()
        it[1024 + 256 + byte] = kind(byte).toByte()
        it[1536 + byte] = (size(byte) shl 3).toByte()
        it[1536 + 256 + byte] = size(byte).toByte()
    }
}

/** In a text, a quarter of the last byte's share, for ASCII. */
private const val TEXT_CONTEXTS =
    "000000000110010000000000000000002343353467338393bbbbbbbbbb886a73" +
        "3cdddcdddcdddddcdddddcddddd637333efffefffefffffefffffefffff63730"

// MARK: The dictionary

private const val UPPER_FIRST = 10
private const val UPPER_ALL = 11

/** This omits one byte, the next number two, and so on. 1 to 9 omit as many bytes at the end. */
private const val OMIT_FIRST = 12

private const val DICTIONARY_SIZE = 122_784

/** All words of 4 bytes, then all of 5, up to 24. Read when a page first uses it. */
private val DICTIONARY: ByteArray by lazy {
    val stream = Brotli::class.java.classLoader?.getResourceAsStream("app/inkpad/parquet/brotli-dictionary.bin")
    stream?.use { it.readBytes() }?.takeIf { it.size == DICTIONARY_SIZE } ?: throw Damaged("needs Brotli's dictionary, which is missing")
}

/** By the length of a word: how many there are, as a power of 2, and where they begin. */
private val WORD_LOGS = intArrayOf(0, 0, 0, 0, 10, 10, 11, 11, 10, 10, 10, 10, 10, 9, 9, 8, 7, 7, 8, 7, 7, 6, 6, 5, 5)
private val WORD_OFFSETS: IntArray = run {
    var next = 0
    IntArray(25) { length -> next.also { if (length >= 4) next += length shl WORD_LOGS[length] } }
}

/** What a transform puts before or after a word. */
private val AFFIXES: Array<ByteArray> = arrayOf(
    "", " ", ", ", " of the ", " of ", "s ", ".", " and ", " in ", "\"", " to ", "\">", "\n", ". ", "]", " for ",
    " a ", " that ", "'", " with ", " from ", " by ", "(", ". The ", " on ", " as ", " is ", "ing ", "\n\t", ":",
    "ed ", "=\"", " at ", "ly ", ",", "='", ".com/", ". This ", " not ", "er ", "al ", "ful ", "ive ", "less ",
    "est ", "ize ", "\u00A0", "ous ", " the ", "e ",
).map { it.toByteArray() }.toTypedArray()

/** The 121 transforms (RFC 7932, appendix B): what goes before the word, the change to the word, what goes after it. */
private val TRANSFORMS: IntArray = intArrayOf(
    0, 0, 0, 0, 0, 1, 1, 0, 1, 0, 12, 0, 0, 10, 1, 0, 0, 48, 1, 0, 0, 5, 0, 1, 0, 0, 4, 0, 10, 0, 0, 0, 7,
    0, 13, 0, 0, 1, 0, 2, 0, 1, 0, 0, 2, 1, 10, 1, 0, 0, 8, 0, 0, 10, 49, 0, 1, 0, 0, 9, 0, 0, 6, 0, 0, 11,
    0, 0, 12, 0, 3, 0, 0, 0, 14, 0, 0, 15, 0, 14, 0, 0, 2, 0, 0, 0, 16, 0, 0, 17, 1, 10, 0, 0, 0, 13, 6, 0, 0,
    1, 0, 2, 0, 15, 0, 0, 0, 19, 0, 0, 18, 0, 0, 20, 0, 0, 21, 0, 16, 0, 0, 17, 0, 48, 0, 0, 0, 4, 0, 0, 0, 23,
    0, 11, 0, 0, 0, 24, 0, 0, 25, 0, 0, 26, 0, 7, 0, 0, 1, 27, 0, 0, 28, 0, 0, 29, 1, 0, 13, 0, 0, 30, 0, 20, 0,
    0, 18, 0, 0, 6, 0, 0, 0, 22, 0, 10, 2, 0, 8, 0, 0, 0, 32, 0, 0, 33, 48, 0, 4, 0, 5, 0, 0, 9, 0, 1, 10, 2,
    0, 10, 9, 6, 0, 22, 0, 11, 1, 0, 10, 11, 0, 0, 31, 1, 0, 6, 36, 0, 0, 48, 0, 3, 0, 10, 18, 0, 0, 37, 0, 0, 34,
    6, 0, 1, 0, 10, 22, 0, 10, 6, 0, 0, 38, 1, 0, 31, 0, 0, 39, 1, 11, 1, 0, 0, 40, 1, 11, 0, 0, 0, 35, 0, 11, 9,
    0, 10, 13, 1, 0, 22, 0, 0, 41, 1, 10, 13, 0, 0, 42, 0, 0, 43, 0, 11, 18, 0, 0, 44, 1, 10, 6, 0, 11, 11, 1, 0, 35,
    0, 10, 34, 0, 0, 45, 0, 11, 6, 46, 0, 0, 1, 0, 34, 0, 10, 31, 0, 11, 31, 0, 0, 47, 0, 11, 2, 0, 10, 35, 1, 10, 34,
    1, 11, 31, 1, 11, 2, 0, 11, 34, 0, 11, 22, 0, 11, 13, 1, 11, 6, 0, 11, 35, 1, 11, 13, 1, 10, 31, 1, 11, 35, 1, 10, 35,
)

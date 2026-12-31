package app.inkpad.parquet

import app.inkpad.parquet.ParquetCodecs.Damaged

/** One block; its matches may reach back to `start` in the output. */
internal fun lz4Block(source: Input, out: Output, start: Int) {
    while (true) {
        val token = source.byte()
        out.append(source, lz4Length(token shr 4, source))
        if (source.isAtEnd) return // the last sequence has literals only
        val distance = source.int16().toLong()
        out.copy(distance, lz4Length(token and 15, source) + 4, start)
    }
}

/** 15 means that more bytes follow. */
private fun lz4Length(nibble: Int, source: Input): Long {
    var length = nibble.toLong()
    if (nibble < 15) return length
    while (true) {
        val byte = source.byte()
        length += byte
        if (byte != 255) return length
    }
}

private const val FRAME = 0x184D_2204L

internal fun startsLz4Frame(input: ByteArray): Boolean = input.size >= 4 && load32(input, 0) == FRAME.toInt()

internal fun lz4Frames(source: Input, out: Output) {
    while (!source.isAtEnd) {
        val magic = source.number(4)
        when {
            magic and 15L.inv() == 0x184D_2A50L -> source.take(source.number(4)) // a frame to skip
            magic == FRAME -> lz4Frame(source, out)
            else -> throw Damaged("isn't LZ4")
        }
    }
}

private fun lz4Frame(source: Input, out: Output) {
    val descriptor = source.position
    val flags = source.byte()
    val blockSizes = source.byte()
    if (flags and 0xC2 != 0x40 || blockSizes and 0x8F != 0 || blockSizes < 0x40) throw Damaged("has a broken header")
    if (flags and 1 != 0) throw Damaged("uses a dictionary")
    val contentSize = if (flags and 8 != 0) source.size64() else -1
    val sum = xxh32(source.bytes, descriptor, source.position)
    if (source.byte() != (sum shr 8 and 0xFF).toInt()) throw Damaged("has a wrong checksum")

    val largest = 1 shl (8 + 2 * (blockSizes shr 4))
    val frameStart = out.count
    while (true) {
        val header = source.number(4)
        if (header == 0L) break
        val block = source.part(header and 0x7FFF_FFFF)
        val from = block.position
        val start = out.count
        if (header shr 31 == 1L) {
            out.append(block, block.left.toLong())
        } else {
            lz4Block(block, out, if (flags and 0x20 != 0) start else frameStart)
        }
        if (out.count - start > largest) throw Damaged("has a block that is too large")
        if (flags and 0x10 != 0 && source.number(4) != xxh32(block.bytes, from, block.end)) throw Damaged("has a wrong checksum")
    }
    if (flags and 4 != 0 && source.number(4) != xxh32(out.bytes, frameStart, out.count)) throw Damaged("has a wrong checksum")
    if (contentSize >= 0 && contentSize != (out.count - frameStart).toLong()) throw Damaged("has a wrong size")
}

private const val P1 = 0x9E37_79B1.toInt()
private const val P2 = 0x85EB_CA77.toInt()
private const val P3 = 0xC2B2_AE3D.toInt()
private const val P4 = 0x27D4_EB2F
private const val P5 = 0x1656_67B1

/** The bytes from `start` to `end`, as an unsigned number. */
private fun xxh32(bytes: ByteArray, start: Int, end: Int): Long {
    fun round(lane: Int, at: Int) = (lane + load32(bytes, at) * P2).rotateLeft(13) * P1
    var h = P5
    var i = start
    if (end - start >= 16) {
        var a = P1 + P2
        var b = P2
        var c = 0
        var d = -P1
        while (end - i >= 16) {
            a = round(a, i)
            b = round(b, i + 4)
            c = round(c, i + 8)
            d = round(d, i + 12)
            i += 16
        }
        h = a.rotateLeft(1) + b.rotateLeft(7) + c.rotateLeft(12) + d.rotateLeft(18)
    }
    h += end - start
    while (end - i >= 4) {
        h = (h + load32(bytes, i) * P3).rotateLeft(17) * P4
        i += 4
    }
    while (i < end) h = (h + u8(bytes, i++) * P5).rotateLeft(11) * P1
    h = (h xor (h ushr 15)) * P2
    h = (h xor (h ushr 13)) * P3
    return (h xor (h ushr 16)).toLong() and 0xFFFF_FFFFL
}

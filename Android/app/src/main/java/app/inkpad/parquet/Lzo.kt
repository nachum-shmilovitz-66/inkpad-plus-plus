package app.inkpad.parquet

import app.inkpad.parquet.ParquetCodecs.Damaged

/**
 * One LZO1X block; its matches may reach back to `start` in the output. An instruction is a match, followed by 0 to 3
 * literals whose number is in its lowest bits, or a longer run of literals. What the instructions below 16 mean depends on
 * how many literals the one before had.
 */
internal fun lzoBlock(source: Input, out: Output, start: Int) {
    var literals = 0
    if (!source.isAtEnd && u8(source.bytes, source.position) > 17) { // only a block's first byte can mean this
        val count = source.byte() - 17
        out.append(source, count.toLong())
        literals = minOf(count, RUN)
    }
    while (true) {
        val code = source.byte()
        val low: Int
        if (code >= 64) {
            low = code
            out.copy(1L + (code shr 2 and 7) + (source.byte() shl 3), (code shr 5) + 1L, start)
        } else if (code >= 32) {
            val length = lzoLength(code, 31, source) + 2
            low = source.int16()
            out.copy(1L + (low shr 2), length, start)
        } else if (code >= 16) {
            val length = lzoLength(code, 7, source) + 2
            low = source.int16()
            val distance = (code and 8 shl 11) + (low shr 2)
            if (distance == 0) { // the end of the block
                if (!source.isAtEnd) throw Damaged("has data after its end")
                return
            }
            out.copy(16384L + distance, length, start)
        } else if (literals == 0) {
            out.append(source, lzoLength(code, 15, source) + 3)
            literals = RUN
            continue
        } else {
            low = code
            val distance = 1L + (code shr 2) + (source.byte() shl 2)
            if (literals == RUN) out.copy(distance + 2048, 3, start) else out.copy(distance, 2, start)
        }
        literals = low and 3
        if (literals > 0) out.append(source, literals.toLong())
    }
}

/** Any run of 4 literals or more. */
private const val RUN = 4

/** The length in the bits of `mask`; without any, it goes on in bytes: 255 for each zero, up to one that isn't. */
private fun lzoLength(code: Int, mask: Int, source: Input): Long {
    if (code and mask != 0) return (code and mask).toLong()
    var length = mask.toLong()
    while (true) {
        val byte = source.byte()
        if (byte != 0) return length + byte
        length += 255
    }
}

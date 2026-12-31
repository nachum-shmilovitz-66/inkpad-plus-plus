package app.inkpad.parquet

import java.math.BigInteger

/** Turns the stored values of one column into text; a port of ParquetFormat.swift. Bytes are given with their first and the end. */
internal class ParquetFormat(leaf: ParquetNode, private val limit: Int) {
    private val logical = leaf.logical
    private val physical = leaf.physical

    /** Inside lists and structs a text is in quotes, so that its commas and brackets are its own. */
    private val quotes = leaf.isNested
    private val isRaw = leaf.isRaw

    /** The value of a numeric leaf from its bits. */
    fun number(bits: Long): String = when (physical) {
        ParquetPhysicalType.BOOLEAN -> if (bits != 0L) "true" else "false"
        ParquetPhysicalType.FLOAT -> ShortestDecimal.text(Float.fromBits(bits.toInt()))
        ParquetPhysicalType.DOUBLE -> ShortestDecimal.text(Double.fromBits(bits))
        else -> int(bits)
    }

    private fun int(value: Long): String = when (logical) {
        ParquetLogicalType.Simple.DATE -> date(value)
        is ParquetLogicalType.Time -> time(value, logical.unit)
        is ParquetLogicalType.Timestamp -> timestamp(value, logical.unit)
        // The absolute value of the smallest number has the same bits.
        is ParquetLogicalType.Decimal -> decimal(java.lang.Long.toUnsignedString(Math.abs(value)), value < 0, logical.scale)
        is ParquetLogicalType.Integer -> when {
            logical.signed -> value.toString()
            physical == ParquetPhysicalType.INT32 || logical.bits <= 32 -> (value and 0xFFFF_FFFF).toString()
            else -> java.lang.Long.toUnsignedString(value)
        }
        else -> value.toString()
    }

    /** The old 12-byte timestamp of Hive and Impala: nanoseconds of the day, then the Julian day. */
    fun int96(bytes: ByteArray, from: Int): String {
        val nanos = bytes.little(from, 8)
        if (nanos !in 0 until 86_400_000_000_000) return hex(bytes, from, from + 12, limit)
        return date(bytes.little(from + 8, 4) - 2_440_588) + " " + time(nanos, ParquetLogicalType.Unit.NANOS)
    }

    fun bytes(bytes: ByteArray, from: Int, to: Int): String {
        val count = to - from
        if (isRaw) return if (count <= MAXIMUM_RAW) String(bytes, from, count, Charsets.ISO_8859_1) else ""
        return when {
            logical == ParquetLogicalType.Simple.TEXT || logical == ParquetLogicalType.Simple.JSON -> text(bytes, from, to)
            logical is ParquetLogicalType.Decimal && count in 1..64 -> decimal(magnitude(bytes, from, to), bytes[from] < 0, logical.scale)
            logical == ParquetLogicalType.Simple.UUID && count == 16 -> uuid(bytes, from)
            logical == ParquetLogicalType.Simple.BSON -> ParquetValues.bson(bytes, from, to, limit) ?: hex(bytes, from, to, limit)
            logical == ParquetLogicalType.Simple.GEOMETRY || logical == ParquetLogicalType.Simple.GEOGRAPHY ->
                ParquetValues.geometry(bytes, from, to, limit) ?: hex(bytes, from, to, limit)
            logical == ParquetLogicalType.Simple.FLOAT16 && count == 2 -> half(bytes.little(from, 2).toInt())
            logical == ParquetLogicalType.Simple.INTERVAL && count == 12 ->
                "${bytes.little(from, 4)} months ${bytes.little(from + 4, 4)} days ${bytes.little(from + 8, 4)} ms"
            // Older programs write texts without saying so.
            logical == null && physical == ParquetPhysicalType.BYTE_ARRAY && isText(bytes, from, minOf(to, from + limit * 4)) -> text(bytes, from, to)
            else -> hex(bytes, from, to, limit)
        }
    }

    private fun text(bytes: ByteArray, from: Int, to: Int): String {
        val shown = shown(bytes, from, to, limit)
        return if (quotes) quoted(shown) else shown
    }

    companion object {
        /** Of the bytes of a variant; a longer one isn't shown. */
        const val MAXIMUM_RAW = 64 shl 10

        /** Numbers are aligned to the right. */
        fun isNumber(node: ParquetNode): Boolean {
            if (node.isNested || node.physical == null) return false
            return when (node.logical) {
                is ParquetLogicalType.Integer, is ParquetLogicalType.Decimal, ParquetLogicalType.Simple.FLOAT16 -> true
                null -> when (node.physical) {
                    ParquetPhysicalType.INT32, ParquetPhysicalType.INT64, ParquetPhysicalType.FLOAT, ParquetPhysicalType.DOUBLE -> true
                    else -> false
                }
                else -> false
            }
        }

        // MARK: - Texts

        private fun shown(bytes: ByteArray, from: Int, to: Int, limit: Int): String {
            // No character takes more than 4 bytes: what is behind them can't be shown anyway.
            val end = minOf(to, from + (limit + 1) * 4)
            return clean(decode(bytes, from, end), limit, isCut = end < to)
        }

        fun quoted(text: String) = "\"" + text.replace("\"", "\\\"") + "\""

        fun quoted(bytes: ByteArray, from: Int, to: Int, limit: Int) = quoted(shown(bytes, from, to, limit))

        /**
         * One line of at most [limit] characters: line breaks, tabs and characters that would disturb the table (control
         * characters, changes of the writing direction) are written as escapes.
         */
        fun clean(text: String, limit: Int, isCut: Boolean = false): String {
            val result = StringBuilder()
            var count = 0
            var i = 0
            while (i < text.length) {
                if (count == limit) return result.append('…').toString()
                count++
                val c = text.codePointAt(i)
                i += Character.charCount(c)
                when (c) {
                    0x0A -> result.append("\\n")
                    0x0D -> result.append("\\r")
                    0x09 -> result.append("\\t")
                    in 0 until 0x20, in 0x7F until 0xA0, 0x2028, 0x2029, 0x200E, 0x200F, 0x061C, in 0x202A..0x202E, in 0x2066..0x2069, 0xFEFF ->
                        result.append("\\u{").append(Integer.toHexString(c)).append('}')
                    else -> result.appendCodePoint(c)
                }
            }
            if (isCut) result.append('…')
            return result.toString()
        }

        /** Whether bytes without a type are readable text (their end may be cut inside a character). */
        fun isText(bytes: ByteArray, from: Int, to: Int): Boolean {
            for (i in from until to) {
                val b = bytes[i].toInt()
                if (b in 0 until 0x20 && b != 0x09 && b != 0x0A && b != 0x0D || b == 0x7F) return false
            }
            return (0..minOf(3, to - from)).any { utf8(bytes, from, to - it, null) }
        }

        /** UTF-8 with U+FFFD for what is wrong in it. Android's own decoder replaces differently from version to version. */
        fun decode(bytes: ByteArray, from: Int, to: Int): String = StringBuilder(to - from).also { utf8(bytes, from, to, it) }.toString()

        /** False when something was wrong. As Unicode recommends, the longest beginning of a character becomes one U+FFFD. */
        private fun utf8(bytes: ByteArray, from: Int, to: Int, out: StringBuilder?): Boolean {
            var i = from
            var isRight = true
            while (i < to) {
                val first = bytes.unsigned(i++)
                if (first < 0x80) {
                    out?.append(first.toChar())
                    continue
                }
                val more = when (first) {
                    in 0xC2..0xDF -> 1
                    in 0xE0..0xEF -> 2
                    in 0xF0..0xF4 -> 3
                    else -> 0
                }
                // The second byte is limited further where the character would be too small, a surrogate or too large.
                var lowest = when (first) { 0xE0 -> 0xA0; 0xF0 -> 0x90; else -> 0x80 }
                var highest = when (first) { 0xED -> 0x9F; 0xF4 -> 0x8F; else -> 0xBF }
                var c = first and (0x3F shr more)
                var done = 0
                while (done < more && i < to && bytes.unsigned(i) in lowest..highest) {
                    c = c shl 6 or (bytes.unsigned(i++) and 0x3F)
                    done++
                    lowest = 0x80
                    highest = 0xBF
                }
                if (more == 0 || done < more) {
                    if (out == null) return false
                    isRight = false
                    c = 0xFFFD
                }
                out?.appendCodePoint(c)
            }
            return isRight
        }

        fun uuid(bytes: ByteArray, from: Int): String =
            listOf(0 to 4, 4 to 6, 6 to 8, 8 to 10, 10 to 16).joinToString("-") { digits(bytes, from + it.first, from + it.second) }

        fun digits(bytes: ByteArray, from: Int, to: Int): String {
            val hex = "0123456789abcdef"
            val out = StringBuilder((to - from) * 2)
            for (i in from until to) out.append(hex[bytes.unsigned(i) shr 4]).append(hex[bytes.unsigned(i) and 15])
            return out.toString()
        }

        fun hex(bytes: ByteArray, from: Int, to: Int, limit: Int): String {
            val end = minOf(to, from + maxOf(limit / 2 - 1, 1))
            return "0x" + digits(bytes, from, end) + if (end < to) "…" else ""
        }

        // MARK: - Numbers

        /** Without the ".0" of a whole number, as maps write them. */
        fun coordinate(value: Double) = ShortestDecimal.text(value).removeSuffix(".0")

        /** The absolute value of a big-endian two's complement number, in decimal digits. */
        fun magnitude(bytes: ByteArray, from: Int, to: Int): String = BigInteger(bytes.copyOfRange(from, to)).abs().toString()

        fun decimal(digits: String, isNegative: Boolean, scale: Long): String {
            val sign = if (isNegative) "-" else ""
            if (scale !in 1..200) return sign + digits
            val padded = digits.padStart(scale.toInt() + 1, '0')
            return sign + padded.dropLast(scale.toInt()) + "." + padded.takeLast(scale.toInt())
        }

        private fun half(bits: Int): String {
            val exponent = bits shr 10 and 31
            val fraction = (bits and 1023).toFloat()
            val sign = if (bits >= 0x8000) -1f else 1f
            return ShortestDecimal.text(
                when (exponent) {
                    0 -> sign * fraction / 16_777_216
                    31 -> if (fraction == 0f) sign * Float.POSITIVE_INFINITY else Float.NaN
                    else -> sign * Math.scalb(1 + fraction / 1024, exponent - 15)
                },
            )
        }

        private fun pad(value: Long, width: Int) = value.toString().padStart(width, '0')

        // MARK: - Dates and times

        /** Days since 1970-01-01, in the Gregorian calendar without a gap (as Parquet defines it). */
        fun date(days: Long): String {
            if (days <= -(1L shl 50) || days >= 1L shl 50) return "$days days"
            // Eras of 400 years that begin on 1 March, so that leap days are the last of a year.
            val shifted = days + 719_468
            val era = Math.floorDiv(shifted, 146_097L)
            val day = shifted - era * 146_097
            val year = (day - day / 1460 + day / 36_524 - day / 146_096) / 365
            val dayOfYear = day - (365 * year + year / 4 - year / 100)
            val month = (5 * dayOfYear + 2) / 153
            val y = year + era * 400 + if (month >= 10) 1 else 0
            return (if (y < 0) "-" + pad(-y, 4) else pad(y, 4)) + "-" + pad(if (month < 10) month + 3 else month - 9, 2) +
                "-" + pad(dayOfYear - (153 * month + 2) / 5 + 1, 2)
        }

        private fun perSecond(unit: ParquetLogicalType.Unit) = when (unit) {
            ParquetLogicalType.Unit.MILLIS -> 1_000L
            ParquetLogicalType.Unit.MICROS -> 1_000_000L
            ParquetLogicalType.Unit.NANOS -> 1_000_000_000L
        }

        /** "13:51:00", with the fraction of a second only when there is one. */
        fun time(value: Long, unit: ParquetLogicalType.Unit): String {
            if (value < 0) return value.toString()
            val scale = perSecond(unit)
            val seconds = value / scale
            val text = pad(seconds / 3600, 2) + ":" + pad(seconds / 60 % 60, 2) + ":" + pad(seconds % 60, 2)
            if (value % scale == 0L) return text
            // The digits behind the 1 of the scale, in groups of three.
            var tail = (scale + value % scale).toString().drop(1)
            while (tail.endsWith("000")) tail = tail.dropLast(3)
            return "$text.$tail"
        }

        fun timestamp(value: Long, unit: ParquetLogicalType.Unit): String {
            val perDay = perSecond(unit) * 86_400
            return date(Math.floorDiv(value, perDay)) + " " + time(Math.floorMod(value, perDay), unit)
        }
    }
}

/**
 * The shortest digits that lead back to the same number, written as Swift writes them: 0.0001, 1e-05, 9007199254740992.0, 1e+16.
 * Kotlin's own text differs, and older versions of Android don't find the shortest. The method is Raffaello Giulietti's
 * Schubfach ("The Schubfach way to render doubles"), and the names are those of his paper.
 */
internal object ShortestDecimal {
    private const val MINIMUM_K = -324
    private const val MAXIMUM_K = 292
    private const val LOW = Long.MAX_VALUE

    /** 10^-k with 126 bits, rounded up, in two halves of 63. */
    private val g = LongArray(2 * (MAXIMUM_K - MINIMUM_K + 1)).also {
        for (k in MINIMUM_K..MAXIMUM_K) {
            val shift = 125 - log2OfPower10(-k)
            val power = BigInteger.TEN.pow(Math.abs(k))
            val value = when {
                k > 0 -> BigInteger.ONE.shiftLeft(shift).divide(power)
                else -> power.shiftLeft(shift)  // to the right when it is negative
            }.add(BigInteger.ONE)
            it[2 * (k - MINIMUM_K)] = value.shiftRight(63).toLong()
            it[2 * (k - MINIMUM_K) + 1] = value.toLong() and LOW
        }
    }

    private fun log2OfPower10(e: Int) = (e * 913_124_641_741L shr 38).toInt()

    fun text(value: Double): String {
        val bits = value.toRawBits()
        val exponent = (bits ushr 52).toInt() and 0x7FF
        val fraction = bits and (1L shl 52) - 1
        if (exponent == 0x7FF) return special(fraction, bits < 0)
        return text(bits < 0, fraction, exponent, 52, -1074)
    }

    fun text(value: Float): String {
        val bits = value.toRawBits()
        val exponent = bits ushr 23 and 0xFF
        val fraction = (bits and (1 shl 23) - 1).toLong()
        if (exponent == 0xFF) return special(fraction, bits < 0)
        return text(bits < 0, fraction, exponent, 23, -149)
    }

    private fun special(fraction: Long, isNegative: Boolean) = if (fraction != 0L) "nan" else if (isNegative) "-inf" else "inf"

    private fun text(isNegative: Boolean, fraction: Long, exponent: Int, width: Int, lowest: Int): String {
        val sign = if (isNegative) "-" else ""
        if (exponent == 0 && fraction == 0L) return sign + "0.0"
        val c = if (exponent == 0) fraction else fraction or (1L shl width)
        val q = if (exponent == 0) lowest else lowest + exponent - 1
        // Below a power of 2 the next number is nearer than above it.
        val isIrregular = fraction == 0L && exponent > 1
        val k = (if (isIrregular) q * 661_971_961_083L - 274_743_187_321L shr 41 else q * 661_971_961_083L shr 41).toInt()
        var digits = shortest(c, q, k, isIrregular)
        var end = k
        while (digits % 10 == 0L) {
            digits /= 10
            end++
        }
        val text = digits.toString()
        val point = end + text.length  // the number is 0.text * 10^point
        val isLarge = q > 1 || q == 1 && c > 1L shl width  // than the last number before which none is left out
        return sign + when {
            point < -3 || isLarge -> {
                val e = point - 1
                text.take(1) + (if (text.length > 1) "." + text.drop(1) else "") + (if (e < 0) "e-" else "e+") + Math.abs(e).toString().padStart(2, '0')
            }
            point <= 0 -> "0." + "0".repeat(-point) + text
            point >= text.length -> text + "0".repeat(point - text.length) + ".0"
            else -> text.take(point) + "." + text.drop(point)
        }
    }

    /** The digits of c * 2^q, as a multiple of 10^k. */
    private fun shortest(c: Long, q: Int, k: Int, isIrregular: Boolean): Long {
        // The ends of the interval belong to it when c is even.
        val out = c and 1
        val h = q + log2OfPower10(-k) + 2
        val cb = c shl 2
        val high = g[2 * (k - MINIMUM_K)]
        val low = g[2 * (k - MINIMUM_K) + 1]
        val v = roundToOdd(high, low, cb shl h)
        val left = roundToOdd(high, low, cb - (if (isIrregular) 1 else 2) shl h) + out
        val right = roundToOdd(high, low, cb + 2 shl h) - out
        val s = v shr 2
        if (s >= 10) {
            val below = s / 10 * 10
            val above = below + 10
            val isBelowIn = left <= below shl 2
            if (isBelowIn != (above shl 2 <= right)) return if (isBelowIn) below else above
        }
        val isIn = left <= s shl 2
        if (isIn != (s + 1 shl 2 <= right)) return if (isIn) s else s + 1
        val compared = v - (2 * s + 1 shl 1)
        return if (compared < 0 || compared == 0L && s and 1 == 0L) s else s + 1
    }

    /** g * cp / 2^127, with the lowest bit set when it isn't exact. */
    private fun roundToOdd(high: Long, low: Long, cp: Long): Long {
        val z = (high * cp ushr 1) + multiplyHigh(low, cp)
        return multiplyHigh(high, cp) + (z ushr 63) or ((z and LOW) + LOW ushr 63)
    }

    /** The upper half of the product of two numbers that aren't negative; Android has its own only since version 12. */
    private fun multiplyHigh(a: Long, b: Long): Long {
        val a0 = a and 0xFFFF_FFFF
        val a1 = a ushr 32
        val b0 = b and 0xFFFF_FFFF
        val b1 = b ushr 32
        val middle = a1 * b0 + (a0 * b0 ushr 32)
        val other = a0 * b1 + (middle and 0xFFFF_FFFF)
        return a1 * b1 + (middle ushr 32) + (other ushr 32)
    }
}

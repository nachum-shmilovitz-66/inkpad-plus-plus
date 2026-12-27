package app.inkpad.edit

import java.text.Collator
import java.util.Locale
import kotlin.random.Random

enum class SortKind { LEXICOGRAPHIC, IGNORING_CASE, LOCALE, INTEGERS, DECIMALS_COMMA, DECIMALS_DOT, LENGTH, REVERSE, RANDOMIZE }

/** A numeric sort met a line it cannot read; [line] is the 1-based line upstream names. */
class SortException(val line: Int) : Exception("line $line")

/**
 * upstream's Sorters.h, on lines (UTF-16 order as the Windows wstring comparisons). It answers the new order of the
 * lines, so that the caller moves the lines' own bytes and nothing is re-encoded.
 */
object LineSorter {
    fun order(
        keys: List<String>, kind: SortKind, descending: Boolean = false, random: Random = Random.Default, locale: Locale = Locale.getDefault(),
    ): IntArray {
        val all = IntArray(keys.size) { it }
        // Equal lines keep their order, ascending and descending alike.
        fun ordered(compare: (Int, Int) -> Int): IntArray = sorted(all) { a, b -> if (descending) compare(b, a) else compare(a, b) }
        return when (kind) {
            SortKind.REVERSE -> IntArray(keys.size) { keys.size - 1 - it }
            SortKind.RANDOMIZE -> all.toList().shuffled(random).toIntArray()
            SortKind.LEXICOGRAPHIC -> ordered { a, b -> keys[a].compareTo(keys[b]) }
            SortKind.IGNORING_CASE -> {
                val lowered = keys.map { it.lowercase() }
                ordered { a, b -> lowered[a].compareTo(lowered[b]) }
            }
            SortKind.LOCALE -> {
                val collator = Collator.getInstance(locale)
                ordered { a, b -> localeCompare(keys[a], keys[b], collator) }
            }
            SortKind.LENGTH -> ordered { a, b -> keys[a].length.compareTo(keys[b].length) }
            SortKind.INTEGERS -> ordered { a, b -> naturalCompare(keys[a], keys[b]) }
            SortKind.DECIMALS_COMMA, SortKind.DECIMALS_DOT -> decimals(keys, kind == SortKind.DECIMALS_COMMA, descending)
        }
    }

    /**
     * NumericSorter<double>: the longest prefix of digits, sign, separator and blanks is parsed; lines with none keep
     * their order, first when ascending and last when descending.
     */
    private fun decimals(keys: List<String>, comma: Boolean, descending: Boolean): IntArray {
        val allowed = if (comma) " \t\r\n0123456789,-" else " \t\r\n0123456789.-"
        val empties = mutableListOf<Int>()
        val numbers = mutableListOf<Int>()
        val values = DoubleArray(keys.size)
        for ((index, key) in keys.withIndex()) {
            var prepared = key.takeWhile { it in allowed }
            if (comma) prepared = prepared.replace(',', '.')
            if (prepared.all { it == ' ' || it == '\t' || it == '\r' || it == '\n' }) {
                empties += index
                continue
            }
            val value = leadingNumber.find(prepared)?.groupValues?.get(1)?.toDoubleOrNull()
            if (value == null || !value.isFinite()) throw SortException(index + 1)
            values[index] = value
            numbers += index
        }
        val sortedNumbers = sorted(numbers.toIntArray()) { a, b ->
            val result = values[a].compareTo(values[b])
            if (descending) -result else result
        }.toList()
        return (if (descending) sortedNumbers + empties else empties + sortedNumbers).toIntArray()
    }

    /** What strtod reads at the start of the text. */
    private val leadingNumber = Regex("^[ \\t\\r\\n]*(-?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+))")

    /** A stable merge sort: unlike the library's it does not throw when a comparison is not quite an order. */
    private fun sorted(items: IntArray, compare: (Int, Int) -> Int): IntArray {
        var from = items.copyOf()
        var to = IntArray(items.size)
        var width = 1
        while (width < items.size) {
            var start = 0
            while (start < items.size) {
                val middle = minOf(start + width, items.size)
                val end = minOf(start + width * 2, items.size)
                var left = start
                var right = middle
                for (at in start until end) {
                    to[at] = if (left < middle && (right >= end || compare(from[right], from[left]) >= 0)) from[left++] else from[right++]
                }
                start = end
            }
            from = to.also { to = from }
            width *= 2
        }
        return from
    }

    /** The Mac's "localized standard" order: numbers by value, letters as the language orders them, case last. */
    private fun localeCompare(a: String, b: String, collator: Collator): Int {
        var i = 0
        var j = 0
        collator.strength = Collator.SECONDARY
        while (i < a.length && j < b.length) {
            val digits = a[i].isDigit()
            if (digits != b[j].isDigit()) return collator.compare(a.substring(i), b.substring(j))
            var x = i
            var y = j
            while (x < a.length && a[x].isDigit() == digits) x++
            while (y < b.length && b[y].isDigit() == digits) y++
            val left = a.substring(i, x)
            val right = b.substring(j, y)
            val result = if (digits) {
                val p = left.trimStart('0')
                val q = right.trimStart('0')
                if (p.length != q.length) p.length.compareTo(q.length) else p.compareTo(q)
            } else {
                collator.compare(left, right)
            }
            if (result != 0) return result
            i = x
            j = y
        }
        val rest = (a.length - i).compareTo(b.length - j)
        if (rest != 0) return rest
        collator.strength = Collator.TERTIARY
        return collator.compare(a, b)
    }

    /**
     * IntegerSorter: a natural order where numbers (digits, or "-" right before a digit) compare by value and other
     * text by character.
     */
    fun naturalCompare(x: String, y: String): Int {
        fun isDigit(c: Char) = c in '0'..'9'
        fun numberStarts(s: String, i: Int) = i < s.length && (isDigit(s[i]) || (s[i] == '-' && i + 1 < s.length && isDigit(s[i + 1])))
        var i = 0
        var j = 0
        while (i < x.length && j < y.length) {
            val xn = numberStarts(x, i)
            if (xn != numberStarts(y, j)) {
                if (x[i] != y[j]) return x[i] - y[j]
                i++
                j++
                continue
            }
            if (xn) {
                val xNegative = x[i] == '-'
                if (xNegative != (y[j] == '-')) return if (xNegative) -1 else 1
                if (xNegative) {
                    i++
                    j++
                }
                var xs = i
                var ys = j
                while (i < x.length && isDigit(x[i])) i++
                while (j < y.length && isDigit(y[j])) j++
                var xZeros = 0
                while (xs < i && x[xs] == '0') {
                    xs++
                    xZeros++
                }
                var yZeros = 0
                while (ys < j && y[ys] == '0') {
                    ys++
                    yZeros++
                }
                val result = if (i - xs != j - ys) (i - xs).compareTo(j - ys) else x.substring(xs, i).compareTo(y.substring(ys, j))
                if (result != 0) {
                    val sign = if (result < 0) -1 else 1
                    return if (xNegative) -sign else sign
                }
                if (xZeros != yZeros) return if (xZeros > yZeros) -1 else 1   // "007" < "07" < "7"
            } else {
                val xs = i
                val ys = j
                if (x[i] == '-') i++
                if (y[j] == '-') j++
                while (i < x.length && !numberStarts(x, i) && x[i] != '-') i++
                while (j < y.length && !numberStarts(y, j) && y[j] != '-') j++
                val result = x.substring(xs, i).compareTo(y.substring(ys, j))
                if (result != 0) return if (result < 0) -1 else 1
                if (i == xs) i++
                if (j == ys) j++
            }
        }
        return (x.length - i) - (y.length - j)
    }
}

package app.inkpad.edit

import java.io.ByteArrayOutputStream

/** TAB to Space and Space to TAB on one line's UTF-8 bytes; columns count characters. */
object Whitespace {
    private const val TAB = '\t'.code.toByte()
    private const val SPACE = ' '.code.toByte()

    private fun startsCharacter(byte: Byte) = byte.toInt() and 0xC0 != 0x80

    /** Each tab becomes the spaces up to the next tab stop. */
    fun tabsToSpaces(line: ByteArray, tabWidth: Int): ByteArray {
        val out = ByteArrayOutputStream(line.size)
        var column = 0
        for (byte in line) {
            if (byte == TAB) {
                val count = tabWidth - column % tabWidth
                repeat(count) { out.write(SPACE.toInt()) }
                column += count
            } else {
                out.write(byte.toInt())
                if (startsCharacter(byte)) column++
            }
        }
        return out.toByteArray()
    }

    /**
     * upstream's wsTabConvert space-to-tab: a run of spaces reaching a tab stop becomes a tab (a lone space only if a
     * space or tab follows); spaces just before a tab are absorbed into it. Leading only stops at the first character
     * that is not part of such a run.
     */
    fun spacesToTabs(line: ByteArray, tabWidth: Int, leadingOnly: Boolean): ByteArray {
        val out = ByteArrayOutputStream(line.size)
        var column = 0
        var pending = 0
        var converting = true
        fun flush() {
            repeat(pending) { out.write(SPACE.toInt()) }
            pending = 0
        }
        for ((i, byte) in line.withIndex()) {
            if (converting && byte == SPACE) {
                pending++
                column++
                if (column % tabWidth == 0) {
                    val next = line.getOrNull(i + 1)
                    if (pending >= 2 || next == SPACE || next == TAB) {
                        out.write(TAB.toInt())
                        pending = 0
                    } else {
                        flush()
                    }
                }
            } else if (converting && byte == TAB && pending > 0) {
                pending = 0   // the spaces before a tab are absorbed into it
                out.write(TAB.toInt())
                column += tabWidth - column % tabWidth
            } else {
                flush()
                out.write(byte.toInt())
                if (byte == TAB) column += tabWidth - column % tabWidth else if (startsCharacter(byte)) column++
                if (leadingOnly) converting = false
            }
        }
        flush()
        return out.toByteArray()
    }
}

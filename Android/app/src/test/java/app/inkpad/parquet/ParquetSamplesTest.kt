package app.inkpad.parquet

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Files written by other programs, in every compression, encoding and type: TestData/parquet. The text is Swift's, byte for byte. */
class ParquetSamplesTest {
    private val folder = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "TestData/parquet") }.first { it.isDirectory }
    private val files = folder.listFiles().orEmpty().filter { it.extension == "parquet" }.sorted()

    private fun text(file: File): String = RandomAccessFile(file, "r").use { checkNotNull(ParquetTable.text(ChannelSource(it.channel), file.name)) }
    private fun table(text: String) = text.substring(text.indexOf("\nColumn  Type"))

    @Test fun everySampleShowsItsValues() {
        assertTrue(files.size > 46)
        val common = table(File(folder, "compression-none.txt").readText())
        val different = files.filter { it.name != "encrypted.parquet" }.filterNot { file ->
            val shown = text(file)
            val expected = File(folder, "${file.nameWithoutExtension}.txt")
            if (expected.exists()) shown == expected.readText() else table(shown) == common
        }
        assertEquals(emptyList<File>(), different)
    }

    @Test fun whatCannotBeShownIsNamed() {
        assertThrows(ParquetException.Encrypted::class.java) { text(File(folder, "encrypted.parquet")) }
        assertTrue("(can't be shown: encrypted)" in text(File(folder, "encrypted-columns-only.parquet")))
        assertTrue("(can't be shown: a column kept in another file isn't supported)" in text(File(folder, "data-in-another-file.parquet")))
    }

    /** Damaged copies of real files: shown or refused, and no other exception. */
    @Test fun damagedSamplesNeverCrash() {
        val random = java.util.Random(20_270_101)
        for (file in files) {
            val original = file.readBytes()
            repeat(if (original.size > 9_000) 8 else 60) {
                val bytes = original.copyOf()
                repeat(1 + random.nextInt(4)) { bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte() }
                try {
                    ParquetTable.text(BytesSource(bytes), "t")
                } catch (_: ParquetException) {
                    // Refused.
                }
            }
        }
    }
}

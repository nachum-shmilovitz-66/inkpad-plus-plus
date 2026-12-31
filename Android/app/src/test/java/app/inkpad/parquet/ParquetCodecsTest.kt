package app.inkpad.parquet

import app.inkpad.core.bytes
import app.inkpad.parquet.ParquetCodecs.Damaged
import app.inkpad.parquet.ParquetCodecs.TooLarge
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.Adler32
import java.util.zip.CRC32
import java.util.zip.Deflater
import kotlin.random.Random

/** Streams of the real compressors come out as they went in, and nothing damaged does more than throw one of the two exceptions. */
class ParquetCodecsTest {
    private val codecs = mapOf<String, (ByteArray, Int) -> ByteArray>(
        "snappy" to ParquetCodecs::snappy, "gzip" to ParquetCodecs::gzip, "lz4Raw" to ParquetCodecs::lz4Raw, "lz4Hadoop" to ParquetCodecs::lz4Hadoop,
        "zstd" to ParquetCodecs::zstd, "brotli" to ParquetCodecs::brotli, "lzo" to ParquetCodecs::lzo,
    )

    private class Sample(val codec: String, val payload: String, val label: String, val stream: ByteArray) {
        val expected get() = payloads.getValue(payload)
        override fun toString() = "$codec $payload $label"
    }

    private val samples = listOf(SNAPPY, GZIP, LZ4RAW, LZ4HADOOP, ZSTD, BROTLI, LZO).flatMap { it.trim().split("\n\n") }.map { block ->
        val (codec, payload, label) = block.substringBefore('\n').split(' ')
        Sample(codec, payload, label, base64(block.substringAfter('\n')))
    }

    private fun Sample.decode(stream: ByteArray = this.stream, size: Int = expected.size) = codecs.getValue(codec)(stream, size)

    /** The result, or null after one of the two exceptions. Any other one fails the test. */
    private inline fun attempt(decode: () -> ByteArray): ByteArray? = try {
        decode()
    } catch (_: Damaged) {
        null
    } catch (_: TooLarge) {
        null
    }

    private fun assertDamaged(decode: () -> Any) {
        assertThrows(Damaged::class.java) { decode() }
    }

    private fun assertTooLarge(decode: () -> Any) {
        assertThrows(TooLarge::class.java) { decode() }
    }

    // MARK: All codecs

    @Test
    fun streamsOfTheRealCompressorsComeOutAsTheyWentIn() {
        assertEquals(codecs.keys, samples.map { it.codec }.toSet())
        for (sample in samples) {
            val stream = sample.stream.copyOf()
            assertArrayEquals(sample.toString(), sample.expected, sample.decode(stream))
            assertArrayEquals("$sample: the input changed", sample.stream, stream)
        }
    }

    @Test
    fun theSizeHasToBeTheDeclaredOne() {
        for (sample in samples) {
            val size = sample.expected.size
            assertEquals(sample.toString(), null, attempt { sample.decode(size = size + 1) })
            assertDamaged { sample.decode(size = Int.MAX_VALUE) } // and not TooLarge, as no memory is taken for what isn't there
            if (size == 0) continue
            assertEquals(sample.toString(), null, attempt { sample.decode(size = size - 1) })
            assertEquals(sample.toString(), null, attempt { sample.decode(size = 0) })
        }
    }

    @Test
    fun nothingIsFineForNothingOnly() {
        for (decode in codecs.values) {
            assertEquals(0, decode(ByteArray(0), 0).size)
            assertDamaged { decode(ByteArray(0), 1) }
            assertTooLarge { decode(ByteArray(0), -1) }
            assertTooLarge { decode(bytes(1, 2, 3), -1) }
        }
    }

    @Test
    fun aStreamThatWasCutIsNeverTakenForAWholeOne() {
        for (sample in samples) {
            if (sample.expected.isEmpty()) continue
            for (length in sample.stream.indices) {
                if (attempt { sample.decode(sample.stream.copyOf(length)) } != null) fail("$sample, cut to $length bytes")
            }
        }
    }

    @Test
    fun damagedStreamsOnlyThrowTheTwoExceptions() {
        val random = Random(20261231)
        val small = samples.filter { it.expected.size < 100_000 }
        var whole = 0
        repeat(120_000) {
            val sample = small[random.nextInt(small.size)]
            val stream = damage(sample.stream, random)
            val size = if (random.nextInt(4) > 0) sample.expected.size else random.nextInt(sample.expected.size + 100)
            val made = try {
                attempt { sample.decode(stream, size) }
            } catch (e: Throwable) {
                throw AssertionError("$sample, size $size: ${Base64.getEncoder().encodeToString(stream)}", e)
            }
            if (made == null) return@repeat
            assertEquals(size, made.size)
            whole++
        }
        assertTrue("$whole", whole in 1000..60_000) // some damage doesn't show, as most formats have no checksum
    }

    private fun damage(stream: ByteArray, random: Random): ByteArray {
        val at = random.nextInt(stream.size)
        val length = random.nextInt(1, 9)
        return when (random.nextInt(6)) {
            0 -> stream.copyOf(at)
            1 -> stream + random.nextBytes(length)
            2 -> stream.copyOf(at) + stream.copyOfRange(minOf(at + length, stream.size), stream.size)
            3 -> stream.copyOf(at) + random.nextBytes(length) + stream.copyOfRange(at, stream.size)
            else -> stream.copyOf().also { copy ->
                repeat(length / 3 + 1) {
                    // Half of it at the start, where the headers and codes are.
                    val index = random.nextInt(if (random.nextBoolean()) minOf(40, copy.size) else copy.size)
                    copy[index] = (if (random.nextBoolean()) copy[index].toInt() xor (1 shl random.nextInt(8)) else random.nextInt()).toByte()
                }
            }
        }
    }

    @Test
    fun randomBytesOnlyThrowTheTwoExceptions() {
        val random = Random(7)
        val starts = listOf(ByteArray(0), bytes(0x28, 0xB5, 0x2F, 0xFD), bytes(0x04, 0x22, 0x4D, 0x18), bytes(0x1F, 0x8B, 8, 0, 0, 0, 0, 0, 0, 0))
        repeat(20_000) {
            val stream = starts[it % starts.size] + random.nextBytes(random.nextInt(1, 200))
            for (decode in codecs.values) attempt { decode(stream, random.nextInt(5000)) }
        }
    }

    // MARK: Snappy

    @Test
    fun snappyLiteralsOfEveryForm() {
        for ((extra, length) in listOf(0 to 60, 1 to 61, 1 to 256, 2 to 257, 3 to 70_000, 4 to 70_000)) {
            val text = noise(length)
            val tag = if (extra == 0) length - 1 shl 2 else 59 + extra shl 2
            val stream = varint(length) + bytes(tag) + little(length - 1L, extra) + text
            assertArrayEquals("$length", text, ParquetCodecs.snappy(stream, length))
        }
        // 4 GB of literals that aren't there.
        assertDamaged { ParquetCodecs.snappy(varint(100) + bytes(63 shl 2, 0xFF, 0xFF, 0xFF, 0xFF, 1), 100) }
    }

    @Test
    fun snappyCopiesOfEveryForm() {
        val text = noise(3000)
        val start = varint(3011) + bytes(61 shl 2) + little(2999, 2) + text
        val near = bytes(1 or (11 - 4 shl 2) or (2047 shr 8 shl 5), 2047 and 0xFF)
        assertArrayEquals(text + text.copyOfRange(953, 964), ParquetCodecs.snappy(start + near, 3011))
        assertArrayEquals(text + text.copyOf(11), ParquetCodecs.snappy(start + bytes(2 or (10 shl 2)) + little(3000, 2), 3011))
        assertArrayEquals(text + text.copyOf(11), ParquetCodecs.snappy(start + bytes(3 or (10 shl 2)) + little(3000, 4), 3011))
        for (distance in listOf(0L, 3001L, 0xFFFF_FFFFL)) {
            assertDamaged { ParquetCodecs.snappy(start + bytes(3 or (10 shl 2)) + little(distance, 4), 3011) }
        }
    }

    @Test
    fun snappySizeIsCheckedFirst() {
        assertDamaged { ParquetCodecs.snappy(bytes(2, 0, 65), 1) }
        assertDamaged { ParquetCodecs.snappy(bytes(0x81, 0x80, 0x80, 0x80, 0x80, 0, 65), 1) }
        assertTooLarge { ParquetCodecs.snappy(bytes(1, 1 shl 2, 65, 66), 1) }
    }

    // MARK: Gzip

    @Test
    fun gzipMembersFollowEachOther() {
        val text = payloads.getValue("text")
        val name = "name".toByteArray() + 0
        val members = gzip(text) + gzip(ByteArray(0)) + gzip(text, 4, little(3, 2) + bytes(1, 2, 3)) + gzip(text, 8, name) + gzip(text, 16 + 2, name)
        assertArrayEquals(text + text + text + text, ParquetCodecs.gzip(members, 4 * text.size))
        assertDamaged { ParquetCodecs.gzip(gzip(text) + 0, text.size) }
        assertDamaged { ParquetCodecs.gzip(gzip(text) + gzip(text).copyOf(30), text.size) }
        assertTooLarge { ParquetCodecs.gzip(gzip(text) + gzip(text), text.size) }
    }

    @Test
    fun gzipGrowsWithItsOutput() {
        val zeros = gzip(ByteArray(5_000_000))
        assertEquals(5_000_000, ParquetCodecs.gzip(zeros, 5_000_000).size)
        assertTooLarge { ParquetCodecs.gzip(zeros, 4_999_999) }
        assertDamaged { ParquetCodecs.gzip(zeros, 5_000_001) }
    }

    @Test
    fun gzipChecksItsHeaderAndSums() {
        val text = payloads.getValue("text")
        val good = gzip(text)
        for ((at, value) in listOf(0 to 0x1E, 1 to 0, 2 to 7, 3 to 0x80, 3 to 2, good.size - 8 to good[good.size - 8] + 1, good.size - 4 to 0)) {
            assertDamaged { ParquetCodecs.gzip(good.copyOf().also { it[at] = value.toByte() }, text.size) }
        }
        assertDamaged { ParquetCodecs.gzip(gzip(text, 8, "without an end".toByteArray()).copyOf(24), text.size) }
    }

    @Test
    fun zlibStreamsPassForGzip() {
        val text = payloads.getValue("text")
        val sum = Adler32().apply { update(text) }.value
        val stream = bytes(0x78, 0x9C) + deflate(text) + little(sum, 4).reversedArray()
        assertArrayEquals(text, ParquetCodecs.gzip(stream, text.size))
        assertDamaged { ParquetCodecs.gzip(stream + 0, text.size) }
        assertDamaged { ParquetCodecs.gzip(stream.copyOf().also { it[stream.size - 1]++ }, text.size) }
        assertDamaged { ParquetCodecs.gzip(bytes(0x78, 0xBB) + stream, text.size) }
        assertDamaged { ParquetCodecs.gzip(deflate(text), text.size) }
    }

    // MARK: LZ4 and LZO

    /** The way each byte is copied depends on the length and on how far the two places overlap. */
    @Test
    fun matchesThatOverlapRepeatThemselves() {
        for (distance in 1..40) for (length in (4..70) + 300) {
            val text = noise(distance)
            val expected = ByteArray(distance + length) { text[it % distance] }
            val literals = lz4Token(distance, if (length < 19) length - 4 else 15) + text
            val stream = literals + little(distance.toLong(), 2) + (if (length < 19) ByteArray(0) else lz4More(length - 19)) + 0
            assertArrayEquals("$distance $length", expected, ParquetCodecs.lz4Raw(stream, expected.size))
        }
    }

    @Test
    fun aLongRunIsMadeOfFewBytes() {
        val size = 1 + 4 + 15 + 255 * 60_000 + 7
        val stream = bytes(0x1F, 65, 1, 0) + ByteArray(60_000) { -1 } + bytes(7, 0)
        assertTrue(ParquetCodecs.lz4Raw(stream, size).all { it.toInt() == 65 })
        assertTooLarge { ParquetCodecs.lz4Raw(stream, size - 1) }
        val lzo = bytes(18, 65, 32) + ByteArray(60_000) + bytes(1, 0, 0, 17, 0, 0)
        assertEquals(1 + 2 + 31 + 255 * 60_000 + 1, ParquetCodecs.lzo(lzo, 34 + 255 * 60_000 + 1).size)
    }

    @Test
    fun lz4RefusesMatchesBeforeItsStart() {
        for (distance in listOf(0, 2, 0xFFFF)) {
            assertDamaged { ParquetCodecs.lz4Raw(bytes(0x10, 65, distance and 0xFF, distance shr 8, 0), 5) }
        }
    }

    @Test
    fun hadoopBlocksStandAlone() {
        fun big(value: Int) = little(value.toLong(), 4).reversedArray()
        val block = bytes(0x50, 65, 66, 67, 68, 69)
        val two = big(10) + big(6) + block + big(6) + block
        assertEquals("ABCDEABCDE", ParquetCodecs.lz4Hadoop(two, 10).decodeToString())
        assertEquals("ABCDEABCDE", ParquetCodecs.lz4Hadoop(big(5) + big(6) + block + big(5) + big(6) + block + big(0), 10).decodeToString())
        assertDamaged { ParquetCodecs.lz4Hadoop(big(9) + big(6) + block + big(6) + block, 10) }
        val reachesBack = bytes(0x04, 5, 0, 0x10, 70)
        assertEquals(null, attempt { ParquetCodecs.lz4Hadoop(big(14) + big(6) + block + big(5) + reachesBack, 14) })
    }

    @Test
    fun lz4FramesCheckTheirSums() {
        val text = payloads.getValue("text")
        val frame = samples.first { it.codec == "lz4Hadoop" && it.label == "lz4-1-B4-BX" }.stream
        for (at in listOf(4, 6, 20, frame.size - 1, frame.size - 9)) {
            assertDamaged { ParquetCodecs.lz4Hadoop(frame.copyOf().also { it[at] = (it[at] + 1).toByte() }, text.size) }
        }
        val skipped = bytes(0x51, 0x2A, 0x4D, 0x18, 2, 0, 0, 0, 9, 9)
        assertArrayEquals(text + text, ParquetCodecs.lz4Hadoop(frame + skipped + frame, 2 * text.size))
        assertDamaged { ParquetCodecs.lz4Hadoop(frame + 1, text.size) }
        assertDamaged { ParquetCodecs.lz4Hadoop(frame + bytes(1, 2, 3, 4), text.size) }
    }

    @Test
    fun lzoInstructionsOfEveryKind() {
        val end = bytes(17, 0, 0)
        fun check(expected: String, vararg stream: Int) =
            assertEquals(expected, ParquetCodecs.lzo(bytes(*stream) + end, expected.length).decodeToString())
        check("ABCD", 21, 65, 66, 67, 68)
        check("ABCD", 1, 65, 66, 67, 68)
        check("ABCBCAAA", 20, 65, 66, 67, 0 or (1 shl 2) or 1, 0, 65, 0, 0) // 2 bytes after 1 to 3 literals
        check("ABCDBCD", 21, 65, 66, 67, 68, 64 or (2 shl 2), 0)
        check("ABCDABCDE", 21, 65, 66, 67, 68, 96 or (3 shl 2) or 1, 0, 69)
        check("ABCDABCDABCD", 21, 65, 66, 67, 68, 224 or (3 shl 2), 0)
        check("ABABAAAAE", 19, 65, 66, 32 or 1, 1 shl 2, 0, 32 or 1, 1, 0, 69) // the first match overlaps
        assertDamaged { ParquetCodecs.lzo(bytes(18, 65) + end + 0, 1) }
        assertDamaged { ParquetCodecs.lzo(bytes(18, 65, 64 or (1 shl 2), 0) + end, 4) }
        assertDamaged { ParquetCodecs.lzo(bytes(18, 65), 1) }

        // Far matches: 2049 bytes back and more right after a run, 16 KB and more, and 32 KB and more.
        val text = noise(40_000)
        val run = bytes(0) + ByteArray((text.size - 19) / 255) + bytes((text.size - 19) % 255 + 1) + text
        fun far(size: Int, vararg match: Int) = ParquetCodecs.lzo(run + bytes(*match) + end, text.size + size).copyOfRange(text.size, text.size + size)
        assertArrayEquals(text.copyOfRange(40_000 - 2049 - 5, 40_000 - 2049 - 2), far(3, 1 shl 2, 1))
        assertArrayEquals(text.copyOfRange(40_000 - 16_385, 40_000 - 16_385 + 5), far(5, 16 or 3, 1 shl 2, 0))
        assertArrayEquals(text.copyOfRange(40_000 - 32_768, 40_000 - 32_768 + 12), far(12, 24, 3, 0, 0))
    }

    // MARK: Zstandard

    @Test
    fun zstdFramesFollowEachOther() {
        val text = payloads.getValue("text")
        val frame = samples.first { it.codec == "zstd" && it.payload == "text" }.stream
        val skipped = bytes(0x5F, 0x2A, 0x4D, 0x18, 3, 0, 0, 0, 1, 2, 3)
        assertArrayEquals(text + text, ParquetCodecs.zstd(skipped + frame + skipped + frame, 2 * text.size))
        assertDamaged { ParquetCodecs.zstd(frame + 1, text.size) }
        assertDamaged { ParquetCodecs.zstd(frame + bytes(1, 2, 3, 4), text.size) }
    }

    @Test
    fun zstdBlocksWithoutCompression() {
        val magic = bytes(0x28, 0xB5, 0x2F, 0xFD)
        fun header(type: Int, size: Int, last: Int) = little((size shl 3 or (type shl 1) or last).toLong(), 3)
        val raw = header(0, 3, 0) + bytes(65, 66, 67)
        val run = header(1, 1000, 1) + bytes(68)
        val expected = "ABC".toByteArray() + ByteArray(1000) { 68 }
        assertArrayEquals(expected, ParquetCodecs.zstd(magic + bytes(0, 0) + raw + run, 1003)) // a window of 1 KB
        assertArrayEquals(expected, ParquetCodecs.zstd(magic + bytes(0x60) + little(1003 - 256, 2) + raw + run, 1003))
        assertDamaged { ParquetCodecs.zstd(magic + bytes(0x60) + little(1002 - 256, 2) + raw + run, 1003) }
        assertDamaged { ParquetCodecs.zstd(magic + bytes(0, 0) + raw + header(1, 1025, 1) + bytes(68), 1028) } // over the window
        assertDamaged { ParquetCodecs.zstd(magic + bytes(0, 0) + raw + header(3, 1, 1) + bytes(68), 4) }
        assertDamaged { ParquetCodecs.zstd(magic + bytes(8, 0) + raw + run, 1003) }
        assertArrayEquals(expected, ParquetCodecs.zstd(magic + bytes(1, 0, 0) + raw + run, 1003))
        assertDamaged { ParquetCodecs.zstd(magic + bytes(1, 0, 5) + raw + run, 1003) } // needs a dictionary
        assertTooLarge { ParquetCodecs.zstd(magic + bytes(0xA0) + little(0xFFFF_FFFF, 4) + raw + run, 1003) }
        assertTooLarge { ParquetCodecs.zstd(magic + bytes(0xE0) + ByteArray(8) { -1 } + raw + run, 1003) }
    }

    // MARK: Brotli

    @Test
    fun brotliWordsOfTheDictionaryWithEveryChange() {
        val made = ParquetCodecs.brotli(base64(WORDS), 6886)
        assertEquals(0xF91E_D014L, CRC32().apply { update(made) }.value)
    }

    @Test
    fun brotliBlocksWithoutCompression() {
        // The lowest bit first: window of 16 bits, not the last, 4 digits, size 3, not compressed; then an empty last block.
        val size = 0 or (0 shl 1) or (0 shl 2) or (2 shl 4) or (1 shl 20)
        val raw = little(size.toLong(), 3) + bytes(65, 66, 67)
        assertEquals("ABC", ParquetCodecs.brotli(raw + 3, 3).decodeToString())
        assertDamaged { ParquetCodecs.brotli(raw, 3) }
        assertDamaged { ParquetCodecs.brotli(raw + 7, 3) } // the bits left over aren't 0
        assertDamaged { ParquetCodecs.brotli(raw + 3 + 0, 3) }
        assertTooLarge { ParquetCodecs.brotli(raw + 3, 2) }
        // The writer's own data, 2 bytes of it: not the last, no digits, 0, 1 byte of size, the size less 1.
        val own = little((3 shl 2 or (1 shl 5) or (1 shl 7)).toLong(), 2) + bytes(9, 9)
        assertEquals(0, ParquetCodecs.brotli(own + 3, 0).size)
        assertDamaged { ParquetCodecs.brotli(bytes(0x11), 0) } // the window of an extension
    }
}

private fun base64(text: String) = Base64.getMimeDecoder().decode(text)

/** The lowest byte first. */
private fun little(value: Long, count: Int) = ByteArray(count) { (value shr (8 * it)).toByte() }

private fun varint(value: Int): ByteArray = if (value < 128) bytes(value) else bytes(value and 127 or 128) + varint(value shr 7)

private fun lz4Token(literals: Int, match: Int) =
    if (literals < 15) bytes(literals shl 4 or match) else bytes(0xF0 or match) + lz4More(literals - 15)

private fun lz4More(length: Int) = ByteArray(length / 255) { -1 } + (length % 255).toByte()

private fun deflate(data: ByteArray): ByteArray {
    val deflater = Deflater(9, true)
    deflater.setInput(data)
    deflater.finish()
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(1000)
    while (!deflater.finished()) out.write(buffer, 0, deflater.deflate(buffer))
    deflater.end()
    return out.toByteArray()
}

/** A member with `fields` in its header, as `flags` say. */
private fun gzip(data: ByteArray, flags: Int = 0, fields: ByteArray = ByteArray(0)): ByteArray {
    fun sum(data: ByteArray) = CRC32().apply { update(data) }.value
    var header = bytes(0x1F, 0x8B, 8, flags, 0, 0, 0, 0, 0, 3) + fields
    if (flags and 2 != 0) header += little(sum(header), 2)
    return header + deflate(data) + little(sum(data), 4) + little(data.size.toLong(), 4)
}

// MARK: Payloads

/** The same numbers in every run, and in the script that made the streams below. */
private class Numbers {
    private var last = 1

    fun next(limit: Int): Int {
        last = last * 1103515245 + 12345 and 0x7FFF_FFFF
        return (last shr 16) % limit
    }
}

private val vocabulary = (
    "the and time world about people information government International Development water with over after " +
        "Shalom שלום café привет 日本 2027 100.5 \"name\": null <div> \n"
    ).split(' ')

private fun noise(size: Int) = Numbers().let { numbers -> ByteArray(size) { numbers.next(256).toByte() } }
private fun digits(size: Int) = Numbers().let { numbers -> ByteArray(size) { (48 + numbers.next(10)).toByte() } }
private fun text(words: Int) = Numbers().let { numbers -> List(words) { vocabulary[numbers.next(vocabulary.size)] } }.joinToString(" ").toByteArray()
private fun ints(count: Int) = ByteArray(4 * count) { (it / 4 * 3 shr (8 * (it % 4))).toByte() }

private val payloads = mapOf(
    "empty" to ByteArray(0), "one" to bytes(97), "text" to text(90), "noise" to noise(100), "digits" to digits(900), "zeros" to ByteArray(1_000_000),
    "ints" to ints(300), "far" to noise(60) + ByteArray(70_000) + noise(60),
    "mixed" to text(110) + digits(150) + ints(100) + text(110),
    "switching" to text(400) + ints(2000), // Brotli changes its codes for commands as well
)

/*
 * Streams of the payloads above, in base64: a line with the codec, the payload and the levels or options that all gave
 * this result, then the stream.
 */

/** Snappy, as a real writer makes it. */
private const val SNAPPY = """
snappy empty -
AA==

snappy one -
AQBh

snappy text -
hwVMYWZ0ZXIgSW50ZXJuYXRpb25hbCAJFEzXqdec15XXnSBhbmQgdGltZSB3YQEsoDIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50DTBAdGhlIOaXpeacrCBTaGFsb206bgAFSxBjYWbD
qQ0GKHdvcmxkIDEwMC41CWMyYQAsYWJvdXQgaW5mb3JtBbENKgBnAUgAbgl4CZgUcGVvcGxlCbAFwAHJSkwACXAFNRgibmFtZSI6DRMpCAB3BfYNwjI/AC6FAATXqS0uAHcFvgGNNgwBBRcJ1SVCCREFKA1cDG51
bGwJqR3MCTIJ9TqmAQRuZAlKCSMueQEQPGRpdj4uRgAJQC6wAC4MABW8CfEpjC2sBaEJEiHJLjcALnIALsMANqcAJVgpRAmGMWQwYW5kIHdpdGggd2l0aA==

snappy noise -
ZPBjxn6Ba0v74vtU9r3ffBzhhwG/Md5Wcg9HZ2aHWaqIPFnqVhN70oWh2DxUVS83rmVb2gJ5mMzjGnaOX9mZjx8/Nu5DeE0N+r6m2uSGjtwpbU7/VuFwIPuPsVgFkMUJ3FPNqjtImQ==

snappy ints -
sAn0rwQAAAAAAwAAAAYAAAAJAAAADAAAAA8AAAASAAAAFQAAABgAAAAbAAAAHgAAACEAAAAkAAAAJwAAACoAAAAtAAAAMAAAADMAAAA2AAAAOQAAADwAAAA/AAAAQgAAAEUAAABIAAAASwAAAE4AAABRAAAAVAAA
AFcAAABaAAAAXQAAAGAAAABjAAAAZgAAAGkAAABsAAAAbwAAAHIAAAB1AAAAeAAAAHsAAAB+AAAAgQAAAIQAAACHAAAAigAAAI0AAACQAAAAkwAAAJYAAACZAAAAnAAAAJ8AAACiAAAApQAAAKgAAACrAAAArgAA
ALEAAAC0AAAAtwAAALoAAAC9AAAAwAAAAMMAAADGAAAAyQAAAMwAAADPAAAA0gAAANUAAADYAAAA2wAAAN4AAADhAAAA5AAAAOcAAADqAAAA7QAAAPAAAADzAAAA9gAAAPkAAAD8AAAA/wAAAAIBAAAFAQAACAEA
AAsBAAAOAQAAEQEAABQBAAAXAQAAGgEAAB0BAAAgAQAAIwEAACYBAAApAQAALAEAAC8BAAAyAQAANQEAADgBAAA7AQAAPgEAAEEBAABEAQAARwEAAEoBAABNAQAAUAEAAFMBAABWAQAAWQEAAFwBAABfAQAAYgEA
AGUBAABoAQAAawEAAG4BAABxAQAAdAEAAHcBAAB6AQAAfQEAAIABAACDAQAAhgEAAIkBAACMAQAAjwEAAJIBAACVAQAAmAEAAJsBAACeAQAAoQEAAKQBAACnAQAAqgEAAK0BAACwAQAAswEAALYBAAC5AQAAvAEA
AL8BAADCAQAAxQEAAMgBAADLAQAAzgEAANEBAADUAQAA1wEAANoBAADdAQAA4AEAAOMBAADmAQAA6QEAAOwBAADvAQAA8gEAAPUBAAD4AQAA+wEAAP4BAAABAgAABAIAAAcCAAAKAgAADQIAABACAAATAgAAFgIA
ABkCAAAcAgAAHwIAACICAAAlAgAAKAIAACsCAAAuAgAAMQIAADQCAAA3AgAAOgIAAD0CAABAAgAAQwIAAEYCAABJAgAATAIAAE8CAABSAgAAVQIAAFgCAABbAgAAXgIAAGECAABkAgAAZwIAAGoCAABtAgAAcAIA
AHMCAAB2AgAAeQIAAHwCAAB/AgAAggIAAIUCAACIAgAAiwIAAI4CAACRAgAAlAIAAJcCAACaAgAAnQIAAKACAACjAgAApgIAAKkCAACsAgAArwIAALICAAC1AgAAuAIAALsCAAC+AgAAwQIAAMQCAADHAgAAygIA
AM0CAADQAgAA0wIAANYCAADZAgAA3AIAAN8CAADiAgAA5QIAAOgCAADrAgAA7gIAAPECAAD0AgAA9wIAAPoCAAD9AgAAAAMAAAMDAAAGAwAACQMAAAwDAAAPAwAAEgMAABUDAAAYAwAAGwMAAB4DAAAhAwAAJAMA
ACcDAAAqAwAALQMAADADAAAzAwAANgMAADkDAAA8AwAAPwMAAEIDAABFAwAASAMAAEsDAABOAwAAUQMAAFQDAABXAwAAWgMAAF0DAABgAwAAYwMAAGYDAABpAwAAbAMAAG8DAAByAwAAdQMAAHgDAAB7AwAAfgMA
AIEDAAA=

snappy far -
6KME8D7GfoFrS/vi+1T2vd98HOGHAb8x3lZyD0dnZodZqog8WepWE3vShaHYPFRVLzeuZVvaAnmYzOMado5f2ZkAAAD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+AgD+
AgD+AgD+AgD+AgD+AgDuAgAFAgAA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA
/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEA/gEAqgEA7MZ+gWtL
++L7VPa933wc4YcBvzHeVnIPR2dmh1mqiDxZ6lYTe9KFodg8VFUvN65lW9oCeZjM4xp2jl/ZmQ==

snappy mixed -
2BBMYWZ0ZXIgSW50ZXJuYXRpb25hbCAJFEzXqdec15XXnSBhbmQgdGltZSB3YQEsoDIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50DTBAdGhlIOaXpeacrCBTaGFsb206bgAFSxBjYWbD
qQ0GKHdvcmxkIDEwMC41CWMyYQAsYWJvdXQgaW5mb3JtBbENKgBnAUgAbgl4CZgUcGVvcGxlCbAFwAHJSkwACXAFNRgibmFtZSI6DRMpCAn2DcIyPwAuhQA1LglOAY02DAEd1SVCCREFKA1cDG51bGwJqR3MKQcJ
9TqmAQRuZAlKCSMueQEQPGRpdj4uRgAJQC6wAC4MABW8CfEpjC2sBaEJEiHJLjcALnIALsMANqcAJVgpRAmGMWQBwAkdIa8JIi2zCSklJwF1DV0Nkg0HCawRTQB0QaARDS6ZADKxAT1YFfQJfiWeLt0A9DYCCjg4
MzUxNzA5MjY5NzQwNTM5Mzc2Njg1MTc0MTUyNjQ1NDIxNzQzMTY4ODUzNzY1MzI0MzA0MzI4Mjc3NTkzMTQwOTg3OTY2MDg2NDI2NTE0MzIzNjA5MTE2MTA1OTQ1MzQ5ODEyMTQ3MjU2MzY0MTgzNDMwODAwOTYy
NjczMDE5NjU1MjAwMjUwMDk0NTU1NTQxNjczNwAAAAADAAAABgAAAAkAAAAMAAAADwAAABIAAAAVAAAAGAAAABsAAAAeAAAAIQAAACQAAAAnAAAAKgAAAC0AAAAwAAAAMwAAADYAAAA5AAAAPAAAAD8AAABCAAAA
RQAAAEgAAABLAAAATgAAAFEAAABUAAAAVwAAAFoAAABdAAAAYAAAAGMAAABmAAAAaQAAAGwAAABvAAAAcgAAAHUAAAB4AAAAewAAAH4AAACBAAAAhAAAAIcAAACKAAAAjQAAAJAAAACTAAAAlgAAAJkAAACcAAAA
nwAAAKIAAAClAAAAqAAAAKsAAACuAAAAsQAAALQAAAC3AAAAugAAAL0AAADAAAAAwwAAAMYAAADJAAAAzAAAAM8AAADSAAAA1QAAANgAAADbAAAA3gAAAOEAAADkAAAA5wAAAOoAAADtAAAA8AAAAPMAAAD2AAAA
+QAAAPwAAAD/AAAAAgEAAAUBAAAIAQAACwEAAA4BAAARAQAAFAEAABcBAAAaAQAAHQEAACABAAAjAQAAJgEAACkBAABhZnRlciBJbnRlcm5hdGlv/j8F/j8F/j8F/j8F/j8F/j8F/j8F/j8F/j8F/j8F/j8F/j8F
tT8=
"""

/** `gzip -n`, levels 1 to 9. */
private const val GZIP = """
gzip text 1
H4sIAAAAAAAEA21RPUrEQBTuPcVjDyBxQQQRKxtrT/A0EzMwPyHMJq14B7FZS4sFK0Gws/AC2So32HOYmW+Ul3WbYZh57/vlKqiWrt10Og7aOzbE6W3cjOvxaXwhdiUFbRX1HGeXxfKMfDfdeh1qOqLha/swfA7v
w8f2ka5Up4xvrHIhz4da0e75dbd+o5uajbd7bAnqjqvvDeHsfWtKOimK41NQzAj41q8CaVf51ibBefI+4jjwQlejfGMU9Cb90cgBLPAlMwvHVi3OCU/IAa6zg9m6FPGXFlaTqVkWwlRKUMxlbLcyBkELL4gBpvda
mtwkJIxIsotSd5ckUP6HdlA7DKOF3JVoJxYp1ySjtDCXmXJFhlDxm3FsA59TXT9oumwkhwIAAA==

gzip text 2
H4sIAAAAAAAAA21RvUrEQBDufYrhHkDigQgiVjbWPsFoJmZhdzaEvaQV30FsztLiwEoQ7Cx8gVyVN7jnMLuzyuS8ZgmTme8Xq0AtXPP0MgbjGS1gmo2bcT0+jS+AXEIwjqDHOF8WyzPw3fTVm1DDEQxf24fhc3gf
PraPcEUdWd844pD3Q02we37drd/gpkbr3R5bgrrD6nuT3963toSTojg+FYoZAd76VQDDlW9dEpw37yMOC6/oasg3lkRv0h+NHMASvmRmwehocQ4ykhzEdXYwO9ci/tKS02RqloUylRJUexmbV9ZK0MqLxCCm91qa
3CQkWdFkF6XpLkGh/A/toHYxLF3krlQ7sUh9phm1hbnMlKtkKCp+M45tyM9p4wdoumwkhwIAAA==

gzip text 3
H4sIAAAAAAAAA21RvUrEQBDufYrhHkDigQgiVjbWPsFoJmZhdzaEvaQV30FsztLiwEoQ7Cx8gVyVN7jnMLuzyuS8Zgibme8Xq0AtXPM0GYPxjBYwvY2bcT0+jS+AXEIwjqDH+L4slmfgu+mrN6GGIxi+tg/D5/A+
fGwf4Yo6sr5xxCHvh5pg9/y6W7/BTY3Wuz22BHWH1fcmz963toSTojg+FYoZAd76VQDDlW9dEpw37yMOC6/oasg3lkRv0h+NHMASvnS0YHS0OAd5khzEdXYwO9ci/tKS02RqloUylRSpvYzNK2tFqPIiMYjpvZYm
NwlJVjTZRWm6S43yP7SD2sWwdJG7Uu3EIvWZZtQW5jJTrpKhqPjNOLYhP6fxA2i6bCSHAgAA

gzip text 4,5,6,7,8
H4sIAAAAAAAAA21RvUrEQBDufYrhHkDigQgiVjbWPsFoJmZhdzaEvaQV30FsztLiwEoQ7Cx8gVyVN7jnMLuzyuS8ZlhmZ76/wSpQC9c8VcZgPKMFTL1xM67Hp/EFkEsIxhH0GPvLYnkGvptevQk1HMHwtX0YPof3
4WP7CFfUkfWNIw55PtQEu+fX3foNbmq03u2xJag7rL43ufa+tSWcFMXxqVDMCPDWrwIYrnzrEkSevI84LLyiqyHfWBK9SX80cgBL+NLSgtHR4jy3JAdxkR3M1rWIv7RkNZmaZaFMJUVqLmPzyloRqrzIhgjdu9Lk
JiHJiCa7KE13qVH+h3ZQuxiWK+RbqevEQ+o1zagtzGWmXCVDUfGbcdQvn1P5AWi6bCSHAgAA

gzip text 9
H4sIAAAAAAACA21RvUrEQBDufYrhHkDigQgiVjbWPsFoJmZhdzaEvaQV30FsztLiwEoQ7Cx8gVyVN7jnMLuzyuS8ZlhmZ76/wSpQC9c8VcZgPKMFTL1xM67Hp/EFkEsIxhH0GPvLYnkGvptevQk1HMHwtX0YPof3
4WP7CFfUkfWNIw55PtQEu+fX3foNbmq03u2xJag7rL43ufa+tSWcFMXxqVDMCPDWrwIYrnzrEkSevI84LLyiqyHfWBK9SX80cgBL+NLSgtHR4jy3JAdxkR3M1rWIv7RkNZmaZaFMJUVqLmPzyloRqrzIhgjdu9Lk
JiHJiCa7KE13qVH+h3ZQuxiWK+RbqevEQ+o1zagtzGWmXCVDUfGbcdQvn1P5AWi6bCSHAgAA

gzip empty 6
H4sIAAAAAAAAAwMAAAAAAAAAAAA=

gzip one 6
H4sIAAAAAAAAA0sEAEO+t+gBAAAA

gzip noise 9
H4sIAAAAAAACAwFkAJv/xn6Ba0v74vtU9r3ffBzhhwG/Md5Wcg9HZ2aHWaqIPFnqVhN70oWh2DxUVS83rmVb2gJ5mMzjGnaOX9mZjx8/Nu5DeE0N+r6m2uSGjtwpbU7/VuFwIPuPsVgFkMUJ3FPNqjtImTeDYqNk
AAAA

gzip digits 9
H4sIAAAAAAACAx2TCQ7EMAgDv4S5+f/HOulKK7VJCPaY7kZp7Lxv0ioupntZSpV3VjqPod4tdio8wzJ8faYulHY7123b6V1iK9pOalldVuStXDleHZ3aoH7Nrr0nTNdVbubFUha/FOtzE0eB/qdtNZq2YzS+QgNi
Tl1oT0Tw1MEFZ7M1nnLPrMFGt9OSilZuXuroQLejZ61ObgjVnHVwDjl5Poucq9N6cDIdJi460SEdx/XMPN+TY3530Zy5HsmosEkwHHKx716UFFrWnkxpb2RpsYthX27bXEQnalikV6ESb+hY1KqoSWiX0fFOA/Ah
IU7BFJq3iOiFww5RNjmgTxBuJ6w7f55Qgj1SKWI7E9kSVOgsIb5Wr3Kc/rjBZ9G0PdtrnaDmIS3bes9jMx3BDKh+2301AGycTL5M3/+FYeO4oq4JBRPIqRq9KF9SdJ4ACdvGeaYwG9y2O8xFgAsh/UYIFwcTAQqu
EowJhwgjF7s/Y/PAS7xBe8uzMLnjWvzmnx+2fQh2ocKF0IoC5Aa6gwLIVEDU2UcsTZ5byJlxo4vx22SYYIGlFh8JdywG3jvXY/lZ13sNRsusl1boZgWyYiaMISOJ4Rvjqwv7ALt4+dSEAwAA

gzip zeros 9
H4sIAAAAAAACA+3BAQEAAACCIP+vbkhAAQAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAArwaey3kSQEIPAA==

gzip ints 6
H4sIAAAAAAAAAyXTY7sWBgAA0LebbdtYXHZr3brZtWzbdquWbdeWja22bC2bW7bN8zx9OD/hBAKBQGjCEZEoRCcWcUlAYpKRkjSkJxNZyE5O8pCfQhSlOMGEUJYKVKYaNalNPRrShOa0oi0d6Ew3etKH/gxiKMMZ
yRjGM4mpzGA281jI7yxlBatZx0b+ZCvb2Mke9nOIoxznFGe5wGWu8R+3uMsDHvOMl7zhPZ/4SlCoQCAsEYhMNGISh/gkIikpSE06MpKZbPxIbvJRkCL8RAlKUYbyVKIqNahFXRrQmGa0pA3t6URXetCbfgxkCMP4
jdGMYyJTmM4s5rKAxSxhOatYywY2s4V/2MFu9nGQI/zLSc5wnktc5QY3ucN9HvGUF7zmHR/5QqigQCAM4YlEVGIQm3gkJAnJSUVaMvADWclBLvJSgMIU42dKUppyVKQK1fmFOtSnEU1pQWva0ZEudKcXfRnAYH5l
BKMYywQmM42ZzGE+i/iDZaxkDevZxF/8zXZ2sZcDHOYYJzjNOS5yhev8z23u8ZAnPOcVb/nA56Dv+UMTjohEITqxiEsCEpOMlKQhPZnIQnZykof8FKIoxQkmhLJUoDLVqElt6tGQJjSnFW3pQGe60ZM+9GcQ3wC0
XCHWsAQAAA==

gzip far 6
H4sIAAAAAAAAA+3BoQ4BAQAAUPyAoJl/MEm5LqjntpsgIWiCzZhNsLskE1XBH5gmSRICQ/MByhU/Ib73jrP5oJm9svC7f0wrzyR/qN2jYbHR7yXxNg3iT1SanBebSxC2qvVdt30rjFend3m07FzXOQAAAAAAAAAA
AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAADg746z+aCZvbLwu39MK88kf6jdo2Gx0e8l8TYN4k9UmpwXm0sQtqr1Xbd9K4xXp3d5tOxc1z9loz7h6BEB
AA==

gzip mixed 9
H4sIAAAAAAACA+3UjYcUYRzA8auUulJKKaVMV0pRnnl5npnJKVKUiBQR0XQ32y2zM2vN3UWkEhERqcQl4uiUKKVEiiMi2otsREQuIiIior47z1w3e3d/wi2f2dlnnpffy5qglIY1Y2/MNQ7SchIHkRFkY42hxkDj
auOmEcTdRlquhEZ/0By3hOUaSR93/eW0x2g36i9GztSf1h/WH4+cM3aFfWGUVCthnObz057QGL0+ODpwzzjYE0RJZcJp2VZdQWl4KL/2J7Wo2zCF2Cr1ES0HBMeT3tQox6WkVsm2yGeeaO4T63N1XNUwqUahjjeL
v5nIFHvp87JFHXFQCTu25UO6DjqLPIOW5cUg/ldLL82SaqlFIaksosK8fO+4N4p0oIVc9Aod6IQukU22k55SPKyzu9y3vbjL5KJNGbtOWHch71WhO81GFpcVTyym0BpmVlddQx3FWI2b8euH4zPylumJunGT/j35
l451bLOsbGM/ioG1NKxQkfF+ZadnzSgm1+55tjRd4VvKdx0hbd92lfIYckxpKUc6Fre2qTxP8kTalmMLx7Y8y3Wlb5uO8D3XV0p4yrGUNHlkK+GbpjKF9B1pO75nWqbjWlLZyjE9m/WeEL6ylGsL01dSWkJYkiFH
8nFMxt02PrMwB/OwAIuwBMuwAquwBmuxHhuxGVsgYEPBRyd2YCd2Yw/2YT8O4BAO4wiO4hi6UEIZERLU0IuTOIXTOIvzuICLuITLuIJruIEB3MJtDOIO7uI+HuARnuAZnuMlhvEKr/EGb/EO7/EBH/EJn/EFX/EN
3/EDP/ELv/EHfzFzRlvbbMzFfCzEYizFcqzEahhYhw3YhGD69Tn9+px+fU5+ff4DDttdmVgIAAA=
"""

/** liblz4's blocks, fast (0) and at levels 1 to 12. */
private const val LZ4RAW = """
lz4Raw text 0
8gVhZnRlciBJbnRlcm5hdGlvbmFsIBQA8AXXqdec15XXnSBhbmQgdGltZSB3YSwA8xoyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudDAA+wJ0aGUg5pel5pysIFNoYWxvbW4AAUsAU2Nh
ZsOpBgCyd29ybGQgMTAwLjVjAAlhAMFhYm91dCBpbmZvcm2xAAMqABBnSAASbngAApgAYnBlb3BsZbAAAcAAAMkAD0wAAAJwAAE1AHMibmFtZSI6EwACCAEC9gADwgAJPwAIhQAFLgECTgAAjQAKDAEH1QABQgEH
KAADXABCbnVsbKkAB8wAAgcBAvUACjgBAM4AAUoAAiMACG0AWDxkaXY+RgACQAAIsAAIDAAFvAAC8QACjAEDrAEByQACEgAAyQEINwAIcgAIwwAKpwABWAECRAEChgAEZAEAwACQd2l0aCB3aXRo

lz4Raw text 1
8gVhZnRlciBJbnRlcm5hdGlvbmFsIBQA8AXXqdec15XXnSBhbmQgdGltZSB3YSwA8xoyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudDAA+wJ0aGUg5pel5pysIFNoYWxvbW4AAUsAU2Nh
ZsOpBgCyd29ybGQgMTAwLjVjAAlhAMFhYm91dCBpbmZvcm2xAAMqABBnSAASbngAApgAYnBlb3BsZbAAAcAAAMkAD0wAAAJwAAE1AHMibmFtZSI6EwACCAECxgADwgAJPwAIhQAFLgECOwAAjQAKDAEH1QABkgAH
KAADXABCbnVsbKkAB8wAAt0AAvUACjgBAM4AAUoAAiMACG0AWDxkaXY+RgAONQEPvAACAvEAAoYBA6wBB54BAMkBCDcACHIACMMACqcAAVgBAkQBAsYABGQBAMAAkHdpdGggd2l0aA==

lz4Raw text 3,4,6,9
8gVhZnRlciBJbnRlcm5hdGlvbmFsIBQA8AXXqdec15XXnSBhbmQgdGltZSB3YRgA8xoyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudDAA+wJ0aGUg5pel5pysIFNoYWxvbW4AAUsAU2Nh
ZsOpBgCyd29ybGQgMTAwLjVjAAlhAMFhYm91dCBpbmZvcm1DAAMqABBnSAASbngAApgAYnBlb3BsZbAAAcAAAMkAD0wAAAJwAAE1AHMibmFtZSI6EwACCAECxgADwgAJPwAIhQAFLgECOwAB1QAJDAEH1QABkgAH
KAADXABCbnVsbKkAB8wAAjIAAqkAC6YBIm5kSgACIwAIbQBYPGRpdj5GAA41AQ+8AAIC8QACjAEDrAEHngEAyQEINwAIcgAIwwAKpwABWAECRAEChgAEZAEAwACQd2l0aCB3aXRo

lz4Raw text 10,12
8gVhZnRlciBJbnRlcm5hdGlvbmFsIBQA8AXXqdec15XXnSBhbmQgdGltZSB3YRgA8xoyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudDAA+wJ0aGUg5pel5pysIFNoYWxvbW4AAUsAU2Nh
ZsOpBgCyd29ybGQgMTAwLjVjAAlhAMFhYm91dCBpbmZvcm1DAAMqABBnSAASbngAApgAYnBlb3BsZbAAAcAAAMkADkwAA3AAATUAcyJuYW1lIjoTAAIIAQLGAAPCAAk/AAiFAAUuAQI7AAHVAAkMAQfVAAGSAAco
AANcAEJudWxsqQAHzAACMgACqQALpgEibmRKAAIjAAhtAFg8ZGl2PkYADjUBD7wAAgLxAAKGAQOsAQeeAQDJAQg3AAhyAAjDAAqnAAFYAQJEAQKGAARkAQDAAJB3aXRoIHdpdGg=

lz4Raw empty 9
AA==

lz4Raw one 9
EGE=

lz4Raw noise 9
8FXGfoFrS/vi+1T2vd98HOGHAb8x3lZyD0dnZodZqog8WepWE3vShaHYPFRVLzeuZVvaAnmYzOMado5f2ZmPHz827kN4TQ36vqba5IaO3CltTv9W4XAg+4+xWAWQxQncU82qO0iZ

lz4Raw ints 9
8v////IAAAAAAwAAAAYAAAAJAAAADAAAAA8AAAASAAAAFQAAABgAAAAbAAAAHgAAACEAAAAkAAAAJwAAACoAAAAtAAAAMAAAADMAAAA2AAAAOQAAADwAAAA/AAAAQgAAAEUAAABIAAAASwAAAE4AAABRAAAAVAAA
AFcAAABaAAAAXQAAAGAAAABjAAAAZgAAAGkAAABsAAAAbwAAAHIAAAB1AAAAeAAAAHsAAAB+AAAAgQAAAIQAAACHAAAAigAAAI0AAACQAAAAkwAAAJYAAACZAAAAnAAAAJ8AAACiAAAApQAAAKgAAACrAAAArgAA
ALEAAAC0AAAAtwAAALoAAAC9AAAAwAAAAMMAAADGAAAAyQAAAMwAAADPAAAA0gAAANUAAADYAAAA2wAAAN4AAADhAAAA5AAAAOcAAADqAAAA7QAAAPAAAADzAAAA9gAAAPkAAAD8AAAA/wAAAAIBAAAFAQAACAEA
AAsBAAAOAQAAEQEAABQBAAAXAQAAGgEAAB0BAAAgAQAAIwEAACYBAAApAQAALAEAAC8BAAAyAQAANQEAADgBAAA7AQAAPgEAAEEBAABEAQAARwEAAEoBAABNAQAAUAEAAFMBAABWAQAAWQEAAFwBAABfAQAAYgEA
AGUBAABoAQAAawEAAG4BAABxAQAAdAEAAHcBAAB6AQAAfQEAAIABAACDAQAAhgEAAIkBAACMAQAAjwEAAJIBAACVAQAAmAEAAJsBAACeAQAAoQEAAKQBAACnAQAAqgEAAK0BAACwAQAAswEAALYBAAC5AQAAvAEA
AL8BAADCAQAAxQEAAMgBAADLAQAAzgEAANEBAADUAQAA1wEAANoBAADdAQAA4AEAAOMBAADmAQAA6QEAAOwBAADvAQAA8gEAAPUBAAD4AQAA+wEAAP4BAAABAgAABAIAAAcCAAAKAgAADQIAABACAAATAgAAFgIA
ABkCAAAcAgAAHwIAACICAAAlAgAAKAIAACsCAAAuAgAAMQIAADQCAAA3AgAAOgIAAD0CAABAAgAAQwIAAEYCAABJAgAATAIAAE8CAABSAgAAVQIAAFgCAABbAgAAXgIAAGECAABkAgAAZwIAAGoCAABtAgAAcAIA
AHMCAAB2AgAAeQIAAHwCAAB/AgAAggIAAIUCAACIAgAAiwIAAI4CAACRAgAAlAIAAJcCAACaAgAAnQIAAKACAACjAgAApgIAAKkCAACsAgAArwIAALICAAC1AgAAuAIAALsCAAC+AgAAwQIAAMQCAADHAgAAygIA
AM0CAADQAgAA0wIAANYCAADZAgAA3AIAAN8CAADiAgAA5QIAAOgCAADrAgAA7gIAAPECAAD0AgAA9wIAAPoCAAD9Av0D8J0DAwAABgMAAAkDAAAMAwAADwMAABIDAAAVAwAAGAMAABsDAAAeAwAAIQMAACQDAAAn
AwAAKgMAAC0DAAAwAwAAMwMAADYDAAA5AwAAPAMAAD8DAABCAwAARQMAAEgDAABLAwAATgMAAFEDAABUAwAAVwMAAFoDAABdAwAAYAMAAGMDAABmAwAAaQMAAGwDAABvAwAAcgMAAHUDAAB4AwAAewMAAH4DAACB
AwAA

lz4Raw far 9
/y7GfoFrS/vi+1T2vd98HOGHAb8x3lZyD0dnZodZqog8WepWE3vShaHYPFRVLzeuZVvaAnmYzOMado5f2ZkAAQD/////////////////////////////////////////////////////////////////////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////bvAtxn6Ba0v74vtU9r3ffBzhhwG/
Md5Wcg9HZ2aHWaqIPFnqVhN70oWh2DxUVS83rmVb2gJ5mMzjGnaOX9mZ

lz4Raw mixed 9
8gVhZnRlciBJbnRlcm5hdGlvbmFsIBQA8AXXqdec15XXnSBhbmQgdGltZSB3YRgA8xoyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudDAA+wJ0aGUg5pel5pysIFNoYWxvbW4AAUsAU2Nh
ZsOpBgCyd29ybGQgMTAwLjVjAAlhAMFhYm91dCBpbmZvcm1DAAMqABBnSAASbngAApgAYnBlb3BsZbAAAcAAAMkAD0wAAAJwAAE1AHMibmFtZSI6EwACCAECxgADwgAJPwAIhQAFLgECOwAB1QAJDAEH1QABkgAH
KAADXABCbnVsbKkAB8wAAjIAAqkAC6YBIm5kSgACIwAIbQBYPGRpdj5GAA41AQ+8AAIC8QACjAEDrAEHngEAyQEINwAIcgAIwwAKpwABWAECRAEChgAEZAEjYW51AQciAAOzAQIpAAK5AQ0+AgMHAAKsAARNAAE3
AQQNAAiZAAmxAQcSAQawAQF+AAGNAQjdAP///xoKODgzNTE3MDkyNjk3NDA1MzkzNzY2ODUxNzQxNTI2NDU0MjE3NDMxNjg4NTM3NjUzMjQzMDQzMjgyNzc1OTMxNDA5ODc5NjYwODY0MjY1MTQzMjM2MDkxMTYx
MDU5NDUzNDk4MTIxNDcyNTYzNjQxODM0MzA4MDA5NjI2NzMwMTk2NTUyMDAyNTAwOTQ1NTU1NDE2NzM3AAAAAAMAAAAGAAAACQAAAAwAAAAPAAAAEgAAABUAAAAYAAAAGwAAAB4AAAAhAAAAJAAAACcAAAAqAAAA
LQAAADAAAAAzAAAANgAAADkAAAA8AAAAPwAAAEIAAABFAAAASAAAAEsAAABOAAAAUQAAAFQAAABXAAAAWgAAAF0AAABgAAAAYwAAAGYAAABpAAAAbAAAAG8AAAByAAAAdQAAAHgAAAB7AAAAfgAAAIEAAACEAAAA
hwAAAIoAAACNAAAAkAAAAJMAAACWAAAAmQAAAJwAAACfAAAAogAAAKUAAACoAAAAqwAAAK4AAACxAAAAtAAAALcAAAC6AAAAvQAAAMAAAADDAAAAxgAAAMkAAADMAAAAzwAAANIAAADVAAAA2AAAANsAAADeAAAA
4QAAAOQAAADnAAAA6gAAAO0AAADwAAAA8wAAAPYAAAD5AAAA/AAAAP8AAAACAQAABQEAAAgBAAALAQAADgEAABEBAAAUAQAAFwEAABoBAAAdAQAAIAEAACMBAAAmAQAAKQEAAD8F////BFBpb24gCg==
"""

/** `lz4` with several options, liblz4's bare blocks, and such blocks in Hadoop's framing. */
private const val LZ4HADOOP = """
lz4Hadoop text lz4-1-B4-BX
BCJNGHRAvV8BAADyBWFmdGVyIEludGVybmF0aW9uYWwgFADwBdep15zXldedIGFuZCB0aW1lIHdhLADzGjIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50MAD7AnRoZSDml6XmnKwgU2hh
bG9tbgABSwBTY2Fmw6kGALJ3b3JsZCAxMDAuNWMACWEAwWFib3V0IGluZm9ybbEAAyoAEGdIABJueAACmABicGVvcGxlsAABwAAAyQAPTAAAAnAAATUAcyJuYW1lIjoTAAIIAQL2AAPCAAk/AAiFAAUuAQJOAACN
AAoMAQfVAAFCAQcoAANcAEJudWxsqQAHzAACBwEC9QAKOAEAzgABSgACIwAIbQBYPGRpdj5GAAJAAAiwAAgMAAW8AALxAAKMAQOsAQHJAAISAADJAQg3AAhyAAjDAAqnAAFYAQJEAQKGAARkAQDAAJB3aXRoIHdp
dGjWTpQRAAAAAB6ay+I=

lz4Hadoop text lz4-9--no-frame-crc--content-size
BCJNGGBAglYBAADyBWFmdGVyIEludGVybmF0aW9uYWwgFADwBdep15zXldedIGFuZCB0aW1lIHdhGADzGjIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50MAD7AnRoZSDml6XmnKwgU2hh
bG9tbgABSwBTY2Fmw6kGALJ3b3JsZCAxMDAuNWMACWEAwWFib3V0IGluZm9ybUMAAyoAEGdIABJueAACmABicGVvcGxlsAABwAAAyQAPTAAAAnAAATUAcyJuYW1lIjoTAAIIAQLGAAPCAAk/AAiFAAUuAQI7AAHV
AAkMAQfVAAGSAAcoAANcAEJudWxsqQAHzAACMgACqQALpgEibmRKAAIjAAhtAFg8ZGl2PkYADjUBD7wAAgLxAAKMAQOsAQeeAQDJAQg3AAhyAAjDAAqnAAFYAQJEAQKGAARkAQDAAJB3aXRoIHdpdGgAAAAA

lz4Hadoop text lz4-12-BD
BCJNGGRAp1UBAADyBWFmdGVyIEludGVybmF0aW9uYWwgFADwBdep15zXldedIGFuZCB0aW1lIHdhGADzGjIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50MAD7AnRoZSDml6XmnKwgU2hh
bG9tbgABSwBTY2Fmw6kGALJ3b3JsZCAxMDAuNWMACWEAwWFib3V0IGluZm9ybUMAAyoAEGdIABJueAACmABicGVvcGxlsAABwAAAyQAOTAADcAABNQBzIm5hbWUiOhMAAggBAsYAA8IACT8ACIUABS4BAjsAAdUA
CQwBB9UAAZIABygAA1wAQm51bGypAAfMAAIyAAKpAAumASJuZEoAAiMACG0AWDxkaXY+RgAONQEPvAACAvEAAoYBA6wBB54BAMkBCDcACHIACMMACqcAAVgBAkQBAoYABGQBAMAAkHdpdGggd2l0aAAAAAAemsvi

lz4Hadoop far lz4-9-B4-BD
BCJNGERAXkgBAAD/LsZ+gWtL++L7VPa933wc4YcBvzHeVnIPR2dmh1mqiDxZ6lYTe9KFodg8VFUvN65lW9oCeZjM4xp2jl/ZmQABAP//////////////////////////////////////////////////////////
////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
//////////////////////////////////////////////////////////////////////////////////////////////////////////////////////////+rUAAAAAAAUwAAAA8BAP//////////////////
////qvAtxn6Ba0v74vtU9r3ffBzhhwG/Md5Wcg9HZ2aHWaqIPFnqVhN70oWh2DxUVS83rmVb2gJ5mMzjGnaOX9mZAAAAAAyQW6s=

lz4Hadoop noise lz4
BCJNGGRAp2QAAIDGfoFrS/vi+1T2vd98HOGHAb8x3lZyD0dnZodZqog8WepWE3vShaHYPFRVLzeuZVvaAnmYzOMado5f2ZmPHz827kN4TQ36vqba5IaO3CltTv9W4XAg+4+xWAWQxQncU82qO0iZAAAAACEn8eE=

lz4Hadoop empty lz4
BCJNGGRApwAAAAAFXcwC

lz4Hadoop text raw
8gVhZnRlciBJbnRlcm5hdGlvbmFsIBQA8AXXqdec15XXnSBhbmQgdGltZSB3YRgA8xoyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudDAA+wJ0aGUg5pel5pysIFNoYWxvbW4AAUsAU2Nh
ZsOpBgCyd29ybGQgMTAwLjVjAAlhAMFhYm91dCBpbmZvcm1DAAMqABBnSAASbngAApgAYnBlb3BsZbAAAcAAAMkAD0wAAAJwAAE1AHMibmFtZSI6EwACCAECxgADwgAJPwAIhQAFLgECOwAB1QAJDAEH1QABkgAH
KAADXABCbnVsbKkAB8wAAjIAAqkAC6YBIm5kSgACIwAIbQBYPGRpdj5GAA41AQ+8AAIC8QACjAEDrAEHngEAyQEINwAIcgAIwwAKpwABWAECRAEChgAEZAEAwACQd2l0aCB3aXRo

lz4Hadoop text hadoop
AAABLAAAANzyBWFmdGVyIEludGVybmF0aW9uYWwgFADwBdep15zXldedIGFuZCB0aW1lIHdhGADzGjIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50MAD7AnRoZSDml6XmnKwgU2hhbG9t
bgABSwBTY2Fmw6kGALJ3b3JsZCAxMDAuNWMACWEAwWFib3V0IGluZm9ybUMAAyoAEGdIABJueAACmABicGVvcGxlsAABwAAAyQAPTAAAAnAAATUAcyJuYW1lIjoTAAIIAaB3YXRlciDml6XmAAABLAAAAIXzLJys
INC/0YDQuNCy0LXRgiBpbmZvcm1hdGlvbiDXqdec15XXnSB3b3JsZCBvdmVyIERldmVsb3BtZW50FwCoMTAwLjUgMjAyNygA8APml6XmnKwgbnVsbCB0aW1lIGcXABFuOAACMgDBYWJvdXQgSW50ZXJucADAYWwg
YW5kIDIwMjcgAAAAdfEPMTAwLjUgRGV2ZWxvcG1lbnQgPGRpdj4gZ292ZXJuEQD5AmFib3V0IGluZm9ybWF0aW9uDAD1D9ep15zXldedIGFmdGVyIGNhZsOpIFNoYWxvbSBvdhIAOXRoZTcACHIA8ALml6XmnKwg
bnVsbCBJbnRlcgAAAC8AAAAa8AluYXRpb25hbCB3aXRoIHdhdGVyIGFib3UAAAAZ8Ah0ICJuYW1lIjogYW5kIHdpdGggd2l0aA==

lz4Hadoop one hadoop
AAAAAQAAAAIQYQ==

lz4Hadoop empty hadoop
AAAAAA==
"""

/** `zstd`, levels 1 to 22 and two of the fast ones. */
private const val ZSTD = """
zstd text 1
KLUv/QBIJQoANhI6LYBFSQdzJ4Y6BysmzOEogA1DLO/YRJaiSfk5uxGRjUgNBRI8gFS/N9Cbok4IAywAMQAqABOOggSA84CvZu+czV5JKJ2z8T0d6yvFOzwMD+SJPOfsBd9QlzUqZ6vBOXvBjndR9mbWgavZe2OB
EOOq8b5IgAURztms24br4BCQyUPD5Lm6Nd1jWzZZ8AWJhBPhBNnsVeN9nI1PNd53AUU6VMVXs3fVeJ9SfDrWVxJKz/bYfLSmU85mE3RZY6vZ+2r2rhSbWQeuZq81RnN1L0jQMDWgJJSuFJtZB76xQIiRjvVbY7RZ
JaHEASAAZ6voBpIRlXUS2Qzq4MDengldA6+bweMW87MPcNYDSXAKBw8Dm/Gd7fzT+PnCxjSZsG+Ah5UYsxogjAMhDiga0SxsNjxB78a8vqm7kEGulIvGoe82M2UG

zstd text 2
KLUv/QBQdQkAwo0sKZAp6b8CEXsdXf2Ddw6h/Xbse0vyECk3RjYiskiLaFuGSy0iSXi7XhVdqbM9dbYjvdTZMHUBS0SA9JR6KFvHoiyMbAcauE4bT50N6R1XNqpmsVFGtgu62bd4Gc33YxNOAEBRAo4Ub4tcMKdw
RrZr1SWES0AmEQ+TY+pWXM0qZGjwBgmFM+FUOAwSC+eMp852RrZ3LMpyxr52XNlHeod4HB7IE3nO2MxdnW72KWPrwRmbuTAgEBSCpHYDZwgk4AANZqRKBuMc1HFgT2dCMfDqDIkG0BnwEwUcB7M5DA4gkVNYPAwD
fBlmZwmsGMANeGoAm4N8c2M6E3YDPIgkH4YYC0DMgfBAcYZkBiy0AeycMwMeBgAr+QyujQPsOMpWtqQHmGb4kKFx+m4zc2Y=

zstd text 3,4
KLUv/QBYFQkA0gomKaBFHQ9EIPtn5BmL4yJ/DlpNDbzlJN9OCQBEkh2xJNemLKurveE2VWA87NvqZfaL2JZi9ToHdWLht72sXnaP89OQo0cedKebPuSPPRQYxqDLQY+mA2chz90yhwpIVUClUmb/ze9xx5EZOqEI
5IAskBLKQCpB2bdIIUdXRMM0Cvk3Un7tdfUqwKRMaU5T3ba334b83VDI72w3ICBCQhDEHqA8ZwgkHHD0wNYXqMpgNAd1HNjjTCgGXsvweADdAX5/gJMHkjmFiYc5wLdhdpTAGoOCAU8NYD3oe4aFQdG/gAEPDrBd
iBoQcwEIOBA4UJwh34CFPYA5DbPBHIbHAGDJGRZg5qgNA+w0qk1Aq02yB5hh+JzqtA3j9A3mzMYN7g4=

zstd text 5
KLUv/QBYDQkAMgsnKZAb0gG/nrHF5S4VhCzC9xGKYm9pAyLlxmx/otk47+HbBUqSfpLrVXQBqdV7avWONjX1gVPIAO1azBYcynIPtKlrYV22qeMG1lhZ9WZ4IQcCEETgaDV+ToaSDIxXJoVTNI2JiMY1da+yhZc6
RfjDYwEr4AV0eDDgAZ5avTd1fIIESd60812Z6qPNS0SI2EQnfuWy6tymvQlv2koGNSAgQkKYtAdnCCQ84KiBLS9QIYNxDmo5oHkmNAOvzpBoAN0BfvkABw8kcgrLwzBA0wFT68F6QH3AEwNYD/rMsDaooAsY8NAB
9gueA2IqADEHggNFMyQxYIEMYE7DNZjFwIPOUAFmjNowwL5RrQSGbZIeYIrhc6pDG8bpG0yVjRvcHQ==

zstd text 6,7,8
KLUv/QBYrQgAMgsnKZAb0gG/nrHF5S4VhCzC9xGKYm9pAyLlxmx/otk47+HbBUqSfpLrVXQBqdV7avWONjX1gVPIAO1azBYcynIPtKlrYV22qeMG1lhZ9WZ4IQcCEETgaDV+ToaSDIxXJoVTNI2JiMY1da+yhZc6
RfjDYwEr4AV0eDDgAZ5avTd1fIIESd60812Z6qPNS0SI2EQnfuWy6tymvQlv2koGNagxBzLaFKU0bAcgQkKYtAcRlGRJJLAzrQwHZ0j4UdzSqsKNp3ar5gntr5ZIuvUvFQ5PExN2w68plxrW1P8knXV+cq0Kau6h
Ys/TENMgBoEUnYQF0tlsOGYN8JChsxk3WPumZcGQSbOmeMrqcJlx+AdTrZzn1A==

zstd text 9,10,11,12
KLUv/QBgrQgAMgsnKZAb0gG/nrHF5S4VhCzC9xGKYm9pAyLlxmx/otk47+HbBUqSfpLrVXQBqdV7avWONjX1gVPIAO1azBYcynIPtKlrYV22qeMG1lhZ9WZ4IQcCEETgaDV+ToaSDIxXJoVTNI2JiMY1da+yhZc6
RfjDYwEr4AV0eDDgAZ5avTd1fIIESd60812Z6qPNS0SI2EQnfuWy6tymvQlv2koGNagxBzLaFKU0bAcgQkKYtAcRlGRJJLAzrQwHZ0j4UdzSqsKNp3ar5gntr5ZIuvUvFQ5PExN2w68plxrW1P8knXV+cq0Kau6h
Ys/TENMgBoEUnYQF0tlsOGYN8JChsxk3WPumZcGQSbOmeMrqcJlx+AdTrZzn1A==

zstd text 13,14,15
KLUv/QBgrQgAwkomKqA3HQ9EIPsTE+taqyeOt9onHikn+XZKACCy7RSSijdUU7fie2Xsfp0ZAetZ7OX1DcgUQ3VrTy8UdtuK6uXmODv9GPrEPW+a6T8e2cRhWRCq2vMYLTQrcd52QdQAmgoGJuX13+wcbwzZoQES
gjyQCRJAUpBq0PUs6mPoqmAWRh//RmXHXlWvEkyBCc1oatt29tuPvx/6+JsNNqgxBzLaFKU0bAcgQkKYtAcRlGRJJLAzrQwHeCzOJMEjc4tFpRtLzbW6E6q/IlHp1L8rnJ4mJ/xNv0YuNayp/Fk6i/zGVZXa3EPF
nqchpkEMAik6CQuks9lwzBrgIUNnM26w9k3LgiGTZk3xlNXhMuPwD6ZaOc+pAQ==

zstd text 16
KLUv/QBglQgAkoolKaBFHQ9EIPtn5BmL4yJ/DlpNDbzlJN9OCQBEkh2xJNemLKurveE2VWA87BuzX8S2FKudgzqx8NteVi+7x/lpyNEjD7rTTR/yxx4KDGPQ5aBH04GzkOdumUMFpCqgUimz/+b3uOPIDJ1QBHJA
FkgJZSCVoOxbpJCjK6JhGoX8Gym/9rp6FWBSpjSnqW7b229D/m4o5Hc2N6gxBzLaFKU0bAcgREAIk/QRlGwokKDQtDIc4IbGWRN/pLegKhrnurD1FAqvKhH02O9VnF4lA56mgEYjtfHVeJ7O+j974UoN7KFikY8Q
0xDswq645Bfas0UYcwl4kqGzWTdZO6RpwZjJs+Zyiu7MmPHzBzNQuaOoAQ==

zstd text 17
KLUv/QBobQgAkokiJpA7B7/kiGNOlwohS/g+QiFLJpk7JUKQ2M3awqVwbQBxL0NyvYou7d2BcpDhvakLDcPthp/kLHUDRo/a6U++2EHAcQQKvejVlYmWAf1tUyjFyiaRTLn9N0PJH1OM0AdmkRV5kQ4MIxWg7V2l
kSlXwuM8WylD9wr1qmRCpjWvqW/b3W9H/k5o5I82PKhBT9KkKKVizSBEQIyS9BFQKNoJJCAsqTQGYEP7WRN/pLZI1TXuuqsBmEuovzJR0Ul+VDh+TECYmmvwKLizcer8RIuFfhvLV45QHyoWeI8xEtEukIpMcsES
jcGY0z4pMw8rz2DDYR/jMjQ1Gl9yAnPZR3W+lvFJZSpWWytnlD8=

zstd text 18
KLUv/QBobQgAEkojIJDPAf8LJ0rQbTDQPlsCIZ6VBFPkscvCCBzDjxYy9gkd074/bQW7UAJljK+MBE/ZHEDZPq70V1miLB3l6/vSjjWEYSAcwpbOwjOyD6WxnRoXvRXsVv9p7/xUpfFjv/iWkuiIlqiWmqgDPu2b
ufWY9qMYCpv5U3c7lK1/Kqd6aqg6tlnfbbP1OzNu/Y5sOagRj4wmRSkVawYgREAMk/IRMBAjkmBoVKFaDCAZ7rNM5BG3ZFU3itRB0M/Q8dpE0e3+XHFSIRmGZUg28aQmrqo9qbDSD75cYQB8CGx63xgToYW8qMlf
yKIFw5w5T4Y6dnabkz0Cl6Ldq7GTJ0xzH3X+nPGhMhFXy5Vz+R8=

zstd text 19
KLUv/QBoRQgAkgkiIJDPAf8LJ0rQbTDQPlsCIZ6VBFPkscvCCBzDjxYy9gkd074KdqEE4ysjwVM2B48r/VWWKEtH+fq+tGMNYRgIh7Cls/CM7ENpbKfGRW8Fu9V/2js/VWn82C++pSQ6oiWqpSbqgE/7Zm49pv0o
hsJm/tTdDmXrn8qpnhqqjm3Wd9ts/c6MW78jGzyoQU/SpCilYs0gRECMkvQRcIzvSCAmq2Yx4BhaZ0n8kWwB1TTOda2RmEOofWWi0EF+VBw1JpRhNmvgKNzZOPU/0WKx32S5clz+oVj0cmMkogiwIpJYsKIRxpz6
pMwwjDyjDcO+4zJuttFYyQXmio91HpbxSWUqVluVK8of

zstd text 20
KLUv/QB4RQgAkgkiIJDPAf8LJ0rQbTDQPlsCIZ6VBFPkscvCCBzDjxYy9gkd074KdqEE4ysjwVM2B48r/VWWKEtH+fq+tGMNYRgIh7Cls/CM7ENpbKfGRW8Fu9V/2js/VWn82C++pSQ6oiWqpSbqgE/7Zm49pv0o
hsJm/tTdDmXrn8qpnhqqjm3Wd9ts/c6MW78jGzyoQU/SpCilYs0gRECMkvQRcIzvSCAmq2Yx4BhaZ0n8kWwB1TTOda2RmEOofWWi0EF+VBw1JpRhNmvgKNzZOPU/0WKx32S5clz+oVj0cmMkogiwIpJYsKIRxpz6
pMwwjDyjDcO+4zJuttFYyQXmio91HpbxSWUqVluVK8of

zstd text 21
KLUv/QCARQgAkgkiIJDPAf8LJ0rQbTDQPlsCIZ6VBFPkscvCCBzDjxYy9gkd074KdqEE4ysjwVM2B48r/VWWKEtH+fq+tGMNYRgIh7Cls/CM7ENpbKfGRW8Fu9V/2js/VWn82C++pSQ6oiWqpSbqgE/7Zm49pv0o
hsJm/tTdDmXrn8qpnhqqjm3Wd9ts/c6MW78jGzyoQU/SpCilYs0gRECMkvQRcIzvSCAmq2Yx4BhaZ0n8kWwB1TTOda2RmEOofWWi0EF+VBw1JpRhNmvgKNzZOPU/0WKx32S5clz+oVj0cmMkogiwIpJYsKIRxpz6
pMwwjDyjDcO+4zJuttFYyQXmio91HpbxSWUqVluVK8of

zstd text 22
KLUv/QCIRQgAkgkiIJDPAf8LJ0rQbTDQPlsCIZ6VBFPkscvCCBzDjxYy9gkd074KdqEE4ysjwVM2B48r/VWWKEtH+fq+tGMNYRgIh7Cls/CM7ENpbKfGRW8Fu9V/2js/VWn82C++pSQ6oiWqpSbqgE/7Zm49pv0o
hsJm/tTdDmXrn8qpnhqqjm3Wd9ts/c6MW78jGzyoQU/SpCilYs0gRECMkvQRcIzvSCAmq2Yx4BhaZ0n8kWwB1TTOda2RmEOofWWi0EF+VBw1JpRhNmvgKNzZOPU/0WKx32S5clz+oVj0cmMkogiwIpJYsKIRxpz6
pMwwjDyjDcO+4zJuttFYyQXmio91HpbxSWUqVluVK8of

zstd text fast1
KLUv/QRIvQoAxA1hZnRlciBJbnRlcm5hdGlvbmFsIGFmdGVyINep15zXldedIGFuZCB0aW1lIHdhdGVyIDIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50dGhlIOaXpeacrCBTaGFsb21v
dmVyIGNhZsOpd29ybGQgMTAwLjVhYm91dCBpbmZvcm1hdGlvbmdvdmVybnBlb3BsZXRpbWUgYW5kd2l0aCAibmFtZSI6b3ZlcjIwMjdvdm51bGxhbmQ8ZGl2PnRoZXdpdGhhbmQgd2l0aCB3aXRoMCAQFIKkdgNn
CCTgAA1mpEoG4xzUcWBPZ0Ix8OoMiQbQGfATBRwHszkMDiCRU1g8DAN8GWZnCawYwA14agCbg3xzYzoTdgM8iCQfhhgLQMyB8EBxhmQGLLQB7JwzAx4GACv5DK6NA+w4yla2pAeYZviQoXH6bjNzZkD/oVc=

zstd text fast5
KLUv/QRIlQ4A1BhhZnRlciBJbnRlcm5hdGlvbmFsIGFmdGVyINep15zXldedIGFuZCB0aW1lIHdhdGVyIDIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50dGhlIOaXpeacrCBTaGFsb21v
dmVyIGNhZsOpIGNhZsOpIHdvcmxkIDEwMC41IHdpdGgg0L/RgNC40LLQtdGCIGFib3V0IGluZm9ybWF0aW9uIDEwMC41IGdvdmVybm1lbnQgd2l0aCAKIHBlb3BsZSAyMDI3IHRpbWUgYW5kINC/0YDQuNCy0LXR
giBhYm91dCB3b3JsZCB3aXRoICJuYW1lIjogd29ybGTml6XmnKx3b3JsZCBvdmVyIERldmVsb3BtZW50MjAyN251bGwgdGltZTEwMC41IGFib3V0YW5kIDIwMjcgMTAwLjUgRGV2ZWxvcG1lbnQgPGRpdj5pbmZv
cm1jYWbDqXRoZXdpdGggd2F0ZXIgYWJvdXQgIm5hbWUiOiBhbmQgd2l0aCB3aXRoGAAqk8FoHLgvDmg9E7oGvC5Ruo34mQJeDsCtIQaAJLi3s51/Gr8vZGApR2DtdMwWgDAOCCEraRhkFjaT49B3m5kyA0D/oVc=

zstd empty 3
KLUv/SQAAQAAmenYUQ==

zstd one 3
KLUv/QRYCQAAYVtujKk=

zstd noise 3
KLUv/QRYIQMAxn6Ba0v74vtU9r3ffBzhhwG/Md5Wcg9HZ2aHWaqIPFnqVhN70oWh2DxUVS83rmVb2gJ5mMzjGnaOX9mZjx8/Nu5DeE0N+r6m2uSGjtwpbU7/VuFwIPuPsVgFkMUJ3FPNqjtImXei/0c=

zstd digits 3
KLUv/QRYlQwA9ndiCMB3FK40WxWXYABeAF4AitFEOuKSmzh3DD9ASEWKszEVPTpcaGY5ZEZEJKOQPnyHRWxbHqADWCsXhGVygIFgjCghnalpzihfkEgHiQVVGWVA5J4DFa+9WRCCi4qjM6KgNZayilZHxPEo0Jcd
rMZMhwEJaW/Vclu/b+hrjlQBOxvHtH3nmInpFDec9bOWMwEE+SOFVGA6UuC6MeqQL0jDGyBZHp/E/4Hpex7S9cDxh7Oa4+Pe2Og9dOOdcikmBG6BBKZrCrB3wPbiOZQsAlJOioDVM+C48LLOYDIfhR0WZ8shtw++
5iYDndgMc2etrBV6Q1GMewHJUtWOEBvsCzpQl/QFm044MaccP5ljFjkUxmHCFTqwFJyKvkB5t423PwgTy/QQVeRgj0gj/yYQvog2UHYCo5pswJT/jwAIFDJgrZW5gsuA5zMHr5LIgEtKOJppDAG8s68g+f6xw0RP
jSe8iendOPj7H7ORR8EPJ+Fc55dmPAyJEhFmDEYKDNEwdO0NUoqaohzz/ZomAQCeCkUKbA/+bQ==

zstd digits 19
KLUv/QRohQwARjhjCMB3FK40WxWXYQBeAF8AE+mIS27i3DH8ACEVKc7GVPTocKGZ5ZAZEZFM+A6F9OE7LGLb8gAdwFq5ICyTAwwEY0QJ6UxNc0b5gkQ6SCyoyigDIvccqHjtzYIQXFQcnREFrbGUVbQ6Io5Hgb7s
YDVmAiAh7a1abuv3DX3NkSpgZ+OYtu8cMzGd4oazftZyJoAgf6SQCkxHClw3Rh3yBWl4AyTL45P4PzB9z0O6Hjj+cFZzfNwbG72HbrxTLsWEwC2QwHRNAfYO2F48h5KFYhScFAGrZ8Bx4WWdwWQ+CjsszpZDbh98
zU0GOrEZ5s5aWSv0hqIY9wKSpaodITbYF3SgLukLNp1wYk45fjLHLHIojMOEK3RgKTgVfYHybhtvfxAmlukhqsjBHpFG/s1hAhC+iDZQdgKjmmzAlP+PAAgUMmCtlbmCy4DnMwevksiAS0o4mmkMAbyzryD5/rHD
RE+NJ7yJ6d04+Psfs5FHwQ8n4Vznl2Y8DIkSEWYMRgoM0TB07Q1SipqiHPP9mkYaAGwP/m0=

zstd zeros 19
KLUv/QRoTAAACAABAPz/ORACAgAQAAIAEAACABAAAgAQAAIAEAACABAAAxIKAMyuyjk=

zstd ints 19
KLUv/QRofQoAhBMAAwYJDA8SFRgbHiEkJyotMDM2OTw/QkVIS05RVFdaXWBjZmlsb3J1eHt+gYSHio2Qk5aZnJ+ipairrrG0t7q9wMPGyczP0tXY297h5Ofq7fDz9vn8/wIBAAAFCAsOERQXGh0gIyYpLC8yNTg7
PkFER0pNUFNWWVxfYmVoa25xdHd6fYCDhomMj5KVmJueoaSnqq2ws7a5vL/CxcjLztHU19rd4OPm6ezv8vX4+/4BAgAABAcKDRATFhkcHyIlKCsuMTQ3Oj1AQ0ZJTE9SVVhbXmFkZ2ptcHN2eXx/goWIi46RlJea
naCjpqmsr7K1uLu+wcTHys3Q09bZ3N/i5ejr7vH09/r9AAMGCQwPEhUYGx4hJCcqLTAzNjk8P0JFSEtOUVRXWl1gY2ZpbG9ydXh7fgMAAIEDAACBKKQR4M8B8bNvAE0qADJ/p5fiYgHWi+gA

zstd far 3
KLUv/QRYXQIA1APGfoFrS/vi+1T2vd98HOGHAb8x3lZyD0dnZodZqog8WepWE3vShaHYPFRVLzeuZVvaAnmYzOMado5f2ZkAAgB5jdASaLaIHEABR4KQmg==

zstd mixed 3
KLUv/QRYnRQAFi18OvCctGYI5WbiuRkoCOeFcndcIfxNrWoxq1NKx5YkuBHSVFu2j8RMFDL6rs9CK7u7L3pMn/EO33cRMgWoAHoAQgAc5lndtWWhkAEckujTOYX42cEBgUMSjUY+pA8WPh4RyQIOSfSNekpfD8n0
/ZRm8JhKOaSd6uRTiiHaPFjWVeGMTCUaS7LkiGTwlEYinRVVkyJmkgwxU306pxPp4+kpjb6fj0Slw4sUIChAVIBweLkCVBmodE47NCrT91OqOszCKtN3EtGoPp6dU4VDElVGgoIEFQlaElSNRKTSzklEMn0n0onK
9J1yRAEULuEQ7uAMruAIXuADHuC7rOMubdu2TfMsa8MsC9s2zrusrOMwzrOskJVpWejSuIzbsE67sCvkadmmeZt1cdflWVyGZdq1cZjGhSyO87qQZ2lX5m1dh4WwTLMyDcs2rsu2UIi7Mq27MG3TOGy7tO7aQhzX
ZV62WVrnBZMcyY+8yIlcyIH8x328x3l8x3P8xm28xn1ueumj7zznMg7jL+7iLc7iKp7iKG7iJT7iIg7i3rlnt97hHK7hGF7hAVMbpjJMXZiqpiZMRZh6MNVgasFUgqkDUwSmBEwB+Ju7eZuz+ZqreZqj+ZmXOZmP
uZiHOZh/eZdz+ZZreZZjuZVX+ZRH+ZM7OZMrOUmoEUclM0UpFbbWIEJClJPtEohykswoqSVbaq3//wYnLApVwVMoDfxn24qRVuJkDHKcAfGrczIQxKjUTNlSl1pA/OwTfjS3VFXPGNTW7/XQ6dUfhR7018GJQ9LD
12h+fzuANYXn6TdL+77LFZG1Dz82RF4xF8IWxiLnYQFBNoPdDB5Rw+ZwbHY363ZOe4IGSRZhvvr8nb5h/FLBVFTndn+EA7iP

zstd mixed 19
KLUv/QRoXRMAZhdbOgDdHEhGkFFh9MdkhlEuu2PEDngizQhyE52JkFu2lFCyf+VdRlKjBE00OCnJlFJKa/Z8q28l71//uANNAEUAQABkDlVPkpdij4Rgwx8wW/LWNS3RnnqWwFLE2mAxEZWITkQarCiitVneagaB
qh3zzWTQlqi5Wl1K2qBiT1FYLCrak0xVcyXTtMT6ynVHBlfvrDn3vmOdN989c7x976P+mt89/p7/HTHX3ts+gKYOd56/1ONWomR6K8+eWvZSGNSn7lLTrj/1heQd92KrO31qsGhqFxQSEA4MCggGBAK1Ee97eb43
c94/vnrsuf97vfZ4d915HjfO2P+t+f784o7xv11j3vPu/vb+R//vxvrzccw+6x0aGBZ2IuKhYSHhoGCgVgMISEM7MysjGxML+/Lq4trSyrqyqqKakoJ6alpKQjIiGg4JCYF8eHZ0cnBuamZkYn4+9TR3OZcWlhUV
lBMTkpEQENzv+nJsZFxUBIC7qHF1EohIUpCiQoYD8EREhqoOEhXiqomMTCnD/v8bFoUawg0xFCQjbghwQaFYAWaoECXCBAemBLjIgFQBNliQYsAFBWYEnOR5hgjmHpIH0f+HQY2fVZ/TENqOBsOQW+CJWY4rOtDO
wfkJHOgUAQle/wQRBBGBLZiTLSGlDBjDZ5wRErijhS0aKhTGQOqB6MLMmNDidUsiQUeaX2jh8LCENrDSeGtGFIB3dhCoTZ4GxjL7m3XVK5z9PBBgUb42YnghUAhCijfJzwIRZgdced7pQ5mBoTPYzHtj39e8MLSV
NzA2JNll6j0FgDPENeaQPiu1UCbZA+oONAzYB4QDuI8=
"""

/** `brotli`, levels 0 to 11. */
private const val BROTLI = """
brotli text 0
D0MBAICqqqrq/x6Xk4DD3UDNABwcICAhT37xcxxO6q6irgqwiIGCmOrVwQ93B7+YH/1gAH5yAAfwmx/8cFE76eFm/3fVv+fe6p5RXd7GcFe8WFhY2NhY1cuM6uDDhx+DwWAcZ7KqBoPBYDAYzKHOiFSURuGw0E6y
9wRfkpoxwi4wxiDZUpAOruP3X6c61ku9gQwK2HqELBkjdKLbACWMkC0b+IHymU/lXZ7lNZ9hiwkd9R4Dh0mfs0FYrvdlfMCfkY58iucUXT1I/Z2O0r1M0SlohWjWyWCfyF25p4HBBk3RZxrE9+RICWNIGzlvkx6p
d5hnpDJkGVR8L3CaFHC6CtLj6vdyYlhwyX0pBfbZ6TJiEOMYCyWM8DhrC0ZQ5IvkV+IvYXAus9iWh0HBBV/CVAQVG7K3vMUE/LH+Uzb9j+mE4+jy3J1b/rnQjA/BF2WSr2Y2GPS0S7UrxkJWCbYMR86Jwvm+DAqy
ZQPZshk=

brotli text 1
D0MBAICqqqrq/+6XE4PD3cHcARwcwMHBT37xsx9O4q5ipgqgKmqgIG56dfDD3cEv7kc/OICfHMAB/OYHP1zMTna4mcXOvlga69/9egwHGAb6jSUcBjgdOj1upTTTIyqVE7ainITURSGPeT7qn/2tv/R3kBioC4xM
++m/WTFbIDackJ1ajND+ulP7bd/tpztjww37WAcWvVO+1TKG62O4vbCz5GNgvAJuHKj8P9/KNsfkDaZFMZmDRiLJlvbxqHBSxhREi217hZVcuDO1zTXH2jM0CzyomTc8coJtHgsFHi/HhVnQubmIEEFIS8yzA1FB
izxwRGNQxSF2DX/I0XuIFa+OEv3wFo2vmnrEAE24FsIfK+OadSoVMYLm8N300zT7sL5UjU21zHA1sPpQcoaNvpUfqkK2zNGpPrlz3pMYZKcW2akd

brotli text 2
H4YCAICqqqrq/+6Xk4DB3cHcABwcwMHBT37xsx9O4q5irgqgKmKgIGZ2dfDD3cEv5kc/GICfHMAB/OYHP1zUTna42QAcjAWRmCQGuNMmirBUirBnpcioThg9KNd37MduvI0PKOp82nCBoEWlCEVerEAaitA6tTCD
9Bsu6Zve6TNcYUcNeakCsepT6tQSTPfn1L3gYNFLMKNgw6k9YfnvpYLUSvQGFnk+X5rGYCyweJRawXEpMRhGqNZanKWhyOYWYm1aVCSVJ2sWbA+2RTbGE2JOwTpqnTEGytaKhTgLIXYi1C4MNoRBFiLciQnRXbCN
Gew8TBBQsFUJUShYW6HGV8K19xZroP0I0UsIZAhnJwfZGE2IZgaZ0KWNcc3WSEKMYZA1GyQv3PqF2LQQNyHUfZkgbshmtaSrQWY1yDYMYamCna0Q5yjESoQ5Z6nIDl5R69QC

brotli text 3
H4YCAODWZN2SjtFlDkQQMVnMhnT6N//h/248t18VQxfLjIaBSRBsBkPZ0kIb/P97A4d3/wY0G3XSbPneaKCdgBIuwEQjCZoz6Wf8R2mMnq+wVIqwZ6XIqE4YPdx/P3ZjO97GByAbUBcIGlSKUOTFCiRRhMaphRn0
v+HSf/t3/xmusKNEXqpArDP/qSWY7s+pfcHBopewUXLbCct/9/fUSPQGFnk+X67x7xaPUis4LiUGmXjdnCVR5N14ayqSypNnZThFNnrs1OA+YwyUra9hQZJI4RJmJBNjXMGcxyRHrvq3QWjl2nuzfR4CEnzAriIb
NZ4Z/MvGuLRVQsPAGcTsn/LpI/qapKGjWhq1ui3GoGIVAkecJM4FGfzSOLU=

brotli text 4
H4YCAMSnP9Uj9C7n6RxeLtAfO9l/eMFr7XnA6hX4/v/fBId3X2NRgWwqKv9j4ddOQFknyihIN8Pl2R+pbS51FhVuQro9Wi9G5grzn3nOn/zO37cT/vKmEUjEixHr5fqALooRyXiNAmf5N78D/uMXRPGaxWuBM/nf
4alJ3TUVKd3KiPzPf8LD+ndYLZfVroz8PRLaBQ8Ajhb4sDAucNFT0kwMl6Tl+VCTFh7LljSiPE/DH5AzhSxHEpI6howEJvsRdINUibHs0NiGuhYr8gAQ4KpOtS3nQ5hk/u3KTby7ojFOrx8bAv3gfokdOnst0khV
JQzFhiJv4SOUJD53pDW+T8Zr

brotli text 5,6
H4YCAASCuuUJ7dx49vweB/T/44FnNX5geQIH/9Uu5L7/7ZnBSJeMqBLM6LuuiEpVJep0bIf8Mto0Sdk51fAlpHs07sWqeWT9V0n1qFu9/05osQNQPbvrwHQWK0wWNF67M30P+H9ekPKcda8L9vc34jrpp6Gi4LYs
KX95J2o6x1J1o0y+JOyOAI8O+go3DIKzNJiYFh41lXgWYzIUwl3GC5S4igyRiHSOkS5h2Y84xCrGOr6O1EA26iGLedWpOuZohKWCLz9vzhCpYVybP6LphPcrdsiamVJT1STjgqq8xUeYFJ9NAwFzs9c=

brotli text 7,8,9
H4YCABypUV/M7iDaZrekQ7rNImN9eSE988cL84UhhlBWwgrkGhxywH7wrOYHC/5dW8h9/+0EFUG4JEarRbBvXjFaqtWkOh3z0F9GmyYpO6cavoR0Pvwqmkfmf3937t8JLXYAqmd1HRhLX5isBF67M/0B/0+Q8pxt
mrK+vzlNntErCm6/5P68EzXtY6kpl8mnhN0R4NFBX+GGQXCWBhPTwqOmEs/RpWss03iBEleRIRKRzjHSJSz7EYdYxVjH15YayEY9ZHFcdap6RSMsFXxtta0dqWFcmz+i6YT3K3bImplSU9Uk44KqvMVHmBSfTQMB
S5sG

brotli text 10
H4YCIByJ6cYOWRgfB0WWt66km9AVM63ABE8x60LXWFeyUEhfsrUZNpUGX98N2OfPtXLgAYX5TicRhr1E07aGPfoGhZy7bRJBlElAXUG5+pcPL568oXi0aRwhXVw1mZgp3qV7f94/wMlN/Gcvv6EkV0oI2uHEew5g
phElp8qSK7ru4D+Cm7yNmv0xZT3quIJjJjRnWVCQuhYrLGSISITkUYbR2rrSjl4gVaEFr1MPriGHRmPJe9gCc1Tmexp/t0Ar39b0d7F1h7urd1CfMmYkTRU51BI2eiub4wsD2gM=

brotli text 11
H4YCAByJcSzKUnkYhArket35BQ9++b6b/Gu1VVnzwLOaXziBaioMqraF3H8XmHEwRUPnJBRLNBui6nTo4SsM2dIkQxiipQjWHZbXf38892v3pQJQtbiuamImfEzXE/w/F1KO8ddefiOvo0UE7rLpRQtqlVJyUpg8
ELauX+y96OvcNEjO9a7jDo9SaA5MqHbyZb1QiSoSIokMxxiOsPAjNlhF34Zf9x5kQ4+j3PMhNmh0y4Bv8TIVaWfcnr+inQnna52hKL8zooaMzLWEj57D5ygxlgY=

brotli empty 11
Pw==

brotli one 11
DwCAYQM=

brotli noise 5
jzGAxn6Ba0v74vtU9r3ffBzhhwG/Md5Wcg9HZ2aHWaqIPFnqVhN70oWh2DxUVS83rmVb2gJ5mMzjGnaOX9mZjx8/Nu5DeE0N+r6m2uSGjtwpbU7/VuFwIPuPsVgFkMUJ3FPNqjtImQM=

brotli digits 11
H4MD+MUbbN6IpCTBLlLo83+NTHmNxtvN3RsRzJNFRIv79+a81I6Wz8RdaPrp3fyJZ2i5NwUO48qrPgiFvj3hVzs/0+NlBz2bM/RMZdvCZdNsfYtNs3+4u//bIHws9d7i/Gt1gfPtTDt5hwIpOfe+I36xPOhVobaG
Lmf8KDiHQTq3v0BPZZ6euniuS7Ebwuq0oqamb/tplGHbPXZ7AWbdibTsbbwiTY3v/XO+Bb7BaPZfNr/m6ymo4P5v6Nr+zfOtgYFXXE+aFkkvRmrf3vz02d4D98n0zrgteDmOtiXzJN3TuF6oA1lTLDrK5sfTu3DD
Y0X5laOOfg4ayfG8B00mud3E8AWYq/OL0zM6m2fzHU7Ifc8fqbja2sEGCYVssvj+cfjmVdfN/MecXYDyPYiW/Q0ExQtI6xLF6nGr8f1wld09AavPP9C+qY7UaQdi8Pxty2a6Tv37zH4eqven3NaVtGhCdwYrgo/X
QXLm7wAz0/9+5q8Dh2cTmb/FYOa+baDM8wivRuVpEuHsAA==

brotli zeros 9
Xz9CD0ACIB4LJD/nAQ==

brotli ints 11
H68Eo6Jscfr8f5lgzjlMblViROdt8Ir237nwil90XjAAOG2UTzIACmDAAXBoE6lTjIACCAiBEiW8AOAZACJIoYAaOhhhgR0ueBFAGDEkkUEeJVTRQBs9DGAYY5jEDOaxhFVsYBt7OMQJznGFWzzgGW/4xA/+YYZi
KINKqIF6aIJW6IBu6INBGIFxmIJZWIBlWINN2IF9OAzH4CScgfNwCa7CDbgN9+AhPIHn8Arewgf4DN/gJ/yB/yAkIaeiZWBm4+ThFxKVkJZTVFHX0jUwNrO0sXdy9fD2CwwJj4pNSE7LzMlftHTF6nUbt2zftffA
4WMnz5y/dPXG7XsPPfrE08+9+Mrrb737wcefffnN9z/9+sff/yUQSExGSUPPxMrBzScoIi4lq6Cspqmjb2RqYW3n6OLu5RsQHBYZE5+UmpGdV1hSXlXb0NzW2dM/NDoxPbe4sr61e3Dk+KmzFy5fu3nn/qOnL16/
+/jl+6+/eUREpRXVdY0t7V29A8NjkzPzS6sb23sHDh87eeb8pas3bt97+OT5q7cfPn/7+cd/

brotli far 9
X+cRAUBG5vY/FG3fQ/+evGu9YwlvIpLIEKkaGqORSCSzxrrXMS8Wwt6UhIBVpR7X/ve//lpcSuStCy7ps5mApXCo64x7ovM08eKmPdqKukEx86BnD+UH6weR6Qd2QwD7GgE=

brotli mixed 5
H1cIAAQEwgNLB7GTj8VE4gn/8fcN9ADyu3d+7fQxTJfVZ9ox0TRKQHLPKk8UCqX5ubABXUxfQrou07F7i66cp+7411trbs2/NePWgn8nbLETt9TYPbv23E49W3R1kSzcGO5rd+a7H/D/OtQFFTnL7q1buOf3Z261
1k3ad+rQUeVWzZq0PLZmT9B0H0uf27apq4g9uwQiOvHrsFkgYxaHRuZSPfdU4mn6jk06tEifd9hamEmwqCUKkIFiThexqkeehSrHRn3dUmOwmY+zvJxzqu/YvJrDSsO3/M3b9CxY6YJwl/GbtJ0Iv7JDzcySWroW
GmegSlvraCSdzo2DA1JU2OZgm3f+CIpd4+0KSrpuoICrpmVV0iYEMqQQ/E/FCAJtpS9C5YW+EVaH2ve8wErfSKs8Y42SvtHSCwKrfc9qZbQwWgXK922opRFh4IeeJwLPKM9Ko5X2RCilJ4UNjdUmDKSSxlfW056R
gTZaBEKEnvJ8LWToWauEUFaI0FhrrZGer32AiEAUIDoQC4gLJAASA8mAlEAaIB2QEcgCZAdyAQLQgAeEQH6gEFAUKAGUBsoBFYEqQHWgFlAXaAA0BpoBLYE2QHugE9AV6AH0BvoBA4EhwHBgFDAWmABMBqYBM4E5
wHxgEbAUWAGsBtYBG4EtwHZgF7AXOMDEYTgGJ+EMnIdLcBVuwG24Bw/hCTyHV/AWPsBn+AY/4Q/8A/9DBIfIDtEcYjrEcYjvkMghqUMKh9QOrkMGh8wO2ZzftEso

brotli mixed 11
H1cIEVWTPICOg9xceMG11io/yjq9TQgAHmg6irzgDTYvQRUA0L+ewP7vtU2Wkg68t0qNR1OSqbMY+vDhRzhGL0tSHePQUsF6wsr45931dxfdnX138X8nrLUCqNpcVzcxM8KP6XqB/3PEnoRLj9nfv6rZrnmnrp1n
BO5u2bzNyfVHUKuSkjPT+MHCtgpo0Yu+zi0GhXN913GHRys0V4qCarPAcPMiSqLCECYyHON0hMkP3WCl2IZfnz3ISk/Oyt0XsUEjzBO6PYSzCNLOuD3/iE4mkq81Q2q/U7NKhmst4WNew2e1GKuopC3BCNy9g3IY
vgMQ69qAyDlpcmU8YZCEqMD4Tz7tTuHip79G9Nr2wjUzdTxci72LttFYsOZmNy8af/strp6G1qh4skTekf849E6qmicLB3ynK/CbDDAB3klidrU/hEQYhCcSoiIGYiMeEiIJkpOKtDKQmWxyyiO/QopSQmnlVFRF
dbXU1UBjmtFSG+110lUPvfUz0BCGMwpjmYDJTMNM5mA+i7CUFVjNOmxkC7azC3s5gMMc4yRnOM8lrnKD29zjIU947pW3Pvjsm59+86d//C9EQOiAcAERA6IERA+IFRA3IEFA4oBkASkDaQLpA0so

brotli switching 11
H04qlwjYOAD6eYsiKljdiP//Py1oeVtcAY+RcAd/+ljczT8+LrcclHpNEdG/f0N0LXgSxEvSRr4J51zhfYCQoCAZFhrCIR5SIgIiJoqioiwuwgL6dE8T2nfn3iakCUYjEL7TRdzHSYSEMeA4G5AHW9cx2n+nMcdA
j9e/oG5QFP8LwaBKqAiqorXzdswUCmnl1uufidngtHQ5f//3+JSk9nkkvf+Dgaudp4/XgKB9O9g5z8N+KWbrHCW30Ch+qHVNoUDjw7xQQx8or6M6TnD1n9B80J+f2hYvRQoMiRFCMI8IRu+yS3Loukip6Qt+Tb3i
KnPoxI33wy4wWmk8/3cID2mgQbeZPjbjCNx1Okj/facGlRU+qyVk5DMy6z+MVSO8RlvsGwKI36AbPJTL3+Imn0mUvEAAf+j8xYsiWvLLZDG8acGfuOMB0KRiSeT+VDEgAlAXup5KWBr2jJeOKIN66vTueseNnCBS
/JkZHtM+AYI/qO8tpBjfFgWadBfPNRSglKY4o+WHTDoIGjkUtA69wx5QUYUu9ibds2Ed5n6hOOw6bqsjfvDaQbFn7y8gSTPfa71NdTyd68QG7NpB65j70EiVHW7s9h+/eCQzFDu1Y6nFV5bqCZYRtEDRlIagSXml
cJ0DGUTC1pSAVyli0cehd6Z1RFmNO+hmKcYt5S1z2wBXM7K8Ix1xkowMp/480gn+QFNGVd8hlnCGmg2FngTg3rY9GIJ4BNvJB/uEAwJVXsiHBQ1YKYc36TKsKFWjMm2cLhPgAVj5TwvVDva6xdjrpENJGhD/uom3
q2KWRe7ZgIEKtDAY04p7DihLMFRdGBx8BkVzfsks76I60HdVKsmbplS93Y5lAIvz4OPOt9zhBcvA2pZMirmvrcEZoP3Qrfekq+xSEbB4lGuoGekLDg4ODvHHbqFAhwkHPiKkKFCjw4gFOy68BAgTI0mGPCWqNGjT
Y8iEOSu2HDhz48mHvyChIkSLkyhFuiy5ChQrU6lGvSat2nXpNeAqw8ZMmjFvyaoN2/YcOnbm0o17T15564PPvvnpj/9BOMjQYMCGhxAJclRoMWDGhhMPfkJESZAmR5EKdVp0GTBmxpINe05cefDmJ1CIcFFiJUiW
JlOOfEVKVahWp1GLNp169BsyasK0OYtWrNuy6wDk1IVrdx69eOO9T7764bd/gX9IUAFYcBEgRoYSDXpMWHHgxkeQCHFSZClQpkaTDn1GTFmwZseRC3defAUIFiZSjHhJUmXIlqdQiXJVajVoBtOhW59BI8ZNmbVg
2ZpNO/YdOXHuyq0Hz15756Mvvvvlb+f/EHkGAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJIkSZIkSZIkSZIkSZIkSZIkSZIkSZIkSZIkSZIkSZKkJEmSJEmSJEmSJEmSJEmSJEmSJEmSJEmSJEmSJEmS
JAmKmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZmZGQkAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAkCRJkiRJkiRJkiRJkiRJkiRJkiRJkiRJkiRJkiRJkiQlSZIkSZIkSZIk
SZIkSZIkSZIkSZIkSZIkSZIkSZIkSbJt27Zt27Zt27Zt27Zt27Zt27Zt27Zt27Zt27Zt27Zt65MkSZIkSZIkSZIkSZIkSZIkSZIkSZIkSZIkSZIkSZIkAQAAAAAAAAAAAAAAAAAAAAAAAAAAgG3btm3btm3btm3b
tm3btm3btm3btm3btm3btm3btm0bBAAAAAAAAAAAAAAoAAAAAAAAAAAAAKBPkiRJkiRJkiRJkiRJkiRJkiRJkiRJkiRJkiRJkiRJkmTbtm3btm3btm3btm3btm3btm3btm3btm3btm3btm3bBgAAAAAAAAAAAAAA
AAAAAAAAAAAAABAAAAAAAAAAAAAAiAYAAAAAAAAAAAAAAAAAAAAAAAAAAKCqqqqqqqqqqqqqqqqqqqqqqqqqqqq8AAAAAAAAAAAAAAAAAAAAAFVVVVVVVVVV1YeDAw==
"""

/** liblzo2's five LZO1X compressors, bare and in Hadoop's framing. */
private const val LZO = """
lzo text x_1,x_1_12,x_1_15
AAJhZnRlciBJbnRlcm5hdGlvbmFsIKwCADHXqdec15XXnSBhbmQgdGltZSB3YXRlciAyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudCB3nAUOdGhlIOaXpeacrCBTaGFsb20ttAGICQNj
YWbDqSC0AAl3b3JsZCAxMDAuNSCJDNAqgAEJYWJvdXQgaW5mb3JtgBbFBWd+CG5tnQ5pnBIDcGVvcGxlvBWcF2AZMSwBvA2EDQUibmFtZSI6IKgCvCC0HsQYK/gAKhACJ7QEqAdxESArLAQpUAOEKCmcAMwLAW51
bGygLSksA7ggsB4tlgZuZKwbqAQqsAEDPGRpdj4gKRQBvAcqvAIqLAAn7AKgHrQwzDWAGaQCYDkq2AAqxAEqCAMsmAKcKqwotBDsLAphbmQgd2l0aCB3aXRoEQAA

lzo text x_1_11
AAJhZnRlciBJbnRlcm5hdGlvbmFsIKwCADHXqdec15XXnSBhbmQgdGltZSB3YXRlciAyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudCB3nAUOdGhlIOaXpeacrCBTaGFsb20ttAGICQNj
YWbDqSC0AAl3b3JsZCAxMDAuNSCJDNAqgAEJYWJvdXQgaW5mb3JtgBbFBWd+CG5tnQ5pnBIDcGVvcGxlvBWcF2AZMSwBvA2EDQUibmFtZSI6IKgCvCC0HsQYK/gAKhACJ7QEqAdxESArLAQpUQMyZCgpnADMCwFu
dWxsoC0pLAO4ILAeLZYGbmSsG6gEKrABAzxkaXY+ICkUAbwHKrwCKiwAJ+wCoB60MMw1gBmkAmA5KtgAKsQBKggDLJgCnCqsKLQQ7CwKYW5kIHdpdGggd2l0aBEAAA==

lzo text x_999
GWFmdGVyIEluVAAGbmF0aW9uYWwgrAIAAtep15zXldedIGFuZCB0aW1lIHdhfAIEMjAyNyBvdkQBAA13aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW503gV0aAQOCuaXpeacrCBTaGFsb20ttAGJCWMOHMOp
1AAId29ybGQgMTAwLjWoDCuAAQlhYm91dCBpbmZvcm2ICMUFZ30IbrwOvhJwZQ4hbGW8FZwXYBkxLAG8DZEGIgAkAW1lIjrIArwgtBjEGCv4ACoQAie0BKgHkBorLAQpUAOEEimcAMwLAW51bGygFSksA6QGoBUt
lAZUGYQJqAQqsAECPGRpdj4qFAEw0AQz7AKgHrQwzDUpdAZgOSrYACrEASoIAyyYApwqrCi0EOwsfBewA1AAEQAA

lzo empty x_999
EQAA

lzo one x_999
EmERAAA=

lzo noise x_999
dcZ+gWtL++L7VPa933wc4YcBvzHeVnIPR2dmh1mqiDxZ6lYTe9KFodg8VFUvN65lW9oCeZjM4xp2jl/ZmY8fPzbuQ3hNDfq+ptrkho7cKW1O/1bhcCD7j7FYBZDFCdxTzao7SJkRAAA=

lzo ints x_999
EgBBAANNAAZNAAlNAAxNAA9NABJNABVNABhNABtNAB5NACFNACRNACdNACpNAC1NADBNADNNADZNADlNADxNAD9NAEJNAEVNAEhNAEtNAE5NAFFNAFRNAFdNAFpNAF1NAGBNAGNNAGZNAGlNAGxNAG9NAHJNAHVN
AHhNAHtNAH5NAIFNAIRNAIdNAIpNAI1NAJBNAJNNAJZNAJlNAJxNAJ9NAKJNAKVNAKhNAKtNAK5NALFNALRNALdNALpNAL1NAMBNAMNNAMZNAMlNAMxNAM9NANJNANVNANhNANtNAN5NAOFNAORNAOdNAOpNAO1N
APBNAPNNAPZNAPlNAPxNAP9OAAIBDQAFTQAITQALTQAOTQARTQAUTQAXTQAaTQAdTQAgTQAjTQAmTQApTQAsTQAvTQAyTQA1TQA4TQA7TQA+TQBBTQBETQBHTQBKTQBNTQBQTQBTTQBWTQBZTQBcTQBfTQBiTQBl
TQBoTQBrTQBuTQBxTQB0TQB3TQB6TQB9TQCATQCDTQCGTQCJTQCMTQCPTQCSTQCVTQCYTQCbTQCeTQChTQCkTQCnTQCqTQCtTQCwTQCzTQC2TQC5TQC8TQC/TQDCTQDFTQDITQDLTQDOTQDRTQDUTQDXTQDaTQDd
TQDgTQDjTQDmTQDpTQDsTQDvTQDyTQD1TQD4TQD7TQD+TgABAg0ABE0AB00ACk0ADU0AEE0AE00AFk0AGU0AHE0AH00AIk0AJU0AKE0AK00ALk0AMU0ANE0AN00AOk0APU0AQE0AQ00ARk0ASU0ATE0AT00AUk0A
VU0AWE0AW00AXk0AYU0AZE0AZ00Aak0AbU0AcE0Ac00Adk0AeU0AfE0Af00Agk0AhU0AiE0Ai00Ajk0AkU0AlE0Al00Amk0AnU0AoE0Ao00Apk0AqU0ArE0Ar00Ask0AtU0AuE0Au00Avk0AwU0AxE0Ax00Ayk0A
zU0A0E0A000A1k0A2U0A3E0A300A4k0A5U0A6E0A600A7k0A8U0A9E0A900A+k4A/QKxfwNNAAZNAAlNAAxNAA9NABJNABVNABhNABtNAB5NACFNACRNACdNACpNAC1NADBNADNNADZNADlNADxNAD9NAEJNAEVN
AEhNAEtNAE5NAFFNAFRNAFdNAFpNAF1NAGBNAGNNAGZNAGlNAGxNAG9NAHJNAHVNAHhNAHtNAH5NAIFMABEAAA==

lzo far x_999
TsZ+gWtL++L7VPa933wc4YcBvzHeVnIPR2dmh1mqiDxZ6lYTe9KFodg8VFUvN65lW9oCeZjM4xp2jl/ZmQAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAA
AAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAA
AAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAg
AAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAAAAAAAAAA5gAAIAAAAAAAAADmAAAgAAAAAAAAAOYAACAATwAAACrGfoFrS/vi+1T2vd98HOGHAb8x3lZyD0dnZodZqog8WepWE3vS
haHYPFRVLzeuZVvaAnmYzOMado5f2ZkRAAA=

lzo mixed x_999
GWFmdGVyIEluVAAGbmF0aW9uYWwgrAIAAtep15zXldedIGFuZCB0aW1lIHdhfAIEMjAyNyBvdkQBAA13aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW503gV0aAQOCuaXpeacrCBTaGFsb20ttAGJCWMOHMOp
1AAId29ybGQgMTAwLjWoDCuAAQlhYm91dCBpbmZvcm2ICMUFZ30IbrwOvhJwZQ4hbGW8FZwXYBkxLAG8DZEGIgAkAW1lIjrIArwgtBjEGCv4ACoQAie0BKgHkBorLAQpUAOEEimcAMwLAW51bGygFSksA6QGoBUt
lAZUGYQJqAQqsAECPGRpdj4qFAEw0AQz7AKgHrQwzDUpdAZgOSrYACrEASoIAyyYApwqrCi0EOwsfBewAyiEAMg2oAWgNy/0CNgArBXwCZgm8AEqYAIrwAYpRAQovAaUD5AxKnADAAUKODgzNTE3MDkyNjk3NDA1
MzkzNzY2OEsCNDE1DAQBNDU0MkoBMzEKBDg1RwM1MzIBAzAKADI4Diw3NQ0KMQgMCzk4Nzk2NjA4NjQyNjUxSQMzAgM5MQEMMQETOQoPMzQNBzEIEAg0NzI1NjM2NDE4M10HOAZyOTYFCzcFAjENATUJGTAFQDVK
AjQ1QgA0MV4CNwBBAANNAAZNAAlNAAxNAA9NABJNABVNABhNABtNAB5NACFNACRNACdNACpNAC1NADBNADNNADZNADlNADxNAD9NAEJNAEVNAEhNAEtNAE5NAFFNAFRNAFdNAFpNAF1NAGBNAGNNAGZNAGlNAGxN
AG9NAHJNAHVNAHhNAHtNAH5NAIFNAIRNAIdNAIpNAI1NAJBNAJNNAJZNAJlNAJxNAJ9NAKJNAKVNAKhNAKtNAK5NALFNALRNALdNALpNAL1NAMBNAMNNAMZNAMlNAMxNAM9NANJNANVNANhNANtNAN5NAOFNAORN
AOdNAOpNAO1NAPBNAPNNAPZNAPlNAPxNAP9OAAIBDQAFTQAITQALTQAOTQARTQAUTQAXTQAaTQAdTQAgTQAjTQAmTQApTAAgAAD6+BQRAAA=

lzo text hadoop
AAABLAAAAMoZYWZ0ZXIgSW5UAAZuYXRpb25hbCCsAgAC16nXnNeV150gYW5kIHRpbWUgd2F8AgQyMDI3IG92RAEADXdpdGggCiDQv9GA0LjQstC10YIgRGV2ZWxvcG1lbnTeBXRoBA4K5pel5pysIFNoYWxvbS20
AYkJYw4cw6nUAAh3b3JsZCAxMDAuNagMK4ABCWFib3V0IGluZm9ybYgIxQVnfQhuvA6+EnBlDiFsZbwVnBdgGTEsAbwNkQYiACQBbWUiOsgCvCC0GGQYEQAAAAABLAAAAH9MnKwg0L/RgNC40LLQtdGCIGluZm9y
bWF0aW9uINep15zXldedIHdvcmxkIG92ZXIgRGV2ZWxvcG1lbnTYAgcxMDAuNSAyMDI3KpwAAeaXpeZMCwhudWxsIHRpbWUgZ3kCbpwGpAYGYWJvdXQgSW50WAKdDWEHCmFuZKQJEQAAAAAAdS8xMDAuNSBEZXZl
bG9wbWVudCA8ZGl2PiBnb3Zlcm6AAg5hYm91dCBpbmZvcm1hdGlvbissAAAK16nXnNeV150gYWZ0ZXIgY2Fmw6kgU2hhbG9tIGwIxwJ0aGUr2AAqxAEL5pel5pysIG51bGwgSW5UCBEAAAAAAC8AAAAcKW5hdGlv
bmFsIHdpdGggd2F0ZXIgYWJvdREAAAAAABgjdCAibmFtZSI6IGFuZCB3aXRokAARAAA=

lzo mixed hadoop
AAACWAAAAUMAAmFmdGVyIEludGVybmF0aW9uYWwgrAIAMdep15zXldedIGFuZCB0aW1lIHdhdGVyIDIwMjcgb3ZlciB3aXRoIAog0L/RgNC40LLQtdGCIERldmVsb3BtZW50IHecBQ50aGUg5pel5pysIFNoYWxv
bS20AYgJA2NhZsOpILQACXdvcmxkIDEwMC41IIkM0CqAAQlhYm91dCBpbmZvcm2AFsUFZ34Ibm2dDmmcEgNwZW9wbGW8FZwXYBkxLAG8DYQNBSJuYW1lIjogqAK8ILQexBgr+AAqEAIntASoB3ERICssBClQA4Qo
KZwAzAsBbnVsbKAtKSwDuCCwHi2WBm5krBuoBCqwAQM8ZGl2PiApFAG8Byq8AiosACfsAqAetDDMNYAZpAJgOSrYACrEAQ7ml6XmnKwgbnVsbCBJbnRlchEAAAAAAlgAAAEPABRuYXRpb25hbCB3aXRoIHdhdGVy
IGFib3V0ICJuYW1lIjogYW5kILADKIQAA3Blb3BsZcAFAAQyMDI3IHRoZSDml6XmnKwgU2hhbG9t+gBhZmgK8AkBdGltZSdkAQANRGV2ZWxvcG1lbnQg0L/RgNC40LLQtdGCIGdvdmVybpwCBdep15zXlded3BMA
bG9ybGQgaW5mb3JtYXRpb24gCjg4MzUxNzA5MjY5NzQwNTM5Mzc2Njg1MTc0MTUyNjQ1NDIxNzQzMTY4ODUzNzY1MzI0MzA0MzI4Mjc3NTkzMTQwOTg3OTY2MDg2NDI2NTE0MzIzNjA5MTE2MTA1OTQ1MzQ5ODEy
MTQ3MjU2MxEAAAAAATEAABo2NDE4MzQzMDgwMDk2MjY3MzAxOTY1NTIwMDI1MDA5NDU1NTU0MTY3MzcAAAAAAwAAAAYAAAAJAAAADAAAAA8AAAASAAAAFQAAABgAAAAbAAAAHgAAACEAAAAkAAAAJwAAACoAAAAt
AAAAMAAAADMAAAA2AAAAOQAAADwAAAA/AAAAQgAAAEUAAABIAAAASwAAAE4AAABRAAAAVAAAAFcAAABaAAAAXQAAAGAAAABjAAAAZgAAAGkAAABsAAAAbwAAAHIAAAB1AAAAeAAAAHsAAAB+AAAAgQAAAIQAAACH
AAAAigAAAI0AAACQAAAAkwAAAJYAAACZAAAAnAAAAJ8AAACiAAAApQAAAKgAAACrAAAArgAAALEAAAC0AAAAtwAAALoAAAC9AAAAwBEAAAAAAlgAAAEjAJIAAADDAAAAxgAAAMkAAADMAAAAzwAAANIAAADVAAAA
2AAAANsAAADeAAAA4QAAAOQAAADnAAAA6gAAAO0AAADwAAAA8wAAAPYAAAD5AAAA/AAAAP8AAAACAQAABQEAAAgBAAALAQAADgEAABEBAAAUAQAAFwEAABoBAAAdAQAAIAEAACMBAAAmAQAAKQEAAGFmdGVyIElu
dGVybmF0aW9uYWwgYYwCADHXqdec15XXnSBhbmQgdGltZSB3YXRlciAyMDI3IG92ZXIgd2l0aCAKINC/0YDQuNCy0LXRgiBEZXZlbG9wbWVudCB3nAUPdGhlIOaXpeacrCBTaGFsb20gLLQBiAkABWNhZsOpIGNh
ZsOpIHdvcmxkIDEwMC41EQAAAAAA2gBAIHdpdGgg0L/RgNC40LLQtdGCIGFib3V0IGluZm9ybWF0aW9uIDEwMC41IGdvdmVybm1lbnQgd2l0aCAKIHBlb3BsZSAyMDI3IHRpbWUgYW5kIDEsAQJ3b3JsZKQNBSJu
YW1lIjogqAIFYWZ0ZXIgd2F0AAPml6XmnKwsKAIqEAIF16nXnNeV153IB3ARBiBEZXZlbG9wbYwSkQwxiBUBMjAyNyqcAMwLAm51bGwggRVneAesGaQGsB4DSW50ZXJukB4PYWwgYW5kIDIwMjcgMTAwLjUgEQAA
AAABUAAAAIoABkRldmVsb3BtZW50IDxkaXY+IGdvdmVyboACDmFib3V0IGluZm9ybWF0aW9uKywAAArXqdec15XXnSBhZnRlciBjYWbDqSBTaGFsb20gbAjHAnRoZSvYACrEAQ/ml6XmnKwgbnVsbCBJbnRlcm6Y
DAACYWwgd2l0aCB3YXRlciBhYm91dCARAAAAAACXDSJuYW1lIjogYW5kIHdpdGjQAAAgYXRlciBwZW9wbGUgYWJvdXQgMjAyNyB0aGUg5pel5pysIFNoYWxvbSBTaGFsb20gYWZgBvAJAnRpbWUg8AEADURldmVs
b3BtZW50INC/0YDQuNCy0LXRgiBnb3Zlcm6cAgXXqdec15XXndQPD29ybGQgaW5mb3JtYXRpb24gChEAAA==
"""

/** Words of 4, 8, 14 and 24 bytes with each of the 121 transforms; libbrotlidec makes 6886 bytes of it. */
private const val WORDS = """
H+UaACCCWhBDhCEGAEAAAICr1DMMN7K0JAhsaCMCE8tyiIA3RiOCnMteSURgXHxEkSyHRFItE8xFNNFyHyRgNi1ERC8vV0t6G9NdRVze8oxIYW5a4UiosTxRMlcyE6FI1rX8AjLsM3u8SGa7fCwyujWr7EhGv3xY
8towd4lI17GCBuSCZt46ka5sBVfIRc8c+CIV8ApekYuyeV5H2v8VNCTvfos5EFmnrIAshR2xmB6RUdQKdlNcIwvmFRnnrdAChXmzuGeRkeYK+1CYTAu8GFmxrrAaxd+12L6RvfkKW1JYa4vbHXkVrPAwJRKw0P+R
O8YKpVO+BMuBEfkfrYgESntkyYgiF60VCUJJnSy9WuTquCJ0KJ2bJRqMHHdX5BIlLLW0j5En8Ir0ogy7ltE48hVfUXaUAttSkkdhD1Y0IxVPYHUfREEvViQp1VFhJVFEUWdW1C6VgWLllESxg1Y0NBUQY1XtRMGs
VuQ5FYdkBSBF8clW5D7VuWW1RkWx8lY8BJUfZkWAReEGV2wKVftnFfNFkTVXHBDVKGhVO0ZRUVdsFdWzaXVlRiFsV7waFd9qRZBGAaZXnB/VUmtV6EYRxFfMI9VmbHU6R9HtV7wplYFtJWJHCQBWLC/VEW91oEcp
J1ZMNfUmYJX7R1lEVow5tcFgrU1ECWNWnD8172H9n0TJlFYCBuqbxhpXiTJ5rcQU1IWSdcYT5aFbyT6oeyZruSlKlreSq1BPatbBWJTVciW1oV7mrB24KB3oSjZEfQpap4tRetyVfIkasrROLaMMyStZFTWlaj25
RpmhV+Iu6lnXWqCNMrWvhGPU2rB1qBxllV+J3Kj5aut4O6rYYCW5o8birXPyqHSGlfiPGuy3RvSjSjJW8kWaZ4FNJyEqMGQlsqTZQ9hwFqJSUVaiUxrZhA2pIqq9ZiWJpUGC2GA9oopwVjJamgeJDQElqppoJROm
cb3YeGKiUpxWQmaaH45NZyeq/GolsKbx9dgofaLCvFYCcRqhkQ2JKar7bCVcp4lL2USloqriVnJ7GreVjaorqsFupRmgmY3ZjMKi4gRX2gaa05kNey2qOnGl7aA5x9nA6qKCLFcqFRpynw3oL6qmc6XLoWEF2hQN
o5JMV+oimrKiDQEyqoV1pYai+UrawCOjMnRXiiyaVqcN5zMqXXilGqMhmdp8UKNamFeqN5pzq42nNSpweqXxo9nb2mhqo7q+V7pDmg+wTQs4ql58pZKkWRPbWIujmtlXOk+a+bPNhToqCn+lZqWxY9scr6NWBVY6
W5qIuA0RPOpJYaUJphGf2+DQo54jVspmGl28jRE+6q1jpcCmQfLbZPmj1kdWSnFaIYCtMiBqP2WlaqdtMNi+HKJWYla6fNo6ha1CImozaGU1QIv9sJVwRG0ZrWwRaFUitlWUqMemlfEDLQHGtgUTda61MqeghdbY
qmaiRspWRhu0YCBbDlDUxtnKGIR2e2SbMYo6mVtZmdDypWyvUlH/eSvzFdooli1WK+qHcGUWQ3sDs1V9RZ08rixuaHlqtiqzqD3Klf0OrcvN1lcX9c65sgyiDfLZBvSi1ktXBki0VUDbzmDUmezKwomW4WhbRoz6
8V3ZTdHOKW1TlFEvxSsrLdpgpu3ZM2qQeWXnRRsotcWERp1er4zJaFevtlDYqPHvlbkaLVnW9mEbtW6+soejbQTbroOjltlXJna0JWVbeHLUIv7Kgo/2x2wrY44GHrCyDqRdVtuKqqN5EqyMDGlZ3ra672huCysL
RtrEuS00PZpEw8pWkhbZbitzjwY/sbLGpDXz2w7wo/ldrIw7AQ==
"""

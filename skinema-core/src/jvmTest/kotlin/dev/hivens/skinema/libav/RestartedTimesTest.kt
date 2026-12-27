package dev.hivens.skinema.libav

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Files whose times start over on the way: transport streams joined end to end,
 * and recordings of a broadcast whose clock was restarted. What is shown and
 * heard has to go on from where it was, on one timeline.
 */
class RestartedTimesTest {

    private val dir: Path = Files.createTempDirectory("skinema-restarted-times")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    /** [seconds] of picture and sound whose first time is [startSeconds]. */
    private fun part(name: String, startSeconds: Int = 0, seconds: Int = 1): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=$seconds",
        "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=$seconds",
        "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "10", "-bf", "2",
        "-c:a", "aac", "-output_ts_offset", "$startSeconds", "-f", "mpegts",
    )

    private fun joined(name: String, vararg parts: Path): Path {
        val file = dir.resolve(name)
        Files.newOutputStream(file).use { out -> parts.forEach { Files.copy(it, out) } }
        return file
    }

    private fun VideoDecoder.times(): List<Long> = generateSequence { nextFrame(convert = false)?.ptsNanos }.toList()

    private fun AudioDecoder.times(): List<Long> = generateSequence { nextChunk()?.ptsNanos }.toList()

    private fun assertRises(what: String, times: List<Long>, stepMs: Long) {
        val steps = times.zipWithNext { a, b -> (b - a) / 1_000_000 }
        assertTrue(steps.all { it in 0L..2 * stepMs }, "$what: $steps")
    }

    private fun assertOneTimeline(file: Path, seconds: Int, chunkMs: LongRange = 20L..23L) {
        VideoDecoder.open(file).use { d ->
            val times = d.times()
            assertEquals(25 * seconds, times.size)
            assertRises("pictures", times, 40L)
            val length = assertNotNull(d.durationNanos())
            assertTrue(length - times.last() in 40_000_000L..150_000_000L, "$length long, and the last picture is at ${times.last()}")
            d.seekTo(0L)
            assertEquals(times, d.times(), "the second lap")
            for (target in times + length) {
                d.seekTo(target)
                val after = d.times()
                assertTrue(after.isNotEmpty() && after.first() <= target, "a seek to $target starts at ${after.firstOrNull()}")
                assertEquals(times.takeLast(after.size), after, "after a seek to $target")
            }
        }
        assertNotNull(AudioDecoder.openOrNull(file, null)).use { d ->
            val times = d.times()
            assertTrue(times.zipWithNext { a, b -> (b - a + 500_000L) / 1_000_000L }.all { it in chunkMs }, "a gap in the sound: $times")
            for (target in times.filterIndexed { i, _ -> i % 7 == 0 }) {
                d.seekTo(target)
                val after = d.times()
                assertTrue(after.isNotEmpty() && after.first() <= target, "a seek to $target sounds from ${after.firstOrNull()}")
                assertEquals(times.takeLast(after.size), after, "the sound after a seek to $target")
            }
        }
    }

    @Test
    fun `transport streams joined end to end play as one`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val one = part("one.ts")
        assertOneTimeline(joined("joined.ts", one, one, one, one), 4)
    }

    /** Of one length each, an end counted twice would be the right one by chance. */
    @Test
    fun `parts of different lengths are as long together as each of them is`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val long = part("long.ts", seconds = 3)
        val short = part("short.ts")
        assertOneTimeline(joined("falling.ts", long, short), 4)
        assertOneTimeline(joined("rising.ts", short, long, short), 5)
        val file = Files.readAllBytes(joined("source-falling.ts", long, long, short))
        VideoDecoder.open(BytesSource(file)).use { d ->
            assertEquals(175, d.times().size)
            assertEquals(7.05, assertNotNull(d.durationNanos()) / 1e9, 0.1)
        }
    }

    @Test
    fun `a clock that starts over far below where it was goes on from there`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        assertOneTimeline(joined("restarted.ts", part("late.ts", 3 * 3600), part("early.ts")), 2)
    }

    @Test
    fun `a clock set ahead goes on from there`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        assertOneTimeline(joined("ahead.ts", part("early.ts"), part("late.ts", 3600)), 2)
    }

    /** What a DVD is cut from: its cells each have a clock of their own. */
    @Test
    fun `program streams joined end to end play as one`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val one = Fixtures.generate(
            dir.resolve("one.vob"),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=1",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=1",
            "-c:v", "mpeg2video", "-q:v", "4", "-g", "10", "-bf", "2", "-c:a", "mp2", "-f", "vob",
        )
        assertOneTimeline(joined("joined.vob", one, one, one), 3, chunkMs = 23L..25L)
    }

    @Test
    fun `a sound alone goes on over the seams`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val one = Fixtures.generate(
            dir.resolve("sound.ts"),
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=1", "-c:a", "aac", "-f", "mpegts",
        )
        assertNotNull(AudioDecoder.openOrNull(joined("sounds.ts", one, one, one), null)).use { d ->
            assertEquals(3.05, assertNotNull(d.durationNanos) / 1e9, 0.1)
            val times = d.times()
            assertTrue(times.zipWithNext { a, b -> b - a }.all { it in 20_000_000L..23_000_000L }, "$times")
            d.seekTo(2_500_000_000L)
            val after = d.times()
            assertTrue(after.first() <= 2_500_000_000L)
            assertEquals(times.takeLast(after.size), after)
        }
    }

    /** The picture and the sound have a demuxer each, and are shown by one clock. */
    @Test
    fun `the picture and the sound stay together over the seams`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val one = part("one.ts")
        val file = joined("together.ts", one, one, one, one)
        val pictures = VideoDecoder.open(file).use { it.times() }
        val sound = assertNotNull(AudioDecoder.openOrNull(file, null)).use { it.times() }
        val apart = (0 until 4).map { pictures[25 * it] - sound[sound.size / 4 * it] }
        assertTrue(apart.all { abs(it - apart[0]) < 1_000_000L }, "a part's first picture is ahead of its first sound by $apart")
    }

    /** Too large to be read through at the open: the seams are looked for. */
    @Test
    fun `the seams of a large file are found at the open`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        fun noise(seconds: Int) = Fixtures.generate(
            dir.resolve("noise-$seconds.ts"),
            "-f", "lavfi", "-i", "nullsrc=size=640x360:rate=25:duration=$seconds,geq=random(1)*255:128:128",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=$seconds",
            "-c:v", "mpeg2video", "-q:v", "2", "-g", "10", "-bf", "2", "-c:a", "mp2", "-f", "mpegts",
        )
        val large = noise(6)
        assertTrue(Files.size(large) > 9L shl 20, "${Files.size(large)} bytes are read through")
        VideoDecoder.open(large).use { d ->
            assertEquals(150, d.times().size, "a file with nothing wrong with it")
            assertEquals(6.0, assertNotNull(d.durationNanos()) / 1e9, 0.2)
        }
        val file = joined("large-joined.ts", large, large, noise(3))
        VideoDecoder.open(file).use { d ->
            assertEquals(15.0, assertNotNull(d.durationNanos()) / 1e9, 0.3, "before anything is decoded")
            d.seekTo(13_000_000_000L)
            val first = assertNotNull(d.nextFrame(convert = false)).ptsNanos
            assertTrue(first in 12_000_000_000L..13_000_000_000L, "a seek to 13 s starts at $first")
            d.seekTo(0L)
            val times = d.times()
            assertEquals(375, times.size)
            assertRises("pictures", times, 40L)
        }
    }

    /**
     * Past a seam nobody knew of, packets are read ahead in search of a sound.
     * They belong to where the demuxer was, and not to where a seek takes it.
     */
    @Test
    fun `a seek right after a seam leaves what was read ahead behind`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val silent = Fixtures.generate(
            dir.resolve("silent.ts"),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=1",
            "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "10", "-bf", "0", "-f", "mpegts",
        )
        val file = Files.readAllBytes(joined("silent-joined.ts", silent, silent, silent))
        val all = VideoDecoder.open(BytesSource(file)).use { it.times() }
        assertEquals(75, all.size)
        VideoDecoder.open(BytesSource(file)).use { d ->
            // Far enough for the seam to have been read on any number of frame threads.
            repeat(30) { assertNotNull(d.nextFrame(convert = false)) }
            d.seekTo(0L)
            assertEquals(all, d.times())
        }
    }

    @Test
    fun `a stream that reads forward only goes on over the seams`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val one = part("one.ts")
        val bytes = Files.newInputStream(joined("live.ts", one, one, one))
        val source = object : MediaSource {
            override fun read(dst: ByteArray, offset: Int, length: Int): Int = bytes.read(dst, offset, length)
            override fun close() = bytes.close()
        }
        SharedDemux.open(source).use { demux ->
            VideoDecoder.openLane(demux, HwAccel.OFF).use { d ->
                demux.settle()
                val times = d.times()
                assertEquals(75, times.size)
                assertRises("pictures", times, 40L)
            }
        }
    }

    private class BytesSource(private val data: ByteArray) : MediaSource {
        private var at = 0

        override fun read(dst: ByteArray, offset: Int, length: Int): Int {
            if (at >= data.size) return -1
            val n = minOf(length, data.size - at)
            data.copyInto(dst, offset, at, at + n)
            at += n
            return n
        }

        override fun seek(position: Long): Long = position.also { at = it.toInt() }

        override fun size(): Long = data.size.toLong()
    }

    /** A source of the caller's is not surveyed, so what it holds is found as it is read. */
    @Test
    fun `a stream that can seek is found to be longer as it plays`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val one = part("one.ts")
        val file = joined("source.ts", one, one, one)
        VideoDecoder.open(BytesSource(Files.readAllBytes(file))).use { d ->
            val times = d.times()
            assertEquals(75, times.size)
            assertRises("pictures", times, 40L)
            assertEquals(3.0, assertNotNull(d.durationNanos()) / 1e9, 0.2)
            d.seekTo(1_500_000_000L)
            val after = d.times()
            assertTrue(after.first() <= 1_500_000_000L)
            assertEquals(times.takeLast(after.size), after)
        }
    }
}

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

    /** Not looked over at the open, so nobody knows of the parts ahead. Those behind were read. */
    @Test
    fun `a seek in a stream to a place that was read stays there`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val two = part("two.ts", seconds = 2)
        val bytes = Files.readAllBytes(joined("resumed.ts", two, two, two, two, two, two))
        val all = VideoDecoder.open(BytesSource(bytes)).use { it.times() }
        VideoDecoder.open(BytesSource(bytes)).use { d ->
            var length = 0L
            repeat(80) {
                assertNotNull(d.nextFrame(convert = false))
                val now = assertNotNull(d.durationNanos())
                assertTrue(now >= length, "the length falls from $length to $now")
                length = now
            }
            // Three seconds and more are read, and ten are not.
            for (target in listOf(all[60], all[20], all[74], all[55])) {
                d.seekTo(target)
                var frame = assertNotNull(d.nextFrame(convert = false))
                assertTrue(frame.ptsNanos <= target)
                while (frame.ptsNanos < target) frame = assertNotNull(d.nextFrame(convert = false))
                assertEquals(target, frame.ptsNanos)
            }
            // Had one of them gone to a part ahead, what follows would be less than is left.
            assertEquals(all.drop(56), d.times())
        }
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

    /** What broadcasts are heard in. Its last frame before a seam is handed out after it, without a byte of its own. */
    @Test
    fun `recordings with AC-3 sound joined end to end play as one`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        fun recording(name: String, seconds: Int, vararg format: String) = Fixtures.generate(
            dir.resolve(name),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=$seconds",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=$seconds", "-c:a", "ac3", *format,
        )
        val x264 = arrayOf("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "10", "-bf", "2", "-f", "mpegts")
        val parts = listOf(recording("ac3-2.ts", 2, *x264), recording("ac3-3.ts", 3, *x264), recording("ac3-1.ts", 1, *x264))
        assertOneTimeline(joined("ac3.ts", *parts.toTypedArray()), 6, chunkMs = 31L..33L)
        val dvd = arrayOf("-c:v", "mpeg2video", "-q:v", "4", "-g", "10", "-bf", "2", "-f", "vob")
        val cells = listOf(recording("ac3-2.vob", 2, *dvd), recording("ac3-1.vob", 1, *dvd))
        assertOneTimeline(joined("ac3.vob", *cells.toTypedArray()), 3, chunkMs = 31L..33L)
    }

    /** A recorder stops where it stops, in the middle of a frame as a rule. */
    @Test
    fun `a frame cut where two recordings were joined costs itself and not the sound behind it`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val one = Files.readAllBytes(
            Fixtures.generate(
                dir.resolve("cut.vob"),
                "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=3", "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=3",
                "-c:v", "mpeg2video", "-q:v", "4", "-c:a", "ac3", "-f", "vob",
            ),
        )
        for (cut in listOf(1, 700, 1_500, 5_000)) {
            assertNotNull(AudioDecoder.openOrNull(BytesSource(one.copyOf(one.size - 2_048 - cut) + one), null)).use { d ->
                val chunks = d.times().size
                assertTrue(chunks > 170, "$chunks chunks of 188, with $cut bytes gone")
            }
        }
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

    /** The picture an exact seek ends on, told by its pixels, since the times are what a wrong seek gets wrong. */
    private fun assertSeeksToWhatIsThere(file: Path) {
        val pictures = LinkedHashMap<Int, Long>()
        VideoDecoder.open(file).use { d ->
            while (true) {
                val frame = d.nextFrame() ?: break
                pictures[frame.rgba.contentHashCode()] = frame.ptsNanos
            }
        }
        val times = pictures.values.toList()
        VideoDecoder.open(file).use { d ->
            // Back and forth, since what a seek leaves behind is what the next one meets.
            for (i in 0 until 40) {
                val target = times[(i * 37) % times.size]
                d.seekTo(target)
                var frame = assertNotNull(d.nextFrame(convert = false))
                assertTrue(frame.ptsNanos <= target, "${file.fileName}: a seek to $target lands at ${frame.ptsNanos}")
                while (frame.ptsNanos < target) frame = assertNotNull(d.nextFrame(convert = false))
                assertEquals(target, pictures[d.convertLast().rgba.contentHashCode()], "${file.fileName}: what is shown at $target")
            }
        }
    }

    /** With pictures put in order, a program stream says when to decode one and not when to show it. */
    @Test
    fun `an exact seek in a program stream ends on the picture asked for`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        fun film(name: String, seconds: Int, hue: Int) = Fixtures.generate(
            dir.resolve(name),
            "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25:duration=$seconds,hue=h=$hue",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=$seconds",
            "-c:v", "mpeg2video", "-b:v", "4M", "-g", "15", "-bf", "2", "-c:a", "mp2", "-f", "vob",
        )
        val one = film("one-film.vob", 6, 0)
        assertSeeksToWhatIsThere(one)
        assertSeeksToWhatIsThere(joined("films.vob", one, film("another-film.vob", 4, 90)))
    }

    /** One clock, and times that looked like a seam to the first rule this had. */
    @Test
    fun `a file with one clock is left alone`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val x264 = arrayOf("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p")
        // The sound is over at four seconds, and its last packet is at the end of the file.
        val short = Fixtures.generate(
            dir.resolve("short-sound.ts"),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=20", "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=4",
            *x264, "-g", "50", "-c:a", "aac", "-f", "mpegts",
        )
        VideoDecoder.open(short).use { d ->
            val all = d.times()
            assertEquals(500, all.size)
            for (target in listOf(19_000_000_000L, 5_000_000_000L, 0L, 10_000_000_000L)) {
                d.seekTo(target)
                val times = d.times()
                assertTrue(times.first() <= maxOf(target, all.first()), "a seek to $target lands at ${times.first()}")
                assertEquals(all.takeLast(times.size), times, "from $target")
            }
            assertEquals(20.0, assertNotNull(d.durationNanos()) / 1e9, 0.1)
        }
        // A picture every fifteen seconds, and nothing to hear.
        val slides = Fixtures.generate(
            dir.resolve("slides.ts"),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=60", "-vf", "select=not(mod(n\\,375))", "-fps_mode", "vfr",
            *x264, "-g", "1", "-bf", "0", "-f", "mpegts",
        )
        assertEquals(listOf(0L, 15L, 30L, 45L), VideoDecoder.open(slides).use { d -> d.times().map { it / 1_000_000_000L } })
        // A header that states two pictures a second for twenty five.
        val lying = Fixtures.generate(
            dir.resolve("lying.ts"),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=4",
            *x264, "-bsf:v", "h264_metadata=tick_rate=2:fixed_frame_rate_flag=0", "-f", "mpegts",
        )
        VideoDecoder.open(lying).use { d ->
            val times = d.times()
            assertEquals(100, times.size)
            assertTrue(times.zipWithNext { a, b -> b - a }.all { it == 40_000_000L }, "$times")
        }
    }

    /** Parts made alike start at one time, and a reader that came by a seek may know a later one first. */
    @Test
    fun `parts found out of order are shown in it`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val parts = listOf(2, 5, 3, 4).map { part("part-$it.ts", seconds = it) }
        VideoDecoder.open(BytesSource(Files.readAllBytes(joined("out-of-order.ts", *parts.toTypedArray())))).use { d ->
            repeat(10) { d.nextFrame(convert = false) }
            // Somewhere behind the first seam, as FFmpeg goes by times that do not rise.
            d.seekTo(1_500_000_000L)
            d.times()
            d.seekTo(0L)
            val times = d.times()
            assertEquals(350, times.size)
            assertRises("pictures", times, 40L)
            assertEquals(14.1, assertNotNull(d.durationNanos()) / 1e9, 0.1)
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
        // Of moderate size it is read through, and only then is the short part at
        // the start found: at the first place that is looked at, its time was passed.
        val faint = Fixtures.generate(
            dir.resolve("faint.ts"),
            "-f", "lavfi", "-i", "color=c=gray:size=640x360:rate=25:duration=1",
            "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=1",
            "-c:v", "mpeg2video", "-q:v", "2", "-g", "10", "-bf", "2", "-c:a", "mp2", "-f", "mpegts",
        )
        VideoDecoder.open(joined("hiding.ts", faint, large, noise(3))).use { d ->
            assertEquals(10.0, assertNotNull(d.durationNanos()) / 1e9, 0.3)
        }
        val file = joined("large-joined.ts", large, large, large, noise(3))
        assertTrue(Files.size(file) > 130L shl 20, "${Files.size(file)} bytes are read through")
        VideoDecoder.open(file).use { d ->
            assertEquals(21.0, assertNotNull(d.durationNanos()) / 1e9, 0.3, "before anything is decoded")
            d.seekTo(13_000_000_000L)
            val first = assertNotNull(d.nextFrame(convert = false)).ptsNanos
            assertTrue(first in 12_000_000_000L..13_000_000_000L, "a seek to 13 s starts at $first")
            d.seekTo(0L)
            val times = d.times()
            assertEquals(525, times.size)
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
        // The sound is in the first part only, so at the seam it is waited for.
        val silent = Fixtures.generate(
            dir.resolve("silent.ts"),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25:duration=1",
            "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "10", "-bf", "0", "-f", "mpegts",
        )
        val file = Files.readAllBytes(joined("silent-joined.ts", part("heard.ts"), silent, silent, silent))
        val all = VideoDecoder.open(BytesSource(file)).use { it.times() }
        assertEquals(100, all.size)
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

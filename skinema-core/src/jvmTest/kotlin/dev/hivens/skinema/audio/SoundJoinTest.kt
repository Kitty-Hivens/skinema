package dev.hivens.skinema.audio

import dev.hivens.skinema.audio.AudioPipeline.NextFate
import dev.hivens.skinema.libav.AudioDecoder
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaSource
import dev.hivens.skinema.libav.ResolvedInput
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One file's sound going on into the next on the same line, sample behind sample. */
class SoundJoinTest {

    private val dir: Path = Files.createTempDirectory("skinema-join")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    private fun tone(name: String, hz: Int, seconds: String = "1", rate: Int = 44_100, codec: String = "flac"): Path = Fixtures.generate(
        dir.resolve(name), "-f", "lavfi", "-i", "sine=frequency=$hz:sample_rate=$rate", "-t", seconds, "-c:a", codec,
    )

    /** Every sample of [file] as the decoder gives them out. */
    private fun samples(file: Path, format: PcmFormat? = null): ByteArray = AudioDecoder.openOrNull(file)!!.use { d ->
        val out = ByteArrayOutputStream()
        var chunk = d.nextChunk()
        if (chunk != null && format != null) chunk = d.convertLastAs(format)
        while (chunk != null) {
            out.write(chunk.pcm, 0, chunk.byteCount)
            chunk = d.nextChunk()
        }
        out.toByteArray()
    }

    private fun prepared(file: Path): PreparedSound = assertNotNull(prepareSound(ResolvedInput.File(file)))

    @Test
    fun `the next file's first sample follows this one's last`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", 440)
        val two = tone("two.flac", 660)
        val sink = RecordingSink()
        val advanced = CopyOnWriteArrayList<PreparedSound>()
        val pipeline = AudioPipeline(ResolvedInput.File(one), sink, onAdvanced = { advanced += it })
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            val next = prepared(two)
            assertTrue(pipeline.setNext(next))
            assertTrue(awaitTrue { pipeline.hasEnded }, "both must play out")
            assertContentEquals(samples(one) + samples(two), sink.bytes, "nothing between them, nothing lost, nothing twice")
            assertEquals(1, sink.opens.get(), "on one line")
            assertEquals(0, sink.flushes.get(), "that dropped nothing")
            assertEquals(listOf(next), advanced.toList(), "and the change was told once")
            assertEquals(NextFate.PLAYING, pipeline.takeNext(next).get(5, TimeUnit.SECONDS), "it is past taking back")
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    /**
     * These code a whole number of blocks and say in the file how many samples
     * at either end are not the song's. Left in, they are the gap between two
     * tracks this exists to remove.
     */
    @Test
    fun `an mp3 brings no padding into the join`() = joinsWithoutPadding("mp3", "libmp3lame")

    @Test
    fun `an aac brings no padding into the join`() = joinsWithoutPadding("m4a", "aac")

    private fun joinsWithoutPadding(extension: String, codec: String) {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder(codec)
        val two = tone("two.$extension", 660, codec = codec)
        val sink = RecordingSink()
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.$extension", 440, codec = codec)), sink)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            assertTrue(awaitTrue { pipeline.hasEnded }, "both must play out")
            val frame = checkNotNull(pipeline.activeFormat).bytesPerFrame
            assertEquals(88_200, sink.bytes.size / frame, "two seconds of song and nothing else")
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    /** What is written is a line's length ahead of what is heard, and the player speaks for what is heard. */
    @Test
    fun `the file changes when the device reaches it, not when it is written`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 660, seconds = "3")
        val sink = FakePcmSink().apply { positionFrames.set(0) }
        val advanced = CopyOnWriteArrayList<PreparedSound>()
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.flac", 440)), sink, onAdvanced = { advanced += it })
        try {
            val clock = assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val frame = checkNotNull(sink.format).bytesPerFrame
            assertTrue(awaitTrue { sink.totalBytes == 4 * 44_100 * frame }, "both files must be written")
            sink.positionFrames.set(44_099)
            Thread.sleep(80)
            assertTrue(advanced.isEmpty(), "the last sample of the old file is still to come")
            assertEquals(1_000_000_000L, pipeline.durationNanos, "and it is the old file's length")

            sink.positionFrames.set(44_100 + 4_410)
            assertTrue(awaitTrue { advanced.size == 1 }, "the device is in the next file")
            assertEquals(3_000_000_000L, pipeline.durationNanos)
            val at = clock.mediaNanos()
            assertTrue(at in 99_000_000L..165_000_000L, "a tenth of a second into it by the device, not from when it was noticed, at $at")
        } finally {
            pipeline.close()
        }
    }

    /** A write can be as long as the file's own frames, and the change is not to wait for one that spans it. */
    @Test
    fun `the change is told within a moment of being heard however long the file's frames are`() {
        Fixtures.assumeDecodeEnvironment()
        val two = Fixtures.generate(
            dir.resolve("long-frames.flac"), "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=44100", "-t", "2",
            "-c:a", "flac", "-frame_size", "32768",
        )
        val sink = RecordingSink(bufferFrames = 2_205)
        val heard = CopyOnWriteArrayList<Long>()
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.flac", 440)), sink, onAdvanced = { heard += sink.framePosition() })
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            assertTrue(awaitTrue { heard.size == 1 }, "it must be reached")
            assertTrue(heard[0] - 44_100 in 0..11_025, "told ${(heard[0] - 44_100) * 1_000 / 44_100}ms after it was heard")
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    @Test
    fun `a seek over the join is a seek in the file being heard, and the next one still follows`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 660)
        val one = tone("one.flac", 440)
        val sink = RecordingSink(bufferFrames = 44_100)
        val advanced = CopyOnWriteArrayList<PreparedSound>()
        val pipeline = AudioPipeline(ResolvedInput.File(one), sink, onAdvanced = { advanced += it })
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val whole = samples(one)
            assertTrue(awaitTrue { sink.bytes.size > whole.size }, "the next file must be on the line")
            assertTrue(advanced.isEmpty(), "and not reached")
            val before = sink.bytes.size
            pipeline.seek(500_000_000L)
            pipeline.videoLanded()
            assertTrue(awaitTrue { pipeline.hasEnded }, "it must play out")
            assertEquals(1, advanced.size, "the next file came after all, once")
            val after = sink.bytes.let { it.copyOfRange(it.size - whole.size / 2 - samples(two).size, it.size) }
            assertContentEquals(whole.copyOfRange(whole.size / 2, whole.size) + samples(two), after, "half of the old one and all of the new")
            // A write in flight as the seek arrived may land first.
            assertTrue(sink.bytes.size - after.size - before in 0..whole.size, "with nothing else after the press")
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    @Test
    fun `a file taken back off the line leaves the old one to its end and is whole for the next time`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", 440)
        val two = tone("two.flac", 660)
        val sink = RecordingSink(bufferFrames = 44_100)
        val pipeline = AudioPipeline(ResolvedInput.File(one), sink)
        try {
            val clock = assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            val next = prepared(two)
            pipeline.setNext(next)
            val whole = samples(one).size
            // Several chunks of it, or there is nothing to lose but the first.
            assertTrue(awaitTrue { sink.bytes.size > whole + whole / 3 }, "the next file must be on the line")
            val at = clock.mediaNanos()
            assertEquals(NextFate.RETURNED, pipeline.takeNext(next).get(5, TimeUnit.SECONDS))
            assertTrue(clock.mediaNanos() >= at, "the old file must not go back")
            assertEquals(1_000_000_000L, pipeline.durationNanos)
            assertTrue(awaitTrue { pipeline.hasEnded }, "the old file must play out")
            val rest = samples(one).let { it.copyOfRange(it.size - it.size / 4, it.size) }
            assertContentEquals(rest, sink.bytes.let { it.copyOfRange(it.size - rest.size, it.size) }, "to its own last sample")
            // Played later it starts with the samples it had already given.
            assertNull(pipeline.setSource(next.input, alone = true, ahead = next).get(5, TimeUnit.SECONDS))
            pipeline.videoLanded(0)
            assertTrue(awaitTrue { pipeline.hasEnded }, "it must play out")
            val all = samples(two)
            assertContentEquals(all, sink.bytes.let { it.copyOfRange(it.size - all.size, it.size) }, "all of the next file")
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    @Test
    fun `a press meant for the file that has just ended is not performed on the next`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 660, seconds = "5")
        val sink = FakePcmSink().apply { positionFrames.set(0) }
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.flac", 440)), sink)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val whole = 44_100 * checkNotNull(sink.format).bytesPerFrame
            assertTrue(awaitTrue { sink.totalBytes == 6 * whole }, "both must be written")
            sink.positionFrames.set(44_200)
            assertTrue(awaitTrue { pipeline.advances == 1 }, "the device is in the next file")
            // Its caller had not heard of that yet.
            pipeline.seek(900_000_000L, advancesSeen = 0)
            pipeline.videoLanded()
            assertTrue(awaitTrue { pipeline.pendingSeeks.get() == 0 }, "it is answered all the same")
            assertEquals(0, sink.flushes, "and moves nothing")
            assertTrue(!sink.stopped)
            pipeline.seek(900_000_000L, advancesSeen = 1)
            pipeline.videoLanded()
            assertTrue(awaitTrue { sink.flushes == 1 }, "where one meant for this file does")
        } finally {
            pipeline.close()
        }
    }

    /** The press is about the file being heard, and what the line holds of the next one is not in its way. */
    @Test
    fun `a rate change over the join acts on the file being heard`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", 440)
        val two = tone("two.flac", 660)
        val sink = FakePcmSink().apply { positionFrames.set(0) }
        val pipeline = AudioPipeline(ResolvedInput.File(one), sink)
        try {
            val clock = assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val whole = 44_100 * checkNotNull(sink.format).bytesPerFrame
            assertTrue(awaitTrue { sink.totalBytes == 2 * whole }, "both must be written")
            sink.positionFrames.set(22_050)
            pipeline.setTempo(2.0)
            // Half of the old file and all of the next, at twice the speed.
            assertTrue(awaitTrue { sink.flushes == 1 && sink.bytesSinceLastFlush > whole * 7 / 10 }, "got ${sink.bytesSinceLastFlush * 100 / whole}% of a file")
            assertEquals(1_000_000_000L, pipeline.durationNanos, "the old file is what is heard")
            assertTrue(clock.mediaNanos() in 490_000_000L..700_000_000L, "at ${clock.mediaNanos()}")
        } finally {
            pipeline.close()
        }
    }

    @Test
    fun `a track switch over the join is one of the file being heard`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 660)
        val one = Fixtures.generate(
            dir.resolve("tracks.mka"),
            "-f", "lavfi", "-t", "1", "-i", "sine=frequency=440:sample_rate=44100",
            "-f", "lavfi", "-t", "1", "-i", "sine=frequency=880:sample_rate=44100",
            "-map", "0:a", "-map", "1:a", "-c:a", "flac", "-disposition:a:0", "default",
        )
        val sink = FakePcmSink().apply { positionFrames.set(0) }
        val pipeline = AudioPipeline(ResolvedInput.File(one), sink)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val whole = 44_100 * checkNotNull(sink.format).bytesPerFrame
            assertTrue(awaitTrue { sink.totalBytes == 2 * whole }, "both must be written")
            sink.positionFrames.set(22_050)
            pipeline.selectTrack(1)
            assertTrue(awaitTrue { pipeline.activeAudioTrack == 1 }, "its other track")
            assertTrue(awaitTrue { sink.bytesSinceLastFlush in whole * 14 / 10..whole * 16 / 10 }, "half of it and the whole of the next file")
        } finally {
            pipeline.close()
        }
    }

    /** The refused track must cost the one that plays on nothing, not even what the line held of it. */
    @Test
    fun `a refused track leaves every sample of the one playing`() {
        Fixtures.assumeDecodeEnvironment()
        val file = Fixtures.generate(
            dir.resolve("short-second.mka"),
            "-f", "lavfi", "-t", "2", "-i", "sine=frequency=440:sample_rate=44100",
            "-f", "lavfi", "-t", "0.3", "-i", "sine=frequency=880:sample_rate=44100",
            "-map", "0:a", "-map", "1:a", "-c:a", "flac", "-disposition:a:0", "default",
        )
        val sink = RecordingSink(bufferFrames = 13_230)
        val pipeline = AudioPipeline(ResolvedInput.File(file), sink)
        try {
            val clock = assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            assertTrue(awaitTrue { clock.mediaNanos() > 700_000_000L })
            pipeline.selectTrack(1)
            assertTrue(awaitTrue { pipeline.hasEnded }, "it must play out")
            assertEquals(0, pipeline.activeAudioTrack)
            assertContentEquals(samples(file), sink.bytes)
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    @Test
    fun `a file of another rate is left for a line of its own`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 440, rate = 48_000)
        val sink = RecordingSink()
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.flac", 440)), sink)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            val next = prepared(two)
            pipeline.setNext(next)
            assertTrue(awaitTrue { pipeline.hasEnded }, "this file must end")
            assertEquals(44_100 * checkNotNull(pipeline.activeFormat).bytesPerFrame, sink.bytes.size, "with nothing of the other on its line")
            assertEquals(NextFate.RETURNED, pipeline.takeNext(next).get(5, TimeUnit.SECONDS))
            next.close()
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    @Test
    fun `a device that narrowed the first file gets the second narrowed the same`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val two = tone("two.mp3", 660, codec = "libmp3lame")
        val sink = FakePcmSink().apply { accepts = { it.encoding == PcmEncoding.S16LE } }
        sink.positionFrames.set(0)
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.mp3", 440, codec = "libmp3lame")), sink)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val frame = checkNotNull(sink.format).bytesPerFrame
            assertTrue(awaitTrue { sink.totalBytes == 88_200 * frame }, "both, in the line's shape, got ${sink.totalBytes / frame} frames")
            assertEquals(1, sink.opens)
        } finally {
            pipeline.close()
        }
    }

    @Test
    fun `looping keeps the next file waiting, up to the last moment`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 660)
        val loop = java.util.concurrent.atomic.AtomicBoolean(true)
        val one = tone("one.flac", 440)
        val sink = FakePcmSink().apply { positionFrames.set(0) }
        val pipeline = AudioPipeline(ResolvedInput.File(one), sink, repeats = loop::get)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val whole = 44_100 * checkNotNull(sink.format).bytesPerFrame
            assertTrue(awaitTrue { sink.totalBytes == whole }, "the file must be written")
            Thread.sleep(80)
            assertEquals(whole, sink.totalBytes, "with nothing behind it while it loops")

            // Off with the tail still playing, which is in time.
            loop.set(false)
            assertTrue(awaitTrue { sink.totalBytes == 2 * whole }, "the next file follows")
            assertEquals(0, sink.flushes)

            // And on again before the device got there: the lap turns after all.
            loop.set(true)
            assertTrue(awaitTrue { sink.flushes == 1 }, "the next file comes off the line")
            sink.positionFrames.set(2 * 44_100L)
            assertTrue(awaitTrue { pipeline.hasEnded }, "and this one ends, for the player to turn")
            assertEquals(1_000_000_000L, pipeline.durationNanos)
        } finally {
            pipeline.close()
        }
    }

    @Test
    fun `at double speed both files come out half as long`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 660)
        val sink = RecordingSink()
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.flac", 440)), sink)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setTempo(2.0)
            pipeline.setNext(prepared(two))
            assertTrue(awaitTrue { pipeline.hasEnded }, "both must play out")
            val frames = sink.bytes.size / checkNotNull(pipeline.activeFormat).bytesPerFrame
            assertTrue(frames in 42_000..58_000, "two seconds at twice the speed, and the line's worth played before it, got $frames")
            assertEquals(1, sink.opens.get())
        } finally {
            sink.close()
            pipeline.close()
        }
    }

    /** The device goes with the end of one file and the start of the next on its line. */
    @Test
    fun `a device lost over the join costs neither file`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", 660, seconds = "5")
        val inner = FakePcmSink().apply { positionFrames.set(0) }
        val fail = java.util.concurrent.atomic.AtomicBoolean()
        val sink = object : PcmSink by inner {
            override fun write(data: ByteArray, offset: Int, length: Int) {
                Thread.sleep(1)
                if (fail.compareAndSet(true, false)) throw IllegalStateException("the line went away")
                inner.write(data, offset, length)
            }
        }
        val advanced = CopyOnWriteArrayList<PreparedSound>()
        val pipeline = AudioPipeline(ResolvedInput.File(tone("one.flac", 440)), sink, onAdvanced = { advanced += it }, recoveryIntervalMs = 20)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(prepared(two))
            val whole = 44_100 * checkNotNull(inner.format).bytesPerFrame
            assertTrue(awaitTrue { inner.totalBytes > whole }, "the next file must be on the line")
            fail.set(true)
            assertTrue(awaitTrue { inner.opens == 2 }, "the line must come back")
            val before = inner.totalBytes
            assertTrue(advanced.isEmpty(), "in the file that was being heard")
            inner.positionFrames.set(10 * 44_100L)
            assertTrue(awaitTrue { advanced.size == 1 }, "and the next one still follows")
            assertTrue(awaitTrue { pipeline.hasEnded }, "to its end")
            assertEquals(5_000_000_000L, pipeline.durationNanos)
            // Nothing had been heard, so the new line owes most of the old file
            // too, less the moment the outage took.
            assertTrue(inner.totalBytes - before > whole * 11 / 2, "got ${(inner.totalBytes - before) * 100 / whole}% of the old file's length")
        } finally {
            pipeline.close()
        }
    }

    private class Forward(private val stream: InputStream) : MediaSource {
        override fun read(dst: ByteArray, offset: Int, length: Int): Int = stream.read(dst, offset, length)
        override fun close() = stream.close()
    }

    /** Neither can be read twice, so whatever the join takes off either has to be used. */
    @Test
    fun `a stream that reads forward only goes on into another`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.mka", 440)
        val two = tone("two.mka", 660)
        val first = ResolvedInput.Live(Forward(Files.newInputStream(one)))
        val second = ResolvedInput.Live(Forward(Files.newInputStream(two)))
        val sink = RecordingSink()
        val pipeline = AudioPipeline(first, sink)
        try {
            assertNotNull(pipeline.clockFuture.get(10, TimeUnit.SECONDS))
            pipeline.setNext(assertNotNull(prepareSound(second)))
            assertTrue(awaitTrue { pipeline.hasEnded }, "both must play out")
            assertContentEquals(samples(one) + samples(two), sink.bytes)
        } finally {
            sink.close()
            pipeline.close()
            first.close()
            second.close()
        }
    }
}

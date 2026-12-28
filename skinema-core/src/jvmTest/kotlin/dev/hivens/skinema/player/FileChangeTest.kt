package dev.hivens.skinema.player

import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.audio.PcmSink
import dev.hivens.skinema.audio.RecordingSink
import dev.hivens.skinema.core.PlaybackClock
import dev.hivens.skinema.libav.AudioDecoder
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.MediaSource
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What a change of files must not cost: a press, a stream, the file before it, or the player. */
class FileChangeTest {

    private val dir: Path = Files.createTempDirectory("skinema-change")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun awaitTrue(deadlineMs: Long = 8_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    private fun tone(name: String, seconds: String, rate: Int = 44_100, codec: String = "flac"): Path = Fixtures.generate(
        dir.resolve(name), "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=$rate", "-t", seconds, "-c:a", codec,
    )

    private fun file(path: Path) = MediaInput.File(path)

    private fun player(input: MediaInput, sink: PcmSink = RecordingSink(), loop: Boolean = false) =
        VideoPlayer(input, loop = loop, audio = true, sink = sink)

    /** [path] as a stream, which stalls or throws once it is asked for bytes past [free]. */
    private class Stream(path: Path, private val free: Long = Long.MAX_VALUE, private val raise: Boolean = false, private val seeks: Boolean = true) : MediaSource {
        val gate = CountDownLatch(1)
        val asked = CountDownLatch(1)
        val closes = AtomicInteger()

        /** Stalls the next read, wherever it is. */
        @Volatile
        var stall = false
        private val channel = FileChannel.open(path)
        override fun seek(position: Long): Long = if (seeks) position.also { channel.position(it) } else -1
        override fun size(): Long = channel.size()
        override fun read(dst: ByteArray, offset: Int, length: Int): Int {
            if (stall || channel.position() >= free) {
                asked.countDown()
                if (raise) throw IOException("the feed broke")
                gate.await()
            }
            return channel.read(ByteBuffer.wrap(dst, offset, length))
        }

        override fun close() {
            closes.incrementAndGet()
            gate.countDown()
            channel.close()
        }
    }

    /** A sink of [inner]'s whose open takes a while, as a device's does. */
    private class SlowOpen(private val inner: RecordingSink, private val millis: Long) : PcmSink by inner {
        override fun open(format: PcmFormat) {
            Thread.sleep(millis)
            inner.open(format)
        }
    }

    /** The device goes on into the next file while the one asked for instead is on its way. */
    @Test
    fun `presses still work after a switch made as one file ran into the next`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "0.4")
        val two = tone("two.flac", "1")
        val three = tone("three.flac", "4")
        for (early in longArrayOf(60, 30, 15, 5)) {
            player(file(one)).use { p ->
                p.setNextSource(file(two))
                assertTrue(awaitTrue { p.positionNanos() > (400 - early) * 1_000_000L || p.source == file(two) })
                p.setSource(file(three))
                assertTrue(awaitTrue { p.source == file(three) && p.state is VideoPlayer.State.Playing }, "state=${p.state}")
                p.seek(3_000_000_000L)
                assertTrue(awaitTrue(1_500) { p.positionNanos() > 2_900_000_000L }, "asked ${early}ms early, the seek did nothing, at ${p.positionNanos()}")
            }
        }
    }

    @Test
    fun `a next file damaged inside costs itself and not the song before it`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val one = tone("one.mp3", "1", codec = "libmp3lame")
        val good = tone("good.mp3", "0.5", codec = "libmp3lame")
        val bad = tone("bad.mp3", "1", codec = "libmp3lame").also {
            val bytes = Files.readAllBytes(it)
            for (i in bytes.size / 12 until bytes.size / 6) bytes[i] = (i * 31).toByte()
            Files.write(it, bytes)
        }
        val sink = RecordingSink(bufferFrames = 13_230)
        player(file(one), sink).use { p ->
            p.setNextSource(file(bad))
            assertTrue(awaitTrue { p.source == file(bad) }, "state=${p.state} failure=${p.sourceFailure}")
            val frame = checkNotNull(p.activeAudioFormat).bytesPerFrame
            assertTrue(sink.bytes.size / frame >= 44_100, "the song before it was heard whole")
            p.setNextSource(file(good))
            assertTrue(awaitTrue { p.source == file(good) }, "and the one after it plays, state=${p.state}")
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended })
            assertTrue(sink.bytes.size / frame > 44_100 + 22_050, "with sound")
        }
    }

    @Test
    fun `a WAV keeps its sound at another speed`() {
        Fixtures.assumeDecodeEnvironment()
        for (codec in listOf("pcm_s16le", "pcm_u8").filter(Fixtures::libraryHasDecoder)) {
            val sink = RecordingSink()
            player(file(tone("$codec.wav", "1.5", codec = codec)), sink).use { p ->
                p.setRate(2f)
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "state=${p.state}")
                val frames = sink.bytes.size / checkNotNull(p.activeAudioFormat).bytesPerFrame
                assertTrue(frames > 28_000, "$codec: a second and a half at twice the speed, got $frames frames")
                assertEquals("mono", p.activeAudioFormat?.layout, "one channel has a name")
            }
        }
    }

    @Test
    fun `a stream asked for just before a close is closed`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "2")
        val two = tone("two.flac", "2")
        val streams = List(24) { Stream(two) }
        for ((i, stream) in streams.withIndex()) {
            val p = player(file(one))
            if (i % 2 == 0) assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing })
            if (i % 3 == 0) p.setNextSource(MediaInput.Stream(stream)) else p.setSource(MediaInput.Stream(stream))
            Thread.sleep((i % 4).toLong())
            p.close()
        }
        assertTrue(awaitTrue(3_000) { streams.all { it.closes.get() >= 1 } }, "left open: ${streams.count { it.closes.get() == 0 }}")
    }

    @Test
    fun `seekBy counts from where the player is`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "6")
        for (clock in listOf(null, PlaybackClock())) {
            VideoPlayer(file(one), loop = false, audio = true, sink = RecordingSink(), explicitClock = clock).use { p ->
                assertTrue(awaitTrue { p.positionNanos() > 1_000_000_000L })
                p.seekBy(2_000_000_000L)
                assertTrue(awaitTrue(1_000) { p.positionNanos() in 2_950_000_000L..3_600_000_000L }, "at ${p.positionNanos()}")
                // And a burst still adds up.
                repeat(2) { p.seekBy(-1_000_000_000L) }
                assertTrue(awaitTrue(1_000) { p.positionNanos() in 900_000_000L..1_900_000_000L }, "at ${p.positionNanos()}")
            }
        }
    }

    /** What is sent to the sound on a resume is a seek too, and a press right behind it counts from there. */
    @Test
    fun `seekBy straight after a resume counts from where it resumed`() {
        Fixtures.assumeDecodeEnvironment()
        val clip = Fixtures.generate(
            dir.resolve("long.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=20", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
            "-t", "8", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac",
        )
        // A line slow to flush, so the press comes before the sound has moved.
        val inner = RecordingSink()
        val sink = object : PcmSink by inner {
            override fun flush() {
                Thread.sleep(120)
                inner.flush()
            }
        }
        player(file(clip), sink).use { p ->
            assertTrue(awaitTrue { p.acquireFrame(); p.positionNanos() > 1_500_000_000L })
            p.pause()
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Paused })
            p.resume()
            p.seekBy(3_000_000_000L)
            // Sooner than it could have played there from the start of the file.
            assertTrue(awaitTrue(900) { p.acquireFrame(); p.positionNanos() in 4_400_000_000L..5_600_000_000L }, "at ${p.positionNanos()}")
        }
    }

    @Test
    fun `a switch and the file to follow it play in that order, joined`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "0.5")
        val two = tone("two.flac", "0.6")
        val three = tone("three.flac", "0.6")
        for (fromEnd in listOf(false, true)) {
            val sink = RecordingSink()
            player(file(one), sink).use { p ->
                if (fromEnd) assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended })
                else assertTrue(awaitTrue { p.positionNanos() > 350_000_000L })
                // Slow enough to open that the file playing ends first.
                val slow = Stream(two, free = 0)
                p.setSource(MediaInput.Stream(slow))
                p.setNextSource(file(three))
                Thread.sleep(400)
                assertEquals(file(one), p.source, "the one to follow does not come first")
                val flushes = sink.flushes.get()
                slow.gate.countDown()
                assertTrue(awaitTrue { p.source is MediaInput.Stream }, "state=${p.state}")
                assertTrue(awaitTrue { p.source == file(three) }, "state=${p.state}")
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended })
                assertTrue(sink.flushes.get() - flushes <= 1, "the second follows the first with nothing in between, flushed ${sink.flushes.get() - flushes}")
            }
        }
    }

    @Test
    fun `a file that turns out fine does not take back a refusal of one asked for after it`() {
        Fixtures.assumeDecodeEnvironment()
        val slow = Stream(tone("two.flac", "2"), free = 0)
        player(file(tone("one.flac", "5"))).use { p ->
            p.setNextSource(MediaInput.Stream(slow))
            assertTrue(slow.asked.await(5, TimeUnit.SECONDS))
            p.setSource(file(dir.resolve("missing.flac")))
            assertTrue(awaitTrue { p.sourceFailure != null })
            val before = p.changeCount
            slow.gate.countDown()
            Thread.sleep(300)
            assertNotNull(p.sourceFailure, "nobody has answered for the missing file yet")
            assertEquals(MediaInput.Stream(slow), p.nextSource, "and the other still waits, count was $before")
        }
    }

    @Test
    fun `a file asked for after a refusal takes it back however it was asked for before`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", "2")
        player(file(tone("one.flac", "5"))).use { p ->
            p.setNextSource(file(two))
            assertTrue(awaitTrue { p.nextSource != null })
            p.setSource(file(dir.resolve("missing.flac")))
            assertTrue(awaitTrue { p.sourceFailure != null })
            p.setSource(file(two))
            assertTrue(awaitTrue { p.source == file(two) && p.state is VideoPlayer.State.Playing })
            assertNull(p.sourceFailure)
        }
    }

    @Test
    fun `a paused player seeked past its end ends, with a picture and without`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "2")
        for (clock in listOf(null, PlaybackClock())) {
            VideoPlayer(file(one), loop = false, audio = true, sink = RecordingSink(), explicitClock = clock).use { p ->
                assertTrue(awaitTrue { p.positionNanos() > 200_000_000L })
                p.pause()
                p.seek(9_000_000_000L)
                assertTrue(awaitTrue(1_500) { p.state is VideoPlayer.State.Ended }, "state=${p.state}")
                assertEquals(p.durationNanos, p.positionNanos())
                p.seek(0)
                assertTrue(awaitTrue(1_500) { p.state is VideoPlayer.State.Playing && p.positionNanos() in 200_000_000L..1_500_000_000L }, "state=${p.state} at ${p.positionNanos()}")
            }
        }
    }

    @Test
    fun `quick pauses do not leave the position behind the sound`() {
        Fixtures.assumeDecodeEnvironment()
        val sink = RecordingSink()
        player(file(tone("one.flac", "6")), sink).use { p ->
            assertTrue(awaitTrue { p.positionNanos() > 300_000_000L })
            repeat(12) {
                p.pause()
                if (it % 2 == 0) Thread.sleep(20)
                p.resume()
                Thread.sleep(60)
            }
            Thread.sleep(250)
            val at = p.positionNanos() / 1_000_000
            val heard = sink.framePosition() * 1_000 / 44_100
            assertTrue(heard - at in -30..30, "the position reads ${at}ms with ${heard}ms heard")

            p.pause()
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Paused })
            val stood = p.positionNanos()
            Thread.sleep(250)
            assertEquals(stood, p.positionNanos(), "and it stands still under a pause")
        }
    }

    @Test
    fun `a stream that breaks fails the player with what broke it, once what was read is heard`() {
        Fixtures.assumeDecodeEnvironment()
        val wav = tone("one.wav", "3", codec = "pcm_s16le")
        for (seeks in listOf(true, false)) {
            val sink = RecordingSink()
            player(MediaInput.Stream(Stream(wav, free = 100_000, raise = true, seeks = seeks)), sink).use { p ->
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Failed }, "state=${p.state}")
                assertIs<IOException>(assertIs<VideoPlayer.State.Failed>(p.state).cause)
                assertTrue(sink.bytes.size > 30_000, "got ${sink.bytes.size}")
            }
        }
    }

    @Test
    fun `a WAV that can only be read forward is heard from its first sample`() {
        Fixtures.assumeDecodeEnvironment()
        val wav = tone("one.wav", "0.5", codec = "pcm_s16le")
        val sink = RecordingSink()
        player(MediaInput.Stream(Stream(wav, seeks = false)), sink).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "state=${p.state}")
            assertEquals(22_050, sink.bytes.size / checkNotNull(p.activeAudioFormat).bytesPerFrame)
        }
    }

    /** What a queue reads between two looks: a file with nothing behind it is one to hand the next to. */
    @Test
    fun `the next file is named until it is the one playing`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "0.5")
        val two = tone("two.flac", "0.5", rate = 48_000)
        player(file(one), SlowOpen(RecordingSink(), 150)).use { p ->
            p.setNextSource(file(two))
            assertTrue(awaitTrue { p.nextSource == file(two) })
            val orphaned = AtomicInteger()
            val done = AtomicBoolean()
            val looker = thread {
                while (!done.get()) if (p.source == file(one) && p.nextSource == null && p.source == file(one)) orphaned.incrementAndGet()
            }
            assertTrue(awaitTrue { p.source == file(two) }, "state=${p.state}")
            done.set(true)
            looker.join()
            assertEquals(0, orphaned.get(), "times the old file read as having nothing after it")
        }
    }

    @Test
    fun `an end reached by a seek while paused is one the player comes back from`() {
        Fixtures.assumeDecodeEnvironment()
        val clip = Fixtures.generate(
            dir.resolve("clip.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=20", "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
            "-t", "2", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac",
        )
        player(file(clip)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null })
            p.pause()
            p.seek(9_000_000_000L)
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "state=${p.state}")
            p.seek(0)
            assertTrue(awaitTrue(3_000) { p.state is VideoPlayer.State.Playing && p.positionNanos() in 300_000_000L..1_900_000_000L }, "state=${p.state} at ${p.positionNanos()}")
        }
    }

    @Test
    fun `a stream that has stalled does not hold the player to it`() {
        Fixtures.assumeDecodeEnvironment()
        val wav = tone("one.wav", "30", codec = "pcm_s16le")
        val two = tone("two.flac", "3")
        for (seeks in listOf(true, false)) {
            val stalled = Stream(wav, seeks = seeks)
            player(MediaInput.Stream(stalled)).use { p ->
                assertTrue(awaitTrue { p.positionNanos() > 300_000_000L }, "it must play first")
                stalled.stall = true
                assertTrue(stalled.asked.await(5, TimeUnit.SECONDS), "and then ask for more")
                Thread.sleep(300)
                p.setSource(file(two))
                assertTrue(awaitTrue(3_000) { p.source == file(two) && p.state is VideoPlayer.State.Playing }, "seeks=$seeks state=${p.state}")
                assertTrue(awaitTrue { p.positionNanos() > 200_000_000L }, "with its time running")
            }
        }
    }

    @Test
    fun `a file that is slow to open leaves the one playing and the player to it`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "6")
        val two = tone("two.flac", "2")
        val stalled = Stream(two, free = 0)
        player(file(one)).use { p ->
            assertTrue(awaitTrue { p.positionNanos() > 200_000_000L })
            p.setSource(MediaInput.Stream(stalled))
            assertTrue(stalled.asked.await(5, TimeUnit.SECONDS))
            val at = p.positionNanos()
            assertTrue(awaitTrue(2_000) { p.positionNanos() > at + 500_000_000L }, "the old file goes on")
            p.pause()
            assertTrue(awaitTrue(500) { p.state is VideoPlayer.State.Paused }, "a pause lands")
            p.resume()
            p.setSource(file(two))
            assertTrue(awaitTrue(2_000) { p.source == file(two) }, "and a better idea is taken")
            assertTrue(awaitTrue(1_000) { stalled.closes.get() >= 1 }, "with the stalled one closed")
        }
    }

    @Test
    fun `an end answered with a file reads as an opening, and as an end again if that is refused`() {
        Fixtures.assumeDecodeEnvironment()
        player(file(tone("one.flac", "0.3"))).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended })
            val stalled = Stream(tone("two.flac", "1"), free = 0, raise = false)
            p.setSource(MediaInput.Stream(stalled))
            assertTrue(awaitTrue(1_000) { p.state is VideoPlayer.State.Opening }, "state=${p.state}")
            stalled.close()
            assertTrue(awaitTrue(2_000) { p.state is VideoPlayer.State.Ended && p.sourceFailure != null }, "state=${p.state}")
        }
    }

    @Test
    fun `the file waiting can be switched to, and the one playing cannot be read twice`() {
        Fixtures.assumeDecodeEnvironment()
        val two = Stream(tone("two.flac", "2"))
        player(file(tone("one.flac", "5"))).use { p ->
            val next = MediaInput.Stream(two)
            p.setNextSource(next)
            assertTrue(awaitTrue { p.nextSource == next })
            p.setSource(next)
            assertTrue(awaitTrue { p.source == next && p.state is VideoPlayer.State.Playing }, "state=${p.state} failure=${p.sourceFailure}")
            assertTrue(awaitTrue { p.positionNanos() > 200_000_000L })
            assertNull(p.nextSource)
            assertEquals(0, two.closes.get(), "it is still being read")

            p.setNextSource(next)
            assertTrue(awaitTrue { p.sourceFailure != null }, "the same stream again is refused")
            assertEquals(0, two.closes.get())
            val at = p.positionNanos()
            assertTrue(awaitTrue { p.positionNanos() > at + 200_000_000L }, "and plays on")
        }
        assertTrue(awaitTrue { two.closes.get() == 1 }, "closed once, got ${two.closes.get()}")
    }

    @Test
    fun `a window hidden while the player waited for a file finds it paused`() {
        Fixtures.assumeDecodeEnvironment()
        fun clip(name: String) = Fixtures.generate(
            dir.resolve(name), "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=20", "-t", "1",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast",
        )
        val one = clip("one.mkv")
        val stalled = Stream(clip("two.mkv"), free = 0)
        VideoPlayer(file(one), loop = false, unwatched = WhenUnwatched.Freeze).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null })
            p.setNextSource(MediaInput.Stream(stalled))
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Opening }, "state=${p.state}")
            p.reportVisible(false)
            Thread.sleep(50)
            stalled.gate.countDown()
            assertTrue(awaitTrue { p.source is MediaInput.Stream && p.state is VideoPlayer.State.Paused }, "state=${p.state}")
            p.reportVisible(true)
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
        }
    }

    @Test
    fun `a decoder opened for one thread refuses another`() {
        Fixtures.assumeDecodeEnvironment()
        val decoder = assertNotNull(AudioDecoder.openOrNull(tone("one.flac", "0.3")))
        val refused = CopyOnWriteArrayList<Throwable>()
        thread { runCatching { decoder.nextChunk() }.exceptionOrNull()?.let { refused += it } }.join()
        assertEquals(1, refused.size, "a decoder of its own is confined to who opened it")
        decoder.close()
    }
}

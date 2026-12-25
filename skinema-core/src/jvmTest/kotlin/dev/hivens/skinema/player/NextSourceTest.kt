package dev.hivens.skinema.player

import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.audio.PcmSink
import dev.hivens.skinema.audio.RecordingSink
import dev.hivens.skinema.core.AudioClock
import dev.hivens.skinema.core.PlaybackClock
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.FrameSource
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.MediaSource
import dev.hivens.skinema.libav.ResolvedInput
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + deadlineMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        Thread.sleep(5)
    }
    return condition()
}

/** Every distinct state [p] goes through, taken on each change rather than on a poll. */
private class StateLog(private val p: VideoPlayer) : AutoCloseable {
    val seen = CopyOnWriteArrayList<VideoPlayer.State>()
    private val running = AtomicBoolean(true)
    private val reader = thread(isDaemon = true) {
        var count = p.changeCount
        while (running.get()) {
            p.state.let { if (seen.lastOrNull() != it) seen += it }
            count = p.awaitChange(count, 20_000_000L)
        }
    }

    /**
     * What was seen, once the reader has caught up with the state [p] stands
     * in. It hears of a change a moment after whoever polls the state itself.
     */
    fun settled(): List<VideoPlayer.State> {
        awaitTrue { seen.lastOrNull() == p.state }
        return seen.toList()
    }

    override fun close() {
        running.set(false)
        reader.join(1_000)
    }
}

/** The file handed over ahead of its turn, for a player with sound alone. */
class NextSourceTest {

    private val dir: Path = Files.createTempDirectory("skinema-next")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun tone(name: String, seconds: String, rate: Int = 44_100): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=$rate", "-t", seconds, "-metadata", "title=$name", "-c:a", "flac",
    )

    private fun input(path: Path) = MediaInput.File(path)

    private fun player(file: Path, sink: PcmSink, loop: Boolean = false) =
        VideoPlayer(input(file), loop = loop, audio = true, sink = sink)

    @Test
    fun `a queue plays through without the player ever stopping`() {
        Fixtures.assumeDecodeEnvironment()
        val songs = listOf(tone("one.flac", "1"), tone("two.flac", "0.8"), tone("three.flac", "1.2"))
        val sink = RecordingSink()
        player(songs[0], sink).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
            StateLog(p).use { log ->
                p.setNextSource(input(songs[1]))
                assertTrue(awaitTrue { p.nextSource == input(songs[1]) }, "it must be named as the next one")
                assertEquals(input(songs[0]), p.source, "and not as the one playing")

                assertTrue(awaitTrue { p.source == input(songs[1]) }, "the second song must play")
                assertNull(p.nextSource, "nothing is waiting any more")
                assertEquals("two.flac", p.tags["title"] ?: p.tags["TITLE"], "what is published is its own")
                assertEquals(800_000_000L, p.durationNanos)
                assertTrue(p.positionNanos() < 300_000_000L, "from its start, at ${p.positionNanos() / 1_000_000}ms")
                p.setNextSource(input(songs[2]))

                assertTrue(awaitTrue { p.source == input(songs[2]) }, "and the third")
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "to the end of the queue")
                val frame = checkNotNull(p.activeAudioFormat).bytesPerFrame
                assertEquals(3 * 44_100, sink.bytes.size / frame, "three seconds in all, with nothing added between them")
                assertEquals(1, sink.opens.get(), "through one line")
                assertEquals(0, sink.flushes.get())
                assertEquals(listOf(VideoPlayer.State.Playing, VideoPlayer.State.Ended), log.settled())
            }
            assertEquals(p.durationNanos, p.positionNanos(), "standing at the end of the last one")
        }
    }

    /** The queue of docs/guide/video-player.md, as it is written there. */
    @Test
    fun `the guide's queue plays every item that plays, once and in order`() {
        Fixtures.assumeDecodeEnvironment()
        val broken = dir.resolve("broken.flac").also { Files.writeString(it, "not a song\n".repeat(400)) }
        val queue = listOf(
            tone("a.flac", "0.4"), tone("b.flac", "0.3"), broken, dir.resolve("missing.flac"),
            tone("c.flac", "0.3", rate = 48_000), tone("d.flac", "0.3"),
        )
        val heard = CopyOnWriteArrayList<MediaInput>()
        player(queue[0], RecordingSink()).use { player ->
            var asked = 0
            var failureBefore: Throwable? = null

            fun handOver(at: Int) {
                if (at >= queue.size) return
                asked = at
                failureBefore = player.sourceFailure
                player.setNextSource(MediaInput.File(queue[at]))
            }

            fun onChange() {
                val failure = player.sourceFailure
                if (player.source == MediaInput.File(queue[asked])) {
                    handOver(asked + 1)
                } else if (failure != null && failure !== failureBefore) {
                    handOver(asked + 1)
                }
            }

            var count = -1L
            val until = System.nanoTime() + 10_000_000_000L
            while (player.state !is VideoPlayer.State.Ended && System.nanoTime() < until) {
                onChange()
                player.source.let { if (heard.lastOrNull() != it) heard += it }
                count = player.awaitChange(count, 50_000_000L)
            }
            assertIs<VideoPlayer.State.Ended>(player.state)
        }
        assertEquals(listOf(0, 1, 4, 5).map { MediaInput.File(queue[it]) }, heard.toList())
    }

    /** The other queue of the same page, built on setSource. */
    @Test
    fun `the guide's queue of switches goes past a file that will not play`() {
        Fixtures.assumeDecodeEnvironment()
        val broken = Files.write(dir.resolve("broken.flac"), ByteArray(4_096) { it.toByte() })
        val queue = listOf(tone("first.flac", "0.3"), broken, tone("last.flac", "0.3"))
        val started = mutableListOf<Path>()
        player(queue[0], RecordingSink()).use { player ->
            var index = 0
            var failureBefore: Throwable? = null

            fun play(at: Int) {
                index = at
                failureBefore = player.sourceFailure
                started.add(queue[at])
                player.setSource(MediaInput.File(queue[at]))
            }

            fun onChange() {
                val failure = player.sourceFailure
                val refused = failure != null && failure !== failureBefore
                val over = player.state is VideoPlayer.State.Ended && player.source == MediaInput.File(queue[index])
                if (over || refused) play((index + 1) % queue.size)
            }

            var seen = player.changeCount
            val until = System.nanoTime() + 20_000_000_000L
            while (started.size < 5 && System.nanoTime() < until) {
                onChange()
                seen = player.awaitChange(seen, 50_000_000L)
            }
        }
        assertEquals(listOf(queue[1], queue[2], queue[0], queue[1], queue[2]), started, "round and round, with the broken one asked for each time")
    }

    @Test
    fun `a file of another rate starts at the end without an opening in between`() {
        Fixtures.assumeDecodeEnvironment()
        val sink = RecordingSink()
        val next = tone("two.flac", "1", rate = 48_000)
        player(tone("one.flac", "1"), sink).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
            StateLog(p).use { log ->
                p.setNextSource(input(next))
                assertTrue(awaitTrue { p.source == input(next) }, "it must play, state=${p.state} failure=${p.sourceFailure}")
                assertTrue(awaitTrue { p.positionNanos() in 200_000_000L..900_000_000L }, "at ${p.positionNanos()}")
                assertEquals(48_000, p.activeAudioFormat?.sampleRate)
                assertEquals(2, sink.opens.get(), "on a line of its own shape")
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "to its end")
                assertEquals(listOf(VideoPlayer.State.Playing, VideoPlayer.State.Ended), log.settled())
            }
        }
    }

    @Test
    fun `a file that will not play is refused while there is still time`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "2")
        val text = dir.resolve("text.flac").also { Files.writeString(it, "not a song\n".repeat(400)) }
        player(one, RecordingSink()).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
            for (bad in listOf(dir.resolve("missing.flac"), text)) {
                val before = p.sourceFailure
                p.setNextSource(input(bad))
                assertTrue(awaitTrue(1_500) { p.sourceFailure !== before }, "the refusal must come now, not at the end")
                assertNull(p.nextSource, "and nothing is waiting")
                assertEquals(input(one), p.source)
                assertIs<VideoPlayer.State.Playing>(p.state)
            }
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "with nothing to go on to it ends")
        }
    }

    @Test
    fun `handed over after the end it plays at once`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", "1")
        player(tone("one.flac", "0.3"), RecordingSink()).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "state=${p.state}")
            p.setNextSource(input(two))
            assertTrue(awaitTrue { p.source == input(two) && p.state is VideoPlayer.State.Playing }, "state=${p.state}")
            assertNull(p.nextSource)
        }
    }

    @Test
    fun `looping outranks it for as long as it is on`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "0.5")
        val two = tone("two.flac", "1")
        val sink = RecordingSink()
        player(one, sink, loop = true).use { p ->
            p.setNextSource(input(two))
            assertTrue(awaitTrue { sink.flushes.get() >= 2 }, "the laps must turn")
            assertEquals(input(one), p.source)
            assertEquals(input(two), p.nextSource, "and it goes on waiting")
            p.loop = false
            assertTrue(awaitTrue { p.source == input(two) }, "then it is its turn")
        }
    }

    @Test
    fun `taken back it does not play`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "1")
        val two = tone("two.flac", "1")
        player(one, RecordingSink()).use { p ->
            p.setNextSource(input(two))
            assertTrue(awaitTrue { p.nextSource != null })
            p.setNextSource(null)
            assertTrue(awaitTrue { p.nextSource == null })
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "state=${p.state}")
            assertEquals(input(one), p.source)
        }
    }

    @Test
    fun `a switch drops what was to follow the old file and keeps what was asked for after it`() {
        Fixtures.assumeDecodeEnvironment()
        val (one, two, three, four) = listOf(tone("one.flac", "5"), tone("two.flac", "0.6"), tone("three.flac", "0.6"), tone("four.flac", "0.6"))
        player(one, RecordingSink()).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing })
            p.setNextSource(input(two))
            assertTrue(awaitTrue { p.nextSource == input(two) })

            p.setSource(input(dir.resolve("missing.flac")))
            assertTrue(awaitTrue { p.sourceFailure != null }, "a refused switch")
            assertEquals(input(two), p.nextSource, "changes nothing")

            p.setSource(input(three))
            assertTrue(awaitTrue { p.source == input(three) })
            assertNull(p.nextSource, "the one that was to follow the first is gone with it")

            p.setSource(input(one))
            p.setNextSource(input(four))
            assertTrue(awaitTrue { p.source == input(one) && p.nextSource == input(four) }, "asked for together, both stand")
            p.seek(4_700_000_000L)
            assertTrue(awaitTrue { p.source == input(four) }, "and it follows")
        }
    }

    /** [file] as a stream that answers nothing past its first [free] bytes until [gate] opens. */
    private class Gated(file: Path, private val gate: CountDownLatch, private val free: Long = 0) : MediaSource {
        val asked = CountDownLatch(1)
        val closes = AtomicLong()
        private val channel = FileChannel.open(file)
        override fun seek(position: Long): Long = position.also { channel.position(it) }
        override fun size(): Long = channel.size()
        override fun read(dst: ByteArray, offset: Int, length: Int): Int {
            if (channel.position() >= free) {
                asked.countDown()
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

    @Test
    fun `a file still opening at the end is waited for`() {
        Fixtures.assumeDecodeEnvironment()
        val gate = CountDownLatch(1)
        val slow = Gated(tone("two.flac", "1"), gate)
        val sink = RecordingSink()
        player(tone("one.flac", "0.5"), sink).use { p ->
            p.setNextSource(MediaInput.Stream(slow))
            assertTrue(awaitTrue { p.nextSource != null && p.state is VideoPlayer.State.Opening && p.source is MediaInput.File && sink.bytes.isNotEmpty() })
            assertTrue(awaitTrue { p.positionNanos() == 500_000_000L || p.positionNanos() > 400_000_000L }, "at the end of the first")
            gate.countDown()
            assertTrue(awaitTrue { p.source is MediaInput.Stream && p.state is VideoPlayer.State.Playing }, "state=${p.state}")
        }
        assertTrue(awaitTrue { slow.closes.get() >= 1 }, "and the stream is closed with the player")
    }

    /** The stream may never open, and the player is still the consumer's meanwhile. */
    @Test
    fun `a player waiting for a stalled file still does what it is told`() {
        Fixtures.assumeDecodeEnvironment()
        val one = tone("one.flac", "0.5")
        val two = tone("two.flac", "1")
        fun stalled() = Gated(two, CountDownLatch(1))
        player(one, RecordingSink()).use { p ->
            fun hold(stream: Gated) {
                p.setNextSource(MediaInput.Stream(stream))
                assertTrue(awaitTrue { p.nextSource is MediaInput.Stream && p.state is VideoPlayer.State.Opening }, "it must wait, state=${p.state}")
            }
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing })
            val first = stalled()
            hold(first)
            p.seek(0)
            assertTrue(awaitTrue(1_000) { p.state is VideoPlayer.State.Playing && p.positionNanos() < 400_000_000L }, "a seek goes back into the file, state=${p.state}")
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Opening }, "and it waits again at the end")
            p.setNextSource(null)
            assertTrue(awaitTrue(1_000) { p.state is VideoPlayer.State.Ended }, "taken back, this is the end, state=${p.state}")
            assertTrue(awaitTrue(1_000) { first.closes.get() >= 1 }, "and the stream is closed")

            hold(stalled())
            p.setSource(input(two))
            assertTrue(awaitTrue(2_000) { p.source == input(two) && p.state is VideoPlayer.State.Playing }, "a switch is made, state=${p.state}")
        }
    }

    @Test
    fun `a pause pressed while it waits holds the next file at its start`() {
        Fixtures.assumeDecodeEnvironment()
        val gate = CountDownLatch(1)
        player(tone("one.flac", "0.4"), RecordingSink()).use { p ->
            p.setNextSource(MediaInput.Stream(Gated(tone("two.flac", "2"), gate)))
            assertTrue(awaitTrue { p.nextSource != null && p.state is VideoPlayer.State.Opening && p.positionNanos() > 300_000_000L })
            p.pause()
            gate.countDown()
            assertTrue(awaitTrue { p.source is MediaInput.Stream && p.state is VideoPlayer.State.Paused }, "state=${p.state}")
            assertTrue(p.positionNanos() < 300_000_000L, "at ${p.positionNanos()}")
            p.resume()
            assertTrue(awaitTrue { p.positionNanos() > 500_000_000L }, "and it goes on from there")
        }
    }

    @Test
    fun `an end is never left standing with a file waiting`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", "2")
        for (nextFirst in listOf(false, true)) {
            player(tone("one$nextFirst.flac", "0.3"), RecordingSink()).use { p ->
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended })
                val missing = input(dir.resolve("missing.flac"))
                if (nextFirst) p.setNextSource(input(two)) else p.setSource(missing)
                if (nextFirst) p.setSource(missing) else p.setNextSource(input(two))
                assertTrue(awaitTrue(3_000) { p.source == input(two) && p.state is VideoPlayer.State.Playing }, "next first: $nextFirst, state=${p.state}")
            }
        }
    }

    /**
     * The sound side is inside a read of the next file when it is asked for it
     * back, and the close comes before it can answer. The file is still its to
     * close: freed from here, the read goes on in memory that is gone, which
     * takes the process down rather than the test.
     */
    @Test
    fun `a close over a file being taken back leaves it to the side reading it`() {
        Fixtures.assumeDecodeEnvironment()
        val two = Fixtures.generate(
            dir.resolve("noise.wav"), "-f", "lavfi", "-i", "anoisesrc=r=44100:d=8", "-c:a", "pcm_s16le",
        )
        val one = Fixtures.generate(
            dir.resolve("one.wav"), "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", "1", "-c:a", "pcm_s16le",
        )
        val gate = CountDownLatch(1)
        val stream = Gated(two, gate, free = 200_000)
        val sink = RecordingSink(bufferFrames = 44_100)
        val p = player(one, sink)
        p.setNextSource(MediaInput.Stream(stream))
        assertTrue(stream.asked.await(8, TimeUnit.SECONDS), "the sound side must be reading the next file")
        p.setNextSource(null)
        Thread.sleep(150)
        val began = System.nanoTime()
        p.close()
        assertTrue(awaitTrue(3_000) { p.state is VideoPlayer.State.Closed }, "state=${p.state}")
        assertTrue(System.nanoTime() - began < 4_000_000_000L)
        assertTrue(awaitTrue(2_000) { stream.closes.get() >= 1 }, "and the stream is closed")
    }

    @Test
    fun `a clock of the consumer's turns over with the file`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", "2")
        VideoPlayer(input(tone("one.flac", "1")), loop = false, audio = true, explicitClock = PlaybackClock(), sink = RecordingSink()).use { p ->
            p.setNextSource(input(two))
            assertTrue(awaitTrue { p.source == input(two) }, "state=${p.state}")
            assertTrue(p.positionNanos() < 400_000_000L, "at ${p.positionNanos() / 1_000_000}ms")
        }
    }

    @Test
    fun `a close does not wait for a next file that has stalled`() {
        Fixtures.assumeDecodeEnvironment()
        val stalled = Gated(tone("two.flac", "1"), CountDownLatch(1))
        val p = player(tone("one.flac", "3"), RecordingSink())
        p.setNextSource(MediaInput.Stream(stalled))
        assertTrue(stalled.asked.await(5, TimeUnit.SECONDS), "it must be opening")
        val began = System.nanoTime()
        p.close()
        assertTrue(awaitTrue(2_000) { p.state is VideoPlayer.State.Closed }, "state=${p.state}")
        assertTrue(System.nanoTime() - began < 2_500_000_000L, "within the close's own budget")
        assertTrue(awaitTrue(2_000) { stalled.closes.get() >= 1 }, "and the stream is closed")
    }

    private class NoDevice : PcmSink {
        override fun open(format: PcmFormat): Unit = throw IllegalStateException("no audio device")
        override fun write(data: ByteArray, offset: Int, length: Int) = Unit
        override fun stop() = Unit
        override fun start() = Unit
        override fun flush() = Unit
        override fun framePosition(): Long = 0
        override fun setVolume(volume: Float) = Unit
        override fun close() = Unit
    }

    @Test
    fun `without a device a queue still runs on the clock, and still refuses what is no song`() {
        Fixtures.assumeDecodeEnvironment()
        val two = tone("two.flac", "0.8")
        player(tone("one.flac", "0.6"), NoDevice()).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
            p.setNextSource(input(two))
            assertTrue(awaitTrue { p.source == input(two) }, "the second must follow")
            assertEquals(800_000_000L, p.durationNanos, "with its own length")
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended })

            p.setSource(input(dir.resolve("missing.flac")))
            assertTrue(awaitTrue { p.sourceFailure != null }, "a switch to nothing is refused here too")
            assertEquals(input(two), p.source)
        }
    }
}

/** The same with a picture, where the files meet at the end of the last frame. */
class NextSourceWithPictureTest {

    private val dir: Path = Files.createTempDirectory("skinema-next-picture")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private val frames = AtomicLong(0)
    private val clock = AudioClock(48_000) { frames.get() }
    private fun setMillis(ms: Long) = frames.set(ms * 48)
    private val first: Path = Path.of("first")
    private val second: Path = Path.of("second")

    private fun scripted(sources: Map<Path, FrameSource>, loop: Boolean = false) = VideoPlayer(
        MediaInput.File(first), loop, false, clock, null, 4, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
    ) { asked ->
        val path = (asked as ResolvedInput.File).path
        sources[path] ?: throw NoSuchFileException(path.toString())
    }

    @Test
    fun `the next picture follows the last frame once that has had its time`() {
        val one = ScriptedFrameSource(frameCount = 4, declaredDurationNanos = 400_000_000L)
        val two = ScriptedFrameSource(frameCount = 60)
        scripted(mapOf(first to one, second to two)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            p.setNextSource(MediaInput.File(second))
            assertTrue(awaitTrue { two.decodeCount.get() == 1 }, "it is opened ahead, as far as its first frame")
            StateLog(p).use { log ->
                var seen = -1L
                for (ms in longArrayOf(100, 200, 300)) {
                    setMillis(ms)
                    assertTrue(awaitTrue { p.acquireFrame()?.let { seen = it.ptsNanos }; seen == ms * 1_000_000L }, "the frame at ${ms}ms, saw $seen")
                }
                Thread.sleep(100)
                assertEquals(MediaInput.File(first), p.source, "the last frame is still being shown")
                assertFalse(one.closed.get())

                setMillis(400)
                assertTrue(awaitTrue { p.source == MediaInput.File(second) }, "then the next file")
                assertTrue(awaitTrue { p.acquireFrame()?.let { seen = it.ptsNanos }; seen == 0L }, "from its first frame, saw $seen")
                assertTrue(one.closed.get(), "with the old one closed")
                assertEquals(0, two.seekCount.get(), "and nothing decoded twice")
                assertEquals(listOf<VideoPlayer.State>(VideoPlayer.State.Playing), log.settled(), "the state never left Playing")
            }
        }
        assertTrue(two.closed.get())
    }

    @Test
    fun `a paused seek past the end holds there and goes on when resumed`() {
        val one = ScriptedFrameSource(frameCount = 4, declaredDurationNanos = 400_000_000L)
        val two = ScriptedFrameSource(frameCount = 60)
        scripted(mapOf(first to one, second to two)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            p.setNextSource(MediaInput.File(second))
            p.pause()
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Paused && p.nextSource != null })
            p.seek(5_000_000_000L)
            Thread.sleep(200)
            assertIs<VideoPlayer.State.Paused>(p.state, "a pause is not lifted by reaching the end")
            assertEquals(MediaInput.File(first), p.source)
            p.resume()
            assertTrue(awaitTrue { p.source == MediaInput.File(second) }, "state=${p.state}")
        }
    }

    @Test
    fun `a file that is dropped or outlived is closed`() {
        val one = ScriptedFrameSource(frameCount = 60)
        val two = ScriptedFrameSource(frameCount = 60)
        scripted(mapOf(first to one, second to two)).use { p ->
            p.setNextSource(MediaInput.File(second))
            assertTrue(awaitTrue { two.decodeCount.get() == 1 })
            p.setNextSource(null)
            assertTrue(awaitTrue { two.closed.get() }, "taken back, it is closed")
        }
    }

    private fun clip(name: String, seconds: String, colour: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "color=c=$colour:size=64x48:rate=20",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100",
        "-t", seconds, "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac",
    )

    @Test
    fun `clips with sound follow each other on one line`() {
        Fixtures.assumeDecodeEnvironment()
        val one = clip("one.mkv", "1", "red")
        val two = clip("two.mkv", "1", "blue")
        val sink = RecordingSink()
        VideoPlayer(MediaInput.File(one), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            p.setNextSource(MediaInput.File(two))
            assertTrue(awaitTrue { p.nextSource != null })
            StateLog(p).use { log ->
                var blue: VideoPlayer.FrameSlot? = null
                assertTrue(awaitTrue { p.acquireFrame()?.takeIf { (it.rgba[2].toInt() and 0xFF) > 200 }?.let { blue = it } != null }, "the second clip's picture")
                assertTrue(assertNotNull(blue).ptsNanos < 200_000_000L)
                assertEquals(MediaInput.File(two), p.source)
                assertEquals(1, p.audioTracks.size)
                assertTrue(awaitTrue { p.positionNanos() in 300_000_000L..900_000_000L }, "its time runs, at ${p.positionNanos()}")
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "state=${p.state}")
                assertEquals(1, sink.opens.get(), "one line for both")
                assertEquals(listOf(VideoPlayer.State.Playing, VideoPlayer.State.Ended), log.settled())
            }
        }
    }
}

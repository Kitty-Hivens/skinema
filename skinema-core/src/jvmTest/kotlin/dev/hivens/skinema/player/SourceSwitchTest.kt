package dev.hivens.skinema.player

import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.audio.FakePcmSink
import dev.hivens.skinema.audio.PacedPcmSink
import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.audio.PcmSink
import dev.hivens.skinema.core.AudioClock
import dev.hivens.skinema.libav.FrameSource
import dev.hivens.skinema.libav.FrameSources
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.LibavException
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.MediaSource
import dev.hivens.skinema.libav.ResolvedInput
import dev.hivens.skinema.libav.VideoDecoder
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Another file on the same player.
 *
 * A queue was one player per item before this, and the cost was not the
 * allocation: a new player opens its own device and its own threads, knows
 * nothing of the volume, rate or looping set on the last one, and shows a gap
 * where one has gone and the next has not opened yet. Everything here is proven
 * over [ScriptedFrameSource] and a hand-driven clock, so no file and no device
 * are involved in the decision.
 */
class SourceSwitchTest {

    private val frames = AtomicLong(0)
    private val clock = AudioClock(48_000) { frames.get() }

    /** DAC frames for a media time, at the 48 kHz test rate. */
    private fun framesFor(ms: Long): Long = ms * 48

    private val first: Path = Path.of("first")
    private val second: Path = Path.of("second")
    private val missing: Path = Path.of("missing")

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun player(sources: Map<Path, FrameSource>, loop: Boolean = false) = VideoPlayer(
        MediaInput.File(first), loop, false, clock, null, 4, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
    ) { asked ->
        val path = (asked as ResolvedInput.File).path
        sources[path] ?: throw NoSuchFileException(path.toString())
    }

    @Test
    fun `a switch plays the next file on the same player`() {
        val one = ScriptedFrameSource(frameCount = 60)
        val two = ScriptedFrameSource(frameCount = 60)
        player(mapOf(first to one, second to two)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            frames.set(framesFor(200))
            assertTrue(awaitTrue { one.maxStartedIndex.get() >= 2 }, "the first file must be playing")

            p.setSource(MediaInput.File(second))
            assertTrue(awaitTrue { p.source == MediaInput.File(second) }, "the switch must take, source=${p.source}")
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "and it must run on, state=${p.state}")
            assertNull(p.sourceFailure, "nothing was refused")
            assertTrue(one.closed.get(), "the file that left must be closed")
            var seen = -1L
            assertTrue(
                awaitTrue { p.acquireFrame()?.let { seen = it.ptsNanos }; seen == 0L },
                "the new file must be on screen from its start, saw ${seen}ns",
            )
            assertTrue(p.positionNanos() < 100_000_000L, "on its own timeline, at ${p.positionNanos()}ns")
        }
    }

    /**
     * The refusal a queue is built on: one unreadable item must cost that item,
     * not the player and the rest of the queue behind it.
     */
    @Test
    fun `a file that will not open leaves the one playing alone`() {
        val one = ScriptedFrameSource(frameCount = 60)
        player(mapOf(first to one)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")

            p.setSource(MediaInput.File(missing))
            assertTrue(awaitTrue { p.sourceFailure != null }, "the refusal must be reported")
            assertIs<NoSuchFileException>(p.sourceFailure, "with the cause the open gave")
            assertEquals(MediaInput.File(first), p.source, "and the file playing must not change")
            assertIs<VideoPlayer.State.Playing>(p.state, "nor may the player stop")
            assertFalse(one.closed.get(), "the file playing must not be closed under it")

            frames.set(framesFor(400))
            assertTrue(awaitTrue { one.maxStartedIndex.get() >= 4 }, "and it must carry on playing")
        }
    }

    /**
     * The refusal that comes after the open: a file that opens and then cannot
     * give its first frame. It used to be decoded after the sound had switched
     * and the old file had closed, so it failed the whole player, and the file
     * it opened was never closed.
     */
    @Test
    fun `a file that opens and refuses its first frame leaves the one playing alone`() {
        val one = ScriptedFrameSource(frameCount = 60)
        val two = ScriptedFrameSource(frameCount = 60, failAt = 0)
        player(mapOf(first to one, second to two)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")

            p.setSource(MediaInput.File(second))
            assertTrue(awaitTrue { p.sourceFailure != null }, "the refusal must be reported, state=${p.state}")
            assertIs<IllegalStateException>(p.sourceFailure, "with the cause the first frame gave")
            assertEquals(MediaInput.File(first), p.source, "and the file playing must not change")
            assertIs<VideoPlayer.State.Playing>(p.state, "nor may the player stop")
            assertFalse(one.closed.get(), "the file playing must not be closed under it")
            assertTrue(two.closed.get(), "the file that was refused must be closed, not leaked")

            frames.set(framesFor(400))
            assertTrue(awaitTrue { one.maxStartedIndex.get() >= 4 }, "and the first file must carry on playing")
        }
    }

    /** The same for a paused player, which must stay paused on its own picture. */
    @Test
    fun `a paused player refused at the first frame stays paused on its own file`() {
        val one = ScriptedFrameSource(frameCount = 60)
        val two = ScriptedFrameSource(frameCount = 60, failAt = 0)
        player(mapOf(first to one, second to two)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            p.pause()
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Paused }, "the pause must land")

            p.setSource(MediaInput.File(second))
            assertTrue(awaitTrue { p.sourceFailure != null }, "the refusal must be reported")
            assertEquals(MediaInput.File(first), p.source)
            assertIs<VideoPlayer.State.Paused>(p.state, "the pause must survive a refused switch")
            assertTrue(two.closed.get(), "the refused file must be closed")
        }
    }

    @Test
    fun `a switch revives a player that has ended`() {
        val one = ScriptedFrameSource(frameCount = 4)
        val two = ScriptedFrameSource(frameCount = 60)
        player(mapOf(first to one, second to two)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            frames.set(framesFor(300))
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "the first file must end")

            p.setSource(MediaInput.File(second))
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "the next file must play, state=${p.state}")
            assertEquals(MediaInput.File(second), p.source)
            var seen = -1L
            assertTrue(
                awaitTrue { p.acquireFrame()?.let { seen = it.ptsNanos }; seen == 0L },
                "from its first frame, saw ${seen}ns",
            )
        }
    }

    /**
     * A pause the consumer asked for outlives the switch, the way it outlives
     * everything else. The picture is still up, because a paused player showing
     * nothing is what a poster frame exists to prevent.
     */
    @Test
    fun `a paused player takes the switch and holds on the first frame`() {
        val one = ScriptedFrameSource(frameCount = 60)
        val two = ScriptedFrameSource(frameCount = 60)
        player(mapOf(first to one, second to two)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            p.pause()
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Paused }, "the pause must land")

            p.setSource(MediaInput.File(second))
            // The source names the new file a moment before the switch settles,
            // so the state is read once it has.
            assertTrue(
                awaitTrue { p.source == MediaInput.File(second) && p.state !is VideoPlayer.State.Opening },
                "the switch must take and settle",
            )
            assertIs<VideoPlayer.State.Paused>(p.state, "and it must stay paused")
            var seen = -1L
            assertTrue(
                awaitTrue { p.acquireFrame()?.let { seen = it.ptsNanos }; seen == 0L },
                "the first frame of the new file must be up, saw ${seen}ns",
            )
            Thread.sleep(150)
            assertEquals(0, two.maxStartedIndex.get(), "a paused player must not decode past its poster")
        }
    }

    /**
     * The switch is asked for while the decoder is somewhere else entirely: a
     * looping file at the end of its lap, waiting out the tail before it turns.
     * The wait is where a queue's "next" press lands whenever the file is short,
     * and it must not cost a lap.
     */
    @Test
    fun `a switch asked for at the end of a lap is taken instead of the wrap`() {
        val one = ScriptedFrameSource(frameCount = 4, declaredDurationNanos = 1_000_000_000L)
        val two = ScriptedFrameSource(frameCount = 60)
        player(mapOf(first to one, second to two), loop = true).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            // Stepped for the reason LoopToggleTest gives at the same point: a
            // clock that lands on the last frame's pts while the pacer is still
            // writing that playhead lets the lap turn early, and the wait this
            // test needs to be inside never happens.
            var seen = -1L
            for (ms in longArrayOf(100, 200, 300)) {
                frames.set(framesFor(ms))
                assertTrue(
                    awaitTrue { p.acquireFrame()?.let { seen = it.ptsNanos }; seen == ms * 1_000_000L },
                    "the frame at ${ms}ms must present, saw ${seen}ns",
                )
            }
            Thread.sleep(200)
            assertEquals(0, one.seekCount.get(), "the wrap must still be waiting the tail out")

            p.setSource(MediaInput.File(second))
            assertTrue(awaitTrue { p.source == MediaInput.File(second) }, "the switch must take from inside the wait")
            assertEquals(0, one.seekCount.get(), "and the lap must not have turned on the way out")
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
        }
    }
}

/**
 * The half a scripted source cannot answer: the sound, the device and the
 * metadata that only a container carries.
 */
class SourceSwitchAudioTest {

    private val dir: Path = Files.createTempDirectory("skinema-source-switch")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun awaitTrue(deadlineMs: Long = 15_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    /**
     * A device that takes its time to open, which is what makes the player's
     * wait for the audio side observable at all.
     *
     * The audio side publishes the new file's tracks after it has opened the
     * line for them, so on a device that opens instantly the window in which
     * the old file's tracks still stand is a few microseconds wide and a player
     * that never waited would win the race nearly every time. A line that takes
     * a moment is not a contrivance either: a real one does.
     */
    private class SlowOpenSink(private val delayMs: Long) : PcmSink {
        val inner = FakePcmSink()

        override fun open(format: PcmFormat) {
            Thread.sleep(delayMs)
            inner.open(format)
        }

        override fun write(data: ByteArray, offset: Int, length: Int) = inner.write(data, offset, length)
        override fun stop() = inner.stop()
        override fun start() = inner.start()
        override fun flush() = inner.flush()
        override fun framePosition(): Long = inner.framePosition()
        override fun setVolume(volume: Float) = inner.setVolume(volume)
        override fun close() = inner.close()
    }

    private fun sounded(name: String, seconds: String, tracks: Int, rate: Int = 44_100): Path {
        val args = mutableListOf(
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=$rate",
            "-t", seconds, "-map", "0:v",
        )
        repeat(tracks) { args += listOf("-map", "1:a") }
        args += listOf("-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-c:a", "aac")
        return Fixtures.generate(dir.resolve(name), *args.toTypedArray())
    }

    /**
     * What the sink counts is the point: the same object, opened again for the
     * new file rather than closed and replaced. A consumer's sink is a device,
     * a socket or a server connection, and taking it away and handing back
     * another one between two items of a queue is the thing a second player
     * would have done.
     */
    @Test
    fun `the sound follows the switch through the sink the player was given`() {
        Fixtures.assumeDecodeEnvironment()
        val one = sounded("one.mkv", "2", tracks = 1)
        // Another rate, because a file the line is already open for never
        // reaches the open this sink is slow in.
        val two = sounded("two.mkv", "1", tracks = 2, rate = 48_000)
        val slow = SlowOpenSink(delayMs = 300)
        val sink = slow.inner
        VideoPlayer(MediaInput.File(one), loop = false, audio = true, sink = slow).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null && p.audioTracks.size == 1 }, "the first file must play")
            val opensBefore = sink.opens
            val bytesBefore = sink.totalBytes

            p.setSource(MediaInput.File(two))
            // Settled facts only. Whether the file is still running when this
            // looks is not one of them: the sink takes every write the moment
            // it is offered, so a one-second file can be through the device
            // between two polls, and a state assertion here would be a race the
            // slowest runner loses. What the switch owes is that it happened.
            assertTrue(
                awaitTrue { p.source == MediaInput.File(two) && p.state !is VideoPlayer.State.Opening },
                "the switch must take and settle, source=${p.source} state=${p.state}",
            )
            assertTrue(p.state !is VideoPlayer.State.Failed, "and it must not have failed: ${p.state}")
            assertEquals(0, sink.closes, "the sink the player was given must survive the switch")
            assertTrue(sink.opens > opensBefore, "the line is reopened for the new file's rate")
            // Read the moment the switch settles, not awaited: the player holds
            // the state back until the audio side has changed files, and
            // without that wait these would still be the last file's.
            assertEquals(2, p.audioTracks.size, "the new file's tracks must be published with it")
            assertTrue(
                awaitTrue { sink.totalBytes > bytesBefore },
                "and its sound must reach the same sink",
            )
        }
    }

    /**
     * A silent item in the middle of a queue, and the file after it.
     *
     * The audio side has no decoder for a file with no audio stream, and what
     * it must NOT do about that is end: ending closes the sink the consumer
     * lent the player, and the sound would then be gone for every later item as
     * well. Playing the second half of this test is what proves the thread and
     * the device survived the silent one.
     */
    @Test
    fun `a file with no sound in it does not take the sound away from the next one`() {
        Fixtures.assumeDecodeEnvironment()
        val sounded = sounded("sounded.mkv", "2", tracks = 1)
        val silent = Fixtures.generate(
            dir.resolve("silent.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10", "-t", "2",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast",
        )
        val sink = FakePcmSink()
        // A device that has played nothing yet, and the whole scenario turns on
        // it: left to report everything written as played, this sink drains a
        // two-second file in milliseconds, the audio side reaches the end of the
        // track before the switch and hands the timeline to the wall there. The
        // silent file would then inherit a clock that was already right, and
        // what happens at the switch itself would be unobservable.
        sink.positionFrames.set(0)
        VideoPlayer(MediaInput.File(sounded), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null && p.audioTracks.size == 1 }, "the first file must play")

            p.setSource(MediaInput.File(silent))
            assertTrue(
                awaitTrue { p.source == MediaInput.File(silent) && p.state !is VideoPlayer.State.Opening },
                "the silent file must be taken, state=${p.state}",
            )
            assertTrue(p.state !is VideoPlayer.State.Failed, "and it must not have failed: ${p.state}")
            assertTrue(p.audioTracks.isEmpty(), "with nothing to select from")
            assertEquals(0, sink.closes, "and the sink must not be taken away with the sound")
            assertTrue(
                awaitTrue { p.positionNanos() > 300_000_000L },
                "its picture must run on the wall clock, at ${p.positionNanos() / 1_000_000}ms",
            )

            val bytesWhileSilent = sink.totalBytes
            p.setSource(MediaInput.File(sounded))
            assertTrue(awaitTrue { p.source == MediaInput.File(sounded) }, "the file after it must be taken too")
            assertTrue(awaitTrue { p.audioTracks.size == 1 }, "its track must come back")
            assertTrue(
                awaitTrue { sink.totalBytes > bytesWhileSilent },
                "and its sound must reach the sink the silent file did not close",
            )
        }
    }

    /**
     * B3 on a real decoder rather than a script: an AV1 file that opens under
     * REQUIRE and is refused at its first packet, which is what a GPU without
     * AV1 decode does to it. Reached here without a device by opening FFmpeg's
     * own AV1 decoder as a device would pick it, with none behind it.
     */
    @Test
    fun `a file REQUIRE refuses at its first frame is skipped rather than failing the player`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeAv1Fixture()
        val one = Fixtures.generate(
            dir.resolve("one.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10", "-t", "3",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast",
        )
        val refused = Fixtures.av1(dir.resolve("refused.mp4"))
        val player = VideoPlayer(
            MediaInput.File(one), false, false, null, null, 1, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
        ) { input ->
            val path = (input as ResolvedInput.File).path
            if (path == refused) VideoDecoder.openWithoutDevice(path, HwAccel.REQUIRE, "av1") else FrameSources.open(path)
        }
        player.use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "the first file must play")

            p.setSource(MediaInput.File(refused))
            assertTrue(awaitTrue { p.sourceFailure != null }, "the refusal must be reported, state=${p.state}")
            assertIs<LibavException>(p.sourceFailure)
            assertEquals(MediaInput.File(one), p.source, "the file playing must not change")
            assertTrue(p.state !is VideoPlayer.State.Failed, "and the player must not fail: ${p.state}")
            val before = p.positionNanos()
            assertTrue(awaitTrue { p.positionNanos() > before + 200_000_000L }, "the first file must carry on")
        }
    }

    /** The same switch with no picture anywhere: a queue of music. */
    @Test
    fun `a frameless player takes the next file and republishes its duration`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val one = Fixtures.generate(
            dir.resolve("one.mp3"),
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", "1", "-c:a", "libmp3lame",
        )
        val two = Fixtures.generate(
            dir.resolve("two.mp3"),
            "-f", "lavfi", "-i", "sine=frequency=660:sample_rate=44100", "-t", "3", "-c:a", "libmp3lame",
        )
        // Held, or this sink is through the first file before anyone looks.
        val sink = FakePcmSink().apply { positionFrames.set(0) }
        VideoPlayer(MediaInput.File(one), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(
                awaitTrue { p.state is VideoPlayer.State.Playing && p.durationNanos != null },
                "the first file must play, state=${p.state}",
            )
            assertEquals(1_000L, p.durationNanos!! / 100_000_000 * 100, "one second to start with")

            p.setSource(MediaInput.File(two))
            assertTrue(awaitTrue { p.source == MediaInput.File(two) }, "the switch must take")
            assertEquals(0, sink.closes, "the sink must survive it here too")
            assertEquals(
                3_000L,
                p.durationNanos!! / 100_000_000 * 100,
                "the new file's duration must be published with the switch",
            )
        }
    }

    private fun tone(name: String, seconds: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", seconds, "-c:a", "libmp3lame",
    )

    /**
     * The refusal a queue of music is built on. What each file is refused for
     * differs, and what the player owes does not: the one playing plays on.
     */
    private fun refusedWhileSoundPlays(wanted: Path, describe: (Throwable) -> Unit = {}) {
        val one = tone("playing.mp3", "4")
        val next = tone("next.mp3", "1")
        val sink = PacedPcmSink(bufferFrames = 4_410)
        VideoPlayer(MediaInput.File(one), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(awaitTrue { p.positionNanos() > 200_000_000L }, "the first file must play")

            p.setSource(MediaInput.File(wanted))
            assertTrue(awaitTrue(3_000) { p.sourceFailure != null }, "the refusal must be reported, state=${p.state} source=${p.source}")
            describe(p.sourceFailure!!)
            assertEquals(MediaInput.File(one), p.source, "the file playing must not change")
            assertIs<VideoPlayer.State.Playing>(p.state, "nor may the player stop")
            assertEquals(4_000L, p.durationNanos!! / 100_000_000 * 100, "and it is still that file's duration")
            val at = p.positionNanos()
            assertTrue(at > 200_000_000L, "its position must not go back, at ${at / 1_000_000}ms")
            assertTrue(awaitTrue(3_000) { p.positionNanos() > at + 500_000_000L }, "it must carry on, at ${p.positionNanos() / 1_000_000}ms")

            p.setSource(MediaInput.File(next))
            assertTrue(awaitTrue { p.source == MediaInput.File(next) }, "and the file after the refused one is taken")
            assertNull(p.sourceFailure, "with nothing left of the refusal")
        }
    }

    @Test
    fun `a missing file leaves the sound that is playing alone`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        refusedWhileSoundPlays(dir.resolve("missing.mp3")) { assertTrue("missing.mp3" in it.message.orEmpty(), "names the file: $it") }
    }

    @Test
    fun `a file that is no media leaves the sound that is playing alone`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val text = dir.resolve("text.mp3").also { Files.writeString(it, "not a song\n".repeat(400)) }
        refusedWhileSoundPlays(text)
    }

    @Test
    fun `a file with a picture and no sound leaves the sound that is playing alone`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val silent = Fixtures.generate(
            dir.resolve("mute.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10", "-t", "1",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast",
        )
        refusedWhileSoundPlays(silent)
    }

    @Test
    fun `a refused file leaves a player with sound alone standing at its end`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val one = tone("short.mp3", "1")
        VideoPlayer(MediaInput.File(one), loop = false, audio = true, sink = FakePcmSink()).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Ended }, "the file must end first")
            p.setSource(MediaInput.File(dir.resolve("missing.mp3")))
            assertTrue(awaitTrue(3_000) { p.sourceFailure != null }, "the refusal must be reported, state=${p.state}")
            assertIs<VideoPlayer.State.Ended>(p.state, "an end stays an end")
            assertEquals(p.durationNanos, p.positionNanos(), "standing on the duration")
        }
    }

    /**
     * The file opens and the line will not take it. By then the old line is
     * gone, so what the player owes is the old file back on a line of its own.
     */
    @Test
    fun `a line that refuses the next file goes back to the sound that was playing`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val one = tone("playing.mp3", "4")
        val other = Fixtures.generate(
            dir.resolve("other.mp3"),
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "1", "-c:a", "libmp3lame",
        )
        val paced = PacedPcmSink(bufferFrames = 4_410)
        val sink = object : PcmSink by paced {
            override fun open(format: PcmFormat) {
                require(format.sampleRate == 44_100) { "this line takes 44100 alone" }
                paced.open(format)
            }
        }
        VideoPlayer(MediaInput.File(one), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(awaitTrue { p.positionNanos() > 200_000_000L }, "the first file must play")
            p.setSource(MediaInput.File(other))
            assertTrue(awaitTrue(3_000) { p.sourceFailure != null }, "the refusal must be reported, state=${p.state}")
            assertEquals(MediaInput.File(one), p.source, "the file playing must not change")
            val at = p.positionNanos()
            assertTrue(at in 200_000_000L..2_000_000_000L, "its position must hold, at ${at / 1_000_000}ms")
            val written = paced.framePosition()
            assertTrue(awaitTrue(3_000) { p.positionNanos() > at + 500_000_000L }, "it must carry on, at ${p.positionNanos() / 1_000_000}ms")
            assertTrue(awaitTrue(3_000) { paced.framePosition() > written }, "with its sound reaching the line")
        }
    }

    /**
     * The switch waits for the sound side with no limit, so a stream that has
     * stalled must not hold a close: nothing else knows of it yet to break it.
     */
    @Test
    fun `a close breaks a stalled live stream the sound is still opening`() = closedWhileOpening(seekable = false)

    /** Letting go of one that can seek waits for its readers, and the reader is what has stalled. */
    @Test
    fun `a close breaks a stalled seekable stream the sound is still opening`() = closedWhileOpening(seekable = true)

    private fun closedWhileOpening(seekable: Boolean) {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val asked = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val stalled = object : MediaSource {
            override fun seek(position: Long): Long = if (seekable) position else -1
            override fun read(dst: ByteArray, offset: Int, length: Int): Int {
                asked.countDown()
                closed.await()
                return -1
            }
            override fun close() = closed.countDown()
        }
        val p = VideoPlayer(MediaInput.File(tone("playing.mp3", "4")), loop = false, audio = true, sink = PacedPcmSink(bufferFrames = 4_410))
        try {
            assertTrue(awaitTrue { p.positionNanos() > 200_000_000L }, "the first file must play")
            p.setSource(MediaInput.Stream(stalled))
            assertTrue(asked.await(5, TimeUnit.SECONDS), "the sound must be reading the stream")
            val began = System.nanoTime()
            p.close()
            assertTrue(closed.await(2, TimeUnit.SECONDS), "the stream must be closed")
            assertTrue(awaitTrue(2_000) { p.state is VideoPlayer.State.Closed }, "and the player gone, state=${p.state}")
            assertTrue(System.nanoTime() - began < 3_000_000_000L, "within the close's own budget")
        } finally {
            closed.countDown()
            p.close()
        }
    }

    @Test
    fun `a picture's sound goes on through the open line when the shape is the same`() {
        Fixtures.assumeDecodeEnvironment()
        val one = sounded("one.mkv", "3", tracks = 1)
        val two = sounded("two.mkv", "2", tracks = 2)
        val sink = FakePcmSink()
        VideoPlayer(MediaInput.File(one), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null && p.audioTracks.size == 1 }, "the first file must play")
            val before = sink.totalBytes
            p.setSource(MediaInput.File(two))
            assertTrue(
                awaitTrue { p.source == MediaInput.File(two) && p.state !is VideoPlayer.State.Opening },
                "the switch must take, state=${p.state}",
            )
            assertEquals(2, p.audioTracks.size, "the new file's tracks must be published")
            assertTrue(awaitTrue { sink.totalBytes > before }, "its sound must reach the line")
            assertEquals(1, sink.opens, "which was never reopened")
        }
    }

    /**
     * The next song in a queue, both ways it is reached: over one still
     * playing, and after one that has ended. The device takes a moment to open,
     * as a real one does, and none of that moment may be heard.
     */
    @Test
    fun `the next song starts without the line being reopened`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val songs = listOf(tone("one.mp3", "4"), tone("two.mp3", "1"), tone("three.mp3", "2"))
        val paced = PacedPcmSink(bufferFrames = 8_820)
        val opens = AtomicInteger()
        val sink = object : PcmSink by paced {
            override fun open(format: PcmFormat) {
                opens.incrementAndGet()
                paced.open(format)
            }
        }
        VideoPlayer(MediaInput.File(songs[0]), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(awaitTrue { p.positionNanos() > 500_000_000L }, "the first song must play")

            p.setSource(MediaInput.File(songs[1]))
            assertTrue(awaitTrue { p.source == MediaInput.File(songs[1]) && p.state is VideoPlayer.State.Playing }, "state=${p.state}")
            assertTrue(p.positionNanos() < 400_000_000L, "from its start, at ${p.positionNanos() / 1_000_000}ms")
            assertTrue(awaitTrue(5_000) { p.state is VideoPlayer.State.Ended }, "and to its end, state=${p.state}")

            val played = paced.framePosition()
            p.setSource(MediaInput.File(songs[2]))
            assertTrue(awaitTrue(3_000) { p.positionNanos() in 300_000_000L..900_000_000L }, "at ${p.positionNanos() / 1_000_000}ms")
            assertTrue(paced.framePosition() > played, "with its sound on the same line")
            assertEquals(1, opens.get(), "one line for the whole queue")
        }
    }
}

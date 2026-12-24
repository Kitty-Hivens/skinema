package dev.hivens.skinema.player

import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.audio.FakePcmSink
import dev.hivens.skinema.audio.PacedPcmSink
import dev.hivens.skinema.audio.PcmSink
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.NoVideoStreamException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A file with nothing to show, on a machine with nothing to play it through.
 *
 * The constructor documents both halves of the degrade -- audio-only files
 * play frameless, and machines without an audio device fall back to silent
 * wall-clock playback -- and the two were asked as one question: frameless
 * was entered only where the pipeline had resolved a clock, which it cannot
 * do when no line will open. An audio-only file on such a machine failed
 * outright, with no duration and a position of zero.
 */
class FramelessPlaybackTest {

    private val dir: Path = Files.createTempDirectory("skinema-frameless")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    /** A machine with no sound card: the line refuses to open. */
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

    private fun awaitTrue(deadlineMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun audioOnly(name: String, seconds: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", seconds, "-c:a", "libmp3lame",
    )

    @Test
    fun `an audio-only file without a device still runs its lifecycle`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        VideoPlayer(MediaInput.File(audioOnly("nodevice.mp3", "2")), loop = false, audio = true, sink = NoDevice()).use { player ->
            assertTrue(
                awaitTrue(5_000) { player.state is VideoPlayer.State.Playing },
                "a device that will not open must degrade, not fail: ${player.state}",
            )
            assertEquals(2_000_000_000L, player.durationNanos?.let { it / 100_000_000 * 100_000_000 })
            assertNull(player.acquireFrame(), "there is nothing to show")

            // The wall clock is the only thing moving here; it has to move.
            assertTrue(
                awaitTrue(3_000) { player.positionNanos() > 500_000_000L },
                "the timeline stood at ${player.positionNanos() / 1_000_000}ms",
            )
            assertTrue(
                awaitTrue(6_000) { player.state is VideoPlayer.State.Ended },
                "it must end where the file does, state=${player.state}",
            )
            assertEquals(player.durationNanos, player.positionNanos(), "and rest on the duration")
        }
    }

    @Test
    fun `a looping audio-only file without a device comes round instead of spinning`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        VideoPlayer(MediaInput.File(audioOnly("looping.mp3", "1")), loop = true, audio = true, sink = NoDevice()).use { player ->
            assertTrue(awaitTrue(5_000) { player.state is VideoPlayer.State.Playing }, "must start")
            // Past the end of one lap and into the next: a level test on a
            // flag nothing clears fired ten times a second and pinned the
            // position near zero instead.
            assertTrue(
                awaitTrue(4_000) { player.positionNanos() > 300_000_000L },
                "the first lap must actually play, at ${player.positionNanos() / 1_000_000}ms",
            )
            assertTrue(
                awaitTrue(4_000) { player.positionNanos() < 200_000_000L },
                "the lap must come round, stuck at ${player.positionNanos() / 1_000_000}ms",
            )
            assertIs<VideoPlayer.State.Playing>(player.state, "and keep playing")
        }
    }

    /**
     * The frameless lap reads the same flag as the framed one, and its consumer
     * is a music player, where repeat is a button rather than a decision taken
     * when the file was opened.
     */
    @Test
    fun `a looping audio-only file stops coming round when the flag goes off`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        VideoPlayer(MediaInput.File(audioOnly("toggle.mp3", "1")), loop = true, audio = true, sink = NoDevice()).use { player ->
            assertTrue(awaitTrue(5_000) { player.state is VideoPlayer.State.Playing }, "must start")
            assertTrue(
                awaitTrue(4_000) { player.positionNanos() > 300_000_000L },
                "a lap must be running before the flag moves, at ${player.positionNanos() / 1_000_000}ms",
            )
            player.loop = false
            assertTrue(
                awaitTrue(8_000) { player.state is VideoPlayer.State.Ended },
                "the lap that was running must be the last one, state=${player.state}",
            )
        }
    }

    /**
     * A frameless lap that cannot be measured has to end rather than turn.
     *
     * Both marks go at once here: an audio side that never opened a stream
     * sets its ended flag together with the flag saying it is gone, and with
     * no track there is no duration to fall back on either. The lap then reads
     * as finished on every pass, and looping on that answer wrapped to zero
     * ten times a second for as long as the file stayed open -- the position
     * pinned there, the state still reporting Playing, and nothing to tell a
     * consumer anything was wrong.
     *
     * The pair is reached through the frame-source seam rather than a fixture.
     * What has to exist is a container this build can neither show nor play,
     * and the seam states that in one line where a file would have to lean on
     * a codec no build is promised to lack.
     */
    @Test
    fun `a looping frameless lap with nothing to measure ends instead of spinning`() {
        Fixtures.assumeDecodeEnvironment()
        // Video only, so the audio side finds no stream and never gets a
        // duration; the seam then takes the picture away as well.
        val noSound = Fixtures.generate(
            dir.resolve("nosound.mp4"),
            "-f", "lavfi", "-i", "color=c=black:s=32x32:r=5", "-t", "1",
            "-c:v", "libx264", "-preset", "ultrafast",
        )
        VideoPlayer(
            MediaInput.File(noSound), true, true, null, NoDevice(), 1, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
        ) { throw NoVideoStreamException("nothing this player can show") }.use { player ->
            assertTrue(
                awaitTrue(5_000) { player.state is VideoPlayer.State.Ended },
                "a lap with nothing to measure must end rather than turn, state=${player.state}",
            )
        }
    }

    /**
     * A line in real time whose flush takes a while, which is where a seek
     * reaches the audio thread: until it returns, that thread still says what
     * was true before the seek. A real line answers too soon to hold the
     * window open on purpose, and too late to close it.
     */
    private class SlowFlush(private val inner: PacedPcmSink = PacedPcmSink(bufferFrames = 4_410)) : PcmSink by inner {
        override fun flush() {
            Thread.sleep(150)
            inner.flush()
        }
    }

    @Test
    fun `a seek brings an audio-only player back from its end`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        VideoPlayer(MediaInput.File(audioOnly("revive.mp3", "1")), loop = false, audio = true, sink = SlowFlush()).use { player ->
            assertTrue(awaitTrue(8_000) { player.state is VideoPlayer.State.Ended }, "must end first, state=${player.state}")

            player.seek(0)
            assertTrue(
                awaitTrue(3_000) { player.state is VideoPlayer.State.Playing && player.positionNanos() in 200_000_000L..800_000_000L },
                "the seek must start it again, state=${player.state} at ${player.positionNanos() / 1_000_000}ms",
            )
            assertTrue(awaitTrue(5_000) { player.state is VideoPlayer.State.Ended }, "and it ends again, state=${player.state}")
            assertEquals(player.durationNanos, player.positionNanos(), "on the duration")
        }
    }

    @Test
    fun `an audio-only lap is turned once`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val flushes = AtomicInteger()
        val paced = PacedPcmSink(bufferFrames = 4_410)
        val sink = object : PcmSink by paced {
            override fun flush() {
                flushes.incrementAndGet()
                // Longer than the loop goes without looking, or nothing looks.
                Thread.sleep(1_300)
                paced.flush()
            }
        }
        VideoPlayer(MediaInput.File(audioOnly("lap.mp3", "1")), loop = true, audio = true, sink = sink).use { player ->
            assertTrue(awaitTrue(5_000) { flushes.get() == 1 }, "the first lap must turn")
            // The next one is a second away, so anything flushed before that turned the same lap again.
            assertTrue(awaitTrue(3_000) { player.positionNanos() in 300_000_000L..700_000_000L }, "the second lap must play")
            assertEquals(1, flushes.get(), "the lap was turned again before the sound had taken the first turn")
        }
    }

    /**
     * The end of a song is what a queue hands the next one over on, so how late
     * the player says it is silence. The device is held a moment after a press,
     * which puts the end right after the loop has gone back to sleep: found by
     * the fallback poll instead of the wake, it is most of a second late.
     */
    @Test
    fun `the end of the sound is reported when it comes`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libmp3lame")
        val sink = FakePcmSink().apply { positionFrames.set(0) }
        VideoPlayer(MediaInput.File(audioOnly("prompt.mp3", "1")), loop = false, audio = true, sink = sink).use { player ->
            assertTrue(awaitTrue(5_000) { player.state is VideoPlayer.State.Playing && sink.totalBytes > 0 }, "must start")
            player.setRate(1f)
            Thread.sleep(100)
            val playedOut = System.nanoTime()
            sink.positionFrames.set(1_000_000)
            assertTrue(awaitTrue(5_000) { player.state is VideoPlayer.State.Ended }, "must end, state=${player.state}")
            val late = (System.nanoTime() - playedOut) / 1_000_000
            assertTrue(late < 450, "the end came ${late}ms after the sound did")
        }
    }
}

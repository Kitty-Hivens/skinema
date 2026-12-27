package dev.hivens.skinema.player

import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.audio.FakePcmSink
import dev.hivens.skinema.core.PlaybackClock
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Time and sound start with the first picture, however long a decoder takes to
 * give it. The source here holds that picture back for as long as a test likes.
 */
class StartWithPictureTest {

    private val dir: Path = Files.createTempDirectory("skinema-start-with-picture")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun tone(): Path = Fixtures.generate(
        dir.resolve("tone.flac"),
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "5", "-c:a", "flac",
    )

    private fun withSound(source: ScriptedFrameSource, sink: FakePcmSink) = VideoPlayer(
        MediaInput.File(tone()), false, true, null, sink, 1, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
    ) { source }

    @Test
    fun `time stands until the first picture is there`() {
        val source = ScriptedFrameSource(frameCount = 60)
        val held = source.blockAt(0)
        VideoPlayer(
            MediaInput.File(Path.of("scripted")), false, false, PlaybackClock(), null, 1, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
        ) { source }.use { p ->
            try {
                assertTrue(awaitTrue { source.maxStartedIndex.get() == 0 }, "the first picture must be asked for")
                Thread.sleep(400)
                assertIs<VideoPlayer.State.Opening>(p.state)
                assertEquals(0L, p.positionNanos(), "there is nothing on screen for time to run under")

                val released = System.nanoTime()
                held.countDown()
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
                assertTrue(awaitTrue { p.acquireFrame() != null }, "the picture must reach the screen")
                val position = p.positionNanos()
                val since = System.nanoTime() - released
                assertTrue(position <= since, "time ran for $position ns in the $since ns there was a picture")
            } finally {
                held.countDown()
            }
        }
    }

    @Test
    fun `the sound waits for the first picture`() {
        Fixtures.assumeDecodeEnvironment()
        val sink = FakePcmSink()
        val source = ScriptedFrameSource(frameCount = 60)
        val held = source.blockAt(0)
        withSound(source, sink).use { p ->
            try {
                assertTrue(awaitTrue { sink.opens == 1 && sink.stopped }, "the line must open and hold")
                Thread.sleep(400)
                assertEquals(0, sink.totalBytes, "nothing may be heard ahead of the picture")

                held.countDown()
                assertTrue(awaitTrue { sink.totalBytes > 0 }, "the sound must start with it, state=${p.state}")
                assertEquals(0, sink.writesWhileStopped, "and only once the line runs")
            } finally {
                held.countDown()
            }
        }
    }

    @Test
    fun `a picture that never comes does not keep the sound`() {
        Fixtures.assumeDecodeEnvironment()
        val sink = FakePcmSink()
        withSound(ScriptedFrameSource(frameCount = 0), sink).use { p ->
            assertTrue(awaitTrue { sink.totalBytes > 0 }, "a video stream with no pictures still has its sound, state=${p.state}")
        }
    }
}

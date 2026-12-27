package dev.hivens.skinema.player

import dev.hivens.skinema.audio.PacedPcmSink
import dev.hivens.skinema.audio.RecordingSink
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.MediaSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The player over a picture and a sound that come from two places, as a video service offers them. */
class ApartInputTest {

    private val dir: Path = Files.createTempDirectory("skinema-apart-test")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private class MemorySource(private val data: ByteArray, private val seeks: Boolean = true) : MediaSource {
        private var pos = 0
        val closes = AtomicInteger()
        override fun read(dst: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(length, data.size - pos)
            System.arraycopy(data, pos, dst, offset, n)
            pos += n
            return n
        }

        override fun seek(position: Long): Long = if (seeks && position in 0..data.size) position.also { pos = it.toInt() } else -1L
        override fun size(): Long = data.size.toLong()
        override fun close() {
            closes.incrementAndGet()
        }
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    /** Ten frames a second with a keyframe every ten, and a silent track of its own with [silence]. */
    private fun picture(name: String, seconds: Int = 6, silence: Boolean = false): Path = Fixtures.generate(
        dir.resolve("$name.mkv"),
        *listOfNotNull(
            listOf("-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10"),
            listOf("-f", "lavfi", "-i", "anullsrc=sample_rate=48000:channel_layout=mono", "-c:a", "flac").takeIf { silence },
            listOf("-t", "$seconds", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-g", "10"),
        ).flatten().toTypedArray(),
    )

    private fun sound(name: String, seconds: Int = 6): Path = Fixtures.generate(
        dir.resolve("$name.flac"), "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000", "-t", "$seconds", "-c:a", "flac",
    )

    private fun file(path: Path) = MediaInput.File(path)
    private fun stream(path: Path, seeks: Boolean = true) = MemorySource(Files.readAllBytes(path), seeks)

    @Test
    fun `the picture of one plays to the sound of the other, whatever else either holds`() {
        Fixtures.assumeDecodeEnvironment()
        val sink = RecordingSink()
        VideoPlayer(MediaInput.Apart(file(picture("mute", silence = true)), file(sound("tone"))), loop = false, audio = true, sink = sink).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "a picture must arrive, state=${p.state}")
            assertEquals(1, p.audioTracks.size, "the silent track beside the picture is not offered")
            val before = p.positionNanos()
            Thread.sleep(600)
            val moved = p.positionNanos() - before
            assertTrue(moved in 300_000_000L..900_000_000L, "the clock must run on the sound: moved $moved")
            assertTrue(sink.bytes.any { it.toInt() != 0 }, "what is heard is the tone and not the silence")
        }
    }

    @Test
    fun `a seek takes both there, and the end of both ends it`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.Apart(file(picture("seeks")), file(sound("seeks"))), loop = false, audio = true, sink = PacedPcmSink(4_800), startPaused = true).use { p ->
            assertTrue(awaitTrue { p.state == VideoPlayer.State.Paused }, "state=${p.state}")
            p.seek(5_000_000_000L)
            assertTrue(awaitTrue { p.acquireFrame()?.ptsNanos == 5_000_000_000L }, "the picture lands on its frame")
            p.resume()
            assertTrue(awaitTrue { p.positionNanos() > 5_300_000_000L }, "it plays on from there, at ${p.positionNanos()}")
            var shown = 0L
            assertTrue(awaitTrue { p.acquireFrame()?.let { shown = it.ptsNanos } != null }, "with its picture")
            assertTrue(abs(shown - p.positionNanos()) < 300_000_000L, "a frame of $shown at ${p.positionNanos()}")
            assertTrue(awaitTrue { p.state == VideoPlayer.State.Ended }, "state=${p.state}")
        }
    }

    @Test
    fun `it turns its lap`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.Apart(file(picture("laps", seconds = 1)), file(sound("laps", seconds = 1))), loop = true, audio = true, sink = PacedPcmSink(4_800)).use { p ->
            assertTrue(awaitTrue { p.positionNanos() > 600_000_000L }, "the first lap must play")
            assertTrue(awaitTrue { p.positionNanos() < 400_000_000L }, "the lap must turn, position=${p.positionNanos()}")
            assertEquals(VideoPlayer.State.Playing, p.state)
        }
    }

    @Test
    fun `two streams are read each through its own, and both are closed when it leaves them`() {
        Fixtures.assumeDecodeEnvironment()
        val seen = stream(picture("streams"))
        val heard = stream(sound("streams"))
        val apart = MediaInput.Apart(MediaInput.Stream(seen), MediaInput.Stream(heard))
        VideoPlayer(apart, loop = false, audio = true, sink = PacedPcmSink(4_800)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null && p.positionNanos() > 200_000_000L }, "state=${p.state}")
            assertTrue(p.seekable)
            p.setNextSource(apart)
            assertTrue(awaitTrue { p.sourceFailure != null }, "streams play once, so it is refused as the one to follow itself")
            assertEquals(0, seen.closes.get() + heard.closes.get(), "and it plays on")
            val whole = file(picture("after", silence = true))
            p.setSource(whole)
            assertTrue(awaitTrue { p.source == whole }, "failure=${p.sourceFailure}")
            assertTrue(awaitTrue { seen.closes.get() == 1 && heard.closes.get() == 1 }, "closed ${seen.closes} and ${heard.closes} times")
        }
        assertEquals(listOf(1, 1), listOf(seen.closes.get(), heard.closes.get()))
    }

    @Test
    fun `a player goes from a whole file to one that comes apart and back`() {
        Fixtures.assumeDecodeEnvironment()
        val whole = file(picture("whole", silence = true))
        val apart = MediaInput.Apart(file(picture("part")), file(sound("part")))
        VideoPlayer(whole, loop = false, audio = true, sink = PacedPcmSink(4_800)).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null })
            for (next in listOf(apart, whole)) {
                p.setSource(next)
                assertTrue(awaitTrue { p.source == next && p.state == VideoPlayer.State.Playing }, "state=${p.state} failure=${p.sourceFailure}")
                assertTrue(awaitTrue { p.acquireFrame() != null }, "its picture arrives")
            }
            assertNull(p.sourceFailure)
        }
    }

    @Test
    fun `a stream that reads forward only is refused by name, and nothing is left open`() {
        Fixtures.assumeDecodeEnvironment()
        val seen = stream(picture("live"), seeks = false)
        val heard = stream(sound("live"))
        VideoPlayer(MediaInput.Apart(MediaInput.Stream(seen), MediaInput.Stream(heard)), audio = true, sink = PacedPcmSink(4_800)).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Failed }, "state=${p.state}")
            assertTrue("forward only" in assertNotNull(assertIs<VideoPlayer.State.Failed>(p.state).cause.message))
        }
        assertEquals(listOf(1, 1), listOf(seen.closes.get(), heard.closes.get()))
    }

    @Test
    fun `a part is one input, and one stream is not both`() {
        val a = file(Path.of("a"))
        val b = file(Path.of("b"))
        assertFailsWith<IllegalArgumentException> { MediaInput.Apart(MediaInput.Apart(a, b), b) }
        assertFailsWith<IllegalArgumentException> { MediaInput.Apart(a, MediaInput.Apart(a, b)) }
        val stream = MediaInput.Stream(MemorySource(ByteArray(0)))
        assertFailsWith<IllegalArgumentException> { MediaInput.Apart(stream, stream) }
    }
}

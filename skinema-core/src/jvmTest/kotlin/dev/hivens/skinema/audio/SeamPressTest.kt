package dev.hivens.skinema.audio

import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.ResolvedInput
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A press made while the last of a file plays out with the next one's samples
 * behind it on the line. The audio thread is inside a write then, and by the
 * time it hears the press the device has gone on into the next file.
 */
class SeamPressTest {

    private val dir: Path = Files.createTempDirectory("skinema-seam-press")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(2)
        }
        return condition()
    }

    private fun tone(name: String): ResolvedInput.File = ResolvedInput.File(
        Fixtures.generate(
            dir.resolve(name), "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=44100", "-t", "1", "-c:a", "pcm_s16le",
        ),
    )

    @Test
    fun `a seek made before the seam is performed on the file it was made in`() {
        Fixtures.assumeDecodeEnvironment()
        val sink = BoundedPcmSink(capacityFrames = 4_410)
        val pipe = AudioPipeline(tone("one.wav"), sink)
        try {
            val clock = assertNotNull(pipe.clockFuture.get(5, TimeUnit.SECONDS), "a tone must open with sound")
            pipe.setNext(assertNotNull(prepareSound(tone("two.wav"))))

            // To a thousand frames before the seam, with the line full behind it.
            while (sink.framePosition() < 43_100) {
                assertTrue(awaitTrue { sink.writerParked }, "the writer must be waiting for room")
                sink.consume(minOf(441L, 43_100 - sink.framePosition()))
            }
            assertTrue(awaitTrue { sink.writerParked })
            assertEquals(0, pipe.advances, "the first file is still the one heard")

            pipe.seek(200_000_000L)
            pipe.videoLanded()
            // The device goes on past the seam before the write lets go.
            sink.consume(3_000)

            assertTrue(awaitTrue { pipe.pendingSeeks.get() == 0 }, "the seek must be performed")
            assertEquals(0, pipe.advances, "it was made in the first file, and there it stays")
            assertEquals(1, sink.flushes, "what the line held of either file is dropped")
            // To the sample below, which is 23 microseconds long.
            assertTrue(clock.mediaNanos() in 199_970_000L..210_000_000L, "at ${clock.mediaNanos() / 1_000} us")

            // From there the first file plays to its end, and the next follows.
            val from = sink.framePosition()
            while (pipe.advances == 0) {
                assertTrue(awaitTrue { sink.writerParked || pipe.advances > 0 }, "the line must be fed again")
                sink.consume(100)
            }
            val heard = sink.framePosition() - from
            // The device may be told to play on by up to what the line holds
            // before the thread behind it says where it is.
            assertTrue(heard in 35_280L..35_280L + 4_410L, "eight tenths of a second were left of it, heard $heard frames")
        } finally {
            sink.release()
            pipe.close()
        }
    }
}

package dev.hivens.skinema.player

import dev.hivens.skinema.audio.PacedPcmSink
import dev.hivens.skinema.audio.PcmSink
import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.MediaSource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The player over transport streams joined end to end, whose times start over at every join. */
class RestartedTimesPlaybackTest {

    private val dir: Path = Files.createTempDirectory("skinema-restarted-playback")

    @BeforeTest
    fun gate() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
    }

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    /** A second of picture in [size], with a sound beside it or without. */
    private fun part(size: String, sound: Boolean): Path = Fixtures.generate(
        dir.resolve("$size-$sound.ts"),
        *listOfNotNull(
            listOf("-f", "lavfi", "-i", "testsrc2=size=$size:rate=25:duration=1"),
            listOf("-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=1", "-c:a", "aac").takeIf { sound },
            listOf("-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p", "-g", "25", "-bf", "2", "-f", "mpegts"),
        ).flatten().toTypedArray(),
    )

    /** Four seconds, small and large pictures by turns. */
    private fun joined(sound: Boolean): Path {
        val file = dir.resolve("joined-$sound.ts")
        val parts = listOf(part("64x48", sound), part("128x96", sound))
        Files.newOutputStream(file).use { out -> repeat(2) { parts.forEach { Files.copy(it, out) } } }
        return file
    }

    private class Shown(val ptsNanos: Long, val width: Int, val behindNanos: Long)

    /** Takes pictures as a window does until [done], or for ten seconds. */
    private fun watch(p: VideoPlayer, done: (List<Shown>) -> Boolean): List<Shown> {
        val shown = ArrayList<Shown>()
        val deadline = System.nanoTime() + 10_000_000_000L
        while (System.nanoTime() < deadline && !done(shown)) {
            p.acquireFrame()?.let { shown += Shown(it.ptsNanos, it.width, p.positionNanos() - it.ptsNanos) }
            Thread.sleep(4)
        }
        return shown
    }

    private fun assertPlaysThrough(sound: Boolean, sink: PcmSink?) {
        VideoPlayer(MediaInput.File(joined(sound)), loop = false, audio = sound, sink = sink).use { p ->
            val shown = watch(p) { p.state == VideoPlayer.State.Ended }
            assertEquals(VideoPlayer.State.Ended, p.state)
            for ((second, width) in listOf(64, 128, 64, 128).withIndex()) {
                // By the size and not only by the time, so a second is known for the one it is.
                // A few are enough: raced through, a second is over in less than two of them.
                val there = shown.count { it.width == width && it.ptsNanos / 1_000_000 in second * 1_000L + 80 * second..second * 1_000L + 960 }
                assertTrue(there >= 4, "$there pictures of second $second: ${shown.map { "${it.ptsNanos / 1_000_000}/${it.width}" }}")
            }
            assertTrue(shown.zipWithNext().all { (a, b) -> b.ptsNanos > a.ptsNanos }, "time only goes ahead")
            assertTrue(shown.drop(2).all { abs(it.behindNanos) < 800_000_000L }, "with the clock: ${shown.map { it.behindNanos / 1_000_000 }}")
            assertTrue(abs(p.positionNanos() - 4_050_000_000L) < 150_000_000L, "ends at ${p.positionNanos()}")
            assertTrue(abs((p.durationNanos ?: 0L) - 4_050_000_000L) < 150_000_000L, "is ${p.durationNanos} long")
        }
    }

    @Test
    fun `every part is shown for as long as it lasts, with the sound`() = assertPlaysThrough(sound = true, PacedPcmSink(4_800))

    @Test
    fun `every part is shown for as long as it lasts, without one`() = assertPlaysThrough(sound = false, null)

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

    /** A stream is not looked over at the open, so its length is known by the time it was heard. */
    @Test
    fun `a stream of sound alone ends where its last part does`() {
        val one = Files.readAllBytes(
            Fixtures.generate(
                dir.resolve("sound.ts"),
                "-f", "lavfi", "-i", "sine=f=440:sample_rate=48000:duration=1", "-c:a", "aac", "-f", "mpegts",
            ),
        )
        VideoPlayer(MediaInput.Stream(BytesSource(one + one + one)), loop = false, audio = true, sink = PacedPcmSink(4_800)).use { p ->
            watch(p) { p.state == VideoPlayer.State.Ended }
            assertEquals(VideoPlayer.State.Ended, p.state)
            assertTrue(abs((p.durationNanos ?: 0L) - 3_050_000_000L) < 100_000_000L, "is ${p.durationNanos} long")
            assertTrue(abs(p.positionNanos() - 3_050_000_000L) < 100_000_000L, "ends at ${p.positionNanos()}")
        }
    }

    @Test
    fun `a lap goes back to the first part, and a seek to the one it names`() {
        VideoPlayer(MediaInput.File(joined(sound = true)), loop = true, audio = true, sink = PacedPcmSink(4_800)).use { p ->
            assertTrue(watch(p) { it.isNotEmpty() }.isNotEmpty())
            p.seek(3_500_000_000L)
            val landed = watch(p) { it.any { s -> s.ptsNanos >= 3_500_000_000L } }.last()
            assertEquals(128, landed.width, "3.5 s is in a part of large pictures")
            val turned = watch(p) { it.any { s -> s.ptsNanos in 200_000_000L..900_000_000L } }.last()
            assertEquals(64, turned.width, "the lap starts with small ones")
            p.seek(2_500_000_000L)
            val back = watch(p) { it.any { s -> s.ptsNanos in 2_500_000_000L..2_900_000_000L } }.last()
            assertEquals(64, back.width, "2.5 s is in the second part of small ones")
        }
    }
}

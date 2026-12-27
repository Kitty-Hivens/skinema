package dev.hivens.skinema.player

import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.MediaSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a player says of an input that gives nothing, that breaks, and that it is closed in the middle of. */
class BrokenInputTest {

    private val dir: Path = Files.createTempDirectory("skinema-broken-input")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    /** The bytes of a file, up to [stopsAt], where a read throws [raises] or, with none, stands until the close. */
    private class Source(
        private val data: ByteArray,
        private val canSeek: Boolean = false,
        private val stopsAt: Int = Int.MAX_VALUE,
        private val raises: Throwable? = null,
    ) : MediaSource {
        private var pos = 0
        private val closed = CountDownLatch(1)

        @Volatile
        var standing = false
            private set

        override fun read(dst: ByteArray, offset: Int, length: Int): Int {
            if (pos >= stopsAt) {
                raises?.let { throw it }
                standing = true
                closed.await()
                throw IOException("closed under a read")
            }
            val n = minOf(length, data.size - pos, stopsAt - pos)
            if (n <= 0) return -1
            System.arraycopy(data, pos, dst, offset, n)
            pos += n
            return n
        }

        override fun seek(position: Long): Long = if (canSeek) position.also { pos = it.toInt() } else -1L
        override fun size(): Long = if (canSeek) data.size.toLong() else -1L
        override fun close() = closed.countDown()
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    private fun clip(name: String, vararg more: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=25", "-t", "4", "-pix_fmt", "yuv420p",
        "-c:v", "libx264", "-preset", "ultrafast", "-g", "25", *more,
    )

    /**
     * An mp4 with its index behind its pictures, on a source that cannot go
     * back for them: the index is read, and names nothing that is still to
     * come. It read as a file that had been watched to its end.
     */
    @Test
    fun `a file that opens and gives no picture fails, and is refused after another`() {
        Fixtures.assumeDecodeEnvironment()
        val behind = Files.readAllBytes(clip("behind.mp4"))
        for (startPaused in listOf(false, true)) {
            VideoPlayer(MediaInput.Stream(Source(behind)), loop = true, startPaused = startPaused).use { p ->
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Failed }, "startPaused=$startPaused: ${p.state}")
            }
        }
        val good = MediaInput.File(clip("good.mkv"))
        VideoPlayer(good, loop = true).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing })
            p.setSource(MediaInput.Stream(Source(behind)))
            assertTrue(awaitTrue { p.sourceFailure != null }, "a switch to it must be refused, state=${p.state}")
            assertEquals<MediaInput>(good, p.source)
            assertIs<VideoPlayer.State.Playing>(p.state)
        }
        VideoPlayer(good, loop = true).use { p ->
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing })
            p.setNextSource(MediaInput.Stream(Source(behind)))
            assertTrue(awaitTrue { p.sourceFailure != null && p.nextSource == null }, "and so must handing it over")
        }
    }

    /** At the first byte, where the open stands, and part way, where the play does. */
    @Test
    fun `a player closed over a read that stands says it was closed`() {
        Fixtures.assumeDecodeEnvironment()
        val data = Files.readAllBytes(clip("stalls.mkv"))
        assertTrue(data.size > 200_000, "the fixture must outlast what an open reads, it is ${data.size} bytes")
        for (canSeek in listOf(true, false)) {
            for (stopsAt in listOf(0, data.size / 2)) {
                val source = Source(data, canSeek, stopsAt)
                val p = VideoPlayer(MediaInput.Stream(source), loop = false)
                assertTrue(awaitTrue { source.standing }, "canSeek=$canSeek stopsAt=$stopsAt: the read must get there")
                p.close()
                assertTrue(awaitTrue { p.state is VideoPlayer.State.Closed }, "canSeek=$canSeek stopsAt=$stopsAt: ${p.state}")
            }
        }
    }

    @Test
    fun `a source that throws is what the failure names`() {
        Fixtures.assumeDecodeEnvironment()
        val data = Files.readAllBytes(clip("throws.mkv", "-f", "matroska"))
        for (canSeek in listOf(true, false)) {
            for (audio in listOf(true, false)) {
                for (stopsAt in listOf(0, 3_000, data.size / 2)) {
                    val raised = IOException("404")
                    VideoPlayer(
                        MediaInput.Stream(Source(data, canSeek, stopsAt, raised)), loop = false, audio = audio, volume = 0f,
                    ).use { p ->
                        val where = "canSeek=$canSeek audio=$audio stopsAt=$stopsAt"
                        assertTrue(awaitTrue { p.state is VideoPlayer.State.Failed }, "$where: ${p.state}")
                        val cause = assertNotNull(p.state as? VideoPlayer.State.Failed).cause
                        assertTrue(generateSequence(cause) { it.cause }.any { it === raised }, "$where: $cause")
                    }
                }
            }
        }
    }
}

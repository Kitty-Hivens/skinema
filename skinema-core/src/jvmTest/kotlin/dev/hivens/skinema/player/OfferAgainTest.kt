package dev.hivens.skinema.player

import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One reader of a player's frames taking over from another. A frame is handed
 * out once, so on a player that stands still the second reader has nothing to
 * show unless it asks for what the first one took.
 */
class OfferAgainTest {

    private val dir: Path = Files.createTempDirectory("skinema-offer-again")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun red(name: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "color=c=red:size=64x64:rate=10", "-t", "10",
        "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
    )

    private fun awaitTrue(deadlineMs: Long = 15_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun assertRed(rgba: ByteArray, what: String) {
        assertEquals(64 * 64 * 4, rgba.size, "$what must be a whole RGBA picture")
        val at = (32 * 64 + 32) * 4
        val (r, g, b, a) = List(4) { rgba[at + it].toInt() and 0xFF }
        assertTrue(r > 200 && g < 50 && b < 50 && a == 255, "$what must be opaque red, got ($r, $g, $b, $a)")
    }

    @Test
    fun `a paused player gives its picture to a second reader that asks for it`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.File(red("poster.mp4")), startPaused = true).use { player ->
            var poster: VideoPlayer.FrameSlot? = null
            assertTrue(awaitTrue { player.acquireFrame()?.also { poster = it } != null }, "no poster, state ${player.state}")
            assertTrue(awaitTrue { player.state is VideoPlayer.State.Paused }, "state ${player.state}")
            val at = poster!!.ptsNanos
            assertNull(player.acquireFrame(), "a frame is handed out once")

            val changes = player.changeCount
            player.offerAgain()
            val again = assertNotNull(player.acquireFrame(), "the picture on screen was asked for again")
            assertEquals(at, again.ptsNanos)
            assertRed(again.rgba, "the picture handed out again")
            assertNull(player.acquireFrame(), "asked for once, handed out once")
            assertEquals(changes, player.changeCount, "nothing has changed, so nobody else is to be woken")
        }
    }

    /** The first reader drew from planes and the second wants RGBA: the slot is the same one, and the promise is the call's. */
    @Test
    fun `a picture taken in planes comes again as RGBA to a reader of RGBA`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.File(red("planes.mp4")), loop = false).use { player ->
            assertTrue(awaitTrue { player.acquireFramePlanes()?.planes != null }, "no frame arrived in planes, state ${player.state}")
            player.pause()
            assertTrue(awaitTrue { player.state is VideoPlayer.State.Paused }, "state ${player.state}")
            // Whatever was published before the pause landed is taken first, so
            // that what comes next can only be the frame taken before.
            var last: VideoPlayer.FrameSlot? = null
            val settled = System.currentTimeMillis() + 300
            while (System.currentTimeMillis() < settled) {
                player.acquireFramePlanes()?.let { last = it }
                Thread.sleep(10)
            }
            player.offerAgain()
            val inPlanes = assertNotNull(player.acquireFramePlanes(), "the picture on screen was asked for again")
            assertNotNull(inPlanes.planes, "to a reader of planes it comes as it was taken")
            last?.let { assertEquals(it.ptsNanos, inPlanes.ptsNanos) }

            player.offerAgain()
            val rgba = assertNotNull(player.acquireFrame())
            assertNull(rgba.planes, "acquireFrame hands out RGBA and says so")
            assertRed(rgba.rgba, "the same picture as RGBA")
        }
    }

    @Test
    fun `asking before anything was taken neither invents a frame nor repeats the first`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.File(red("early.mp4")), startPaused = true).use { player ->
            player.offerAgain()
            assertTrue(awaitTrue { player.acquireFrame() != null }, "no poster, state ${player.state}")
            assertNull(player.acquireFrame(), "the poster was new, and is handed out once")
        }
    }
}

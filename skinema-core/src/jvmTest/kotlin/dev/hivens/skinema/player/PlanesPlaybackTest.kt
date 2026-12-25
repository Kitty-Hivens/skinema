package dev.hivens.skinema.player

import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.YuvPlanes
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Frames taken from a player in the planes they were decoded into, and the
 * way back: a reader that asks for RGBA gets RGBA from its first call, whatever
 * the player was making until then.
 *
 * A solid colour is the picture, so that "is this the frame" is a question
 * about one pixel whichever way the frame came.
 */
class PlanesPlaybackTest {

    private val dir: Path = Files.createTempDirectory("skinema-planes-player")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun red(name: String, pixFmt: String = "yuv420p"): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "color=c=red:size=64x64:rate=10", "-t", "10",
        "-pix_fmt", pixFmt, "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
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

    /**
     * Takes frames as planes until one arrives that is in them. The first few
     * were decoded before the player had been asked for anything, and those
     * are RGBA.
     */
    private fun firstInPlanes(player: VideoPlayer): VideoPlayer.FrameSlot {
        var found: VideoPlayer.FrameSlot? = null
        assertTrue(
            awaitTrue { player.acquireFramePlanes()?.takeIf { it.planes != null }?.also { found = it } != null },
            "no frame arrived in planes, state ${player.state}",
        )
        return found!!
    }

    @Test
    fun `a reader that asks for planes gets the picture in them`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.File(red("planes.mp4")), loop = false).use { player ->
            val slot = firstInPlanes(player)
            val planes = assertNotNull(slot.planes)
            assertEquals(64 to 64, slot.width to slot.height)
            assertEquals(YuvPlanes.byteCount(64, 64), slot.rgba.size, "the slot holds the planes and nothing more")

            val rgba = ByteArray(64 * 64 * 4)
            planes.toRgba(slot.width, slot.height, slot.rgba, rgba)
            assertRed(rgba, "the planes, converted")

            // And it stays that way: a stream of frames, not one.
            var more = 0
            assertTrue(
                awaitTrue {
                    player.acquireFramePlanes()?.let {
                        assertNotNull(it.planes, "frame at ${it.ptsNanos} came back as RGBA to a reader of planes")
                        more++
                    }
                    more >= 3
                },
                "only $more more frames arrived, state ${player.state}",
            )
        }
    }

    /**
     * The promise [VideoPlayer.acquireFrame] makes is RGBA, and a frame decoded
     * a moment earlier for a reader of planes is still waiting in the mailbox
     * when the reader changes its mind. That frame is converted on the way
     * out, so the caller never sees planes it did not ask for.
     */
    @Test
    fun `a reader that goes back to RGBA gets RGBA from its first call`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.File(red("back.mp4")), loop = false).use { player ->
            val seenAt = firstInPlanes(player).ptsNanos
            // Left unread until the player is three frames on. Whatever the
            // mailbox holds by then was decoded for a reader of planes, since
            // nothing has told the player otherwise yet.
            assertTrue(
                awaitTrue { player.positionNanos() >= seenAt + 300_000_000L },
                "playback stopped at ${player.positionNanos()}, state ${player.state}",
            )

            val first = assertNotNull(player.acquireFrame(), "a newer frame was published while nobody read")
            assertNull(first.planes, "acquireFrame hands out RGBA and says so")
            assertRed(first.rgba, "the frame that was waiting in planes")
            assertEquals(1, player.lateConversions, "that frame was in planes, and was converted on its way out")

            // The frames already decoded when the reader changed its mind come
            // the same way. Then the decoder is making RGBA, and it stops.
            fun take(count: Int) {
                var taken = 0
                assertTrue(
                    awaitTrue {
                        player.acquireFrame()?.let {
                            assertNull(it.planes, "frame at ${it.ptsNanos} came back in planes to a reader of RGBA")
                            assertRed(it.rgba, "the frame at ${it.ptsNanos}")
                            taken++
                        }
                        taken >= count
                    },
                    "only $taken of $count frames arrived, state ${player.state}",
                )
            }
            take(6)
            val settled = player.lateConversions
            take(6)
            assertEquals(settled, player.lateConversions, "frames decoded for a reader of RGBA must arrive as RGBA")
        }
    }

    /**
     * The other side of the same count, and the one that would go unnoticed:
     * a player that made planes for a reader who never asked would still hand
     * out the right picture, converted late, at several times the cost.
     */
    @Test
    fun `a reader that only ever asked for RGBA is never served through the late conversion`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.File(red("rgba.mp4")), loop = false).use { player ->
            var frames = 0
            assertTrue(
                awaitTrue {
                    player.acquireFrame()?.let {
                        assertNull(it.planes)
                        assertRed(it.rgba, "the frame at ${it.ptsNanos}")
                        frames++
                    }
                    frames >= 8
                },
                "only $frames frames arrived, state ${player.state}",
            )
            assertEquals(0, player.lateConversions)
        }
    }

    /** 4:4:4 has no planes this path knows, so asking for planes changes nothing about what arrives. */
    @Test
    fun `a picture that cannot stay in planes arrives as RGBA to a reader of planes`() {
        Fixtures.assumeDecodeEnvironment()
        VideoPlayer(MediaInput.File(red("full-chroma.mkv", pixFmt = "yuv444p")), loop = false).use { player ->
            var frames = 0
            assertTrue(
                awaitTrue {
                    player.acquireFramePlanes()?.let {
                        assertNull(it.planes, "a 4:4:4 picture was handed out as 4:2:0 planes")
                        assertRed(it.rgba, "the frame at ${it.ptsNanos}")
                        frames++
                    }
                    frames >= 5
                },
                "only $frames frames arrived, state ${player.state}",
            )
        }
    }
}

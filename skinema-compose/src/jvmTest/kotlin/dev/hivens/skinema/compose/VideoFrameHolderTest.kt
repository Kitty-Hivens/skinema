package dev.hivens.skinema.compose

import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The desktop holder between a real player and whoever draws: it takes a
 * frame in planes where the picture allows it and as RGBA where not, and
 * answers for the frame the same way from both.
 *
 * What it draws is [VideoSurfaceRenderTest]'s to look at. Here it is asked for
 * the frame and for its pixels.
 */
class VideoFrameHolderTest {

    private companion object {
        const val CHANGES_OF_KIND = 40_000
    }

    private val dir: Path = Files.createTempDirectory("skinema-holder-test")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun ffmpegAvailable(): Boolean = runCatching {
        val p = ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start()
        p.inputStream.readAllBytes()
        p.waitFor() == 0
    }.getOrDefault(false)

    /** Solid red, wider than tall so that a width taken for a height shows. */
    private fun redClip(pixFmt: String): Path {
        val out = dir.resolve("red-$pixFmt.mkv")
        val p = ProcessBuilder(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=c=red:size=64x48:rate=10", "-t", "10",
            "-pix_fmt", pixFmt, "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
            out.toString(),
        ).redirectErrorStream(true).start()
        val log = p.inputStream.readAllBytes().decodeToString()
        check(p.waitFor() == 0) { "ffmpeg failed: $log" }
        return out
    }

    private fun assertHoldsRed(holder: VideoFrameHolder, what: String) {
        val frame = assertNotNull(holder.frameForDraw(), "$what: nothing to draw after an update that took a frame")
        assertEquals(64 to 48, frame.width to frame.height, what)

        val pixels = assertNotNull(holder.copyPixels(), "$what: no pixels after an update that took a frame")
        assertEquals(64 to 48, pixels.width to pixels.height, what)
        assertEquals(64 * 48 * 4, pixels.rgba.size, "$what: the copy is RGBA whatever the frame arrived as")
        val at = (24 * 64 + 32) * 4
        val (r, g, b, a) = List(4) { pixels.rgba[at + it].toInt() and 0xFF }
        assertTrue(r > 200 && g < 50 && b < 50 && a == 255, "$what: expected opaque red, copied ($r, $g, $b, $a)")
    }

    /** Takes [count] frames of [video] through a holder, asking it about each. */
    private fun takeFrames(video: Path, count: Int) {
        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            VideoFrameHolder().use { holder ->
                var taken = 0
                val deadline = System.currentTimeMillis() + 20_000
                while (taken < count && System.currentTimeMillis() < deadline) {
                    if (holder.update(player)) {
                        taken++
                        assertHoldsRed(holder, "frame $taken")
                    }
                    Thread.sleep(10)
                }
                assertTrue(taken >= count, "only $taken frames arrived, state ${player.state}")
            }
        }
    }

    /**
     * Eight frames, because the first of them were decoded before the holder
     * had asked the player for anything and are RGBA. Every one after the
     * first take was decoded for a reader of planes, so the run crosses from
     * one kind to the other inside one holder as well.
     */
    @Test
    fun `a picture that arrives in planes is held and copied out as the picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv420p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        takeFrames(video, 8)
    }

    /**
     * A copy is for a snapshot of what the screen shows. A frame in planes is
     * drawn with its chroma interpolated, so where red meets blue the screen
     * has a column of something between the two, and the copy has to have it
     * as well. A conversion made the plain way repeats each chroma sample and
     * has only the two colours.
     */
    @Test
    fun `the pixels copied from a frame in planes are the ones drawn`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = dir.resolve("halves.mkv")
        val p = ProcessBuilder(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-filter_complex", "color=c=red:s=32x48:r=10[l];color=c=blue:s=32x48:r=10[r];[l][r]hstack",
            "-t", "10", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-qp", "0",
            video.toString(),
        ).redirectErrorStream(true).start()
        val log = p.inputStream.readAllBytes().decodeToString()
        check(p.waitFor() == 0) { "ffmpeg failed: $log" }
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            VideoFrameHolder().use { holder ->
                // Past the frames decoded before the holder had asked for
                // planes, which are RGBA and have no such column.
                var taken = 0
                val deadline = System.currentTimeMillis() + 20_000
                while (taken < 8 && System.currentTimeMillis() < deadline) {
                    if (holder.update(player)) taken++ else Thread.sleep(10)
                }
                assertTrue(taken >= 8, "only $taken frames arrived, state ${player.state}")

                val pixels = assertNotNull(holder.copyPixels())
                assertEquals(64 to 48, pixels.width to pixels.height)
                fun at(x: Int): Pair<Int, Int> {
                    val i = (24 * 64 + x) * 4
                    return (pixels.rgba[i].toInt() and 0xFF) to (pixels.rgba[i + 2].toInt() and 0xFF)
                }
                val (leftRed, leftBlue) = at(8)
                val (rightRed, rightBlue) = at(56)
                assertTrue(leftRed > 230 && leftBlue < 25 && rightRed < 25 && rightBlue > 230, "the halves must be red and blue, got ${at(8)} and ${at(56)}")
                val (seamRed, seamBlue) = at(31)
                assertTrue(seamRed in 60..200 && seamBlue in 60..200, "the last red column is drawn half way to blue, copied as ${at(31)}")
            }
        }
    }

    /**
     * The two kinds of frame live in two holders of their own, and the draw
     * looks at both. When the kind changes, the new frame goes up before the
     * old side lets go and the draw reads the two as one step, or a draw
     * landing in between would find both empty and paint nothing for a
     * refresh. Here the kind changes on every update, as fast as one thread
     * can make it, under a thread that does nothing but look. The changes are
     * what is counted and not the looks: a machine can take its time starting
     * the second thread, and looks alone would be over before it had.
     */
    @Test
    fun `a draw always finds a frame while the kind of frame changes under it`() {
        val rgba = ByteArray(16 * 16 * 4) { if (it % 4 == 0 || it % 4 == 3) -1 else 0 }
        val samples = ByteArray(16 * 16 + 2 * 8 * 8) { if (it < 16 * 16) 81.toByte() else 128.toByte() }
        VideoFrameHolder().use { holder ->
            assertTrue(holder.showRgba(16, 16, rgba))
            val done = AtomicBoolean(false)
            val updater = thread(name = "updater") {
                try {
                    repeat(CHANGES_OF_KIND) {
                        if (it % 2 == 0) {
                            holder.showPlanes(16, 16, samples, 0.2126f, 0.0722f, false, 0.25f, 0f)
                        } else {
                            holder.showRgba(16, 16, rgba)
                        }
                    }
                } finally {
                    done.set(true)
                }
            }
            var empty = 0
            while (!done.get()) if (holder.frameForDraw() == null) empty++
            updater.join()
            assertEquals(0, empty, "draws that found nothing to draw, over $CHANGES_OF_KIND changes of kind")
        }
    }

    /**
     * A plane is one texture and a shader does not tile, so a picture past
     * what a GPU takes in one piece is an RGBA image, which Skia does tile.
     * Held as the decision: no runner has a GPU to refuse the texture.
     */
    @Test
    fun `a picture too large for one texture is not drawn from planes`() {
        assertTrue(fitsOneTexture(3840, 2160))
        assertTrue(fitsOneTexture(7680, 4320), "an 8K picture fits")
        assertTrue(fitsOneTexture(LARGEST_TEXTURE_SIDE, LARGEST_TEXTURE_SIDE))
        assertFalse(fitsOneTexture(LARGEST_TEXTURE_SIDE + 1, 16), "too wide")
        assertFalse(fitsOneTexture(16, LARGEST_TEXTURE_SIDE + 1), "too tall")
    }

    /**
     * A holder in place of another on the same player: a painter of the
     * consumer's own that was made anew. The frame on screen went to the one
     * before, and neither a paused player nor one at its end has another.
     */
    @Test
    fun `a holder that follows another starts with the frame on screen`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv420p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        fun followOn(player: VideoPlayer, what: String, stands: () -> Boolean) {
            VideoFrameHolder().use { first ->
                val deadline = System.currentTimeMillis() + 20_000
                var taken = 0
                while (!(taken > 0 && stands()) && System.currentTimeMillis() < deadline) {
                    if (first.update(player)) taken++
                    Thread.sleep(5)
                }
                assertTrue(taken > 0 && stands(), "$what: took $taken frames, state ${player.state}")
                // What was still on its way when it came to stand.
                repeat(20) {
                    first.update(player)
                    Thread.sleep(10)
                }
                assertFalse(first.update(player), "$what: nothing new comes any more")
            }
            VideoFrameHolder().use { second ->
                assertTrue(second.update(player), "$what: the frame on screen is one this holder has not had")
                assertHoldsRed(second, what)
                assertFalse(second.update(player), "$what: and it has it now")
            }
        }
        VideoPlayer(MediaInput.File(video), startPaused = true).use { player ->
            followOn(player, "a paused start") { player.state is VideoPlayer.State.Paused }
        }
        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            player.seek(9_000_000_000L)
            followOn(player, "an ended player") { player.state is VideoPlayer.State.Ended }
        }
    }

    /** 4:4:4 has no planes this path draws from, and has to come through as it always did. */
    @Test
    fun `a picture that stays RGBA is held and copied out as the picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv444p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        takeFrames(video, 8)
    }
}

package dev.hivens.skinema.compose

import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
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

    /** 4:4:4 has no planes this path draws from, and has to come through as it always did. */
    @Test
    fun `a picture that stays RGBA is held and copied out as the picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv444p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        takeFrames(video, 8)
    }
}

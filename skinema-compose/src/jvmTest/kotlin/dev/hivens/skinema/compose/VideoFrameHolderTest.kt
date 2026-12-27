package dev.hivens.skinema.compose

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The desktop holder between a real player and whoever draws: it takes a
 * frame as RGBA, or in planes where that was asked for and the picture allows
 * it, and answers for the frame the same way from both.
 *
 * What it draws is [VideoSurfaceRenderTest]'s to look at. Here it is asked for
 * the frame and for its pixels.
 */
class VideoFrameHolderTest {

    private companion object {
        const val CHANGES_OF_KIND = 40_000
    }

    private val dir: Path = Files.createTempDirectory("skinema-holder-test")

    /** Compose has no graphics of its own to draw with until the first scene of the process brings them. */
    @OptIn(ExperimentalComposeUiApi::class)
    @BeforeTest
    fun bringGraphics() = ImageComposeScene(1, 1, Density(1f)) {}.close()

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

    /** Draws what [holder] has to draw, the way a painter does, and answers the colour of the middle. Null where it had nothing. */
    private fun draw(holder: VideoFrameHolder): Triple<Float, Float, Float>? {
        val frame = holder.frameForDraw() ?: return null
        val image = ImageBitmap(64, 48)
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(64f, 48f)) {
            with(frame) { drawInto(Rect(0f, 0f, 64f, 48f)) }
        }
        return image.toPixelMap()[32, 24].let { Triple(it.red, it.green, it.blue) }
    }

    private fun assertRed(colour: Triple<Float, Float, Float>?, what: String) {
        val (r, g, b) = assertNotNull(colour, "$what: nothing to draw")
        assertTrue(r > 0.9f && g < 0.1f && b < 0.1f, "$what: expected red, drew $colour")
    }

    /** Takes and draws frames until one of them was taken in planes, which is past the first few. */
    private fun untilDrawnFromPlanes(player: VideoPlayer, holder: VideoFrameHolder) {
        val deadline = System.currentTimeMillis() + 20_000
        while (holder.drawnFrom != DrawnFrom.Planes && System.currentTimeMillis() < deadline) {
            if (holder.update(player)) assertRed(draw(holder), "on the way to planes")
            Thread.sleep(5)
        }
        assertEquals(DrawnFrom.Planes, holder.drawnFrom, "no picture was drawn from planes, state ${player.state}")
    }

    /** Stops [player] and takes whatever was still on its way, so that nothing new comes after. */
    private fun standStill(player: VideoPlayer, holder: VideoFrameHolder) {
        player.pause()
        val deadline = System.currentTimeMillis() + 10_000
        while (player.state !is VideoPlayer.State.Paused && System.currentTimeMillis() < deadline) Thread.sleep(5)
        repeat(20) {
            holder.update(player)
            Thread.sleep(10)
        }
        assertFalse(holder.update(player), "a paused player has nothing new")
    }

    /** Takes [count] frames of [video] through a holder, asking it about each. */
    private fun takeFrames(video: Path, count: Int, planes: Boolean) {
        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            VideoFrameHolder(planes).use { holder ->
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
        takeFrames(video, 8, planes = true)
    }

    /**
     * What a holder does that was made with no argument, which is every one
     * made before there was an argument to give: the picture is drawn from RGBA
     * from the first to the last, and nothing of planes is touched.
     */
    @Test
    fun `a holder that was not asked for planes draws every frame from RGBA`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv420p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            VideoFrameHolder().use { holder ->
                holder.beforePlanes = { error("nothing asked for planes, and this is step $it of them") }
                assertNull(holder.drawnFrom, "nothing has been drawn")
                var drawn = 0
                val deadline = System.currentTimeMillis() + 20_000
                while (drawn < 12 && System.currentTimeMillis() < deadline) {
                    if (holder.update(player)) {
                        assertRed(draw(holder), "frame $drawn")
                        assertHoldsRed(holder, "frame $drawn")
                        if (drawn > 0) assertEquals(DrawnFrom.Rgba, holder.drawnFrom)
                        drawn++
                    }
                    Thread.sleep(5)
                }
                assertTrue(drawn >= 12, "only $drawn frames arrived, state ${player.state}")
                assertNull(holder.planesFailure)
            }
        }
    }

    /** A window draws after it has recorded, so a frame is known to be out when the next is asked for and not sooner. */
    @Test
    fun `a frame counts as drawn once the draw after it begins`() {
        val samples = ByteArray(16 * 16 + 2 * 8 * 8) { if (it < 16 * 16) 81.toByte() else 128.toByte() }
        VideoFrameHolder(planes = true).use { holder ->
            assertTrue(holder.showPlanes(16, 16, samples, 0.2126f, 0.0722f, false, 0.25f, 0f))
            assertNotNull(holder.frameForDraw())
            assertNotNull(holder.frameForDraw())
            assertNull(holder.drawnFrom, "taken twice, and drawn neither time")
            assertNotNull(draw(holder))
            assertNull(holder.drawnFrom, "recorded, and maybe not drawn yet")
            assertNotNull(holder.frameForDraw())
            assertEquals(DrawnFrom.Planes, holder.drawnFrom)

            assertTrue(holder.showRgba(16, 16, ByteArray(16 * 16 * 4) { -1 }))
            assertNotNull(draw(holder))
            assertEquals(DrawnFrom.Planes, holder.drawnFrom, "the picture before is the last one known to be out")
            assertNotNull(holder.frameForDraw())
            assertEquals(DrawnFrom.Rgba, holder.drawnFrom)
        }
    }

    /** The way in fails: a shader that does not parse, no memory. The very picture it failed on goes up as RGBA. */
    @Test
    fun `a failure to take planes costs no picture and is not tried again`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv420p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            VideoFrameHolder(planes = true).use { holder ->
                val refusal = IllegalStateException("no planes here")
                var tries = 0
                holder.beforePlanes = {
                    tries++
                    throw refusal
                }
                var after = 0
                val deadline = System.currentTimeMillis() + 20_000
                while (after < 5 && System.currentTimeMillis() < deadline) {
                    if (holder.update(player)) {
                        assertRed(draw(holder), "the frame, $tries tries in")
                        assertHoldsRed(holder, "the frame, $tries tries in")
                        if (tries > 0) after++
                    }
                    Thread.sleep(5)
                }
                assertTrue(after >= 5, "only $after frames after the failure, $tries tries, state ${player.state}")
                assertEquals(1, tries, "planes that failed once are left alone")
                assertSame(refusal, holder.planesFailure)
                holder.frameForDraw()
                assertEquals(DrawnFrom.Rgba, holder.drawnFrom)
            }
        }
    }

    /**
     * The draw itself fails, on a player that stands still: the picture it left
     * out has gone from the mailbox, and no other is coming. Asked again, the
     * player has it, and it comes as RGBA.
     */
    @Test
    fun `a failure to draw planes gives the picture back at the next update, of a paused player too`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv420p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            VideoFrameHolder(planes = true).use { holder ->
                untilDrawnFromPlanes(player, holder)
                standStill(player, holder)
                assertRed(draw(holder), "before the failure")
                assertFalse(holder.owesPicture)

                val refusal = IllegalStateException("not drawn")
                holder.beforePlanes = { throw refusal }
                val (_, _, blue) = assertNotNull(draw(holder), "the frame was there to try")
                assertEquals(0f, blue, "the failure stays inside, and the draw is empty")
                assertSame(refusal, holder.planesFailure)
                assertTrue(holder.owesPicture)
                assertNull(draw(holder), "the frame that failed is not tried again")

                assertTrue(holder.update(player), "the picture on screen comes again")
                assertFalse(holder.owesPicture)
                assertRed(draw(holder), "after the failure")
                assertHoldsRed(holder, "after the failure")
                holder.frameForDraw()
                assertEquals(DrawnFrom.Rgba, holder.drawnFrom)
                assertFalse(holder.update(player), "asked for once")
            }
        }
    }

    /**
     * A switch a person throws while watching, for a consumer that draws
     * through holders of its own: the new holder has its picture before the old
     * one goes, so no draw in between is empty, and the player is not touched.
     */
    @Test
    fun `one kind of holder takes over from the other while the player plays and while it stands`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv420p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            var holder = VideoFrameHolder()
            try {
                fun drawUntil(from: DrawnFrom) {
                    val deadline = System.currentTimeMillis() + 20_000
                    while (holder.drawnFrom != from && System.currentTimeMillis() < deadline) {
                        holder.update(player)
                        draw(holder)?.let { assertRed(it, "on the way to $from") }
                        Thread.sleep(5)
                    }
                    assertEquals(from, holder.drawnFrom, "state ${player.state}, failure ${holder.planesFailure}")
                }

                fun turnTo(planes: Boolean, what: String) {
                    val before = player.positionNanos()
                    val next = VideoFrameHolder(planes)
                    assertTrue(next.update(player), "$what: the picture on screen is there at the first asking")
                    assertRed(draw(next), what)
                    assertHoldsRed(next, what)
                    holder.close()
                    holder = next
                    assertTrue(player.positionNanos() >= before, "$what: time went back")
                    assertNull(next.planesFailure, what)
                }

                drawUntil(DrawnFrom.Rgba)
                for (planes in listOf(true, false, true)) {
                    turnTo(planes, "playing, planes=$planes")
                    drawUntil(if (planes) DrawnFrom.Planes else DrawnFrom.Rgba)
                    assertEquals(VideoPlayer.State.Playing, player.state)
                }

                standStill(player, holder)
                val stands = player.positionNanos()
                for (planes in listOf(false, true, false)) turnTo(planes, "paused, planes=$planes")
                assertEquals(stands, player.positionNanos(), "nothing of this moves a paused player")
                assertEquals(VideoPlayer.State.Paused, player.state)
            } finally {
                holder.close()
            }
        }
    }

    /** The one refusal that is the caller's doing. It is raised as it always was, and planes stay on. */
    @Test
    fun `a frame kept past its draw is refused and does not end planes`() {
        val samples = ByteArray(16 * 16 + 2 * 8 * 8) { if (it < 16 * 16) 81.toByte() else 128.toByte() }
        fun VideoFrameHolder.show() = assertTrue(showPlanes(16, 16, samples, 0.2126f, 0.0722f, false, 0.25f, 0f))
        VideoFrameHolder(planes = true).use { holder ->
            holder.show()
            val kept = assertNotNull(holder.frameForDraw())
            holder.show()
            assertNotNull(holder.frameForDraw())
            assertFailsWith<IllegalStateException> {
                CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(ImageBitmap(16, 16)), Size(16f, 16f)) {
                    with(kept) { drawInto(Rect(0f, 0f, 16f, 16f)) }
                }
            }
            assertNull(holder.planesFailure)
            assertNotNull(draw(holder))
            holder.frameForDraw()
            assertEquals(DrawnFrom.Planes, holder.drawnFrom)
        }
    }

    @Test
    fun `the system property outranks the parameter, and only when it says yes or no`() {
        val before = System.getProperty("skinema.planes")
        try {
            System.clearProperty("skinema.planes")
            assertEquals(listOf(false, true), listOf(false, true).map(::planesAskedFor))
            System.setProperty("skinema.planes", "true")
            assertEquals(listOf(true, true), listOf(false, true).map(::planesAskedFor))
            System.setProperty("skinema.planes", "false")
            assertEquals(listOf(false, false), listOf(false, true).map(::planesAskedFor))
            System.setProperty("skinema.planes", "maybe")
            assertEquals(listOf(false, true), listOf(false, true).map(::planesAskedFor))
        } finally {
            if (before == null) System.clearProperty("skinema.planes") else System.setProperty("skinema.planes", before)
        }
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
        val seam = seamOfHalves(planes = true)
        assertTrue(seam.first in 60..200 && seam.second in 60..200, "the last red column is drawn half way to blue, copied as $seam")
    }

    /** And without planes the copy is the RGBA the player handed over, seam and all. */
    @Test
    fun `the pixels copied from a frame in RGBA are the player's`() {
        val seam = seamOfHalves(planes = false)
        assertTrue(seam.first > 230 && seam.second < 25, "the last red column is red, copied as $seam")
    }

    /** Red and blue of the last red column of a picture half red and half blue, from the copy a holder makes. */
    private fun seamOfHalves(planes: Boolean): Pair<Int, Int> {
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

        return VideoPlayer(MediaInput.File(video), loop = false).use { player ->
            VideoFrameHolder(planes).use { holder ->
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
                at(31)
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
        VideoFrameHolder(planes = true).use { holder ->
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

        fun followOn(player: VideoPlayer, what: String, planes: Boolean, stands: () -> Boolean) {
            VideoFrameHolder(planes).use { first ->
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
            VideoFrameHolder(planes).use { second ->
                assertTrue(second.update(player), "$what: the frame on screen is one this holder has not had")
                assertHoldsRed(second, what)
                assertFalse(second.update(player), "$what: and it has it now")
            }
        }
        for (planes in listOf(false, true)) {
            VideoPlayer(MediaInput.File(video), startPaused = true).use { player ->
                followOn(player, "a paused start, planes=$planes", planes) { player.state is VideoPlayer.State.Paused }
            }
            VideoPlayer(MediaInput.File(video), loop = false).use { player ->
                player.seek(9_000_000_000L)
                followOn(player, "an ended player, planes=$planes", planes) { player.state is VideoPlayer.State.Ended }
            }
        }
    }

    /** 4:4:4 has no planes this path draws from, and has to come through as it always did. */
    @Test
    fun `a picture that stays RGBA is held and copied out as the picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip("yuv444p")
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        takeFrames(video, 8, planes = true)
    }
}

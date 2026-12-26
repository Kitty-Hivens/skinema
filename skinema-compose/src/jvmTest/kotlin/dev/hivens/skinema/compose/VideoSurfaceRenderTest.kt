package dev.hivens.skinema.compose

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.use
import dev.hivens.skinema.ass.Ass
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import org.jetbrains.skia.Image
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The composable a consumer puts on screen, rendered headlessly.
 *
 * Coverage said every instruction of its body had never run. The geometry
 * beside it is tested, and the wiring that uses it was not: the loop that
 * drains the player's mailbox, the Skia images it owns across recompositions,
 * and the draw itself.
 *
 * Rendered through [ImageComposeScene] rather than the UI-test harness on
 * purpose. That harness synchronises on composition going idle, and this
 * surface's loop never completes, so it never does. The scene renders on a
 * frame time this test hands it and asks nothing about idleness. It also
 * answers the question the surface's redraw rule is about: whether anything
 * is asking for a frame at all, which is [ImageComposeScene.hasInvalidations].
 */
class VideoSurfaceRenderTest {

    private val dir: Path = Files.createTempDirectory("skinema-surface-test")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun ffmpegAvailable(): Boolean = runCatching {
        val p = ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start()
        p.inputStream.readAllBytes()
        p.waitFor() == 0
    }.getOrDefault(false)

    /** The same, plus a subtitle track, so the surface's text half has work. */
    private fun subbedClip(): Path {
        val srt = dir.resolve("subs.srt")
        Files.writeString(srt, "1\n00:00:00,200 --> 00:00:09,000\nTypeset\n")
        val out = dir.resolve("subbed.mkv")
        val p = ProcessBuilder(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=c=red:size=64x48:rate=10", "-i", srt.toString(),
            "-map", "0:v", "-map", "1", "-t", "9",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
            "-c:s", "srt",
            out.toString(),
        ).redirectErrorStream(true).start()
        val log = p.inputStream.readAllBytes().decodeToString()
        check(p.waitFor() == 0) { "ffmpeg failed: $log" }
        return out
    }

    /** A solid red clip, so "did it paint" is a question about one pixel. */
    private fun redClip(): Path {
        val out = dir.resolve("red.mp4")
        val p = ProcessBuilder(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=c=red:size=64x64:rate=10", "-t", "2",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
            out.toString(),
        ).redirectErrorStream(true).start()
        val log = p.inputStream.readAllBytes().decodeToString()
        check(p.waitFor() == 0) { "ffmpeg failed: $log" }
        return out
    }

    /**
     * The state helper is the fallback branch of every consumer's player
     * cell -- what it shows while a file opens, and what it shows when one
     * fails. Core keeps the state in a plain volatile a composition cannot
     * watch, so this waits on the player's change count. That wait had never
     * run.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `the state helper follows the player`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI -- the fixture cannot be built")
        val video = redClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            var seen: VideoPlayer.State? = null
            ImageComposeScene(16, 16, Density(1f)) {
                seen = rememberPlayerState(player)
            }.use { scene ->
                var frame = 0L
                fun pump(until: () -> Boolean): Boolean {
                    val deadline = System.currentTimeMillis() + 20_000
                    while (!until() && System.currentTimeMillis() < deadline) {
                        scene.render(frame)
                        frame += 16_000_000L
                        Thread.sleep(10)
                    }
                    return until()
                }
                assertTrue(pump { seen is VideoPlayer.State.Playing }, "must reach Playing, saw $seen")
                // The change has to happen AFTER the first composition read the
                // state, or the initial value alone satisfies the assertion and
                // the poll -- the only thing under test -- is never needed.
                player.pause()
                assertTrue(pump { seen is VideoPlayer.State.Paused }, "the poll must carry the change, saw $seen")
            }
        }
    }

    /**
     * The letterbox bars under [VideoScale.Fit]. The surface draws pixels and
     * nothing else by default, so a consumer composing nothing behind it got
     * whatever the window happened to hold there; a colour makes the bars the
     * surface's own. Sixty-four square of red into bounds half as tall leaves
     * a third of the width bare on each side, which is where this looks.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `Fit paints its letterbox in the colour it was given`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI -- the fixture cannot be built")
        val video = redClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            ImageComposeScene(64, 32, Density(1f)) {
                VideoSurface(
                    player,
                    Modifier.size(width = 64.dp, height = 32.dp),
                    scale = VideoScale.Fit,
                    background = Color.Blue,
                )
            }.use { scene ->
                var painted = false
                var frame = 0L
                val deadline = System.currentTimeMillis() + 20_000
                while (!painted && System.currentTimeMillis() < deadline) {
                    val image = scene.render(frame)
                    frame += 16_000_000L
                    val bitmap = image.peekPixels()
                    if (bitmap != null) {
                        val bar = bitmap.getColor(2, 16)
                        val picture = bitmap.getColor(32, 16)
                        val barBlue = bar and 0xFF
                        val barRed = (bar shr 16) and 0xFF
                        val pictureRed = (picture shr 16) and 0xFF
                        if (pictureRed > 200) {
                            // The picture landed, so the bar beside it is
                            // whatever the surface put there -- checked in the
                            // same render, or a torn read could pass on a
                            // frame the video had not reached yet.
                            assertTrue(barBlue > 200 && barRed < 60, "the bar must be the given colour, got $bar")
                            painted = true
                        }
                    }
                    Thread.sleep(10)
                }
                assertTrue(painted, "the surface never painted a frame to check the bars against")
            }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `the surface paints the player's frames`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI -- the fixture cannot be built")
        val video = redClip()
        // A player that cannot open its file leaves the surface drawing
        // nothing, which would fail this for the wrong reason.
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            ImageComposeScene(64, 64, Density(1f)) {
                VideoSurface(player, Modifier.size(64.dp))
            }.use { scene ->
                var painted = false
                var frame = 0L
                val deadline = System.currentTimeMillis() + 20_000
                while (!painted && System.currentTimeMillis() < deadline) {
                    // Each render lets the surface past the frame it waits on
                    // once it has handed a picture over, which is what lets it
                    // take the next one.
                    val image = scene.render(frame)
                    frame += 16_000_000L
                    val bitmap = image.peekPixels()
                    if (bitmap != null) {
                        val argb = bitmap.getColor(32, 32)
                        val r = (argb shr 16) and 0xFF
                        val g = (argb shr 8) and 0xFF
                        val b = argb and 0xFF
                        painted = r > 150 && g < 90 && b < 90
                    }
                    if (!painted) Thread.sleep(10)
                }
                assertTrue(painted, "the surface must put the decoded picture on the canvas")
            }
        }
    }

    /**
     * The surface tells the player what size to rasterize text at, and that
     * post is what papers over anything that loses the size elsewhere -- it
     * had never executed, along with the whole subtitle half of the draw.
     * A surface far larger than the video makes the answer unambiguous: the
     * canvas the overlay reports has to be the surface's rect, not the
     * video's own 64x48.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `the surface tells the player what size to rasterize text at`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI -- the fixture cannot be built")
        val video = subbedClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            var canvas = 0 to 0
            var selected = false
            var activeSince = 0L
            val deadline = System.currentTimeMillis() + 25_000
            ImageComposeScene(240, 180, Density(1f)) {
                VideoSurface(player, Modifier.size(240.dp, 180.dp))
            }.use { scene ->
                var frame = 0L
                // Render only until the track has been ACTIVE for a second --
                // the post lives in the draw and needs nothing from the overlay.
                // A second of renders rather than a count of them: a render
                // re-runs the surface's draw only when the surface invalidated
                // it, which it does once the new track's first overlay arrives,
                // and a count of renders could run out before that on a slow
                // machine. Then close the scene: the surface takes overlays from
                // the mailbox itself, and a mailbox with one slot has one winner
                // per publish. Two readers made this a coin flip that a slower
                // machine lost. Stopping the renders used to be enough, back when
                // the surface read only on the frame clock. It now reads when the
                // player changes, so it has to be gone.
                //
                // Counting draws from the SELECT rather than from the track
                // going active was the other half of that coin, and the worse
                // half: selection is a command for the decode thread, which
                // builds the pipeline, and the surface posts nothing until it
                // exists. A slow build meant every counted draw saw no track,
                // the size was never posted, and rendering then stopped for
                // good -- so the wait below could not have succeeded however
                // long it was given.
                while (System.currentTimeMillis() < deadline) {
                    if (!selected) {
                        player.subtitleTracks.firstOrNull()?.let {
                            player.selectSubtitleTrack(it.id)
                            selected = true
                        }
                    }
                    scene.render(frame)
                    frame += 16_000_000L
                    if (player.activeSubtitleTrack != null && activeSince == 0L) activeSince = System.currentTimeMillis()
                    if (activeSince != 0L && System.currentTimeMillis() - activeSince > 1_000) break
                    Thread.sleep(10)
                }
            }
            assumeTrue(selected, "no subtitle track to select")
            assertTrue(
                activeSince != 0L,
                "the track never became active, so the surface never posted a size to wait for",
            )

            // The surface is gone, so nothing is taking frames any more and the
            // player would otherwise notice: an unread mailbox is an unwatched
            // player, and an unwatched player stops the clock the subtitle side
            // renders against. This test is a consumer that stopped taking
            // pictures and still wants the player to run, which is what saying
            // so exists for.
            player.setPresenting(true)

            while (canvas.first < 200 && System.currentTimeMillis() < deadline) {
                player.acquireSubtitles()?.let { canvas = it.canvasWidth to it.canvasHeight }
                Thread.sleep(10)
            }
            assertTrue(
                canvas.first >= 200,
                "the overlay must rasterize at the surface's rect, not the video's, saw $canvas",
            )
        }
    }

    /** A solid red clip at [fps], [seconds] long. */
    private fun redClipAt(fps: Int, seconds: Int): Path = clipAt("red", fps, seconds)

    private fun clipAt(colour: String, fps: Int, seconds: Int): Path {
        val out = dir.resolve("$colour-$fps.mp4")
        val p = ProcessBuilder(
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "lavfi", "-i", "color=c=$colour:size=64x64:rate=$fps", "-t", "$seconds",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
            out.toString(),
        ).redirectErrorStream(true).start()
        val log = p.inputStream.readAllBytes().decodeToString()
        check(p.waitFor() == 0) { "ffmpeg failed: $log" }
        return out
    }

    /**
     * Whether anything is asking the scene for a frame. A state write reaches
     * [ImageComposeScene.hasInvalidations] only once snapshot changes have been
     * applied, and this scene has no pump of its own that would apply them, so
     * without the call a surface invalidating by writing state would read as
     * asking for nothing.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.asksForFrame(): Boolean {
        Snapshot.sendApplyNotifications()
        return hasInvalidations()
    }

    /**
     * [asksForFrame] for a test that nothing asks. The scene answers yes for a
     * coroutine queued or running as well as for a frame, and a surface at
     * rest still has timers that wake it, so on a loaded machine the plain
     * question catches one of those in passing. The two part on their own: a
     * coroutine runs and is gone, and a frame stays asked for until somebody
     * draws it, which nobody does here.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.keepsAskingForFrame(): Boolean {
        val deadline = System.currentTimeMillis() + 500
        while (asksForFrame()) {
            if (System.currentTimeMillis() >= deadline) return true
            Thread.sleep(1)
        }
        return false
    }

    private fun redAt(image: Image, x: Int, y: Int): Boolean {
        val argb = image.peekPixels()?.getColor(x, y) ?: return false
        return (argb shr 16) and 0xFF > 150 && (argb shr 8) and 0xFF < 90 && argb and 0xFF < 90
    }

    /**
     * The redraw rule itself: a surface on a paused player asks for no frames.
     * It used to ask for one on every refresh of the display, forever, to poll
     * a mailbox nothing was publishing into.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a surface on a paused player asks for no frames`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true, startPaused = true).use { player ->
            ImageComposeScene(64, 64, Density(1f)) {
                VideoSurface(player, Modifier.size(64.dp))
            }.use { scene ->
                var frame = 0L
                var painted = false
                val deadline = System.currentTimeMillis() + 20_000
                while (!painted && System.currentTimeMillis() < deadline) {
                    painted = redAt(scene.render(frame), 32, 32)
                    frame += 16_000_000L
                    Thread.sleep(10)
                }
                assertTrue(painted, "the poster frame must be drawn first, or there is nothing to settle after")
                // Whatever the poster set off (the take after the draw, the
                // empty one after that) is given a moment and a few frames.
                repeat(5) {
                    scene.render(frame)
                    frame += 16_000_000L
                    Thread.sleep(50)
                }
                val settleDeadline = System.currentTimeMillis() + 2_000
                var quietSince = System.currentTimeMillis()
                while (System.currentTimeMillis() < settleDeadline) {
                    if (scene.keepsAskingForFrame()) {
                        scene.render(frame)
                        frame += 16_000_000L
                        quietSince = System.currentTimeMillis()
                    }
                    Thread.sleep(10)
                }
                assertTrue(
                    System.currentTimeMillis() - quietSince >= 1_000,
                    "a paused surface must stop asking for frames, last asked ${System.currentTimeMillis() - quietSince}ms ago",
                )
            }
        }
    }

    /** The same for the state helper: a spinner's worth of state is not a reason to redraw the window. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `the state helper asks for no frames while nothing changes`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true, startPaused = true).use { player ->
            var seen: VideoPlayer.State? = null
            ImageComposeScene(16, 16, Density(1f)) {
                seen = rememberPlayerState(player)
            }.use { scene ->
                var frame = 0L
                val deadline = System.currentTimeMillis() + 20_000
                while (seen !is VideoPlayer.State.Paused && System.currentTimeMillis() < deadline) {
                    scene.render(frame)
                    frame += 16_000_000L
                    Thread.sleep(10)
                }
                assertIs<VideoPlayer.State.Paused>(seen, "the helper must reach the paused state first")
                scene.render(frame)
                frame += 16_000_000L
                Thread.sleep(300)
                assertFalse(scene.keepsAskingForFrame(), "nothing changed, so nothing may ask for a frame")
            }
        }
    }

    /**
     * While playing, the frames asked for follow the file rather than whoever
     * is drawing. The caller here is willing to draw every two milliseconds,
     * which is a 500 Hz display, and a 10 fps clip has ten pictures a second to
     * give it. The old surface asked for every one of those refreshes.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a playing surface asks for frames at the file's rate, not the display's`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClipAt(fps = 10, seconds = 10)
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            ImageComposeScene(64, 64, Density(1f)) {
                VideoSurface(player, Modifier.size(64.dp))
            }.use { scene ->
                var frame = 0L
                var painted = false
                val paintDeadline = System.currentTimeMillis() + 20_000
                while (!painted && System.currentTimeMillis() < paintDeadline) {
                    painted = redAt(scene.render(frame), 32, 32)
                    frame += 2_000_000L
                    Thread.sleep(2)
                }
                assertTrue(painted, "playback must reach the screen before its rate can be measured")

                var renders = 0
                val start = System.currentTimeMillis()
                while (System.currentTimeMillis() - start < 2_000) {
                    if (scene.asksForFrame()) {
                        scene.render(frame)
                        renders++
                    }
                    frame += 2_000_000L
                    Thread.sleep(2)
                }
                // Two seconds of a 10 fps clip is twenty pictures. The bound
                // leaves room for a state change or two and for a loop wrap, and
                // stays far below the several hundred refreshes on offer.
                assertTrue(renders in 5..60, "expected about twenty frames asked for in two seconds, saw $renders")
            }
        }
    }

    /**
     * The first picture a surface shows was decoded before anything had asked
     * the player for planes, and is RGBA. The ones after it arrive in planes
     * and go through a shader, which is another draw altogether and has to
     * put the same picture on the canvas: planes taken in the wrong order turn
     * red into blue, and a matrix or a range read wrongly dims it.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `the picture stays the picture once its frames arrive in planes`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClipAt(fps = 10, seconds = 10)
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        fun pureRedAt(image: Image, x: Int, y: Int): Boolean {
            val argb = image.peekPixels()?.getColor(x, y) ?: return false
            return (argb shr 16) and 0xFF > 235 && (argb shr 8) and 0xFF < 20 && argb and 0xFF < 20
        }

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            ImageComposeScene(64, 64, Density(1f)) {
                VideoSurface(player, Modifier.size(64.dp), planes = true)
            }.use { scene ->
                var frame = 0L
                var painted = false
                val paintDeadline = System.currentTimeMillis() + 20_000
                while (!painted && System.currentTimeMillis() < paintDeadline) {
                    painted = redAt(scene.render(frame), 32, 32)
                    frame += 16_000_000L
                    Thread.sleep(8)
                }
                assertTrue(painted, "playback must reach the screen first")

                // Fifteen pictures on, which at ten a second is well past
                // anything decoded before the surface took its first.
                var renders = 0
                val deadline = System.currentTimeMillis() + 20_000
                while (renders < 15 && System.currentTimeMillis() < deadline) {
                    if (scene.asksForFrame()) {
                        val image = scene.render(frame)
                        assertTrue(
                            pureRedAt(image, 32, 32) && pureRedAt(image, 1, 1) && pureRedAt(image, 62, 62),
                            "render $renders after the first lost the picture, the centre is ${image.peekPixels()?.getColor(32, 32)?.toUInt()?.toString(16)}",
                        )
                        renders++
                    }
                    frame += 16_000_000L
                    Thread.sleep(8)
                }
                assertTrue(renders >= 15, "only $renders frames were asked for, state ${player.state}")
            }
        }
    }

    /** Whether the surface is in the layout: what a tab, a list or a dialog switches in an application. */
    private class Layout {
        var shown by mutableStateOf(true)
    }

    /** Renders until [condition] holds for what was drawn, for ten seconds at most. Answers whether it did. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.drawUntil(from: Long, condition: (Image) -> Boolean): Pair<Boolean, Long> {
        var frame = from
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            Snapshot.sendApplyNotifications()
            val held = condition(render(frame))
            frame += 16_000_000L
            if (held) return true to frame
            Thread.sleep(8)
        }
        return false to frame
    }

    /**
     * Takes the surface out of the layout and puts it back, twice, on a player
     * that publishes nothing meanwhile. [drawn] tells the picture from an empty
     * canvas.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.leaveAndReturn(layout: Layout, player: VideoPlayer, drawn: (Image) -> Boolean) {
        var (painted, frame) = drawUntil(0L, drawn)
        assertTrue(painted, "the picture must be on screen before the surface leaves, state ${player.state}")
        repeat(2) { round ->
            // Everything still in the mailbox is taken by the surface that is
            // leaving, or the one that comes back would find it there.
            repeat(30) {
                Snapshot.sendApplyNotifications()
                render(frame)
                frame += 16_000_000L
                Thread.sleep(10)
            }
            layout.shown = false
            val left = drawUntil(frame) { it.peekPixels()?.getColor(32, 32) == 0 }
            assertTrue(left.first, "round $round: a surface that has left draws nothing")
            layout.shown = true
            val back = drawUntil(left.second, drawn)
            assertTrue(back.first, "round $round: the surface came back to an empty canvas, state ${player.state}")
            frame = back.second
        }
    }

    /**
     * A surface that leaves the layout while its player stays: a tab switched
     * away from and back. The surface that comes back is a new one, the frame
     * on screen went to the old one, and a player that stands still publishes
     * no other. It drew nothing until something played.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a surface that comes back to a paused player draws its picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), startPaused = true).use { player ->
            val layout = Layout()
            ImageComposeScene(64, 64, Density(1f)) {
                if (layout.shown) VideoSurface(player, Modifier.size(64.dp))
            }.use { scene -> scene.leaveAndReturn(layout, player) { redAt(it, 32, 32) } }
        }
    }

    /** The same at the end of a file that was played, with planes and without. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a surface that comes back to an ended player draws its last picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        for (planes in listOf(false, true)) {
            VideoPlayer(MediaInput.File(video), loop = false).use { player ->
                val layout = Layout()
                ImageComposeScene(64, 64, Density(1f)) {
                    if (layout.shown) VideoSurface(player, Modifier.size(64.dp), planes = planes)
                }.use { scene -> scene.leaveAndReturn(layout, player) { redAt(it, 32, 32) && player.state is VideoPlayer.State.Ended } }
            }
        }
    }

    /** Plays [player] through a surface until its picture is known to have been drawn from planes, then pauses it. */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun ImageComposeScene.playIntoPlanes(player: VideoPlayer, holder: () -> VideoFrameHolder): Long {
        val (reached, at) = drawUntil(0L) { holder().drawnFrom == DrawnFrom.Planes }
        assertTrue(reached, "no picture was drawn from planes, state ${player.state}")
        player.pause()
        val (stands, after) = drawUntil(at) { player.state is VideoPlayer.State.Paused }
        assertTrue(stands, "state ${player.state}")
        var frame = after
        repeat(20) {
            render(frame)
            frame += 16_000_000L
            Thread.sleep(10)
        }
        return frame
    }

    /**
     * A draw that fails on a paused player. The loop hands out a take when the
     * player changes or a picture has been drawn, and here neither happens
     * after the failure, so the draw has to ask for the take itself. A surface
     * new to the player, so that its first draw is the one that fails.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a paused surface whose draw from planes fails draws its picture from RGBA`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClipAt(fps = 10, seconds = 10)
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            val layout = Layout()
            var holder = VideoFrameHolder(planes = true)
            ImageComposeScene(64, 64, Density(1f)) {
                if (layout.shown) VideoSurfaceOver(player, Modifier.size(64.dp), VideoScale.Cover, null, planes = true) { holder }
            }.use { scene ->
                val paused = scene.playIntoPlanes(player) { holder }
                layout.shown = false
                val (left, at) = scene.drawUntil(paused) { it.peekPixels()?.getColor(32, 32) == 0 }
                assertTrue(left, "a surface that has left draws nothing")

                var tries = 0
                holder = VideoFrameHolder(planes = true).also {
                    it.beforePlanes = { step ->
                        if (step == PlanesStep.DRAW) {
                            tries++
                            error("not drawn")
                        }
                    }
                }
                layout.shown = true
                val (back, _) = scene.drawUntil(at) { redAt(it, 32, 32) }
                assertTrue(back, "the picture did not come back, $tries tries, failure ${holder.planesFailure}, state ${player.state}")
                assertEquals(1, tries, "the draw that failed was from planes, and was the only one")
                assertEquals("not drawn", holder.planesFailure?.message)
            }
        }
    }

    /** The switch a consumer gives its user, thrown while the player stands still: another holder, and the same picture. */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `planes can be turned on and off under a paused picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClipAt(fps = 10, seconds = 10)
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), startPaused = true).use { player ->
            var planes by mutableStateOf(false)
            val asked = mutableListOf<Boolean>()
            ImageComposeScene(64, 64, Density(1f)) {
                VideoSurfaceOver(player, Modifier.size(64.dp), VideoScale.Cover, null, planes) {
                    asked += it
                    VideoFrameHolder(it)
                }
            }.use { scene ->
                var (painted, frame) = scene.drawUntil(0L) { redAt(it, 32, 32) }
                assertTrue(painted, "the poster must be drawn first, state ${player.state}")
                for (next in listOf(true, false, true)) {
                    repeat(20) {
                        scene.render(frame)
                        frame += 16_000_000L
                        Thread.sleep(10)
                    }
                    planes = next
                    Snapshot.sendApplyNotifications()
                    scene.render(frame)
                    frame += 16_000_000L
                    val (back, at) = scene.drawUntil(frame) { redAt(it, 32, 32) }
                    assertTrue(back, "turned to planes=$next, the picture did not come back")
                    frame = at
                }
                assertEquals(listOf(false, true, false, true), asked, "each turn is a holder of its own kind")
            }
        }
    }

    /**
     * A video over a moving background, both from planes, in one frame of one
     * window. Each holder writes buffers of its own, and a mix-up of the two
     * would show one player's colour on the other's side.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `two holders draw from planes in one frame, each its own picture`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val red = clipAt("red", fps = 25, seconds = 4)
        val blue = clipAt("blue", fps = 30, seconds = 4)
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(red), loop = true).close(); true }.getOrDefault(false), "no natives")

        fun blueAt(image: Image, x: Int, y: Int): Boolean {
            val argb = image.peekPixels()?.getColor(x, y) ?: return false
            return (argb shr 16) and 0xFF < 60 && (argb shr 8) and 0xFF < 60 && argb and 0xFF > 200
        }

        VideoPlayer(MediaInput.File(red), loop = true).use { left ->
            VideoPlayer(MediaInput.File(blue), loop = true).use { right ->
                val holders = List(2) { VideoFrameHolder(planes = true) }
                ImageComposeScene(128, 64, Density(1f)) {
                    Row {
                        VideoSurfaceOver(left, Modifier.size(64.dp), VideoScale.Cover, null, planes = true) { holders[0] }
                        VideoSurfaceOver(right, Modifier.size(64.dp), VideoScale.Cover, null, planes = true) { holders[1] }
                    }
                }.use { scene ->
                    var (both, frame) = scene.drawUntil(0L) { holders.all { it.drawnFrom == DrawnFrom.Planes } }
                    assertTrue(both, "drawn from ${holders.map { it.drawnFrom }}, states ${left.state} and ${right.state}")
                    repeat(150) { i ->
                        Snapshot.sendApplyNotifications()
                        val image = scene.render(frame)
                        frame += 16_000_000L
                        for ((x, y) in listOf(2 to 2, 32 to 32, 61 to 61)) {
                            assertTrue(redAt(image, x, y), "render $i: the left picture lost its colour at $x,$y")
                            assertTrue(blueAt(image, 64 + x, y), "render $i: the right picture lost its colour at $x,$y")
                        }
                        Thread.sleep(8)
                    }
                    assertEquals(listOf(null, null), holders.map { it.planesFailure })
                }
            }
        }
    }

    /**
     * Phone footage, which is stored on its side with the turn beside it. The
     * turn is the surface's to make, whatever the frame under it is drawn from.
     * Red on the left as stored goes to the top at a quarter turn clockwise and
     * to the bottom at three.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a turned picture is turned from RGBA and from planes alike`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val stored = dir.resolve("stored.mp4")
        fun ffmpeg(vararg args: String) {
            val p = ProcessBuilder("ffmpeg", "-y", "-hide_banner", "-loglevel", "error", *args).redirectErrorStream(true).start()
            val log = p.inputStream.readAllBytes().decodeToString()
            check(p.waitFor() == 0) { "ffmpeg failed: $log" }
        }
        ffmpeg(
            "-filter_complex", "color=c=red:s=32x48:r=10[l];color=c=blue:s=32x48:r=10[r];[l][r]hstack",
            "-t", "10", "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-qp", "0", stored.toString(),
        )
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(stored), loop = true).close(); true }.getOrDefault(false), "no natives")

        fun isRed(image: Image, y: Int) = redAt(image, 24, y)
        fun isBlue(image: Image, y: Int): Boolean {
            val argb = image.peekPixels()?.getColor(24, y) ?: return false
            return (argb shr 16) and 0xFF < 60 && argb and 0xFF > 200
        }
        // Counterclockwise is what ffmpeg is told, clockwise what the player says.
        for ((told, turn) in listOf("270" to 90, "90" to 270)) {
            val turned = dir.resolve("turned-$turn.mp4")
            ffmpeg("-display_rotation", told, "-i", stored.toString(), "-c", "copy", turned.toString())
            for (planes in listOf(false, true)) {
                VideoPlayer(MediaInput.File(turned), loop = true).use { player ->
                    val holder = VideoFrameHolder(planes)
                    ImageComposeScene(48, 64, Density(1f)) {
                        VideoSurfaceOver(player, Modifier.size(48.dp, 64.dp), VideoScale.Fit, null, planes) { holder }
                    }.use { scene ->
                        val from = if (planes) DrawnFrom.Planes else DrawnFrom.Rgba
                        var last: Image? = null
                        val (drawn, _) = scene.drawUntil(0L) {
                            last = it
                            holder.drawnFrom == from && if (turn == 90) isRed(it, 8) && isBlue(it, 56) else isBlue(it, 8) && isRed(it, 56)
                        }
                        assertEquals(turn, player.rotationDegrees)
                        assertTrue(
                            drawn,
                            "turned $turn, planes=$planes: drawn from ${holder.drawnFrom}, top ${last?.peekPixels()?.getColor(24, 8)?.toUInt()?.toString(16)}",
                        )
                    }
                }
            }
        }
    }

    /**
     * The words on a paused picture come back with it. They are published
     * once, like a frame, and the size the surface asks for them in is the
     * size they are in already, so nothing else would make them again.
     *
     * A shape and not a word, since a shape needs no font and a runner may
     * have none.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a surface that comes back to a paused player draws the subtitles on it`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClip()
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")
        assumeTrue(Ass.available, "no libass, so nothing renders the track")
        val square = dir.resolve("square.ass")
        Files.writeString(
            square,
            """
            [Script Info]
            ScriptType: v4.00+
            PlayResX: 64
            PlayResY: 64

            [V4+ Styles]
            Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
            Style: Default,sans-serif,20,&H00FFFFFF,&H00FFFFFF,&H00000000,&H00000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1

            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:00.00,0:00:09.00,Default,,0,0,0,,{\an7\pos(0,0)\p1}m 0 0 l 16 0 16 16 0 16{\p0}
            """.trimIndent() + "\n",
        )

        fun whiteAt(image: Image, x: Int, y: Int): Boolean {
            val argb = image.peekPixels()?.getColor(x, y) ?: return false
            return (argb shr 16) and 0xFF > 200 && (argb shr 8) and 0xFF > 200 && argb and 0xFF > 200
        }

        VideoPlayer(MediaInput.File(video), startPaused = true).use { player ->
            val track = player.addExternalSubtitles(square).single()
            player.selectSubtitleTrack(track.id)
            val layout = Layout()
            ImageComposeScene(64, 64, Density(1f)) {
                if (layout.shown) VideoSurface(player, Modifier.size(64.dp))
            }.use { scene -> scene.leaveAndReturn(layout, player) { redAt(it, 48, 48) && whiteAt(it, 8, 8) } }
        }
    }

    /**
     * The one thing the frame clock still decides. A window that stops drawing
     * leaves the surface's request for a frame unanswered, the surface reports
     * the window out of sight, and drawing again brings it back. Waiting on the
     * player instead of polling on every refresh must not have turned a hidden
     * window into one that keeps a player decoding for nobody.
     *
     * The clip is silent, so the default policy pauses it.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a surface that stops being drawn lets the player notice, and drawing again revives it`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClipAt(fps = 30, seconds = 20)
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            ImageComposeScene(64, 64, Density(1f)) {
                VideoSurface(player, Modifier.size(64.dp))
            }.use { scene ->
                var frame = 0L
                fun drawWhile(condition: () -> Boolean, deadlineMs: Long) {
                    val deadline = System.currentTimeMillis() + deadlineMs
                    while (condition() && System.currentTimeMillis() < deadline) {
                        if (scene.asksForFrame()) scene.render(frame)
                        frame += 16_000_000L
                        Thread.sleep(8)
                    }
                }
                var painted = false
                val paintDeadline = System.currentTimeMillis() + 20_000
                while (!painted && System.currentTimeMillis() < paintDeadline) {
                    painted = redAt(scene.render(frame), 32, 32)
                    frame += 16_000_000L
                    Thread.sleep(8)
                }
                assertTrue(painted, "playback must reach the screen first")
                val start = System.currentTimeMillis()
                drawWhile({ System.currentTimeMillis() - start < 1_000 }, 2_000)
                assertIs<VideoPlayer.State.Playing>(player.state)

                // Hidden: nothing is drawn from here on.
                val hiddenDeadline = System.currentTimeMillis() + 15_000
                while (player.state !is VideoPlayer.State.Paused && System.currentTimeMillis() < hiddenDeadline) {
                    Thread.sleep(50)
                }
                assertIs<VideoPlayer.State.Paused>(player.state, "a window that draws nothing must be noticed")

                // Shown again.
                drawWhile({ player.state !is VideoPlayer.State.Playing }, 10_000)
                assertIs<VideoPlayer.State.Playing>(player.state, "drawing again must bring the player back")
            }
        }
    }

    /**
     * The case the mailbox notice could not see, and the reason the surface
     * reports at all. Measured under XWayland on Hyprland, a window on a
     * workspace that is not on screen does not stop drawing: it draws about
     * once a second. The surface then read once a second, which to the player
     * looked like a slow consumer, and a hidden window kept a 4K decode
     * running for nobody. Drawn here on the same schedule.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    @Test
    fun `a window that draws once a second is taken for hidden, and drawing at full rate brings it back`() {
        assumeTrue(ffmpegAvailable(), "no ffmpeg CLI, so the fixture cannot be built")
        val video = redClipAt(fps = 30, seconds = 20)
        assumeTrue(runCatching { VideoPlayer(MediaInput.File(video), loop = true).close(); true }.getOrDefault(false), "no natives")

        VideoPlayer(MediaInput.File(video), loop = true).use { player ->
            ImageComposeScene(64, 64, Density(1f)) {
                VideoSurface(player, Modifier.size(64.dp))
            }.use { scene ->
                var frame = 0L
                var painted = false
                val paintDeadline = System.currentTimeMillis() + 20_000
                while (!painted && System.currentTimeMillis() < paintDeadline) {
                    painted = redAt(scene.render(frame), 32, 32)
                    frame += 16_000_000L
                    Thread.sleep(8)
                }
                assertTrue(painted, "playback must reach the screen first")

                val hiddenDeadline = System.currentTimeMillis() + 15_000
                while (player.state !is VideoPlayer.State.Paused && System.currentTimeMillis() < hiddenDeadline) {
                    scene.render(frame)
                    frame += 1_000_000_000L
                    Thread.sleep(1_000)
                }
                assertIs<VideoPlayer.State.Paused>(player.state, "a window drawing once a second must be taken for hidden")

                val shownDeadline = System.currentTimeMillis() + 10_000
                while (player.state !is VideoPlayer.State.Playing && System.currentTimeMillis() < shownDeadline) {
                    if (scene.asksForFrame()) scene.render(frame)
                    frame += 16_000_000L
                    Thread.sleep(8)
                }
                assertIs<VideoPlayer.State.Playing>(player.state, "drawing at full rate must bring the player back")
            }
        }
    }
}

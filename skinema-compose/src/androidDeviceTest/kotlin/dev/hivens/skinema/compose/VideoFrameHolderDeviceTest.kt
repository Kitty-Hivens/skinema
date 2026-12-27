package dev.hivens.skinema.compose

import androidx.test.platform.app.InstrumentationRegistry
import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class VideoFrameHolderDeviceTest {

    /** The clips skinema-core's fixtures task builds, packaged into this test APK as well. */
    private fun fixture(name: String): Path {
        val dir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir.resolve("skinema-fixtures").apply { mkdirs() }
        val file = File(dir, name)
        if (!file.exists()) {
            val stream = javaClass.getResourceAsStream("/fixtures/$name") ?: error("fixture $name is not in the test APK")
            stream.use { input -> file.outputStream().use { input.copyTo(it) } }
        }
        return file.toPath()
    }

    private fun awaitTrue(timeoutMillis: Long = 5_000, what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for $what")
            Thread.sleep(5)
        }
    }

    @Test
    fun framesArriveAsHardwareBitmapsOfTheRightSizeAndColour() {
        VideoPlayer(MediaInput.File(fixture("red-h264.mp4")), loop = true, hardware = HwAccel.AUTO).use { player ->
            val holder = VideoFrameHolder()
            awaitTrue(what = "a frame") { holder.update(player) }
            val frame = assertNotNull(holder.frameForDraw())
            assertEquals(320, frame.width)
            assertEquals(240, frame.height)
            val pixels = assertNotNull(holder.copyPixels())
            val i = ((pixels.height / 2) * pixels.width + pixels.width / 2) * 4
            val r = pixels.rgba[i].toInt() and 255
            val g = pixels.rgba[i + 1].toInt() and 255
            assertTrue(r > 230 && g < 25, "red, got $r,$g")
            assertNull(holder.drawnFrom, "a frame taken is not yet a frame drawn")
            assertNull(holder.planesFailure)
            holder.close()
        }
    }

    private fun assertRed(pixels: RgbaPixels, what: String) {
        val i = ((pixels.height / 2) * pixels.width + pixels.width / 2) * 4
        val r = pixels.rgba[i].toInt() and 255
        val g = pixels.rgba[i + 1].toInt() and 255
        assertTrue(r > 230 && g < 25, "$what: red, got $r,$g")
    }

    /**
     * A surface that left the layout and came back is a new holder on the same
     * player, and a paused player publishes nothing for it.
     */
    @Test
    fun aHolderThatFollowsAnotherStartsWithTheFrameOnScreen() {
        VideoPlayer(MediaInput.File(fixture("red-h264.mp4")), startPaused = true, hardware = HwAccel.AUTO).use { player ->
            val first = VideoFrameHolder()
            awaitTrue(what = "the poster") { first.update(player) }
            awaitTrue(what = "Paused") { player.state is VideoPlayer.State.Paused }
            // Whatever else the open had on its way.
            val settled = System.nanoTime() + 500_000_000L
            while (System.nanoTime() < settled) {
                first.update(player)
                Thread.sleep(5)
            }
            assertNotNull(first.frameForDraw())
            first.close()

            val second = VideoFrameHolder()
            assertTrue(second.update(player), "the frame on screen is one this holder has not had")
            assertNotNull(second.frameForDraw())
            assertRed(assertNotNull(second.copyPixels()), "the frame taken again")
            assertFalse(second.update(player), "and it has it now")
            second.close()
        }
    }

    /**
     * Two surfaces trade places in a crossfade, so for a while both hold the
     * one image. The first to close is not the last to use it: the image has
     * to stay readable for the other after the player has moved on.
     */
    @Test
    fun aFrameHeldTwiceOutlivesTheFirstToLetGo() {
        VideoPlayer(MediaInput.File(fixture("red-h264.mp4")), loop = true, startPaused = true, hardware = HwAccel.AUTO).use { player ->
            val leaving = VideoFrameHolder()
            awaitTrue(what = "the poster") { leaving.update(player) }
            awaitTrue(what = "Paused") { player.state is VideoPlayer.State.Paused }
            val coming = VideoFrameHolder()
            assertTrue(coming.update(player), "the frame on screen is one this holder has not had")
            leaving.close()

            val changes = player.changeCount
            player.resume()
            // The state is one of these, the rest are pictures put in place of the one held.
            awaitTrue(what = "pictures after it") { player.changeCount >= changes + 5 }
            assertRed(assertNotNull(coming.copyPixels()), "the frame still held")
            coming.close()
        }
    }

    /**
     * The player lends each frame and the reader holds five images, so a
     * holder that never gave one back would stop the picture within a few
     * frames. Two seconds of looping 30 fps through the holder, drawing as a
     * surface would, take about sixty; a leak stops under five. Timed from the
     * first frame, so opening the file is not in the count.
     */
    @Test
    fun aHolderThatDrawsAsItGoesNeverStarvesThePlayer() {
        VideoPlayer(MediaInput.File(fixture("red-h264.mp4")), loop = true, hardware = HwAccel.AUTO).use { player ->
            val holder = VideoFrameHolder()
            awaitTrue(what = "the first frame") { holder.update(player) }
            var taken = 0
            val until = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < until) {
                if (holder.update(player)) taken++
                holder.frameForDraw()
                Thread.sleep(8)
            }
            assertTrue(taken >= 40, "took $taken frames in two seconds")
            holder.close()
        }
    }

    /**
     * The same, with frames taken far faster than they are drawn, which is a
     * window drawing slowly. Most frames are superseded without ever being
     * drawn, and those are the ones only the update side can give back.
     */
    @Test
    fun framesSupersededBeforeAnyDrawAreGivenBack() {
        VideoPlayer(MediaInput.File(fixture("red-h264.mp4")), loop = true, hardware = HwAccel.AUTO).use { player ->
            val holder = VideoFrameHolder()
            awaitTrue(what = "the first frame") { holder.update(player) }
            var taken = 0
            var lastDraw = 0L
            val until = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < until) {
                if (holder.update(player)) taken++
                if (System.nanoTime() - lastDraw > 200_000_000L) {
                    holder.frameForDraw()
                    lastDraw = System.nanoTime()
                }
                Thread.sleep(8)
            }
            assertTrue(taken >= 40, "took $taken frames in two seconds")
            holder.close()
        }
    }
}

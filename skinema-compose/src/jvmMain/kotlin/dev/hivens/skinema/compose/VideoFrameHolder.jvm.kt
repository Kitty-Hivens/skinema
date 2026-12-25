package dev.hivens.skinema.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import dev.hivens.skinema.player.VideoPlayer
import dev.hivens.skinema.skiko.SubtitleOverlayImage
import dev.hivens.skinema.skiko.VideoFrameImage
import dev.hivens.skinema.skiko.VideoPlanesImage
import dev.hivens.skinema.subtitles.SubtitleOverlay
import org.jetbrains.skia.Image
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Rect as SkiaRect

private fun Rect.toSkia(): SkiaRect = SkiaRect.makeLTRB(left, top, right, bottom)

private class SkiaFrame(private val image: Image) : DrawableFrame {
    override val width: Int get() = image.width
    override val height: Int get() = image.height

    override fun DrawScope.drawInto(dst: Rect) {
        drawIntoCanvas { canvas ->
            canvas.skiaCanvas.drawImageRect(
                image,
                SkiaRect.makeWH(image.width.toFloat(), image.height.toFloat()),
                dst.toSkia(),
                SamplingMode.LINEAR,
                null,
                true,
            )
        }
    }
}

private class PlanesFrame(private val frame: VideoPlanesImage.Frame) : DrawableFrame {
    override val width: Int get() = frame.width
    override val height: Int get() = frame.height

    override fun DrawScope.drawInto(dst: Rect) {
        drawIntoCanvas { canvas -> frame.draw(canvas.skiaCanvas, dst.toSkia()) }
    }
}

/**
 * The desktop's holder. A frame that can stay in the planes it was decoded
 * into is drawn from them through [VideoPlanesImage], with the conversion to
 * colour left to the GPU. Every other frame is an RGBA image in
 * [VideoFrameImage]. Both keep the borrow rule described on the expect.
 *
 * `-Dskinema.planes=false` takes every frame as RGBA, the way this holder
 * worked before it knew planes: for telling the two apart when a picture
 * looks wrong, and for a Skia backend that will not run the shader.
 */
actual class VideoFrameHolder actual constructor() : AutoCloseable {

    private val frames = VideoFrameImage()
    private val planes = VideoPlanesImage()

    // Which of the two holds the newest frame. Written by the thread that
    // updates, read by the one that draws.
    @Volatile
    private var newestInPlanes = false

    // The slot the last update copied from. Its array is the player's until
    // the next acquire, which only this same thread makes.
    @Volatile
    private var last: VideoPlayer.FrameSlot? = null

    actual fun update(player: VideoPlayer): Boolean {
        val slot = (if (TAKES_PLANES) player.acquireFramePlanes() else player.acquireFrame()) ?: return false
        last = slot
        val layout = slot.planes
        if (layout == null) {
            if (frames.update(slot.width, slot.height, slot.rgba) == null) return false
            // The side that is no longer fed lets its last frame go, or it
            // would keep one whole picture for as long as the other plays.
            if (newestInPlanes) {
                newestInPlanes = false
                planes.clear()
            }
            return true
        }
        val updated = planes.update(
            slot.width, slot.height, slot.rgba,
            layout.kr, layout.kb, layout.fullRange, layout.chromaShiftX, layout.chromaShiftY,
        )
        if (updated == null) return false
        if (!newestInPlanes) {
            newestInPlanes = true
            frames.clear()
        }
        return true
    }

    actual fun frameForDraw(): DrawableFrame? {
        frames.reclaim()
        planes.reclaim()
        // One of the two is empty but for the moment between a frame of the
        // other kind arriving and the flag above turning, and then the full
        // one still holds the frame to draw.
        return planes.frame?.let(::PlanesFrame) ?: frames.image?.let(::SkiaFrame)
    }

    actual fun copyPixels(): RgbaPixels? {
        val slot = last ?: return null
        val layout = slot.planes ?: return RgbaPixels(slot.width, slot.height, slot.rgba.copyOf(slot.width * slot.height * 4))
        val rgba = ByteArray(slot.width * slot.height * 4)
        layout.toRgba(slot.width, slot.height, slot.rgba, rgba)
        return RgbaPixels(slot.width, slot.height, rgba)
    }

    actual override fun close() {
        last = null
        frames.close()
        planes.close()
    }

    private companion object {
        val TAKES_PLANES: Boolean = System.getProperty("skinema.planes") != "false"
    }
}

internal actual class SubtitleOverlayHolder actual constructor() : AutoCloseable {

    private val images = SubtitleOverlayImage()

    actual fun update(overlay: SubtitleOverlay) {
        images.update(overlay.patches.map { SubtitleOverlayImage.PatchPixels(it.x, it.y, it.width, it.height, it.rgba) })
    }

    actual fun clear() {
        images.update(emptyList())
    }

    actual fun DrawScope.drawPatches(target: Rect, canvasWidth: Int, canvasHeight: Int) {
        drawIntoCanvas { canvas ->
            for (placed in images.images) {
                canvas.skiaCanvas.drawImageRect(
                    placed.image,
                    SkiaRect.makeWH(placed.image.width.toFloat(), placed.image.height.toFloat()),
                    subtitleDrawRect(target, canvasWidth, canvasHeight, placed.x, placed.y, placed.image.width, placed.image.height).toSkia(),
                    SamplingMode.LINEAR,
                    null,
                    true,
                )
            }
        }
    }

    actual override fun close() = images.close()
}

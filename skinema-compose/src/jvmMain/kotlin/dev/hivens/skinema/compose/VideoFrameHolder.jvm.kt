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
 * The largest side a picture may have and still be drawn from planes.
 *
 * A plane is one texture, and a shader does not tile a texture the way Skia
 * tiles an image drawn on its own: past what the GPU takes in one piece the
 * picture would not be drawn at all. What a GPU takes cannot be asked from
 * here, so this is the smallest limit a desktop GPU of the last decade has,
 * which still covers an 8K picture.
 */
internal const val LARGEST_TEXTURE_SIDE = 8192

/** Whether a [width] x [height] picture is drawn from planes, or has to be an RGBA image. */
internal fun fitsOneTexture(width: Int, height: Int): Boolean = maxOf(width, height) <= LARGEST_TEXTURE_SIDE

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

    // Held while the side that is no longer fed lets its frame go, and while
    // the draw looks at both sides. A draw that read one side before the
    // change and the other after it would find both empty.
    private val handover = Any()

    // Which of the two holds the newest frame. Under [handover].
    private var newestInPlanes = false

    // Whether the pictures arriving fit a texture. Read and written by the
    // thread that updates.
    private var drawsFromPlanes = true

    // Whether the player has been asked for what is on screen already. Read
    // and written by the thread that updates.
    private var askedForShown = false

    // The slot the last update copied from. Its array is the player's until
    // the next acquire, which only this same thread makes.
    @Volatile
    private var last: VideoPlayer.FrameSlot? = null

    // Whether that slot's picture went up as planes. With [last].
    @Volatile
    private var lastShownFromPlanes = false

    actual fun update(player: VideoPlayer): Boolean {
        // The frame on screen went to the holder before this one, and a player
        // that is paused has no other to give.
        if (!askedForShown) {
            askedForShown = true
            player.offerAgain()
        }
        val slot = (if (TAKES_PLANES && drawsFromPlanes) player.acquireFramePlanes() else player.acquireFrame()) ?: return false
        // Decided by the picture in hand, for the ones after it: a stream's
        // pictures are of one size, and the first of another size is taken
        // the way the last one was.
        drawsFromPlanes = fitsOneTexture(slot.width, slot.height)
        val shown = show(slot)
        // After it is up, so that a copy never puts this slot's size to the
        // picture before it.
        if (shown) {
            last = slot
            lastShownFromPlanes = slot.planes != null && drawsFromPlanes
        }
        return shown
    }

    private fun show(slot: VideoPlayer.FrameSlot): Boolean {
        val layout = slot.planes ?: return showRgba(slot.width, slot.height, slot.rgba)
        if (!drawsFromPlanes) {
            val rgba = ByteArray(slot.width * slot.height * 4)
            layout.toRgba(slot.width, slot.height, slot.rgba, rgba)
            return showRgba(slot.width, slot.height, rgba)
        }
        return showPlanes(
            slot.width, slot.height, slot.rgba,
            layout.kr, layout.kb, layout.fullRange, layout.chromaShiftX, layout.chromaShiftY,
        )
    }

    /** Makes [rgba] the frame to draw. False once the holder is closed. */
    internal fun showRgba(width: Int, height: Int, rgba: ByteArray): Boolean {
        if (frames.update(width, height, rgba) == null) return false
        // The side that is no longer fed lets its last frame go, or it would
        // keep whole pictures for as long as the other plays. After the new
        // frame is up, never before: the draw must always find one.
        synchronized(handover) {
            if (newestInPlanes) {
                newestInPlanes = false
                planes.clear()
            }
        }
        return true
    }

    /** Makes the picture in [samples] the frame to draw, as [VideoPlanesImage.update] takes it. False once the holder is closed. */
    internal fun showPlanes(
        width: Int,
        height: Int,
        samples: ByteArray,
        kr: Float,
        kb: Float,
        fullRange: Boolean,
        chromaShiftX: Float,
        chromaShiftY: Float,
    ): Boolean {
        if (planes.update(width, height, samples, kr, kb, fullRange, chromaShiftX, chromaShiftY) == null) return false
        synchronized(handover) {
            if (!newestInPlanes) {
                newestInPlanes = true
                frames.clear()
            }
        }
        return true
    }

    actual fun frameForDraw(): DrawableFrame? {
        frames.reclaim()
        planes.reclaim()
        // One of the two is empty but for the moment between a frame of the
        // other kind arriving and the old side letting go, and then the old
        // side still holds a frame to draw.
        return synchronized(handover) { planes.frame?.let(::PlanesFrame) ?: frames.image?.let(::SkiaFrame) }
    }

    actual fun copyPixels(): RgbaPixels? {
        val slot = last ?: return null
        val layout = slot.planes ?: return RgbaPixels(slot.width, slot.height, slot.rgba.copyOf(slot.width * slot.height * 4))
        // What was drawn, where it was drawn through the shader: that
        // interpolates the chroma, and a copy converted the plain way would
        // differ from the picture on screen along every edge of colour.
        val drawn = if (lastShownFromPlanes) planes.copyRgba() else null
        if (drawn != null) return RgbaPixels(slot.width, slot.height, drawn)
        val rgba = ByteArray(slot.width * slot.height * 4)
        layout.toRgba(slot.width, slot.height, slot.rgba, rgba)
        return RgbaPixels(slot.width, slot.height, rgba)
    }

    actual override fun close() {
        last = null
        lastShownFromPlanes = false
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

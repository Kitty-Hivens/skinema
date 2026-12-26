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

private class SkiaFrame(private val image: Image, private val drawn: (DrawnFrom) -> Unit) : DrawableFrame {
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
        drawn(DrawnFrom.Rgba)
    }
}

private class PlanesFrame(
    private val frame: VideoPlanesImage.Frame,
    private val drawn: (DrawnFrom) -> Unit,
    private val step: (PlanesStep) -> Unit,
    private val failed: (Throwable) -> Unit,
) : DrawableFrame {
    override val width: Int get() = frame.width
    override val height: Int get() = frame.height

    override fun DrawScope.drawInto(dst: Rect) {
        drawIntoCanvas { canvas ->
            try {
                step(PlanesStep.DRAW)
                frame.draw(canvas.skiaCanvas, dst.toSkia())
            } catch (t: Throwable) {
                // A frame kept past the draw that took it is the caller's
                // mistake, and says nothing about planes.
                if (frame.isGivenUp) throw t
                failed(t)
                return
            }
        }
        drawn(DrawnFrom.Planes)
    }
}

/** Where a picture in planes can fail. See [VideoFrameHolder.beforePlanes]. */
internal enum class PlanesStep { TAKE, DRAW }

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
 * The desktop's holder. A frame is an RGBA image in [VideoFrameImage]. With
 * [planes] one that can stay in the planes it was decoded into is drawn from
 * them through [VideoPlanesImage], with the conversion to colour left to the
 * GPU. Both keep the borrow rule described on the expect.
 *
 * `-Dskinema.planes=true` or `false` outranks the parameter, for telling the two
 * apart in an application that has no switch of its own.
 */
actual class VideoFrameHolder actual constructor(planes: Boolean) : AutoCloseable {

    private val frames = VideoFrameImage()

    // Null where planes were not asked for: nothing of theirs is then so much
    // as loaded.
    private val planar: VideoPlanesImage? = if (planesAskedFor(planes)) VideoPlanesImage() else null

    @Volatile
    private var lastDrawnFrom: DrawnFrom? = null

    actual val drawnFrom: DrawnFrom? get() = lastDrawnFrom

    @Volatile
    private var failure: Throwable? = null

    actual val planesFailure: Throwable? get() = failure

    // Set by a draw from planes that failed. The frame it was given is still the
    // newest and is not tried again.
    @Volatile
    private var planesUndrawable = false

    // Whether the player is to be asked for the picture on screen. A new holder
    // asks, since that one went to the holder before it, and so does one whose
    // draw was left empty. A paused player has no other to give.
    @Volatile
    private var askForShown = true

    internal actual val owesPicture: Boolean get() = askForShown && planesUndrawable

    /** Called ahead of each step of a picture in planes. No picture makes one fail here, so a test does it by throwing from this. */
    internal var beforePlanes: (PlanesStep) -> Unit = {}

    // What has been drawn since [frameForDraw] last looked. The drawing
    // thread's own.
    private var handedToDraw: DrawnFrom? = null
    private val noteDrawn = { from: DrawnFrom -> handedToDraw = from }
    private val noteUndrawable = { thrown: Throwable ->
        planesUndrawable = true
        failure = thrown
        // Last: an update that sees it has to see the rest.
        askForShown = true
    }

    // Held while the side that is no longer fed lets its frame go, and while
    // the draw looks at both sides. A draw that read one side before the
    // change and the other after it would find both empty.
    private val handover = Any()

    // Which of the two holds the newest frame. Under [handover].
    private var newestInPlanes = false

    // Whether the pictures arriving fit a texture. Read and written by the
    // thread that updates.
    private var drawsFromPlanes = true

    // The slot the last update copied from. Its array is the player's until
    // the next acquire, which only this same thread makes.
    @Volatile
    private var last: VideoPlayer.FrameSlot? = null

    // Whether that slot's picture went up in planes. With [last].
    @Volatile
    private var lastShownFromPlanes = false

    actual fun update(player: VideoPlayer): Boolean {
        if (askForShown) {
            askForShown = false
            player.offerAgain()
        }
        val slot = (if (takesPlanes()) player.acquireFramePlanes() else player.acquireFrame()) ?: return false
        // Decided by the picture in hand, for the ones after it: a stream's
        // pictures are of one size, and the first of another size is taken
        // the way the last one was.
        drawsFromPlanes = fitsOneTexture(slot.width, slot.height)
        val inPlanes = takesPlanes() && showsInPlanes(slot)
        val shown = inPlanes || showsAsRgba(slot)
        // After it is up, so that a copy never puts this slot's size to the
        // picture before it.
        if (shown) {
            last = slot
            lastShownFromPlanes = inPlanes
        }
        return shown
    }

    private fun takesPlanes(): Boolean = planar != null && failure == null && drawsFromPlanes

    /** False for a picture that is RGBA, for one that planes failed on just now, and once the holder is closed. */
    private fun showsInPlanes(slot: VideoPlayer.FrameSlot): Boolean {
        val layout = slot.planes ?: return false
        return try {
            showPlanes(
                slot.width, slot.height, slot.rgba,
                layout.kr, layout.kb, layout.fullRange, layout.chromaShiftX, layout.chromaShiftY,
            )
        } catch (t: Throwable) {
            failure = t
            false
        }
    }

    private fun showsAsRgba(slot: VideoPlayer.FrameSlot): Boolean {
        val layout = slot.planes ?: return showRgba(slot.width, slot.height, slot.rgba)
        val rgba = ByteArray(slot.width * slot.height * 4)
        layout.toRgba(slot.width, slot.height, slot.rgba, rgba)
        return showRgba(slot.width, slot.height, rgba)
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
                planar?.clear()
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
        beforePlanes(PlanesStep.TAKE)
        if (checkNotNull(planar).update(width, height, samples, kr, kb, fullRange, chromaShiftX, chromaShiftY) == null) return false
        synchronized(handover) {
            if (!newestInPlanes) {
                newestInPlanes = true
                frames.clear()
            }
        }
        return true
    }

    actual fun frameForDraw(): DrawableFrame? {
        handedToDraw?.let {
            handedToDraw = null
            lastDrawnFrom = it
        }
        frames.reclaim()
        planar?.reclaim()
        // One of the two is empty but for the moment between a frame of the
        // other kind arriving and the old side letting go, and then the old
        // side still holds a frame to draw.
        return synchronized(handover) {
            val inPlanes = if (planesUndrawable) null else planar?.frame
            inPlanes?.let { PlanesFrame(it, noteDrawn, beforePlanes, noteUndrawable) } ?: frames.image?.let { SkiaFrame(it, noteDrawn) }
        }
    }

    actual fun copyPixels(): RgbaPixels? {
        val slot = last ?: return null
        val layout = slot.planes ?: return RgbaPixels(slot.width, slot.height, slot.rgba.copyOf(slot.width * slot.height * 4))
        // What was drawn, where it was drawn through the shader: that
        // interpolates the chroma, and a copy converted the plain way would
        // differ from the picture on screen along every edge of colour. That
        // copy still beats none, so it is what a failure here comes to.
        val drawn = if (lastShownFromPlanes) runCatching { planar?.copyRgba() }.getOrNull() else null
        if (drawn != null) return RgbaPixels(slot.width, slot.height, drawn)
        val rgba = ByteArray(slot.width * slot.height * 4)
        layout.toRgba(slot.width, slot.height, slot.rgba, rgba)
        return RgbaPixels(slot.width, slot.height, rgba)
    }

    actual override fun close() {
        last = null
        lastShownFromPlanes = false
        frames.close()
        planar?.close()
    }
}

/** What `-Dskinema.planes` says, and [asked] where it says neither yes nor no. */
internal fun planesAskedFor(asked: Boolean): Boolean = System.getProperty("skinema.planes")?.toBooleanStrictOrNull() ?: asked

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

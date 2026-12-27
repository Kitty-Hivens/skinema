package dev.hivens.skinema.compose

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.DrawScope
import dev.hivens.skinema.player.VideoPlayer
import dev.hivens.skinema.subtitles.SubtitleOverlay

/**
 * One frame ready to draw: its stored size and a way to put it in a rect.
 * Only valid on the drawing thread, during the draw that took it.
 */
interface DrawableFrame {
    val width: Int
    val height: Int

    /** Draws the whole frame into [dst], under whatever transform the scope carries. */
    fun DrawScope.drawInto(dst: Rect)
}

/** What the picture on screen is drawn from. See [VideoFrameHolder.drawnFrom]. */
enum class DrawnFrom {
    /** An image of the frame's RGBA, converted on the CPU. The desktop's ordinary way. */
    Rgba,

    /** The planes the frame was decoded into, turned into colour by a shader as it is drawn. Desktop only, and only where asked for. */
    Planes,

    /** The image the GPU drew the frame into. Android's way, and its only one. */
    HardwareImage,
}

/** A frame's pixels on the CPU: RGBA8888, straight alpha, tightly packed. */
class RgbaPixels(val width: Int, val height: Int, val rgba: ByteArray)

/**
 * A player's frames, held for drawing in Compose: what [VideoSurface] draws
 * through, and what a consumer drawing frames its own way (a [androidx.compose.ui.graphics.painter.Painter]
 * of its own, say) uses instead of reaching for a platform type.
 *
 * Two sides, and the split is the point. [update] takes the player's freshest
 * frame, from whatever thread pumps it. [frameForDraw] hands the drawing
 * thread the frame to draw. A frame the drawing side may still be using is
 * never freed under it: the holder frees a superseded frame only once the
 * draws after it have taken a newer one. On the desktop a frame is copied from
 * the player into a Skia image of its RGBA. On Android it is the hardware image
 * the GPU drew, wrapped with no copy.
 *
 * With [planes] the desktop draws a picture from the planes it was decoded into
 * wherever it can stay in them, which is every eight-bit 4:2:0 one, through a
 * shader. That is less than half the bytes and no conversion on the CPU, and at
 * 4K60 the difference between dropping frames and keeping up. It is off unless
 * asked for, because it has been seen on few GPUs: what draws it is the
 * driver's own compiler, and a driver that fails there draws nothing and says
 * nothing. A failure that is raised puts the holder back on RGBA by itself
 * ([planesFailure]). Android has one way of drawing and ignores it.
 *
 * Any number of holders draw in one frame of a window, with planes or without:
 * each keeps memory of its own. One holder is drawn in one place at a time.
 * [frameForDraw] called a second time in the same frame gives up what the first
 * call returned, and with planes the memory behind that can then be written
 * again before the window has drawn it, which shows as a torn picture.
 *
 * One holder per player, as one surface per player: the player's mailbox has
 * one reader. One can follow another, though: the first [update] of a new
 * holder takes the frame already on screen where there is no newer one
 * ([VideoPlayer.offerAgain]), so a paused player has its picture in it too.
 */
expect class VideoFrameHolder(planes: Boolean = false) : AutoCloseable {

    /**
     * What the last picture to reach the screen was drawn from, null before the
     * first. Readable from any thread.
     *
     * It is known one draw late. A window records a drawing and gives it to the
     * GPU after, so a frame counts once the draw after it begins. With planes
     * asked for this can still say [DrawnFrom.Rgba] and nothing be wrong: the
     * first frames of a player arrive as RGBA, and so does every picture that is
     * not eight-bit 4:2:0. [planesFailure] is what tells that from a failure.
     */
    val drawnFrom: DrawnFrom?

    /**
     * What ended drawing from planes in this holder, null while nothing has.
     * Every picture after it is drawn from RGBA. Readable from any thread.
     *
     * A failure on the way in costs nothing, the same picture goes up as RGBA.
     * One while drawing leaves that draw empty, and the picture comes back with
     * the next [update], of a paused player too. What cannot be seen from here is
     * a GPU driver that fails to build the shader: Skia raises nothing for it,
     * and the picture is blank with no failure to show.
     */
    val planesFailure: Throwable?

    /** Whether a draw was left empty and an [update] is what brings its picture back. */
    internal val owesPicture: Boolean

    /** Takes [player]'s freshest frame; true when there was one this holder has not had. */
    fun update(player: VideoPlayer): Boolean

    /** The frame to draw now, or null before the first. On the drawing thread. */
    fun frameForDraw(): DrawableFrame?

    /**
     * The pixels of the frame the last [update] took, copied out, or null
     * before the first. Call it from the thread that calls [update]: that
     * thread is what decides when a frame is superseded.
     */
    fun copyPixels(): RgbaPixels?

    /** Frees every frame held. A teardown: nothing is updated or drawn through the holder after it. */
    override fun close()
}

/** The subtitle overlay, held for drawing the way [VideoFrameHolder] holds frames. */
internal expect class SubtitleOverlayHolder() : AutoCloseable {

    /** Takes [overlay]'s patches. An overlay with none is a clear. */
    fun update(overlay: SubtitleOverlay)

    /** Drops what is shown, keeping the drawing side's borrow rule. */
    fun clear()

    /** Draws the patches, mapping the overlay's canvas onto [target]. */
    fun DrawScope.drawPatches(target: Rect, canvasWidth: Int, canvasHeight: Int)

    override fun close()
}

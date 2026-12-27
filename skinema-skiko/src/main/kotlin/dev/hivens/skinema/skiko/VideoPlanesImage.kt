package dev.hivens.skinema.skiko

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Data
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Shader
import org.jetbrains.skia.Surface
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_BYTE

/**
 * Holds the current video frame as the three planes it was decoded into and
 * draws it through a shader that turns them into colour. What [VideoFrameImage]
 * is for a frame that arrives as RGBA, for one that arrives as eight-bit 4:2:0.
 *
 * The planes are less than half of what the same picture weighs as RGBA, and
 * nothing converts them on the CPU: each goes to Skia as a one-channel image,
 * and the matrix, the range and the chroma upsampling happen per screen pixel
 * on whatever Skia draws with.
 *
 * ## Which thread does what
 *
 * As in [VideoFrameImage]: [update] runs on whatever thread rasters, [frame]
 * is how the drawing thread takes the current picture, [reclaim] hands that
 * borrow back a frame early, and [close] may come from either. A draw or a
 * copy that is under way when the frame is given up finishes, and the frame
 * goes after it.
 *
 * ## The memory is reused
 *
 * This is where the two differ. An RGBA image owns a copy made for it. The
 * planes of a frame live in one of three sets of buffers that [update] writes
 * in turn, because memory taken fresh for every frame costs more than the
 * copy into it. A set is written again once neither side can name the frame
 * that was drawn from it: it is not the current one, and it is not the one
 * the drawing thread took last.
 *
 * So a [Frame] is good for the draw that took it and no longer, which is the
 * rule [VideoFrameImage] asks for as well: read [frame] once per draw and do
 * not keep the result. A frame kept past the next read is closed, and drawing
 * it is refused. What a renderer recorded from a frame and rasterises later is
 * another matter, since Skia keeps what a recorded picture draws from alive:
 * that shows whatever the buffers hold by then. A renderer that records has
 * to let each recording be drawn before it takes the frame after it, which
 * Skiko's window does and `VideoSurface` waits for.
 *
 * The picture is taken for sRGB, as an untagged RGBA image is, and the shader
 * brings it into the colour space the destination names, so the two draw
 * alike on a Display P3 surface as on an sRGB one. One destination it does not
 * tell apart: what it asks a surface in linear sRGB answers as one that names
 * no space at all does, so that is handed the colour as it is, which is too
 * bright there.
 *
 * A picture has to fit one texture of whatever draws it, since a shader does
 * not tile the way an image drawn on its own does.
 *
 * The buffers are written through `java.lang.foreign`, so the module this
 * class is loaded in needs `--enable-native-access`, as skinema-core does.
 */
class VideoPlanesImage : AutoCloseable {

    /** One frame ready to draw, [width] x [height] before any scaling. */
    class Frame internal constructor(
        val width: Int,
        val height: Int,
        internal val buffers: PlaneBuffers,
        private val images: List<Image>,
        private val samplers: List<Shader>,
        private val shader: Shader,
    ) {

        // A frame is given up by whichever thread takes the next one or closes
        // the holder, and Skia takes a closed object for a null pointer: using
        // one ends the process. So its objects go with its last user.
        private var users = 0
        private var givenUp = false

        /** Whether [draw] refuses this frame: a newer one was taken, or its holder closed. */
        val isGivenUp: Boolean @Synchronized get() = givenUp

        /** Keeps the frame's objects until [letGo]. False for a frame already given up. */
        @Synchronized
        internal fun hold(): Boolean {
            if (givenUp) return false
            users++
            return true
        }

        @Synchronized
        internal fun letGo() {
            if (--users == 0 && givenUp) free()
        }

        /**
         * Draws the whole picture into [dst], under whatever transform [canvas]
         * carries. Refused for a frame that has been superseded and given up.
         */
        fun draw(canvas: Canvas, dst: Rect) {
            check(hold()) { "this frame was given up when a newer one was taken or its holder closed, read frame once per draw" }
            try {
                drawHeld(canvas, dst)
            } finally {
                letGo()
            }
        }

        /** [draw] for a caller that holds the frame already. */
        internal fun drawHeld(canvas: Canvas, dst: Rect) {
            // It is the shader that is scaled and not the canvas. The rectangle
            // then reaches Skia as it was given, and covers the pixels an image
            // drawn into it would. Scaled down and up again its edges round,
            // which costs a row where one lies on the middle of a pixel.
            val placed = Matrix33.makeTranslate(dst.left, dst.top)
                .makeConcat(Matrix33.makeScale(dst.width / width, dst.height / height))
            shader.makeWithLocalMatrix(placed).use { scaled ->
                Paint().use { paint ->
                    // An image drawn into a rect has hard edges. So does this.
                    paint.isAntiAlias = false
                    paint.shader = scaled
                    canvas.drawRect(dst, paint)
                }
            }
        }

        @Synchronized
        internal fun close() {
            if (givenUp) return
            givenUp = true
            if (users == 0) free()
        }

        private fun free() {
            shader.close()
            samplers.forEach { it.close() }
            images.forEach { it.close() }
        }
    }

    private val lock = Any()

    // The current frame and the drawing thread's borrow against an older one,
    // as in VideoFrameImage. Both guarded by [lock].
    private var current: Frame? = null
    private var lastDrawn: Frame? = null

    // Superseded frames still spoken for: the drawing thread's borrow, so it
    // is empty or holds one.
    private val retired = ArrayDeque<Frame>()

    // The buffer sets of the current geometry, three at most, and the one an
    // [update] is writing outside the lock.
    private val ring = ArrayList<PlaneBuffers>(RING)
    private var filling: PlaneBuffers? = null

    private var closed = false

    /**
     * The current frame, null before the first [update], after a [clear] and
     * after [close]. Reading it is the drawing thread's borrow: that frame
     * stays drawable until this is read again.
     */
    val frame: Frame? get() = synchronized(lock) {
        current.also {
            lastDrawn = it
            disposeUnreachable()
        }
    }

    /**
     * The current picture as RGBA8888, opaque and tightly packed, or null
     * where there is no current frame. It is made the way [Frame.draw] draws
     * the picture at its own size, chroma interpolated and all, so it is what
     * a screen showed and not what a conversion on the CPU would give.
     *
     * From the thread that calls [update], which is what keeps the picture
     * from being replaced under it. The shader runs on the CPU here, over the
     * whole picture, a quarter of a second at 1080p on a laptop, so this is
     * for a snapshot and not for every frame.
     */
    fun copyRgba(): ByteArray? {
        // Held from under the lock, so that a close on the other thread comes
        // before the copy or waits with the frame until after it.
        val frame = synchronized(lock) { current?.takeIf { it.hold() } } ?: return null
        try {
            return copyOf(frame)
        } finally {
            frame.letGo()
        }
    }

    private fun copyOf(frame: Frame): ByteArray? {
        val info = ImageInfo(frame.width, frame.height, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
        return Surface.makeRaster(info).use { surface ->
            frame.drawHeld(surface.canvas, Rect.makeWH(frame.width.toFloat(), frame.height.toFloat()))
            Bitmap().use { bitmap ->
                check(bitmap.allocPixels(info)) { "no memory for a ${frame.width}x${frame.height} copy" }
                check(surface.readPixels(bitmap, 0, 0)) { "the drawn picture could not be read back" }
                bitmap.readPixels(info, frame.width * 4, 0, 0)
            }
        }
    }

    /** Superseded frames still spoken for, one at most. */
    val pending: Int get() = synchronized(lock) { retired.size }

    /** How many sets of buffers are held for the current geometry, three at most. */
    internal val bufferSets: Int get() = synchronized(lock) { ring.size }

    /**
     * Replaces [frame] with the picture in [planes] and returns it, or null
     * once [close] has run. The bytes are copied, so the caller's buffer is
     * free for reuse immediately.
     *
     * [planes] holds a [width] x [height] picture as three planes back to
     * back: luma, then Cb, then Cr, eight bits a sample, row-major and tightly
     * packed, each chroma plane half the luma plane each way, rounded up.
     *
     * [kr] and [kb] are the weights of red and blue in luma, which pick the
     * matrix (0.2126 and 0.0722 for BT.709). [fullRange] says whether the
     * samples use all of 0..255 or the studio range. The shifts place the
     * chroma: the chroma coordinate of luma position `p` is `p / 2 + shift`,
     * so a quarter texel across is chroma sited beside the left luma sample.
     */
    fun update(
        width: Int,
        height: Int,
        planes: ByteArray,
        kr: Float,
        kb: Float,
        fullRange: Boolean,
        chromaShiftX: Float,
        chromaShiftY: Float,
    ): Frame? {
        require(width > 0 && height > 0) { "a frame must have positive dimensions, got ${width}x$height" }
        val needed = width.toLong() * height + 2L * halfRoundedUp(width) * halfRoundedUp(height)
        // The copy below reads this many bytes whatever the array holds.
        require(planes.size >= needed) { "a ${width}x$height picture in planes needs $needed bytes, got ${planes.size}" }
        require(kr > 0f && kb > 0f && kr + kb < 1f) { "kr and kb are luma weights that leave one for green, got $kr and $kb" }

        val target = synchronized(lock) {
            if (closed) return null
            freeBuffers(width, height).also { filling = it }
        }
        // Filled and wrapped OUTSIDE the lock, which the drawing thread takes
        // on every read. Nothing else can reach these buffers meanwhile: they
        // back neither the current frame nor the one being drawn, and a close
        // leaves the set being filled to this call.
        val next = try {
            target.fill(planes)
            frameOf(target, kr, kb, fullRange, chromaShiftX, chromaShiftY)
        } catch (t: Throwable) {
            synchronized(lock) {
                filling = null
                if (closed) target.close()
            }
            throw t
        }
        synchronized(lock) {
            filling = null
            if (closed) {
                next.close()
                target.close()
                return null
            }
            current?.let { retired.addLast(it) }
            current = next
            disposeUnreachable()
            return next
        }
    }

    /**
     * Drops the current frame without a new one, and the buffers with it,
     * keeping the drawing thread's borrow: that frame holds the memory it
     * draws from by itself. For a holder whose next frames arrive some other
     * way, which would otherwise keep two or three pictures' worth of memory
     * for as long as it lives.
     */
    fun clear() {
        synchronized(lock) {
            current?.let { retired.addLast(it) }
            current = null
            disposeUnreachable()
            // The set an update is writing right now stays: that update is
            // about to publish from it.
            val sets = ring.iterator()
            while (sets.hasNext()) {
                val buffers = sets.next()
                if (buffers === filling) continue
                sets.remove()
                buffers.close()
            }
        }
    }

    /**
     * Gives up the drawing thread's borrow, from the drawing thread at the
     * start of a draw. Optional, as [VideoFrameImage.reclaim] is.
     */
    fun reclaim() {
        synchronized(lock) {
            lastDrawn = null
            disposeUnreachable()
        }
    }

    override fun close() {
        synchronized(lock) {
            closed = true
            lastDrawn = null
            disposeUnreachable()
            current?.close()
            current = null
            for (buffers in ring) if (buffers !== filling) buffers.close()
            ring.clear()
        }
    }

    /** A buffer set neither side can name a frame of. Under [lock]. */
    private fun freeBuffers(width: Int, height: Int): PlaneBuffers {
        if (ring.isNotEmpty() && !ring[0].fits(width, height)) {
            // Another geometry. The frames still in hand hold their own
            // references to the memory they draw from, so letting go of ours
            // frees it when they go.
            ring.forEach { it.close() }
            ring.clear()
        }
        val shown = current?.buffers
        val drawn = lastDrawn?.buffers
        ring.firstOrNull { it !== shown && it !== drawn }?.let { return it }
        // Two are spoken for at most, so the ring never grows past three.
        return PlaneBuffers(width, height).also { ring += it }
    }

    /** Closes every retired frame the drawing thread can no longer name. Under [lock]. */
    private fun disposeUnreachable() {
        val iterator = retired.iterator()
        while (iterator.hasNext()) {
            val frame = iterator.next()
            if (frame === lastDrawn) continue
            iterator.remove()
            frame.close()
        }
    }

    private fun frameOf(
        buffers: PlaneBuffers,
        kr: Float,
        kb: Float,
        fullRange: Boolean,
        chromaShiftX: Float,
        chromaShiftY: Float,
    ): Frame {
        // What is made here is native, so a throw part way closes what there
        // is rather than leaving it to a cleaner that runs whenever it runs.
        val made = ArrayList<AutoCloseable>()
        try {
            val images = buffers.planes.map { Image.makeRaster(it.info, it.data, it.width).also(made::add) }
            val samplers = images.map {
                it.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR).also(made::add)
            }
            val shader = RuntimeShaderBuilder(effect).use { builder ->
                builder.child("luma", samplers[0])
                builder.child("cb", samplers[1])
                builder.child("cr", samplers[2])
                builder.uniform("toRgb", yuvToRgb(kr, kb, fullRange))
                builder.uniform("black", if (fullRange) 0f else 16f / 255f, 128f / 255f, 128f / 255f)
                builder.uniform("chromaShift", chromaShiftX, chromaShiftY)
                builder.makeShader()
            }.also(made::add)
            return Frame(buffers.width, buffers.height, buffers, images, samplers, shader)
        } catch (t: Throwable) {
            for (thing in made.asReversed()) {
                try {
                    thing.close()
                } catch (_: Throwable) {
                    // The throw on its way out is the one worth hearing.
                }
            }
            throw t
        }
    }

    private companion object {
        const val RING = 3

        // The planes are alpha-only images so that nothing colour-manages the
        // samples on their way in: they are not colours until the matrix has
        // been through them. Once they are, the colour is sRGB and has to
        // reach the destination's space. A shader is not told what that is,
        // so it asks what linear sRGB red and grey come out as there. Red
        // unchanged is the sRGB gamut, and grey at a half or at sRGB's
        // encoding of a half is a destination that names no space or names
        // sRGB itself: the colour goes out as it is, which is every Compose
        // window and costs nothing. Anything else is converted in full.
        val effect: RuntimeEffect by lazy {
            RuntimeEffect.makeForShader(
                """
                uniform shader luma;
                uniform shader cb;
                uniform shader cr;
                uniform float3x3 toRgb;
                uniform float3 black;
                uniform float2 chromaShift;
                half4 main(float2 p) {
                    float2 c = p * 0.5 + chromaShift;
                    float3 yuv = float3(luma.eval(p).a, cb.eval(c).a, cr.eval(c).a);
                    half3 rgb = half3(saturate(toRgb * (yuv - black)));
                    half3 red = fromLinearSrgb(half3(1, 0, 0));
                    half grey = fromLinearSrgb(half3(0.5)).r;
                    if (distance(red, half3(1, 0, 0)) < 0.002 && (abs(grey - 0.5) < 0.002 || abs(grey - 0.7354) < 0.003)) {
                        return half4(rgb, 1);
                    }
                    half3 light = mix(rgb / 12.92, pow((rgb + 0.055) / 1.055, half3(2.4)), step(half3(0.04045), rgb));
                    return half4(fromLinearSrgb(light), 1);
                }
                """.trimIndent(),
            )
        }
    }
}

/** The memory of one frame's planes, owned by Skia and written from here. */
internal class PlaneBuffers(val width: Int, val height: Int) {

    class Plane(val width: Int, val height: Int) {
        val bytes: Int = Math.multiplyExact(width, height)
        val data: Data = Data.makeUninitialized(bytes)
        val memory: MemorySegment = MemorySegment.ofAddress(data.writableData()).reinterpret(bytes.toLong())
        val info: ImageInfo get() = ImageInfo(width, height, ColorType.ALPHA_8, ColorAlphaType.PREMUL)
    }

    val planes: List<Plane> = listOf(
        Plane(width, height),
        Plane(halfRoundedUp(width), halfRoundedUp(height)),
        Plane(halfRoundedUp(width), halfRoundedUp(height)),
    )

    fun fits(width: Int, height: Int): Boolean = width == this.width && height == this.height

    fun fill(source: ByteArray) {
        var at = 0
        for (plane in planes) {
            MemorySegment.copy(source, at, plane.memory, JAVA_BYTE, 0, plane.bytes)
            at += plane.bytes
        }
    }

    fun close() = planes.forEach { it.data.close() }
}

/** Half of [size], rounded up, which is what a chroma plane measures. Written so that no size overflows on the way. */
internal fun halfRoundedUp(size: Int): Int = size / 2 + size % 2

/**
 * The matrix that takes YUV to RGB once the black level and the chroma zero
 * have been subtracted: column by column, as SkSL reads a float3x3. Studio
 * range is stretched to full on the way, luma by 255/219 and chroma by 255/224.
 */
internal fun yuvToRgb(kr: Float, kb: Float, fullRange: Boolean): FloatArray {
    val kg = 1f - kr - kb
    val lumaScale = if (fullRange) 1f else 255f / 219f
    val chromaScale = if (fullRange) 1f else 255f / 224f
    return floatArrayOf(
        lumaScale, lumaScale, lumaScale,
        0f, -2f * kb * (1f - kb) / kg * chromaScale, 2f * (1f - kb) * chromaScale,
        2f * (1f - kr) * chromaScale, -2f * kr * (1f - kr) / kg * chromaScale, 0f,
    )
}

package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * Turns decoded pictures into RGBA8888 through swscale: the one place where
 * every pixel format a decoder hands out becomes the bytes a consumer draws.
 *
 * The contexts and buffers are built for one geometry and format, kept across
 * frames (allocating per frame would churn the GC) and rebuilt when a stream
 * changes either. Confined to the thread that converts, which need not be the
 * one that opened the file.
 *
 * [repackNv12] is [REPACKS_NV12] everywhere but in a test that compares the
 * two routes. See [rgbaSourceFormat].
 */
internal class RgbaConverter(private val repackNv12: Boolean = REPACKS_NV12) : AutoCloseable {

    private var ctx = MemorySegment.NULL
    private var width = 0
    private var height = 0
    private var format = Int.MIN_VALUE
    private var colorspace = Int.MIN_VALUE
    private var range = Int.MIN_VALUE

    // Set while pictures are repacked on their way to RGBA. The frame is
    // FFmpeg's own, so its planes carry the alignment and the slack swscale
    // reads and writes past a row.
    private var repackCtx = MemorySegment.NULL
    private var repackFrame = MemorySegment.NULL

    /**
     * Holds the buffers whose size is the current geometry's, so they can be
     * released when it changes. A stream that switches resolution (MPEG-TS, an
     * adaptive segment boundary) otherwise keeps every buffer it ever used for
     * the life of the decoder, several megabytes a switch and no ceiling. That
     * ends as a native out-of-memory, which arrives as a killed process rather
     * than an exception something could catch.
     *
     * Taken at the first conversion rather than at the open, because it is
     * confined to the thread that converts, and the open can be another's.
     */
    private var sized: Arena? = null
    private var dstData = MemorySegment.NULL
    private var dstStride = MemorySegment.NULL
    private var native = MemorySegment.NULL
    private var heap = ByteArray(0)

    private var closed = false

    /**
     * Converts [frame], a picture in system memory, and answers the array its
     * RGBA is in: [target] when that is the picture's size, and otherwise one
     * of this converter's own, which the next call overwrites.
     */
    fun convert(frame: MemorySegment, width: Int, height: Int, format: Int, target: ByteArray?): ByteArray {
        ensureContexts(width, height, format)
        ensureColorspaceDetails(frame, width, height)
        val planes = if (repackCtx == MemorySegment.NULL) frame else repacked(frame, height)

        // Checked, because the destination is not empty when this fails. The
        // arena zero-fills, so a refusal on the first frame publishes a fully
        // transparent black picture, and on any later one it publishes
        // whatever the buffer still holds, the PREVIOUS frame, as if it were
        // newly decoded. Either way the picture stops while the position runs
        // on and the state stays Playing, which is the one failure this
        // pipeline is built never to produce.
        Libav.checkAv(
            Libav.swsScale(
                ctx,
                planes.asSlice(LibavAbi.Frame.DATA),
                planes.asSlice(LibavAbi.Frame.LINESIZE),
                0,
                height,
                dstData,
                dstStride,
            ),
            "sws_scale(decode)",
        )
        val out = target?.takeIf { it.size == heap.size } ?: heap
        MemorySegment.copy(native, JAVA_BYTE, 0, out, 0, out.size)
        return out
    }

    /** [frame] in the layout [rgbaSourceFormat] chose for it. */
    private fun repacked(frame: MemorySegment, height: Int): MemorySegment {
        Libav.checkAv(
            Libav.swsScale(
                repackCtx,
                frame.asSlice(LibavAbi.Frame.DATA),
                frame.asSlice(LibavAbi.Frame.LINESIZE),
                0,
                height,
                repackFrame.asSlice(LibavAbi.Frame.DATA),
                repackFrame.asSlice(LibavAbi.Frame.LINESIZE),
            ),
            "sws_scale(repack)",
        )
        return repackFrame
    }

    private fun ensureContexts(width: Int, height: Int, format: Int) {
        if (ctx != MemorySegment.NULL && width == this.width && height == this.height && format == this.format) return
        // Forgotten as they are freed. What is cached below still describes
        // them until the end of this function, and a throw on the way there
        // must not leave a later frame of the old geometry a freed context.
        if (ctx != MemorySegment.NULL) {
            Libav.swsFreeContext(ctx)
            ctx = MemorySegment.NULL
        }
        if (repackCtx != MemorySegment.NULL) {
            Libav.swsFreeContext(repackCtx)
            repackCtx = MemorySegment.NULL
        }

        val source = rgbaSourceFormat(format, repackNv12)
        if (source != format) prepareRepack(width, height, format, source)
        ctx = Libav.swsGetContext(width, height, source, width, height, LibavAbi.AV_PIX_FMT_RGBA, LibavAbi.SWS_BILINEAR)
        if (ctx == MemorySegment.NULL) {
            throw LibavException("sws_getContext refused ${width}x$height format=$source")
        }
        sized?.close()
        val arena = Arena.ofConfined().also { sized = it }
        val bytes = width.toLong() * height * 4
        // swscale's packed-output writer emits whole SIMD blocks, rounding the
        // row width up to the block, so it spills past the last row for a width
        // that is not block-aligned (1080, say). The padding puts the spill in
        // slack instead of the next heap allocation, where it corrupts the heap
        // and surfaces as an abort far from here.
        native = arena.allocate(bytes + SWS_WRITE_PADDING)
        heap = ByteArray(bytes.toInt())
        // sws_scale takes plane arrays. RGBA is one plane, and slots 1..7 stay
        // NULL and zero.
        dstData = arena.allocate(ADDRESS, 8)
        dstData.setAtIndex(ADDRESS, 0, native)
        dstStride = arena.allocate(JAVA_INT, 8)
        dstStride.setAtIndex(JAVA_INT, 0, width * 4)
        // Cached LAST, once everything it describes exists. Published first,
        // an OutOfMemoryError on the heap buffer above (33 MB at 4K, 132 at
        // 8K) left the cache saying "this context matches" while dstData
        // still pointed into an arena that had just been closed, so every
        // later frame took the early return and died on sws_scale instead.
        this.width = width
        this.height = height
        this.format = format
        // A fresh context starts from swscale's defaults, and this makes the
        // next ensureColorspaceDetails apply the stream's own values again.
        colorspace = Int.MIN_VALUE
        range = Int.MIN_VALUE
    }

    /** Readies [repackCtx] and a frame of [planar] for it to write into. */
    private fun prepareRepack(width: Int, height: Int, format: Int, planar: Int) {
        if (repackFrame == MemorySegment.NULL) {
            repackFrame = Libav.avFrameAlloc().reinterpret(LibavAbi.Frame.SIZEOF)
            if (repackFrame == MemorySegment.NULL) throw LibavException("av_frame_alloc(repack) returned NULL")
        }
        Libav.avFrameUnref(repackFrame)
        repackFrame.set(JAVA_INT, LibavAbi.Frame.WIDTH, width)
        repackFrame.set(JAVA_INT, LibavAbi.Frame.HEIGHT, height)
        repackFrame.set(JAVA_INT, LibavAbi.Frame.FORMAT, planar)
        Libav.checkAv(Libav.avFrameGetBuffer(repackFrame, 0), "av_frame_get_buffer(repack)")
        repackCtx = Libav.swsGetContext(width, height, format, width, height, planar, LibavAbi.SWS_BILINEAR)
        if (repackCtx == MemorySegment.NULL) {
            throw LibavException("sws_getContext refused the repack of ${width}x$height format=$format")
        }
    }

    /**
     * Keeps the conversion's YUV matrix and sample range in step with what
     * the frames declare. Without this swscale converts everything with its
     * BT.601 and limited-range defaults: subtly wrong colours on every BT.709
     * (HD) file, crushed levels on full-range streams.
     *
     * Read off [frame] as it was decoded. A repacked copy carries the samples
     * and none of this.
     */
    private fun ensureColorspaceDetails(frame: MemorySegment, width: Int, height: Int) {
        val declared = frame.get(JAVA_INT, LibavAbi.Frame.COLORSPACE)
        val declaredRange = frame.get(JAVA_INT, LibavAbi.Frame.COLOR_RANGE)
        if (declared == colorspace && declaredRange == range) return
        val coefficients = Libav.swsGetCoefficients(swsCoefficientsFor(declared, width, height))
        val srcFullRange = if (declaredRange == LibavAbi.AVCOL_RANGE_JPEG) 1 else 0
        // RGBA output is always full range. Sources without a YUV matrix
        // (paletted gif, rgba apng) answer a negative and swscale keeps
        // its defaults, which is correct there.
        val applied = Libav.swsSetColorspaceDetails(ctx, coefficients, srcFullRange, coefficients, 1, 0, SWS_UNIT, SWS_UNIT)
        // Cached AFTER the call, not before it. Written first, a refusal for
        // any reason other than the no-matrix case above left the cache
        // saying "applied" for a geometry where it never was, and every later
        // frame took the early return. One refused call then meant the whole
        // stream converted with swscale's defaults instead of the file's own
        // matrix.
        if (applied >= 0) {
            colorspace = declared
            range = declaredRange
        }
    }

    /** Idempotent, since the decoder that owns this is closed more than once. */
    override fun close() {
        if (closed) return
        closed = true
        sized?.close()
        if (ctx != MemorySegment.NULL) Libav.swsFreeContext(ctx)
        if (repackCtx != MemorySegment.NULL) Libav.swsFreeContext(repackCtx)
        if (repackFrame != MemorySegment.NULL) {
            // av_frame_free takes AVFrame** and nulls the pointer.
            Arena.ofConfined().use { scratch ->
                val ptrPtr = scratch.allocate(ADDRESS)
                ptrPtr.set(ADDRESS, 0, repackFrame)
                Libav.avFrameFree(ptrPtr)
            }
        }
    }
}

/**
 * The layout a picture is converted to RGBA from: its own, or planar 4:2:0 in
 * place of NV12 where [repackNv12].
 *
 * swscale converts planar 4:2:0 to RGBA with code written for that pair. On
 * x86 it has none for NV12 and takes its general path instead, measured at
 * 36 ms for a 4K picture against 7.5, while repacking NV12 into planar costs
 * 2. NV12 is what every device here hands an eight-bit picture down as, so on
 * x86 this was most of what a hardware-decoded frame cost the CPU.
 *
 * Ten bits gain nothing by it: P010 measured 27 ms direct and 38 through its
 * planar twin. Measured on swscale 10.5, and to be measured again when the pin
 * moves.
 */
internal fun rgbaSourceFormat(format: Int, repackNv12: Boolean): Int =
    if (repackNv12 && format == LibavAbi.AV_PIX_FMT_NV12) LibavAbi.AV_PIX_FMT_YUV420P else format

/**
 * ARM is left as it was. swscale carries NEON converters for NV12 there, so a
 * repack should only add to the cost, and that has not been measured on one.
 */
internal val REPACKS_NV12: Boolean = !runsOnArm64()

/**
 * Slack after a swscale destination. Its packed writer can spill up to one
 * 16-pixel SIMD block past a width that is not block-aligned. Sized for the
 * widest output (RGBA64, 8 bytes a pixel, 128 bytes), so both the RGBA and the
 * RGBA64 targets are covered.
 */
internal const val SWS_WRITE_PADDING = 128L

/** 1.0 in swscale's 16.16 fixed point (brightness, contrast, saturation). */
internal const val SWS_UNIT = 1 shl 16

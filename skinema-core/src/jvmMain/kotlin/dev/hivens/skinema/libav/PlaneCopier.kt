package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import kotlin.math.abs

/**
 * Copies an eight-bit 4:2:0 picture out of a decoded frame as the three planes
 * [YuvPlanes] describes, with nothing converted: the samples leave as they
 * were decoded, minus the padding at the end of each row.
 *
 * NV12 carries its chroma interleaved, which is what every device hands a
 * picture down as. It is repacked into two planes on the way, by swscale,
 * whose code for that reads the frame once: a surface mapped from a device can
 * be slow memory to read, and a loop here would read it a byte at a time.
 *
 * Confined to the thread that converts, as [RgbaConverter] is.
 */
internal class PlaneCopier : AutoCloseable {

    private var repackCtx = MemorySegment.NULL
    private var repackFrame = MemorySegment.NULL
    private var repackWidth = 0
    private var repackHeight = 0

    private var closed = false

    /**
     * Copies [frame], a picture in system memory whose [format] [keepsPlanes],
     * into [target], which holds [YuvPlanes.byteCount] bytes. False, with
     * [target] untouched, for a frame that lacks a plane or whose rows are
     * shorter than the picture.
     */
    fun copy(frame: MemorySegment, width: Int, height: Int, format: Int, target: ByteArray): Boolean {
        val planar = if (format == LibavAbi.AV_PIX_FMT_NV12) repacked(frame, width, height) else frame
        for (plane in 0 until PLANES) {
            val data = planar.get(ADDRESS, LibavAbi.Frame.DATA + plane * ADDRESS.byteSize())
            val stride = planar.get(JAVA_INT, LibavAbi.Frame.LINESIZE + plane * JAVA_INT.byteSize())
            if (data == MemorySegment.NULL || abs(stride) < planeWidth(plane, width)) return false
        }
        var at = 0
        for (plane in 0 until PLANES) {
            val planeWidth = planeWidth(plane, width)
            val planeHeight = if (plane == 0) height else YuvPlanes.chromaHeight(height)
            val stride = planar.get(JAVA_INT, LibavAbi.Frame.LINESIZE + plane * JAVA_INT.byteSize()).toLong()
            val top = planar.get(ADDRESS, LibavAbi.Frame.DATA + plane * ADDRESS.byteSize()).address()
            // A picture stored bottom up (AMV, some MJPEG) has a negative
            // stride and its top row last in memory. The rows are a stride
            // apart either way, so the plane starts at whichever end is lower.
            val lowest = if (stride < 0) top + stride * (planeHeight - 1) else top
            val rows = MemorySegment.ofAddress(lowest).reinterpret(abs(stride) * (planeHeight - 1) + planeWidth)
            if (stride == planeWidth.toLong()) {
                MemorySegment.copy(rows, JAVA_BYTE, 0, target, at, planeWidth * planeHeight)
            } else {
                for (row in 0 until planeHeight) {
                    MemorySegment.copy(rows, JAVA_BYTE, top - lowest + row * stride, target, at + row * planeWidth, planeWidth)
                }
            }
            at += planeWidth * planeHeight
        }
        return true
    }

    private fun planeWidth(plane: Int, width: Int): Int = if (plane == 0) width else YuvPlanes.chromaWidth(width)

    /** [frame], which is NV12, with its chroma in two planes. */
    private fun repacked(frame: MemorySegment, width: Int, height: Int): MemorySegment {
        prepareRepack(width, height)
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
            "sws_scale(planes)",
        )
        return repackFrame
    }

    private fun prepareRepack(width: Int, height: Int) {
        if (repackCtx != MemorySegment.NULL && width == repackWidth && height == repackHeight) return
        // Forgotten as it is freed, for the reason RgbaConverter gives.
        if (repackCtx != MemorySegment.NULL) {
            Libav.swsFreeContext(repackCtx)
            repackCtx = MemorySegment.NULL
        }
        if (repackFrame == MemorySegment.NULL) {
            repackFrame = Libav.avFrameAlloc().reinterpret(LibavAbi.Frame.SIZEOF)
            if (repackFrame == MemorySegment.NULL) throw LibavException("av_frame_alloc(planes) returned NULL")
        }
        // The frame is FFmpeg's own, so its planes carry the alignment and the
        // slack swscale writes past a row.
        Libav.avFrameUnref(repackFrame)
        repackFrame.set(JAVA_INT, LibavAbi.Frame.WIDTH, width)
        repackFrame.set(JAVA_INT, LibavAbi.Frame.HEIGHT, height)
        repackFrame.set(JAVA_INT, LibavAbi.Frame.FORMAT, LibavAbi.AV_PIX_FMT_YUV420P)
        Libav.checkAv(Libav.avFrameGetBuffer(repackFrame, 0), "av_frame_get_buffer(planes)")
        val ctx = Libav.swsGetContext(
            width, height, LibavAbi.AV_PIX_FMT_NV12, width, height, LibavAbi.AV_PIX_FMT_YUV420P, LibavAbi.SWS_BILINEAR,
        )
        if (ctx == MemorySegment.NULL) throw LibavException("sws_getContext refused the repack of ${width}x$height NV12")
        repackCtx = ctx
        repackWidth = width
        repackHeight = height
    }

    /** Idempotent, since the decoder that owns this is closed more than once. */
    override fun close() {
        if (closed) return
        closed = true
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

    private companion object {
        const val PLANES = 3
    }
}

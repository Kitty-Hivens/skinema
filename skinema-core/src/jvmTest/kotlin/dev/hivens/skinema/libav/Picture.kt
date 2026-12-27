package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT

/**
 * One eight-bit 4:2:0 picture in both of its layouts, as frames FFmpeg
 * allocated, for what is tested on pictures built here rather than decoded:
 * NV12 only ever comes off a GPU, and no runner has one. Freed by [close].
 *
 * Chroma comes in blocks [chromaBlock] samples wide and tall. Two routes to
 * RGBA that treat the chroma between samples differently then differ only
 * where two blocks meet. A block of one makes every sample its own, which is
 * what a test of where each sample lands wants.
 */
internal class Picture(
    val width: Int,
    val height: Int,
    colorspace: Int,
    range: Int,
    private val chromaBlock: Int = 8,
) : AutoCloseable {

    val chromaWidth = (width + 1) / 2
    val chromaHeight = (height + 1) / 2

    val planar = frame(LibavAbi.AV_PIX_FMT_YUV420P, colorspace, range)
    val nv12 = frame(LibavAbi.AV_PIX_FMT_NV12, colorspace, range)

    init {
        for (y in 0 until height) {
            for (x in 0 until width) {
                put(planar, 0, x, y, luma(x, y))
                put(nv12, 0, x, y, luma(x, y))
            }
        }
        for (y in 0 until chromaHeight) {
            for (x in 0 until chromaWidth) {
                put(planar, 1, x, y, cb(x, y))
                put(planar, 2, x, y, cr(x, y))
                put(nv12, 1, x * 2, y, cb(x, y))
                put(nv12, 1, x * 2 + 1, y, cr(x, y))
            }
        }
    }

    /** The luma sample at ([x], [y]): a slope with a little texture. */
    fun luma(x: Int, y: Int): Byte = (16 + (x * 3 + y * 2 + (x xor y) % 7) % 220).toByte()

    /** The Cb sample at ([x], [y]) of the chroma plane. */
    fun cb(x: Int, y: Int): Byte = (40 + (x / chromaBlock * 53 + y / chromaBlock * 17) % 170).toByte()

    /** The Cr sample at ([x], [y]) of the chroma plane. */
    fun cr(x: Int, y: Int): Byte = (40 + (x / chromaBlock * 29 + y / chromaBlock * 71) % 170).toByte()

    /** How many bytes a row of [plane] takes in [frame], padding included. */
    fun stride(frame: MemorySegment, plane: Int): Int = frame.get(JAVA_INT, LibavAbi.Frame.LINESIZE + plane * 4L)

    private fun frame(format: Int, colorspace: Int, range: Int): MemorySegment {
        val f = Libav.avFrameAlloc().reinterpret(LibavAbi.Frame.SIZEOF)
        f.set(JAVA_INT, LibavAbi.Frame.WIDTH, width)
        f.set(JAVA_INT, LibavAbi.Frame.HEIGHT, height)
        f.set(JAVA_INT, LibavAbi.Frame.FORMAT, format)
        Libav.checkAv(Libav.avFrameGetBuffer(f, 0), "av_frame_get_buffer")
        f.set(JAVA_INT, LibavAbi.Frame.COLORSPACE, colorspace)
        f.set(JAVA_INT, LibavAbi.Frame.COLOR_RANGE, range)
        return f
    }

    private fun put(frame: MemorySegment, plane: Int, x: Int, y: Int, value: Byte) {
        val stride = stride(frame, plane)
        val data = frame.get(ADDRESS, LibavAbi.Frame.DATA + plane * 8L).reinterpret(stride.toLong() * (y + 1))
        data.set(JAVA_BYTE, y.toLong() * stride + x, value)
    }

    override fun close() {
        Arena.ofConfined().use { scratch ->
            val ptrPtr = scratch.allocate(ADDRESS)
            for (f in listOf(planar, nv12)) {
                ptrPtr.set(ADDRESS, 0, f)
                Libav.avFrameFree(ptrPtr)
            }
        }
    }
}

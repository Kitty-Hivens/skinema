package dev.hivens.skinema.libav

import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The route a picture takes out of a decoded frame when it stays in planes,
 * on pictures built here for the reason [RgbaConverterTest] gives.
 *
 * Every chroma sample is its own value, so a row or a plane landing one off
 * is a different array rather than the same colours a sample over.
 */
class PlaneCopierTest {

    private fun picture(width: Int, height: Int) = Picture(width, height, LibavAbi.AVCOL_SPC_BT709, 0, chromaBlock = 1)

    /** The planes [YuvPlanes] describes, written from what [picture] was built of. */
    private fun samplesOf(picture: Picture): ByteArray {
        val out = ByteArray(YuvPlanes.byteCount(picture.width, picture.height))
        var at = 0
        for (y in 0 until picture.height) for (x in 0 until picture.width) out[at++] = picture.luma(x, y)
        for (y in 0 until picture.chromaHeight) for (x in 0 until picture.chromaWidth) out[at++] = picture.cb(x, y)
        for (y in 0 until picture.chromaHeight) for (x in 0 until picture.chromaWidth) out[at++] = picture.cr(x, y)
        return out
    }

    private fun PlaneCopier.planesOf(picture: Picture, frame: MemorySegment, format: Int): ByteArray {
        val target = ByteArray(YuvPlanes.byteCount(picture.width, picture.height))
        assertTrue(copy(frame, picture.width, picture.height, format, target), "${picture.width}x${picture.height} as $format was refused")
        return target
    }

    // Rows that end where their samples do, rows FFmpeg pads, and odd sizes,
    // whose chroma planes round up.
    private val shapes = listOf(128 to 96, 1918 to 1080, 127 to 65, 3 to 3, 2 to 2)

    @Test
    fun `a planar picture leaves as the samples it holds`() {
        Fixtures.assumeDecodeEnvironment()
        for ((width, height) in shapes) {
            picture(width, height).use { picture ->
                val planes = PlaneCopier().use { it.planesOf(picture, picture.planar, LibavAbi.AV_PIX_FMT_YUV420P) }
                assertContentEquals(samplesOf(picture), planes, "${width}x$height")
            }
        }
    }

    /**
     * The case the row by row copy exists for, held apart so that it cannot
     * stop being exercised without anyone noticing: a build of FFmpeg that
     * padded no row would pass the test above on the other branch alone.
     */
    @Test
    fun `the padding FFmpeg puts after a row does not leave with it`() {
        Fixtures.assumeDecodeEnvironment()
        picture(1918, 1080).use { picture ->
            assertTrue(picture.stride(picture.planar, 0) > 1918, "this picture's rows were meant to be padded")
            val planes = PlaneCopier().use { it.planesOf(picture, picture.planar, LibavAbi.AV_PIX_FMT_YUV420P) }
            assertContentEquals(samplesOf(picture), planes)
        }
    }

    @Test
    fun `an NV12 picture leaves with its chroma in two planes`() {
        Fixtures.assumeDecodeEnvironment()
        for ((width, height) in shapes) {
            picture(width, height).use { picture ->
                val planes = PlaneCopier().use { it.planesOf(picture, picture.nv12, LibavAbi.AV_PIX_FMT_NV12) }
                assertContentEquals(samplesOf(picture), planes, "${width}x$height")
            }
        }
    }

    @Test
    fun `one copier follows a stream through its changes`() {
        Fixtures.assumeDecodeEnvironment()
        picture(64, 48).use { small ->
            picture(160, 90).use { large ->
                PlaneCopier().use { copier ->
                    val steps = listOf(
                        Triple(small, small.nv12, LibavAbi.AV_PIX_FMT_NV12),
                        Triple(large, large.nv12, LibavAbi.AV_PIX_FMT_NV12),
                        Triple(large, large.planar, LibavAbi.AV_PIX_FMT_YUV420P),
                        Triple(small, small.nv12, LibavAbi.AV_PIX_FMT_NV12),
                    )
                    for ((picture, frame, format) in steps) {
                        assertContentEquals(samplesOf(picture), copier.planesOf(picture, frame, format), "${picture.width}x${picture.height} as $format")
                    }
                }
            }
        }
    }

    /**
     * Turns [frame] bottom up in place, the way a decoder hands such a picture
     * out: each plane's pointer on the row that lies last in memory, and the
     * stride negated. Answers what puts the frame back as it was.
     */
    private fun turnBottomUp(picture: Picture, frame: MemorySegment): () -> Unit {
        val before = (0 until 3).map { plane ->
            frame.get(ADDRESS, LibavAbi.Frame.DATA + plane * 8L) to frame.get(JAVA_INT, LibavAbi.Frame.LINESIZE + plane * 4L)
        }
        for ((plane, was) in before.withIndex()) {
            val (data, stride) = was
            val rows = if (plane == 0) picture.height else picture.chromaHeight
            frame.set(ADDRESS, LibavAbi.Frame.DATA + plane * 8L, MemorySegment.ofAddress(data.address() + stride.toLong() * (rows - 1)))
            frame.set(JAVA_INT, LibavAbi.Frame.LINESIZE + plane * 4L, -stride)
        }
        return {
            for ((plane, was) in before.withIndex()) {
                frame.set(ADDRESS, LibavAbi.Frame.DATA + plane * 8L, was.first)
                frame.set(JAVA_INT, LibavAbi.Frame.LINESIZE + plane * 4L, was.second)
            }
        }
    }

    /** [samplesOf] with the rows of every plane in the opposite order. */
    private fun upsideDown(picture: Picture): ByteArray {
        val out = ByteArray(YuvPlanes.byteCount(picture.width, picture.height))
        var at = 0
        for (y in picture.height - 1 downTo 0) for (x in 0 until picture.width) out[at++] = picture.luma(x, y)
        for (y in picture.chromaHeight - 1 downTo 0) for (x in 0 until picture.chromaWidth) out[at++] = picture.cb(x, y)
        for (y in picture.chromaHeight - 1 downTo 0) for (x in 0 until picture.chromaWidth) out[at++] = picture.cr(x, y)
        return out
    }

    /**
     * AMV and some MJPEG decode bottom up: the first row of the picture is
     * the last in memory and the stride is negative. The conversion to RGBA
     * takes such a frame, so the planes have to as well, top row first.
     */
    @Test
    fun `a picture stored bottom up leaves top row first`() {
        Fixtures.assumeDecodeEnvironment()
        // Rows that end where their samples do, and rows with padding to step over.
        for ((width, height) in listOf(128 to 96, 127 to 65)) {
            picture(width, height).use { picture ->
                val restore = turnBottomUp(picture, picture.planar)
                val planes = try {
                    PlaneCopier().use { it.planesOf(picture, picture.planar, LibavAbi.AV_PIX_FMT_YUV420P) }
                } finally {
                    restore()
                }
                assertContentEquals(upsideDown(picture), planes, "${width}x$height")
            }
        }
    }

    /**
     * A refusal has to come before the first byte moves. The caller falls back
     * to RGBA with the same array still in its hands, and half a picture in it
     * would be read as one.
     */
    @Test
    fun `rows shorter than the picture are refused with the target left alone`() {
        Fixtures.assumeDecodeEnvironment()
        picture(64, 48).use { picture ->
            // The second plane, so that a copier checking as it goes would
            // have copied the first by now.
            val chromaStride = LibavAbi.Frame.LINESIZE + JAVA_INT.byteSize()
            val stride = picture.planar.get(JAVA_INT, chromaStride)
            val target = ByteArray(YuvPlanes.byteCount(64, 48)) { 0x5A }
            for (short in listOf(picture.chromaWidth - 1, -(picture.chromaWidth - 1))) {
                picture.planar.set(JAVA_INT, chromaStride, short)
                val copied = PlaneCopier().use { it.copy(picture.planar, 64, 48, LibavAbi.AV_PIX_FMT_YUV420P, target) }
                picture.planar.set(JAVA_INT, chromaStride, stride)

                assertFalse(copied, "a stride of $short cannot hold a row of ${picture.chromaWidth}")
                assertTrue(target.all { it == 0x5A.toByte() }, "a refused copy must not have written anything")
            }
        }
    }

    /** A double free aborts the process rather than failing a test, as the decoder's own does. */
    @Test
    fun `closing twice is safe`() {
        Fixtures.assumeDecodeEnvironment()
        picture(64, 48).use { picture ->
            val copier = PlaneCopier()
            // A repack first: the scaler and its frame only exist once NV12 came through.
            copier.planesOf(picture, picture.nv12, LibavAbi.AV_PIX_FMT_NV12)
            copier.close()
            copier.close()
        }
    }
}

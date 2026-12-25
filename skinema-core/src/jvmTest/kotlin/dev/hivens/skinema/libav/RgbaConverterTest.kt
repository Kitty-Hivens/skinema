package dev.hivens.skinema.libav

import java.lang.foreign.MemorySegment
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The route a picture takes to RGBA, on pictures built here rather than
 * decoded: NV12 only ever comes off a GPU, and no runner has one.
 */
class RgbaConverterTest {

    private fun RgbaConverter.rgbaOf(frame: MemorySegment, picture: Picture, format: Int): ByteArray =
        convert(frame, picture.width, picture.height, format, null).copyOf()

    private fun planarRgba(picture: Picture): ByteArray =
        RgbaConverter(repackNv12 = false).use { it.rgbaOf(picture.planar, picture, LibavAbi.AV_PIX_FMT_YUV420P) }

    @Test
    fun `only NV12 is repacked, and only where asked`() {
        assertEquals(LibavAbi.AV_PIX_FMT_YUV420P, rgbaSourceFormat(LibavAbi.AV_PIX_FMT_NV12, repackNv12 = true))
        assertEquals(LibavAbi.AV_PIX_FMT_NV12, rgbaSourceFormat(LibavAbi.AV_PIX_FMT_NV12, repackNv12 = false))
        for (other in listOf(LibavAbi.AV_PIX_FMT_YUV420P, LibavAbi.AV_PIX_FMT_YUV444P, LibavAbi.AV_PIX_FMT_RGBA, LibavAbi.AV_PIX_FMT_GBRP)) {
            assertEquals(other, rgbaSourceFormat(other, repackNv12 = true), "format $other has a route of its own")
        }
    }

    /**
     * The repack loses nothing: what comes out is the planar picture's RGBA to
     * the byte, whatever the geometry and whatever the frame says of its colour.
     */
    @Test
    fun `a repacked NV12 picture is the planar picture`() {
        Fixtures.assumeDecodeEnvironment()
        val shapes = listOf(64 to 48, 1918 to 1080, 127 to 65)
        val colours = listOf(
            LibavAbi.AVCOL_SPC_BT709 to 0,
            LibavAbi.AVCOL_SPC_BT470BG to LibavAbi.AVCOL_RANGE_JPEG,
            LibavAbi.AVCOL_SPC_UNSPECIFIED to 0,
        )
        for ((width, height) in shapes) {
            for ((colorspace, range) in colours) {
                Picture(width, height, colorspace, range).use { picture ->
                    val repacked = RgbaConverter(repackNv12 = true).use { it.rgbaOf(picture.nv12, picture, LibavAbi.AV_PIX_FMT_NV12) }
                    assertContentEquals(planarRgba(picture), repacked, "${width}x$height, colorspace $colorspace, range $range")
                }
            }
        }
    }

    /**
     * And it is the picture swscale's own NV12 conversion gives, but for the
     * chroma between two blocks, where that one interpolates. A wrong plane or
     * a matrix left at its default moves every pixel, by tens.
     */
    @Test
    fun `the repacked route agrees with the direct one`() {
        Fixtures.assumeDecodeEnvironment()
        Picture(256, 144, LibavAbi.AVCOL_SPC_BT709, LibavAbi.AVCOL_RANGE_JPEG).use { picture ->
            val direct = RgbaConverter(repackNv12 = false).use { it.rgbaOf(picture.nv12, picture, LibavAbi.AV_PIX_FMT_NV12) }
            val repacked = RgbaConverter(repackNv12 = true).use { it.rgbaOf(picture.nv12, picture, LibavAbi.AV_PIX_FMT_NV12) }
            var sum = 0L
            for (i in direct.indices) sum += abs((direct[i].toInt() and 0xFF) - (repacked[i].toInt() and 0xFF))
            val mean = sum.toDouble() / direct.size
            assertTrue(mean < 3.0, "the two routes differ by $mean of 255 on average")
        }
    }

    /**
     * A frame can carry the full range format and leave its range field
     * empty, as raw video in an AVI does. swscale reads that format as full
     * range by itself and then takes whatever range it is told over it, so
     * telling it "studio" for such a frame crushed the picture.
     */
    @Test
    fun `the full range format is full range whatever the frame's range field says`() {
        Fixtures.assumeDecodeEnvironment()
        Picture(64, 48, LibavAbi.AVCOL_SPC_BT470BG, 0).use { untagged ->
            Picture(64, 48, LibavAbi.AVCOL_SPC_BT470BG, LibavAbi.AVCOL_RANGE_JPEG).use { tagged ->
                val byFormat = RgbaConverter().use { it.rgbaOf(untagged.planar, untagged, LibavAbi.AV_PIX_FMT_YUVJ420P) }
                assertContentEquals(planarRgba(tagged), byFormat, "the format alone must read as the range field does")
                assertFalse(byFormat.contentEquals(planarRgba(untagged)), "and studio range is another picture")
            }
        }
    }

    @Test
    fun `one converter follows a stream through its changes`() {
        Fixtures.assumeDecodeEnvironment()
        Picture(64, 48, LibavAbi.AVCOL_SPC_BT709, 0).use { small ->
            Picture(160, 90, LibavAbi.AVCOL_SPC_BT470BG, LibavAbi.AVCOL_RANGE_JPEG).use { large ->
                RgbaConverter(repackNv12 = true).use { converter ->
                    val steps = listOf(
                        Triple(small, small.nv12, LibavAbi.AV_PIX_FMT_NV12),
                        Triple(large, large.nv12, LibavAbi.AV_PIX_FMT_NV12),
                        Triple(large, large.planar, LibavAbi.AV_PIX_FMT_YUV420P),
                        Triple(small, small.nv12, LibavAbi.AV_PIX_FMT_NV12),
                    )
                    for ((picture, frame, format) in steps) {
                        assertContentEquals(planarRgba(picture), converter.rgbaOf(frame, picture, format), "${picture.width}x${picture.height} as $format")
                    }
                }
            }
        }
    }

    @Test
    fun `the pixels go into the caller's array when it is the picture's size`() {
        Fixtures.assumeDecodeEnvironment()
        Picture(64, 48, LibavAbi.AVCOL_SPC_BT709, 0).use { picture ->
            RgbaConverter().use { converter ->
                val fitting = ByteArray(64 * 48 * 4)
                assertSame(fitting, converter.convert(picture.planar, 64, 48, LibavAbi.AV_PIX_FMT_YUV420P, fitting))
                assertContentEquals(planarRgba(picture), fitting)

                val other = ByteArray(16)
                val own = converter.convert(picture.planar, 64, 48, LibavAbi.AV_PIX_FMT_YUV420P, other)
                assertNotSame(other, own)
                assertContentEquals(fitting, own)
            }
        }
    }
}

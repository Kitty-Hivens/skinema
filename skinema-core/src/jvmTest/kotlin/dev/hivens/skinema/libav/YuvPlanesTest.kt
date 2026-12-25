package dev.hivens.skinema.libav

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * What a frame in planes says about itself, and the conversion a consumer
 * without a shader falls back on. No natives: all of it is arithmetic.
 */
class YuvPlanesTest {

    private fun planesFor(coefficients: Int, fullRange: Boolean = false, location: Int = LibavAbi.AVCHROMA_LOC_LEFT) =
        yuvPlanesFor(coefficients, fullRange, location)

    @Test
    fun `each matrix swscale names gets the weights of its standard`() {
        val expected = mapOf(
            LibavAbi.SWS_CS_ITU709 to (0.2126f to 0.0722f),
            LibavAbi.SWS_CS_ITU601 to (0.299f to 0.114f),
            LibavAbi.SWS_CS_FCC to (0.30f to 0.11f),
            LibavAbi.SWS_CS_SMPTE240M to (0.212f to 0.087f),
            LibavAbi.SWS_CS_BT2020 to (0.2627f to 0.0593f),
        )
        for ((coefficients, weights) in expected) {
            val planes = planesFor(coefficients)
            assertEquals(weights, planes.kr to planes.kb, "swscale table $coefficients")
        }
    }

    @Test
    fun `chroma sits where the stream says it does`() {
        val expected = mapOf(
            LibavAbi.AVCHROMA_LOC_LEFT to (0.25f to 0f),
            LibavAbi.AVCHROMA_LOC_CENTER to (0f to 0f),
            LibavAbi.AVCHROMA_LOC_TOPLEFT to (0.25f to 0.25f),
            LibavAbi.AVCHROMA_LOC_TOP to (0f to 0.25f),
            LibavAbi.AVCHROMA_LOC_BOTTOMLEFT to (0.25f to -0.25f),
            LibavAbi.AVCHROMA_LOC_BOTTOM to (0f to -0.25f),
        )
        for ((location, shift) in expected) {
            // In both ranges: a location that is declared owes the range nothing.
            for (fullRange in listOf(false, true)) {
                val planes = planesFor(LibavAbi.SWS_CS_ITU709, fullRange, location)
                assertEquals(shift, planes.chromaShiftX to planes.chromaShiftY, "location $location, full range $fullRange")
            }
        }
    }

    @Test
    fun `a stream that does not say where its chroma sits is read by its range`() {
        val studio = planesFor(LibavAbi.SWS_CS_ITU709, fullRange = false, location = LibavAbi.AVCHROMA_LOC_UNSPECIFIED)
        assertEquals(0.25f to 0f, studio.chromaShiftX to studio.chromaShiftY, "studio range is MPEG's, beside the left luma sample")
        val full = planesFor(LibavAbi.SWS_CS_ITU709, fullRange = true, location = LibavAbi.AVCHROMA_LOC_UNSPECIFIED)
        assertEquals(0f to 0f, full.chromaShiftX to full.chromaShiftY, "full range is JPEG's, between the luma samples")
    }

    /**
     * Held here because the fixtures cannot hold it. H.264, HEVC and MJPEG
     * set the range on a frame together with the full range format, so a
     * file from them shows the two always agreeing and never which was read.
     * Raw video in an AVI does carry the format with the field left empty.
     */
    @Test
    fun `full range is what the format means or what the frame says`() {
        val unspecified = 0
        val fullRangeFormats = listOf(
            LibavAbi.AV_PIX_FMT_YUVJ420P, LibavAbi.AV_PIX_FMT_YUVJ422P, LibavAbi.AV_PIX_FMT_YUVJ444P,
            LibavAbi.AV_PIX_FMT_YUVJ440P, LibavAbi.AV_PIX_FMT_YUVJ411P,
        )
        for (format in fullRangeFormats) {
            assertTrue(usesFullRange(format, unspecified), "format $format means it whatever the frame says")
        }
        assertFalse(usesFullRange(LibavAbi.AV_PIX_FMT_YUV444P, unspecified))
        assertTrue(usesFullRange(LibavAbi.AV_PIX_FMT_YUV420P, LibavAbi.AVCOL_RANGE_JPEG), "the frame says it")
        assertTrue(usesFullRange(LibavAbi.AV_PIX_FMT_NV12, LibavAbi.AVCOL_RANGE_JPEG))
        assertFalse(usesFullRange(LibavAbi.AV_PIX_FMT_YUV420P, unspecified))
        assertFalse(usesFullRange(LibavAbi.AV_PIX_FMT_NV12, unspecified))
    }

    /**
     * A stream can change any of the three under a decoder that stays open,
     * and a description kept past the change draws every later frame wrongly
     * with nothing to show for it but the colours.
     */
    @Test
    fun `frames described alike share one description, and any difference makes another`() {
        val descriptions = PlaneDescriptions()
        val first = descriptions.of(LibavAbi.SWS_CS_ITU709, false, LibavAbi.AVCHROMA_LOC_LEFT)
        assertSame(first, descriptions.of(LibavAbi.SWS_CS_ITU709, false, LibavAbi.AVCHROMA_LOC_LEFT))

        val fullRange = descriptions.of(LibavAbi.SWS_CS_ITU709, true, LibavAbi.AVCHROMA_LOC_LEFT)
        assertNotSame(first, fullRange)
        assertTrue(fullRange.fullRange, "a change of range alone must be noticed")
        assertSame(fullRange, descriptions.of(LibavAbi.SWS_CS_ITU709, true, LibavAbi.AVCHROMA_LOC_LEFT))

        val otherMatrix = descriptions.of(LibavAbi.SWS_CS_ITU601, true, LibavAbi.AVCHROMA_LOC_LEFT)
        assertEquals(0.299f, otherMatrix.kr, "a change of matrix alone must be noticed")

        val otherSiting = descriptions.of(LibavAbi.SWS_CS_ITU601, true, LibavAbi.AVCHROMA_LOC_CENTER)
        assertEquals(0f, otherSiting.chromaShiftX, "a change of siting alone must be noticed")

        val back = descriptions.of(LibavAbi.SWS_CS_ITU709, false, LibavAbi.AVCHROMA_LOC_LEFT)
        assertEquals(listOf(first.kr, first.kb, first.chromaShiftX), listOf(back.kr, back.kb, back.chromaShiftX))
        assertFalse(back.fullRange, "and so must all three at once")
    }

    @Test
    fun `a refused shape is remembered until another is refused`() {
        val refused = RefusedPlanes()
        assertFalse(refused.covers(LibavAbi.AV_PIX_FMT_NV12, 0, 0), "nothing is refused before anything was")

        refused.note(LibavAbi.AV_PIX_FMT_NV12, 3840, 2160)
        assertTrue(refused.covers(LibavAbi.AV_PIX_FMT_NV12, 3840, 2160))
        // Each of the three alone makes it another picture, which gets its own try.
        assertFalse(refused.covers(LibavAbi.AV_PIX_FMT_YUV420P, 3840, 2160))
        assertFalse(refused.covers(LibavAbi.AV_PIX_FMT_NV12, 1920, 2160))
        assertFalse(refused.covers(LibavAbi.AV_PIX_FMT_NV12, 3840, 1080))

        refused.note(LibavAbi.AV_PIX_FMT_YUV420P, 64, 48)
        assertTrue(refused.covers(LibavAbi.AV_PIX_FMT_YUV420P, 64, 48))
        assertFalse(refused.covers(LibavAbi.AV_PIX_FMT_NV12, 3840, 2160), "one shape is kept, the last")
    }

    @Test
    fun `a chroma plane is half the picture each way, rounded up`() {
        assertEquals(960, YuvPlanes.chromaWidth(1920))
        assertEquals(2, YuvPlanes.chromaWidth(3))
        assertEquals(1, YuvPlanes.chromaHeight(1))
        assertEquals(1920 * 1080 * 3 / 2, YuvPlanes.byteCount(1920, 1080))
        assertEquals(9 + 4 + 4, YuvPlanes.byteCount(3, 3))
        assertEquals(1 + 1 + 1, YuvPlanes.byteCount(1, 1))
        assertEquals(12_441_600, YuvPlanes.byteCount(3840, 2160), "what crosses for a 4K picture, against 33 MB of RGBA")
    }

    private fun solid(width: Int, height: Int, y: Int, cb: Int, cr: Int): ByteArray {
        val planes = ByteArray(YuvPlanes.byteCount(width, height))
        val luma = width * height
        val chroma = YuvPlanes.chromaWidth(width) * YuvPlanes.chromaHeight(height)
        planes.fill(y.toByte(), 0, luma)
        planes.fill(cb.toByte(), luma, luma + chroma)
        planes.fill(cr.toByte(), luma + chroma, luma + 2 * chroma)
        return planes
    }

    private fun YuvPlanes.rgbaOf(width: Int, height: Int, planes: ByteArray): ByteArray =
        ByteArray(width * height * 4).also { toRgba(width, height, planes, it) }

    private fun ByteArray.pixel(width: Int, x: Int, y: Int): List<Int> {
        val at = (y * width + x) * 4
        return List(4) { this[at + it].toInt() and 0xFF }
    }

    /** The samples a colour is stored as, from the definition of the matrix rather than from the code under test. */
    private fun samplesOf(r: Int, g: Int, b: Int, kr: Double, kb: Double, fullRange: Boolean): Triple<Int, Int, Int> {
        val red = r / 255.0
        val green = g / 255.0
        val blue = b / 255.0
        val luma = kr * red + (1 - kr - kb) * green + kb * blue
        val cb = (blue - luma) / (2 * (1 - kb))
        val cr = (red - luma) / (2 * (1 - kr))
        return if (fullRange) {
            Triple((luma * 255).roundToInt(), (128 + cb * 255).roundToInt().coerceIn(0, 255), (128 + cr * 255).roundToInt().coerceIn(0, 255))
        } else {
            Triple((16 + luma * 219).roundToInt(), (128 + cb * 224).roundToInt(), (128 + cr * 224).roundToInt())
        }
    }

    /**
     * Colours at the corners of the cube, where a wrong matrix or a range
     * read the other way is off by tens, through every matrix in both ranges.
     * What is left is the rounding of the samples themselves.
     */
    @Test
    fun `a colour stored in any matrix and range comes back as itself`() {
        val colours = listOf(
            Triple(255, 255, 255), Triple(0, 0, 0), Triple(255, 0, 0), Triple(0, 255, 0), Triple(0, 0, 255),
            Triple(255, 255, 0), Triple(0, 255, 255), Triple(255, 0, 255), Triple(40, 180, 40), Triple(200, 60, 90),
        )
        val tables = listOf(
            LibavAbi.SWS_CS_ITU709, LibavAbi.SWS_CS_ITU601, LibavAbi.SWS_CS_FCC, LibavAbi.SWS_CS_SMPTE240M, LibavAbi.SWS_CS_BT2020,
        )
        for (table in tables) {
            for (fullRange in listOf(false, true)) {
                val planes = planesFor(table, fullRange)
                for ((r, g, b) in colours) {
                    val (y, cb, cr) = samplesOf(r, g, b, planes.kr.toDouble(), planes.kb.toDouble(), fullRange)
                    val got = planes.rgbaOf(2, 2, solid(2, 2, y, cb, cr)).pixel(2, 1, 1)
                    val off = maxOf(abs(got[0] - r), abs(got[1] - g), abs(got[2] - b))
                    assertTrue(off <= 3, "table $table, full range $fullRange: ($r, $g, $b) came back as $got")
                    assertEquals(255, got[3], "a picture in planes has no alpha to carry")
                }
            }
        }
    }

    @Test
    fun `studio range greys stretch to the whole range and no further`() {
        val planes = planesFor(LibavAbi.SWS_CS_ITU709)
        fun grey(y: Int) = planes.rgbaOf(2, 2, solid(2, 2, y, 128, 128)).pixel(2, 0, 0).take(3)
        assertEquals(listOf(0, 0, 0), grey(16))
        assertEquals(listOf(255, 255, 255), grey(235))
        assertEquals(listOf(128, 128, 128), grey(126))
        // Below black and above white exist in a stream, and clip.
        assertEquals(listOf(0, 0, 0), grey(1))
        assertEquals(listOf(255, 255, 255), grey(254))
    }

    /**
     * Where each sample lands. A 4x4 picture has four chroma samples, each
     * its own colour, and luma that says which pixel it is.
     */
    @Test
    fun `each chroma sample colours the four luma samples it was subsampled from`() {
        val planes = planesFor(LibavAbi.SWS_CS_ITU601, fullRange = true)
        val width = 4
        val height = 4
        val bytes = ByteArray(YuvPlanes.byteCount(width, height))
        bytes.fill(128.toByte(), 0, 16)
        // Cb says which column of chroma a pixel took, Cr which row.
        val cb = intArrayOf(60, 200, 60, 200)
        val cr = intArrayOf(60, 60, 200, 200)
        for (i in 0 until 4) {
            bytes[16 + i] = cb[i].toByte()
            bytes[20 + i] = cr[i].toByte()
        }
        val rgba = planes.rgbaOf(width, height, bytes)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val (r, _, b) = rgba.pixel(width, x, y)
                // Blue follows Cb and red follows Cr, each alone.
                assertEquals(x >= 2, b > 128, "pixel ($x, $y) took the wrong column of chroma, blue is $b")
                assertEquals(y >= 2, r > 128, "pixel ($x, $y) took the wrong row of chroma, red is $r")
            }
        }
    }

    @Test
    fun `the last column and row of an odd picture take the last chroma sample`() {
        val planes = planesFor(LibavAbi.SWS_CS_ITU601, fullRange = true)
        val bytes = ByteArray(YuvPlanes.byteCount(3, 3))
        bytes.fill(128.toByte(), 0, 9)
        val cb = intArrayOf(60, 200, 60, 200)
        val cr = intArrayOf(60, 60, 200, 200)
        for (i in 0 until 4) {
            bytes[9 + i] = cb[i].toByte()
            bytes[13 + i] = cr[i].toByte()
        }
        val rgba = planes.rgbaOf(3, 3, bytes)
        val (r, _, b) = rgba.pixel(3, 2, 2)
        assertTrue(b > 128 && r > 128, "the corner belongs to the last chroma sample, got red $r and blue $b")
        val (firstRed, _, firstBlue) = rgba.pixel(3, 1, 1)
        assertTrue(firstBlue < 128 && firstRed < 128, "and the pixel before it to the first, got red $firstRed and blue $firstBlue")
    }

    /** The loop reads and writes by the picture's size, whatever the arrays hold. */
    @Test
    fun `an array too small for the picture is refused before anything is read`() {
        val planes = planesFor(LibavAbi.SWS_CS_ITU709)
        assertFailsWith<IllegalArgumentException> { planes.toRgba(4, 4, ByteArray(YuvPlanes.byteCount(4, 4) - 1), ByteArray(64)) }
        assertFailsWith<IllegalArgumentException> { planes.toRgba(4, 4, ByteArray(YuvPlanes.byteCount(4, 4)), ByteArray(63)) }
        assertFailsWith<IllegalArgumentException> { planes.toRgba(0, 4, ByteArray(24), ByteArray(64)) }
    }

    @Test
    fun `only eight-bit 4-2-0 stays in planes`() {
        for (kept in listOf(LibavAbi.AV_PIX_FMT_YUV420P, LibavAbi.AV_PIX_FMT_YUVJ420P, LibavAbi.AV_PIX_FMT_NV12)) {
            assertTrue(keepsPlanes(kept), "format $kept is eight-bit 4:2:0")
        }
        val others = listOf(
            LibavAbi.AV_PIX_FMT_YUV422P, LibavAbi.AV_PIX_FMT_YUV444P, LibavAbi.AV_PIX_FMT_YUVA420P,
            LibavAbi.AV_PIX_FMT_RGBA, LibavAbi.AV_PIX_FMT_GBRP, LibavAbi.AV_PIX_FMT_NONE,
        )
        for (other in others) {
            assertTrue(!keepsPlanes(other), "format $other has to become RGBA")
        }
    }
}

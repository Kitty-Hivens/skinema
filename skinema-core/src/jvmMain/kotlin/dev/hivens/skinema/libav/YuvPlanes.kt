package dev.hivens.skinema.libav

import kotlin.math.roundToInt

/**
 * What the bytes of a frame are when they are not RGBA: an eight-bit 4:2:0
 * picture in the three planes it was decoded into. Luma comes first, then Cb,
 * then Cr, each row-major and tightly packed. The luma plane is the frame's
 * size, and a chroma plane is half of it each way, rounded up
 * ([chromaWidth], [chromaHeight]).
 *
 * The rest says how those samples become colour, which is the work a consumer
 * of planes takes over from the decoder. [kr] and [kb] are the weights of red
 * and blue in luma, which is all that tells the YUV matrices apart (0.2126 and
 * 0.0722 for BT.709). [fullRange] says whether the samples use all of 0..255
 * or the studio range, 16..235 for luma and 16..240 for chroma. The two
 * shifts say where a chroma sample sits: the chroma coordinate of the luma
 * position `p` is `p / 2 + shift`, in texels of the chroma plane, both
 * measured to texel centres.
 *
 * Desktop only. On Android the picture never leaves the GPU.
 */
class YuvPlanes internal constructor(
    val kr: Float,
    val kb: Float,
    val fullRange: Boolean,
    val chromaShiftX: Float,
    val chromaShiftY: Float,
) {

    /**
     * Converts [planes], a [width] x [height] picture laid out as this class
     * describes, into [rgba]: RGBA8888, opaque, tightly packed.
     *
     * Each chroma sample colours the luma samples it was subsampled from, with
     * nothing interpolated between two of them. The decoder's own RGBA is made
     * the same way for a picture of even height, and a picture taken as planes
     * and converted here then matches one taken as RGBA to within rounding.
     * For an odd height swscale takes another route that does interpolate, and
     * the two differ along edges of colour.
     */
    fun toRgba(width: Int, height: Int, planes: ByteArray, rgba: ByteArray) {
        require(width > 0 && height > 0) { "a frame must have positive dimensions, got ${width}x$height" }
        require(planes.size >= byteCount(width, height)) {
            "a ${width}x$height picture in planes needs ${byteCount(width, height)} bytes, got ${planes.size}"
        }
        require(rgba.size >= width.toLong() * height * 4) {
            "a ${width}x$height RGBA frame needs ${width.toLong() * height * 4} bytes, got ${rgba.size}"
        }
        val chromaWidth = chromaWidth(width)
        val cbStart = width * height
        val crStart = cbStart + chromaWidth * chromaHeight(height)
        // 16.16 fixed point, as the decoder's converter works in.
        val lumaScale = if (fullRange) 1.0 else 255.0 / 219.0
        val chromaScale = if (fullRange) 1.0 else 255.0 / 224.0
        val lumaFloor = if (fullRange) 0 else 16
        val kg = 1.0 - kr - kb
        val lumaGain = (lumaScale * FIXED_ONE).roundToInt()
        val redFromCr = (2.0 * (1.0 - kr) * chromaScale * FIXED_ONE).roundToInt()
        val greenFromCb = (2.0 * kb * (1.0 - kb) / kg * chromaScale * FIXED_ONE).roundToInt()
        val greenFromCr = (2.0 * kr * (1.0 - kr) / kg * chromaScale * FIXED_ONE).roundToInt()
        val blueFromCb = (2.0 * (1.0 - kb) * chromaScale * FIXED_ONE).roundToInt()
        for (row in 0 until height) {
            var lumaAt = row * width
            val chromaRow = (row / 2) * chromaWidth
            var out = row * width * 4
            for (x in 0 until width) {
                val luma = ((planes[lumaAt++].toInt() and 0xFF) - lumaFloor) * lumaGain + FIXED_HALF
                val cb = (planes[cbStart + chromaRow + x / 2].toInt() and 0xFF) - 128
                val cr = (planes[crStart + chromaRow + x / 2].toInt() and 0xFF) - 128
                rgba[out++] = ((luma + redFromCr * cr) shr 16).coerceIn(0, 255).toByte()
                rgba[out++] = ((luma - greenFromCb * cb - greenFromCr * cr) shr 16).coerceIn(0, 255).toByte()
                rgba[out++] = ((luma + blueFromCb * cb) shr 16).coerceIn(0, 255).toByte()
                rgba[out++] = -1
            }
        }
    }

    companion object {
        private const val FIXED_ONE = 65536.0
        private const val FIXED_HALF = 32768

        /** How wide a chroma plane of a [width] wide picture is. */
        fun chromaWidth(width: Int): Int = width / 2 + width % 2

        /** How tall a chroma plane of a [height] tall picture is. */
        fun chromaHeight(height: Int): Int = height / 2 + height % 2

        /** How many bytes the three planes of a [width] x [height] picture take. */
        fun byteCount(width: Int, height: Int): Int =
            Math.toIntExact(width.toLong() * height + 2L * chromaWidth(width) * chromaHeight(height))
    }
}

/** Whether a picture in [format] can be handed out in planes: eight-bit 4:2:0, planar or with its chroma interleaved. */
internal fun keepsPlanes(format: Int): Boolean =
    format == LibavAbi.AV_PIX_FMT_YUV420P || format == LibavAbi.AV_PIX_FMT_YUVJ420P || format == LibavAbi.AV_PIX_FMT_NV12

/**
 * Whether a picture uses the full range. Either its frame says so in [range],
 * or its [format] is one that means it whatever the frame says.
 *
 * Both conversions ask this, the one to RGBA and the one a reader of planes
 * makes, so the two agree on a frame that carries the format without the
 * range. swscale reads such a format as full range by itself and then takes
 * whatever range it is told over that, so telling it "not full" for a frame
 * that merely left the field empty crushed the picture's levels.
 */
internal fun usesFullRange(format: Int, range: Int): Boolean = range == LibavAbi.AVCOL_RANGE_JPEG || when (format) {
    LibavAbi.AV_PIX_FMT_YUVJ420P, LibavAbi.AV_PIX_FMT_YUVJ422P, LibavAbi.AV_PIX_FMT_YUVJ444P,
    LibavAbi.AV_PIX_FMT_YUVJ440P, LibavAbi.AV_PIX_FMT_YUVJ411P,
    -> true
    else -> false
}

/**
 * Remembers the shape of a picture whose planes were promised and then could
 * not be handed out, so that the promise is not made again for the frames
 * like it. A promise broken on every frame costs each of them an array of the
 * wrong size and a copy. Confined to the thread that converts.
 */
internal class RefusedPlanes {

    private var refused = false
    private var format = 0
    private var width = 0
    private var height = 0

    /** A [width] x [height] picture expected in [format] could not leave in planes. */
    fun note(format: Int, width: Int, height: Int) {
        refused = true
        this.format = format
        this.width = width
        this.height = height
    }

    /** Whether a picture of this shape is the one last refused. */
    fun covers(format: Int, width: Int, height: Int): Boolean =
        refused && format == this.format && width == this.width && height == this.height
}

/**
 * Hands out one [YuvPlanes] for as long as the frames asking are described
 * alike, since the player passes the description on with every frame.
 * Confined to the thread that converts.
 */
internal class PlaneDescriptions {

    private var last: YuvPlanes? = null
    private var coefficients = 0
    private var chromaLocation = 0

    /** What [yuvPlanesFor] answers, and the same object as last time where the question is the same. */
    fun of(coefficients: Int, fullRange: Boolean, chromaLocation: Int): YuvPlanes {
        val shared = last
        if (shared != null && coefficients == this.coefficients && chromaLocation == this.chromaLocation &&
            fullRange == shared.fullRange
        ) {
            return shared
        }
        this.coefficients = coefficients
        this.chromaLocation = chromaLocation
        return yuvPlanesFor(coefficients, fullRange, chromaLocation).also { last = it }
    }
}

/**
 * The description of planes whose matrix is the swscale table [coefficients]
 * names, which is how [swsCoefficientsFor] resolves what a frame declares. A
 * picture drawn from its planes then takes the matrix its RGBA would have been
 * made with.
 *
 * A stream that does not say where its chroma sits is read the way players
 * agree on: beside the left luma sample for studio range, which is what
 * MPEG-2 and everything after it encode, and between the luma samples for full
 * range, which is JPEG's.
 */
internal fun yuvPlanesFor(coefficients: Int, fullRange: Boolean, chromaLocation: Int): YuvPlanes {
    val (kr, kb) = when (coefficients) {
        LibavAbi.SWS_CS_ITU709 -> 0.2126f to 0.0722f
        LibavAbi.SWS_CS_FCC -> 0.30f to 0.11f
        LibavAbi.SWS_CS_SMPTE240M -> 0.212f to 0.087f
        LibavAbi.SWS_CS_BT2020 -> 0.2627f to 0.0593f
        else -> 0.299f to 0.114f
    }
    val location = when {
        chromaLocation != LibavAbi.AVCHROMA_LOC_UNSPECIFIED -> chromaLocation
        fullRange -> LibavAbi.AVCHROMA_LOC_CENTER
        else -> LibavAbi.AVCHROMA_LOC_LEFT
    }
    val shiftX = when (location) {
        LibavAbi.AVCHROMA_LOC_LEFT, LibavAbi.AVCHROMA_LOC_TOPLEFT, LibavAbi.AVCHROMA_LOC_BOTTOMLEFT -> 0.25f
        else -> 0f
    }
    val shiftY = when (location) {
        LibavAbi.AVCHROMA_LOC_TOPLEFT, LibavAbi.AVCHROMA_LOC_TOP -> 0.25f
        LibavAbi.AVCHROMA_LOC_BOTTOMLEFT, LibavAbi.AVCHROMA_LOC_BOTTOM -> -0.25f
        else -> 0f
    }
    return YuvPlanes(kr, kb, fullRange, shiftX, shiftY)
}

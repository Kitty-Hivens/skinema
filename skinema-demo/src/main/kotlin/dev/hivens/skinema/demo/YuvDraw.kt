package dev.hivens.skinema.demo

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
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/** How the samples of a raw frame lie: one packed plane, three planes, or luma and interleaved chroma. */
enum class Layout {
    RGBA,
    I420,
    NV12,
    ;

    fun frameBytes(width: Int, height: Int): Long = when (this) {
        RGBA -> width.toLong() * height * 4
        I420, NV12 -> width.toLong() * height * 3 / 2
    }
}

/**
 * How a plane's bytes reach Skia.
 *
 * HEAP is what the surface does now: an array on the Java heap that Skia copies.
 * DATA copies once from native memory into memory Skia owns, which is what a
 * decoder's frame would cost. WRAP hands Skia the native memory as it lies and
 * so costs nothing before the upload: the floor, and only safe here because
 * the frames outlive the window. POOL copies like DATA, into three buffers
 * taken in turn and never given back, so no frame pays for fresh memory.
 */
enum class Route { HEAP, DATA, WRAP, POOL }

/** What a plane is read as. ALPHA carries no colour, so nothing colour-manages it on the way to the shader. */
enum class PlaneType(val color: ColorType, val alpha: ColorAlphaType, val channel: String) {
    ALPHA(ColorType.ALPHA_8, ColorAlphaType.PREMUL, "a"),
    GRAY(ColorType.GRAY_8, ColorAlphaType.OPAQUE, "r"),
}

/** One plane of a frame: where it starts in the frame and what Skia is to read it as. */
class PlaneSpec(val offset: Long, val width: Int, val height: Int, val color: ColorType, val alpha: ColorAlphaType) {
    val rowBytes: Int = width * color.bytesPerPixel
    val bytes: Int = rowBytes * height
    val info: ImageInfo get() = ImageInfo(width, height, color, alpha)
}

fun planesOf(layout: Layout, width: Int, height: Int, type: PlaneType, twoChannel: ColorType): List<PlaneSpec> {
    val luma = width.toLong() * height
    val cw = width / 2
    val ch = height / 2
    return when (layout) {
        Layout.RGBA -> listOf(PlaneSpec(0, width, height, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL))
        Layout.I420 -> listOf(
            PlaneSpec(0, width, height, type.color, type.alpha),
            PlaneSpec(luma, cw, ch, type.color, type.alpha),
            PlaneSpec(luma + cw.toLong() * ch, cw, ch, type.color, type.alpha),
        )
        Layout.NV12 -> listOf(
            PlaneSpec(0, width, height, type.color, type.alpha),
            PlaneSpec(luma, cw, ch, twoChannel, ColorAlphaType.OPAQUE),
        )
    }
}

/** Raw frames of one layout cut from one file, back to back, held in native memory as a decoder's are. */
class RawFrames(file: Path, val width: Int, val height: Int, val layout: Layout) {
    val frameBytes: Long = layout.frameBytes(width, height)
    val count: Int
    private val native: MemorySegment

    init {
        FileChannel.open(file, StandardOpenOption.READ).use { channel ->
            count = (channel.size() / frameBytes).toInt()
            check(count > 0) { "$file holds no whole ${width}x$height $layout frame" }
            native = Arena.global().allocate(count * frameBytes, 64)
            Arena.ofConfined().use { scratch ->
                native.copyFrom(channel.map(FileChannel.MapMode.READ_ONLY, 0, count * frameBytes, scratch))
            }
        }
    }

    fun frame(i: Int): MemorySegment = native.asSlice(i * frameBytes, frameBytes)
}

/** The images of one frame, a plane each. */
class Picture(val images: List<Image>) : AutoCloseable {
    override fun close() = images.forEach { it.close() }
}

/** Makes the [Picture] of a frame by [route]. */
class PictureMaker(private val planes: List<PlaneSpec>, private val route: Route, frames: RawFrames) {

    // HEAP alone needs these: the arrays a consumer is handed today, made ahead so that only Skia's copy is timed.
    private val heap: List<List<ByteArray>> = if (route != Route.HEAP) {
        emptyList()
    } else {
        List(frames.count) { i ->
            planes.map { plane -> frames.frame(i).asSlice(plane.offset, plane.bytes.toLong()).toArray(JAVA_BYTE) }
        }
    }

    private val owner = Data.makeEmpty()

    // POOL alone needs these. Three, so the buffer written next is neither the one on screen nor the one before it.
    private val pool: List<List<Data>> = if (route != Route.POOL) {
        emptyList()
    } else {
        List(3) { planes.map { Data.makeUninitialized(it.bytes) } }
    }
    private var turn = 0

    fun make(frames: RawFrames, index: Int): Picture {
        val frame = frames.frame(index)
        val buffers = if (route == Route.POOL) pool[turn++ % pool.size] else emptyList()
        return Picture(
            planes.mapIndexed { p, plane ->
                when (route) {
                    Route.HEAP -> Image.makeRaster(plane.info, heap[index][p], plane.rowBytes)
                    Route.DATA -> Data.makeUninitialized(plane.bytes).use { data ->
                        MemorySegment.ofAddress(data.writableData()).reinterpret(plane.bytes.toLong())
                            .copyFrom(frame.asSlice(plane.offset, plane.bytes.toLong()))
                        Image.makeRaster(plane.info, data, plane.rowBytes)
                    }
                    Route.WRAP -> Data.makeWithoutCopy(frame.address() + plane.offset, plane.bytes, owner).use { data ->
                        Image.makeRaster(plane.info, data, plane.rowBytes)
                    }
                    Route.POOL -> {
                        MemorySegment.ofAddress(buffers[p].writableData()).reinterpret(plane.bytes.toLong())
                            .copyFrom(frame.asSlice(plane.offset, plane.bytes.toLong()))
                        Image.makeRaster(plane.info, buffers[p], plane.rowBytes)
                    }
                }
            },
        )
    }
}

/**
 * YUV to RGB in a Skia runtime shader: the planes go in as they are, an image
 * each, and the matrix and the scaling to the destination happen per screen
 * pixel.
 */
class YuvShader(private val layout: Layout, type: PlaneType) {

    private val effect: RuntimeEffect = RuntimeEffect.makeForShader(
        when (layout) {
            Layout.I420 -> """
                uniform shader luma;
                uniform shader cb;
                uniform shader cr;
                $UNIFORMS
                half4 main(float2 p) {
                    float2 c = p * 0.5 + chromaShift;
                    float3 yuv = float3(luma.eval(p).${type.channel}, cb.eval(c).${type.channel}, cr.eval(c).${type.channel});
                    $MATRIX
                }
            """
            Layout.NV12 -> """
                uniform shader luma;
                uniform shader chroma;
                $UNIFORMS
                half4 main(float2 p) {
                    float2 c = p * 0.5 + chromaShift;
                    float3 yuv = float3(luma.eval(p).${type.channel}, chroma.eval(c).rg);
                    $MATRIX
                }
            """
            Layout.RGBA -> error("RGBA needs no shader")
        },
    )

    fun paint(picture: Picture, videoToDst: Matrix33, leftSited: Boolean): Paint {
        fun shaderOf(image: Image) =
            image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.LINEAR, Matrix33.IDENTITY)
        val builder = RuntimeShaderBuilder(effect)
        builder.child("luma", shaderOf(picture.images[0]))
        if (layout == Layout.I420) {
            builder.child("cb", shaderOf(picture.images[1]))
            builder.child("cr", shaderOf(picture.images[2]))
        } else {
            builder.child("chroma", shaderOf(picture.images[1]))
        }
        builder.uniform("yuvToRgb", BT709_LIMITED)
        builder.uniform("offset", 16f / 255f, 128f / 255f, 128f / 255f)
        // Left-sited chroma (MPEG-2 and later) sits a quarter chroma texel right of centre sampling.
        builder.uniform("chromaShift", if (leftSited) 0.25f else 0f, 0f)
        return Paint().apply { shader = builder.makeShader(videoToDst) }
    }

    fun draw(canvas: Canvas, picture: Picture, dst: Rect, leftSited: Boolean) {
        val luma = picture.images[0]
        val sx = dst.width / luma.width
        val sy = dst.height / luma.height
        val videoToDst = Matrix33(sx, 0f, dst.left, 0f, sy, dst.top, 0f, 0f, 1f)
        canvas.drawRect(dst, paint(picture, videoToDst, leftSited))
    }

    private companion object {
        const val UNIFORMS = """
                uniform float3x3 yuvToRgb;
                uniform float3 offset;
                uniform float2 chromaShift;
        """
        const val MATRIX = """
                    float3 rgb = yuvToRgb * (yuv - offset);
                    return half4(half3(saturate(rgb)), 1);
        """

        // BT.709, limited range: Y scaled by 255/219 and chroma by 255/224, column-major for SkSL.
        val BT709_LIMITED: FloatArray = run {
            val ys = 255f / 219f
            val cs = 255f / 224f
            floatArrayOf(
                ys, ys, ys,
                0f, -0.1873f * cs, 1.8556f * cs,
                1.5748f * cs, -0.4681f * cs, 0f,
            )
        }
    }
}

/** Where a [w] x [h] picture lands inside the bounds, letterboxed. */
fun fitRect(w: Int, h: Int, boundsW: Float, boundsH: Float): Rect {
    val f = minOf(boundsW / w, boundsH / h)
    val dw = w * f
    val dh = h * f
    return Rect.makeXYWH((boundsW - dw) / 2f, (boundsH - dh) / 2f, dw, dh)
}

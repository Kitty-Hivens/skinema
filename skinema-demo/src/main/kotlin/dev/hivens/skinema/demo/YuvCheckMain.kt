package dev.hivens.skinema.demo

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.log10

/**
 * Draws frame 0 of a planar dump through the YUV shader at full size on a CPU
 * raster surface and compares it pixel by pixel with the swscale RGBA of the
 * same frame.
 * usage: YuvCheckMainKt <frames dir> [width height] [two-channel type]
 */
fun main(args: Array<String>) {
    val dir = Path.of(args[0])
    val w = args.getOrNull(1)?.toInt() ?: 3840
    val h = args.getOrNull(2)?.toInt() ?: 2160
    val twoChannel = args.getOrNull(3)?.let(ColorType::valueOf)
    val reference = RawFrames(dir.resolve("rgba_${w}x$h.raw"), w, h, Layout.RGBA).frame(0).toArray(JAVA_BYTE)
    val info = ImageInfo(w, h, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    val cases = buildList {
        add(Triple(Layout.I420, PlaneType.ALPHA, ColorType.R8G8_UNORM))
        add(Triple(Layout.I420, PlaneType.GRAY, ColorType.R8G8_UNORM))
        if (twoChannel != null) add(Triple(Layout.NV12, PlaneType.ALPHA, twoChannel))
    }
    for ((layout, type, chroma) in cases) {
        val frames = RawFrames(dir.resolve("${layout.name.lowercase()}_${w}x$h.raw"), w, h, layout)
        val maker = PictureMaker(planesOf(layout, w, h, type, chroma), Route.DATA, frames)
        val shader = YuvShader(layout, type)
        for (leftSited in listOf(false, true)) {
            val surface = Surface.makeRaster(info)
            val picture = maker.make(frames, 0)
            shader.draw(surface.canvas, picture, Rect.makeWH(w.toFloat(), h.toFloat()), leftSited)
            val bitmap = Bitmap().apply { allocPixels(info) }
            check(surface.readPixels(bitmap, 0, 0)) { "readPixels failed" }
            val drawn = bitmap.readPixels(info, w * 4, 0, 0) ?: error("no pixels")
            var sq = 0.0
            var worst = 0
            val histogram = IntArray(256)
            for (i in 0 until w * h) {
                for (c in 0 until 3) {
                    val d = abs((drawn[i * 4 + c].toInt() and 0xFF) - (reference[i * 4 + c].toInt() and 0xFF))
                    sq += d.toDouble() * d
                    if (d > worst) worst = d
                    histogram[d]++
                }
            }
            val samples = w.toDouble() * h * 3
            val mse = sq / samples
            val psnr = if (mse == 0.0) Double.POSITIVE_INFINITY else 10 * log10(255.0 * 255.0 / mse)
            println(
                "%-4s %-5s chroma %s PSNR %.2f dB  max diff %d  within 1: %.2f%%  within 3: %.2f%%".format(
                    layout,
                    type,
                    if (leftSited) "left-sited" else "centred   ",
                    psnr,
                    worst,
                    (histogram[0] + histogram[1]) / samples * 100,
                    (0..3).sumOf { histogram[it] } / samples * 100,
                ),
            )
            picture.close()
            surface.close()
        }
    }
}

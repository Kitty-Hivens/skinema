package dev.hivens.skinema.demo

import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Matrix33
import org.jetbrains.skia.Paint
import org.jetbrains.skia.Rect
import org.jetbrains.skia.RuntimeEffect
import org.jetbrains.skia.RuntimeShaderBuilder
import org.jetbrains.skia.SamplingMode
import org.jetbrains.skia.Surface

/**
 * What each of Skiko's colour types turns into inside a runtime shader: a 2x2
 * image whose every pixel is the bytes 0x20 0x60 0xA0 0xE0 (as many as the type
 * takes) is sampled as a child and its channels are read back off a raster
 * surface. Tells which type carries one byte a pixel, which carries two, and
 * whether the names in the jar still mean what the native side takes them for.
 */
fun main() {
    val effects = listOf("rgb", "aaa").associateWith {
        RuntimeEffect.makeForShader("uniform shader child; half4 main(float2 p) { return half4(child.eval(p).$it, 1); }")
    }
    val out = ImageInfo(2, 2, ColorType.RGBA_8888, ColorAlphaType.PREMUL)
    for (type in ColorType.entries) {
        if (type == ColorType.UNKNOWN) continue
        for (alpha in listOf(ColorAlphaType.OPAQUE, ColorAlphaType.PREMUL, ColorAlphaType.UNPREMUL)) {
            val bpp = type.bytesPerPixel
            val bytes = ByteArray(4 * bpp) { (0x20 + 0x40 * (it % bpp % 4)).toByte() }
            val image = try {
                Image.makeRaster(ImageInfo(2, 2, type, alpha), bytes, 2 * bpp)
            } catch (t: Throwable) {
                println("%-20s %-9s refused: %s".format(type, alpha, t.message?.take(60)))
                continue
            }
            val read = effects.map { (channels, effect) ->
                val surface = Surface.makeRaster(out)
                val builder = RuntimeShaderBuilder(effect)
                builder.child("child", image.makeShader(FilterTileMode.CLAMP, FilterTileMode.CLAMP, SamplingMode.DEFAULT, Matrix33.IDENTITY))
                surface.canvas.drawRect(Rect.makeWH(2f, 2f), Paint().apply { shader = builder.makeShader(Matrix33.IDENTITY) })
                val bitmap = Bitmap().apply { allocPixels(out) }
                check(surface.readPixels(bitmap, 0, 0))
                val px = bitmap.readPixels(out, 8, 0, 0)!!
                "$channels=%02x %02x %02x".format(px[0].toInt() and 0xFF, px[1].toInt() and 0xFF, px[2].toInt() and 0xFF)
            }
            println("%-20s %-9s %d bytes  %s".format(type, alpha, bpp, read.joinToString("  ")))
            image.close()
        }
    }
}

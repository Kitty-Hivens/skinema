package dev.hivens.skinema.demo

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.skiaCanvas
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * The draw side alone: raw frames held in memory, a new one made into images
 * for every frame the window draws, so the redraw rate Skiko reports
 * (`-Dskiko.fps.enabled=true`, with `-Dskiko.vsync.enabled=false` to take the
 * display's own rate out) is how many pictures a second this side can carry.
 *
 * usage: YuvProbeMainKt <rgba|i420|nv12> <heap|data|wrap|pool> <frames dir> [seconds] [width height] [alpha|gray] [two-channel type]
 *
 * The frames are `<layout>_<width>x<height>.raw` in the directory.
 */
fun main(args: Array<String>) {
    val layout = Layout.valueOf(args[0].uppercase())
    val route = Route.valueOf(args[1].uppercase())
    val dir = Path.of(args[2])
    val seconds = args.getOrNull(3)?.toInt() ?: 20
    val w = args.getOrNull(4)?.toInt() ?: 3840
    val h = args.getOrNull(5)?.toInt() ?: 2160
    val type = PlaneType.valueOf((args.getOrNull(6) ?: "alpha").uppercase())
    val twoChannel = ColorType.valueOf(args.getOrNull(7) ?: "R8G8_UNORM")

    val frames = RawFrames(dir.resolve("${layout.name.lowercase()}_${w}x$h.raw"), w, h, layout)
    val maker = PictureMaker(planesOf(layout, w, h, type, twoChannel), route, frames)
    val shader = if (layout == Layout.RGBA) null else YuvShader(layout, type)

    var picture: Picture? = null
    var made = 0L
    var makingNanos = 0L
    var warmMade = 0L
    var warmNanos = 0L
    var warmAt = 0L
    val started = System.nanoTime()

    fun advance() {
        val before = System.nanoTime()
        val next = maker.make(frames, (made % frames.count).toInt())
        picture?.close()
        picture = next
        val now = System.nanoTime()
        makingNanos += now - before
        made++
        // The first seconds pay for the shader, the textures and the JIT.
        if (warmAt == 0L && now - started >= WARM_UP_NANOS) {
            warmAt = now
            warmMade = made
            warmNanos = makingNanos
        }
        if (now - started >= seconds * 1_000_000_000L) {
            val counted = made - warmMade
            println(
                "$layout $route ${w}x$h: %.1f pictures a second, %.2f ms making each (%d frames in memory)".format(
                    counted * 1e9 / (now - warmAt),
                    (makingNanos - warmNanos) / 1e6 / counted,
                    frames.count,
                ),
            )
            exitProcess(0)
        }
    }

    application {
        Window(onCloseRequest = ::exitApplication, title = "skinema yuv probe") {
            var stamp by remember { mutableLongStateOf(0L) }
            LaunchedEffect(Unit) {
                while (true) {
                    withFrameNanos {
                        advance()
                        stamp++
                    }
                }
            }
            Canvas(Modifier.fillMaxSize().background(Color.Black)) {
                @Suppress("UNUSED_EXPRESSION")
                stamp
                val dst = fitRect(w, h, size.width, size.height)
                val shown = picture ?: return@Canvas
                drawIntoCanvas { canvas ->
                    val native = canvas.skiaCanvas
                    if (shader != null) {
                        shader.draw(native, shown, dst, leftSited = true)
                    } else {
                        native.drawImageRect(shown.images[0], Rect.makeWH(w.toFloat(), h.toFloat()), dst, SamplingMode.LINEAR, null, true)
                    }
                }
            }
        }
    }
}

private const val WARM_UP_NANOS = 5_000_000_000L

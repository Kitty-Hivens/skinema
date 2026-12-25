package dev.hivens.skinema.demo

import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import java.nio.file.Path
import java.time.Duration

/**
 * The player's side alone, with no window: how many frames a second a reader
 * is handed and what the process spends on them, taken as RGBA or in planes.
 *
 * The player paces to its clock, so a file it keeps up with shows its own
 * frame rate either way, and the processor time is what tells the two apart.
 * A file it does not keep up with shows the difference in the rate itself.
 *
 * usage: PlanesBenchMainKt <file> <rgba|planes> [seconds] [hardware]
 */
fun main(args: Array<String>) {
    val file = Path.of(args[0])
    val planes = when (args[1]) {
        "planes" -> true
        "rgba" -> false
        else -> throw IllegalArgumentException("${args[1]} is neither rgba nor planes")
    }
    val seconds = args.getOrNull(2)?.toInt() ?: 20
    val hardware = args.getOrNull(3)?.let(HwAccel::valueOf) ?: HwAccel.OFF

    VideoPlayer(MediaInput.File(file), loop = true, hardware = hardware).use { player ->
        var frames = 0
        var inPlanes = 0
        var bytes = 0L
        var counting = false
        var startedAt = 0L
        var cpuAtStart = Duration.ZERO
        val opened = System.nanoTime()
        while (true) {
            val now = System.nanoTime()
            // The first seconds pay for the open, the device and the JIT.
            if (!counting && now - opened >= WARM_UP_NANOS) {
                counting = true
                startedAt = now
                cpuAtStart = cpuSoFar()
            }
            if (counting && now - startedAt >= seconds * 1_000_000_000L) break
            val slot = if (planes) player.acquireFramePlanes() else player.acquireFrame()
            if (slot == null) {
                Thread.sleep(1)
                continue
            }
            if (!counting) continue
            frames++
            bytes += slot.rgba.size
            if (slot.planes != null) inPlanes++
        }
        val wall = (System.nanoTime() - startedAt) / 1e9
        val cpu = (cpuSoFar() - cpuAtStart).toNanos() / 1e9
        println(
            "%s, decode %s (%s): %.1f frames a second, %.0f%% of them in planes, %.1f MB a frame, %.2f processor seconds a second".format(
                args[1],
                hardware,
                if (player.hardwareActive) "on the device" else "in software",
                frames / wall,
                if (frames == 0) 0.0 else inPlanes * 100.0 / frames,
                if (frames == 0) 0.0 else bytes / 1e6 / frames,
                cpu / wall,
            ),
        )
    }
}

private fun cpuSoFar(): Duration = ProcessHandle.current().info().totalCpuDuration().orElse(Duration.ZERO)

private const val WARM_UP_NANOS = 4_000_000_000L

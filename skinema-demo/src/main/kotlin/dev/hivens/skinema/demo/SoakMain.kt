package dev.hivens.skinema.demo

import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import dev.hivens.skinema.skiko.VideoFrameImage
import dev.hivens.skinema.skiko.VideoPlanesImage
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Headless soak: loops a video through the full decode/pace/mailbox pipeline
 * for the given number of minutes, polling like a renderer would. The adoption
 * bar (ROADMAP.md, milestones) wants a long run whose RSS does not grow, and
 * this is the tool that measures it.
 *
 *   ./gradlew :skinema-demo:soak -Pvideo=<file> [-Pminutes=N] [-PreadAhead=N]
 *                                 [-PsoakAudio=true] [-Phardware=AUTO]
 *                                 [-Pheap=256m] [-PsoakImages=true]
 *                                 [-Pplanes=false]
 *
 * ## Why it reports a floor and not just a reading
 *
 * An instantaneous RSS is the wrong number to judge growth by, and reporting
 * only that made an hour-long run look like a leak. Heap climbs between
 * collections and RSS follows it, so a series of once-a-minute readings is a
 * sawtooth whose teeth depend entirely on where the collector happened to be
 * when each sample landed. Measured: one run drifted 309 -> 345 MB across its
 * second half with heap climbing 63 -> 103 over the same span, and a single
 * collection in the whole hour.
 *
 * What answers the question is the LOW-WATER MARK -- what the process falls
 * back to once a collection has run. A floor that stays put across a long run
 * is what "RSS does not grow" means; a floor that climbs is a leak, whatever
 * the peaks do. So samples are taken every couple of seconds and each report
 * carries the minimum seen since the last one, and the run ends by reporting
 * the floor of each third -- the first being warm-up, and the verdict read
 * from the last two against each other.
 *
 * `-Pheap` exists for the same reason: capping the heap makes collections
 * frequent, so the floor is sampled many times rather than once or twice.
 *
 * ## What the verdict leaves out
 *
 * Two things move a floor without anything having accumulated, and a two-hour
 * run on a desktop in use met both. The system swaps pages out, the resident
 * set drops by a hundred megabytes and climbs as they come back, so what is
 * counted is resident and swapped together. And the heap takes a page from the
 * system the first time it grows onto it and keeps it, so each stretch without
 * a collection longer than the ones before it is a step up. The verdict is
 * read from what is left once the largest heap so far is taken off, which is
 * where native memory shows.
 *
 * ## Why -PsoakImages exists
 *
 * Without it this measures the pipeline and stops at the mailbox: the only
 * consumer-side call is the acquire, so nothing here ever built
 * a Skia image. That left the component whose entire job is holding native
 * memory outside the run that exists to prove native memory does not grow --
 * and a heap profiler cannot see what a Skia image holds, which is the whole
 * reason [VideoFrameImage] is shaped the way it is.
 *
 * Turned on, the run carries the real image holders in the shape a consumer
 * uses them: this loop rasters, because it is the side holding the frames, and
 * a second thread draws, reclaiming and reading at a screen's cadence. That
 * is the Compose surface's split with the roles named the other way round, and
 * it is what puts the borrow across a thread boundary rather than leaving it a
 * single-threaded exercise.
 *
 * ## Which holder
 *
 * Frames are taken the way the Compose surface takes them: in planes where the
 * stream has them, through [VideoPlanesImage], and as RGBA otherwise, through
 * [VideoFrameImage]. The two hold native memory differently, buffers written in
 * turn against a fresh image per frame, so a run speaks for the one it used and
 * the last line says how many frames came in planes. `-Pplanes=false` takes
 * every frame as RGBA, which is what the runs before planes measured.
 */
fun main(args: Array<String>) {
    val video = Path.of(requireNotNull(args.firstOrNull()) { "usage: soak <video> [minutes]" })
    val minutes = args.getOrNull(1)?.toLong() ?: 10L
    val readAhead = System.getProperty("skinema.demo.readAhead")?.toInt() ?: 1
    // Off by default, because the bar this tool measures is the plain looping
    // path. Turned on it covers what that path never touches: the audio and
    // watchdog threads, a device handle held for the whole run, and frames
    // downloaded off the GPU rather than decoded in place.
    val audio = System.getProperty("skinema.demo.soakAudio") == "true"
    val hardware = System.getProperty("skinema.demo.hardware")
        ?.let { HwAccel.valueOf(it.uppercase()) }
        ?: HwAccel.OFF
    // Off by default so a run can measure the pipeline alone. On, it adds the
    // half the mailbox is not: megabytes of Skia memory per frame, held and
    // freed by classes no heap profiler can account for.
    val images = System.getProperty("skinema.demo.soakImages") == "true"
    // The library's own switch, so one flag means the same thing here and in
    // the windowed tasks.
    val planes = System.getProperty("skinema.planes") != "false"
    // Gain, not routing: at zero the audio path is entirely intact -- its
    // thread, a real device handle held for the whole run, the watchdog and the
    // clock that masters pacing -- and only the amplitude on the line is gone.
    // Without it the sound run is two hours of audible looping next to whoever
    // started it, which is how a pre-release gate quietly stops being run.
    val volume = System.getProperty("skinema.demo.soakVolume")?.toFloat() ?: 1f
    // A minute is the right cadence for a two-hour run and useless for a short
    // one, where the whole point is watching the shape rather than reading a
    // verdict: three lines cannot show a sawtooth. The floor a line reports is
    // still the minimum over its own window, so a shorter window is a finer
    // reading of the same quantity, not a noisier one.
    val reportSeconds = System.getProperty("skinema.demo.soakReport")?.toLong() ?: 60L

    println(
        "soak: minutes=$minutes readAhead=$readAhead audio=$audio hardware=$hardware" +
            " images=$images planes=$planes volume=$volume",
    )
    val shown = if (images) ShownFrame() else null
    VideoPlayer(
        MediaInput.File(video),
        loop = true,
        audio = audio,
        readAheadFrames = readAhead,
        hardware = hardware,
        volume = volume,
    ).use { player ->
        val started = System.nanoTime()
        val deadline = started + minutes * 60_000_000_000L
        val firstThird = started + minutes * 20_000_000_000L
        val secondThird = started + minutes * 40_000_000_000L
        var frames = 0L
        var framesInPlanes = 0L
        var nextSample = started
        var nextReport = started
        val reportNanos = reportSeconds * 1_000_000_000L
        var largestHeap = 0L
        // Floors: one per report window, plus the three the verdict uses.
        var windowMemory = Long.MAX_VALUE
        var windowHeap = Long.MAX_VALUE
        // Thirds, not halves, and the reason is measured: on this machine the
        // floor climbs for the first ten minutes of a thirty-minute run --
        // JIT, native pools, GPU surfaces -- and then sits still. Comparing
        // halves puts that warm-up entirely inside the first one and reports
        // its climb as drift: a run whose floor was flat at 370 MB for its
        // whole last third came out as "+68 MB". Three windows show the shape
        // instead of hiding it in one number, and the verdict reads the last
        // two against each other.
        val thirds = LongArray(3) { Long.MAX_VALUE }

        // The drawing side, when images are on: reclaim, read and draw at a
        // screen's cadence, which is what makes the borrow cross a thread
        // boundary. The picture really is drawn, because a reference that
        // survives while its pixels do not is the same defect one step later,
        // and small, because the shader runs on the CPU here.
        val stop = AtomicBoolean(false)
        val drawFailure = AtomicReference<Throwable>()
        val drawer = shown?.let { frame ->
            Thread({
                var drawn = 0L
                Surface.makeRasterN32Premul(DRAW_WIDTH, DRAW_HEIGHT).use { surface ->
                    while (!stop.get()) {
                        if (frame.draw(surface.canvas)) drawn++
                        Thread.sleep(16)
                    }
                }
                println("soak drawer: $drawn draws")
            }, "soak-draw").apply {
                isDaemon = true
                setUncaughtExceptionHandler { _, thrown -> drawFailure.set(thrown) }
                start()
            }
        }

        while (System.nanoTime() < deadline) {
            val state = player.state
            if (state is VideoPlayer.State.Failed) error("player failed during soak: ${state.cause}")
            drawFailure.get()?.let { throw IllegalStateException("the drawing thread failed during soak", it) }
            (if (planes) player.acquireFramePlanes() else player.acquireFrame())?.let { slot ->
                frames++
                if (slot.planes != null) framesInPlanes++
                shown?.update(slot)
            }

            val now = System.nanoTime()
            if (now >= nextSample) {
                val heap = heapMb()
                if (heap < windowHeap) windowHeap = heap
                if (heap > largestHeap) largestHeap = heap
                memoryMb()?.let { memory ->
                    if (memory < windowMemory) windowMemory = memory
                    val third = if (now < firstThird) 0 else if (now < secondThird) 1 else 2
                    val outsideHeap = memory - largestHeap
                    if (outsideHeap < thirds[third]) thirds[third] = outsideHeap
                }
                nextSample = now + SAMPLE_NANOS
            }

            if (now >= nextReport) {
                println(
                    "frames=%d memoryMb=%s swappedMb=%s floorMb=%s heapMb=%d heapFloorMb=%s heapLargestMb=%d%s".format(
                        frames,
                        memoryMb() ?: "n/a",
                        statusMb("VmSwap:") ?: "n/a",
                        if (windowMemory == Long.MAX_VALUE) "n/a" else windowMemory,
                        heapMb(),
                        if (windowHeap == Long.MAX_VALUE) "n/a" else windowHeap,
                        largestHeap,
                        // Retired images not yet freed, per line rather than only
                        // at teardown. It is the one number here that names a
                        // cause instead of a symptom: RSS says memory is held,
                        // this says whether the holder is the borrow queue.
                        shown?.let { " pending=${it.pending}" } ?: "",
                    ),
                )
                windowMemory = Long.MAX_VALUE
                windowHeap = Long.MAX_VALUE
                nextReport = now + reportNanos
            }
            Thread.sleep(5)
        }

        // Joined before the holders are closed, so the teardown cannot free a
        // session out from under a draw in flight -- the rule the Compose
        // surface keeps for the same pair of threads.
        stop.set(true)
        drawer?.join(2_000)
        shown?.let { println("soak images: pending=${it.pending} at teardown"); it.close() }

        println(
            "soak done: $frames frames over $minutes min, $framesInPlanes in planes, audio=$audio hardware=$hardware" +
                " images=$images hardwareActive=${player.hardwareActive} final memoryMb=${memoryMb() ?: "n/a"}",
        )
        // The verdict, stated rather than left to whoever reads the series. A
        // rising floor is the leak; peaks are the collector's business.
        if (thirds.none { it == Long.MAX_VALUE }) {
            // The verdict is the last third against the middle one. The first
            // is warm-up and is printed rather than judged.
            val drift = thirds[2] - thirds[1]
            println(
                "soak floor outside the heap by third: ${thirds[0]}MB (warm-up), ${thirds[1]}MB, ${thirds[2]}MB" +
                    " -- settled drift ${if (drift >= 0) "+" else ""}${drift}MB",
            )
        } else {
            println("soak floor: not enough samples to fill three windows")
        }
        check(frames > 0) { "soak decoded nothing" }
    }
}

/**
 * The picture on show, held the way the Compose surface holds it: [update] on
 * the thread that takes the frames, [draw] on the one that draws. A stream does
 * not change kind here, so the holder it does not use stays empty.
 */
private class ShownFrame : AutoCloseable {

    private val rgba = VideoFrameImage()
    private val planes = VideoPlanesImage()

    /** Pictures superseded and not yet freed, in both holders. */
    val pending: Int get() = rgba.pending + planes.pending

    fun update(slot: VideoPlayer.FrameSlot) {
        val layout = slot.planes
        if (layout == null) {
            rgba.update(slot.width, slot.height, slot.rgba)
        } else {
            planes.update(
                slot.width, slot.height, slot.rgba,
                layout.kr, layout.kb, layout.fullRange, layout.chromaShiftX, layout.chromaShiftY,
            )
        }
    }

    /** False before the first frame. */
    fun draw(canvas: Canvas): Boolean {
        rgba.reclaim()
        planes.reclaim()
        val target = Rect.makeWH(DRAW_WIDTH.toFloat(), DRAW_HEIGHT.toFloat())
        planes.frame?.let {
            it.draw(canvas, target)
            return true
        }
        val image = rgba.image ?: return false
        canvas.drawImageRect(image, target)
        return true
    }

    override fun close() {
        rgba.close()
        planes.close()
    }
}

private const val DRAW_WIDTH = 320
private const val DRAW_HEIGHT = 180

/** Often enough that a collection cannot hide between two samples. */
private const val SAMPLE_NANOS = 2_000_000_000L

/** What the process holds, in memory and in swap together. Null where the system does not say. */
private fun memoryMb(): Long? = statusMb("VmRSS:")?.let { it + (statusMb("VmSwap:") ?: 0) }

/** One line of /proc on Linux; null elsewhere. */
private fun statusMb(name: String): Long? {
    val status = Path.of("/proc/self/status")
    if (!Files.isReadable(status)) return null
    val line = Files.readAllLines(status).firstOrNull { it.startsWith(name) } ?: return null
    return line.removePrefix(name).trim().split(Regex("\\s+")).first().toLong() / 1024
}

private fun heapMb(): Long {
    val rt = Runtime.getRuntime()
    return (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)
}

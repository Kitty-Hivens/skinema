package dev.hivens.skinema.check

import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.HwDevices
import dev.hivens.skinema.libav.Libav
import dev.hivens.skinema.libav.LibavAbi
import dev.hivens.skinema.libav.Os
import dev.hivens.skinema.libav.VideoDecoder
import java.io.File
import java.io.Writer
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_CHAR
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.system.exitProcess

/**
 * What a graphics card makes of a video, held against what the CPU makes of
 * it: a program for somebody with a machine nobody here has. It is started by
 * hand, decodes the clips beside it both ways, compares them picture by
 * picture and writes one text file for its owner to read and send.
 *
 * A system can have more than one way to a card, and a player takes the first
 * that opens. Here every clip goes through each of them, since they are apart
 * in the driver as well and one says nothing about another.
 *
 * Nothing leaves the machine by itself. The file holds the system's version,
 * the names of the graphics cards with their driver versions, and what came
 * of each clip. Paths are cut out of it, since a home folder carries a name.
 *
 * Each of those has a process of its own. What is looked for includes a
 * driver that takes the process down, and in one process the first of those
 * would take the report with it. For the same reason the report is written
 * line by line as it comes.
 *
 * In the test sources, like [NativeCheck], so that it stays out of the
 * published jar. It is built as a native image, which needs no Java where it
 * is run.
 */
fun main(args: Array<String>) {
    if (args.firstOrNull() == CLIP) {
        checkClip(Path.of(args[1]), args[2].toInt())
        return
    }
    val folder = args.firstOrNull { !it.startsWith("--") }?.let { Path.of(it).toAbsolutePath() } ?: programFolder()
    val failed = checkFolder(folder)
    if ("--no-wait" !in args) {
        // Started by a double click the window goes with the program.
        println("Press Enter to close.")
        System.`in`.read()
    }
    exitProcess(if (failed) 1 else 0)
}

private const val CLIP = "--clip"
private const val REPORT = "gpu-report.txt"
private const val LIBRARIES = "libraries"

/** The ways to a card on this system, in the order the library tries them. */
private val ways = VideoDecoder.preferredHwTypes().toList()

private const val DECLINED = "OK, decoded on the CPU: the card does not take this one"
private const val NO_CARD = "OK, decoded on the CPU: no card opens this way"
private const val REPORT_SAYS_NOTHING =
    "No clip was decoded on a graphics card, so this says nothing about one. A card that plays videos in a browser should have taken most of them."

/** How different a picture may be on average, of 255. Decoders are exact, and what is left is rounding on the way to RGBA. */
internal const val SAME_PICTURE = 1.0

/** How long one clip may take. The longest takes seconds, on a CPU ten years old included. */
private const val CLIP_SECONDS = 180L

// -- The program that is started by hand ----------------------------------------

/** Checks every clip in [folder] and writes the report there. True when a card did something it must not. */
private fun checkFolder(folder: Path): Boolean {
    val clips = Files.list(folder.resolve("clips")).use { found -> found.sorted().toList() }
    check(clips.isNotEmpty()) { "no clips in the clips folder" }
    val report = folder.resolve(REPORT)
    val results = LinkedHashMap<String, String>()
    Files.newBufferedWriter(report).use { file ->
        val out = Report(file, hiding(folder))
        out.line("skinema graphics card check")
        val version = folder.resolve("version.txt")
        if (Files.isReadable(version)) out.line("program     " + Files.readString(version).trim())
        out.line("system      ${System.getProperty("os.name")} ${System.getProperty("os.version")}, ${Runtime.getRuntime().availableProcessors()} processors")
        for (card in graphicsCards()) out.line("card        $card")
        for ((way, card) in decodingCards()) out.line(wayName(way).padEnd(12) + "goes to $card")
        var librariesSaid = false
        for ((clip, way) in clips.flatMap { clip -> ways.map { clip to it } }) {
            val name = "${clip.fileName}, ${wayName(way)}"
            println("$name ...")
            out.line("")
            out.line(name)
            val ended = runClip(clipCommand(folder, clip, way), CLIP_SECONDS * 1_000) { said ->
                // The same for every clip, and known only to a process that has loaded them.
                if (said.startsWith(LIBRARIES)) {
                    if (!librariesSaid) out.line("  $said")
                    librariesSaid = true
                } else {
                    out.line("  $said")
                }
            }
            results[name] = ended.result
            for (said in ended.log) out.line("  ffmpeg: $said")
            out.line("  " + "result".padEnd(LABEL) + ended.result)
            println("    ${ended.result}")
        }
        out.line("")
        for ((name, result) in results) out.line("$name: $result")
        if (results.values.all { it == DECLINED || it == NO_CARD }) out.line(REPORT_SAYS_NOTHING)
    }
    println()
    println("The report is in $REPORT, next to this program.")
    return results.values.any { it.startsWith(BAD) }
}

/** Writes lines out at once, without what [hide] takes from them. */
private class Report(private val file: Writer, private val hide: (String) -> String) {
    fun line(text: String) {
        file.write(hide(text))
        file.write(System.lineSeparator())
        file.flush()
    }
}

/** Cuts the folders of this machine out of a line: they are nobody's business, and a home folder is named after a person. */
internal fun hiding(folder: Path, home: String? = System.getProperty("user.home")): (String) -> String {
    val paths = listOfNotNull(folder.toString(), home).filter { it.length > 1 }.sortedByDescending { it.length }
    // FFmpeg writes a path either way round on Windows.
    val spellings = paths.flatMap { listOf(it, it.replace('\\', '/')) }.distinct()
    return { line -> spellings.fold(line) { left, path -> left.replace(path, "<folder>", ignoreCase = true) } }
}

internal class Ended(val result: String, val log: List<String>)

/** What a clip's own process has to say last, and what stands in for it when that never came. */
private const val RESULT = "result "
internal const val BAD = "BAD"

/**
 * Runs [command], hands what it prints to [say] as it comes and answers how it
 * ended. Its last word is a line starting with [RESULT]. Without one it was
 * ended by something, which on a clip is the driver.
 */
internal fun runClip(command: List<String>, timeoutMillis: Long, say: (String) -> Unit): Ended {
    val process = ProcessBuilder(command).start()
    process.outputStream.close()
    val log = ArrayDeque<String>()
    val errors = thread(name = "log", isDaemon = true) {
        process.errorReader().forEachLine {
            // The last ones are the ones nearest to what went wrong.
            synchronized(log) {
                val line = it.trim().replace(ADDRESS_IN_LOG, "")
                if (line.isNotEmpty() && line !in log) log.addLast(line)
                if (log.size > LOG_LINES) log.removeFirst()
            }
        }
    }
    var result: String? = null
    val lines = thread(name = "lines", isDaemon = true) {
        process.inputReader().forEachLine { if (it.startsWith(RESULT)) result = it.removePrefix(RESULT) else say(it) }
    }
    val inTime = process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
    if (!inTime) process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)
    lines.join(5_000)
    errors.join(5_000)
    val code = if (inTime) process.exitValue() else 0
    return Ended(
        when {
            !inTime -> "$BAD: hung, stopped after ${timeoutMillis / 1_000} s"
            code != 0 -> "$BAD: the process ended by itself, exit code ${if (code < 0) "0x" + Integer.toHexString(code) else "$code"}"
            else -> result ?: "$BAD: the process ended with nothing said"
        },
        synchronized(log) { log.toList() },
    )
}

private const val LOG_LINES = 8

/** FFmpeg names the object a line is about by its address, which makes every repeat of a line a new one. */
private val ADDRESS_IN_LOG = Regex(" @ (0x)?[0-9a-fA-F]+(?=])")

private val inImage = System.getProperty("org.graalvm.nativeimage.imagecode") != null

/** The folder the program lies in, and the current one for a run on a JVM. */
private fun programFolder(): Path =
    (if (inImage) ProcessHandle.current().info().command().map { Path.of(it).toAbsolutePath().parent }.orElse(null) else null)
        ?: Path.of("").toAbsolutePath()

/** This program again, for one clip and one [way] to the card. */
private fun clipCommand(folder: Path, clip: Path, way: Int): List<String> {
    val libraries = folder.resolve("libs").takeIf(Files::isDirectory)?.let { listOf("-Dskinema.libav.dir=$it") }.orEmpty()
    val self = ProcessHandle.current().info().command().orElseThrow()
    val program = if (inImage) listOf(self) else listOf(self, "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"))
    val main = if (inImage) emptyList() else listOf("dev.hivens.skinema.check.GpuCheckKt")
    return program + libraries + "-Dskinema.libav.log=warning" + main + CLIP + clip.toString() + "$way"
}

// -- One clip, in its own process -----------------------------------------------

private const val LABEL = 22

private fun say(label: String, text: String) {
    println(label.padEnd(LABEL) + text)
    System.out.flush()
}

private fun checkClip(clip: Path, way: Int) {
    try {
        say(LIBRARIES, Libav.versions.entries.joinToString { "${it.key.baseName} ${it.value}" })
        val refusal = openingRefusal(way)
        say("the card", if (refusal == null) "opens" else "does not open: $refusal")
        val whole = VideoDecoder.open(clip, HwAccel.OFF).use { cpu ->
            VideoDecoder.openOn(clip, HwAccel.AUTO, way).use { card ->
                val all = compare({ cpu.nextFrame() }, { card.nextFrame() }, card::hardwareActive)
                val on = if (all.onCard == 0) "" else " (${surfaceName(card.negotiatedSurfaceFormat())})"
                say("on the card", "${all.onCard} of ${all.pictures} pictures$on")
                say("against the CPU", all.describe())
                say("time a picture", "CPU %.1f ms, card %.1f ms".format(Locale.ROOT, all.cpuMillis, all.cardMillis))
                all
            }
        }
        val seeks = afterSeeks(clip, way)
        say("after a seek", seeks.describe())
        // A card holds a limited number of decoders, and one that is not given
        // back shows here and not in a single run.
        repeat(REOPENS) {
            VideoDecoder.openOn(clip, HwAccel.AUTO, way).use { d -> repeat(3) { d.nextFrame() } }
        }
        say("opened again", "$REOPENS times")
        println(RESULT + verdict(whole, seeks, opens = refusal == null))
    } catch (t: Throwable) {
        println("$RESULT$BAD: ${t.javaClass.simpleName}: ${t.message}")
    }
    System.out.flush()
}

private const val REOPENS = 20

/**
 * Why no card opens by [way], or null for one that does. The decoder goes on to
 * the CPU either way, and FFmpeg can refuse a card without a line in its log, so
 * a report would otherwise tell this from a card that declined the clip by nothing.
 */
private fun openingRefusal(way: Int): String? = Arena.ofConfined().use { arena ->
    val device = arena.allocate(ADDRESS)
    val answer = HwDevices.open(arena, device, way)
    if (answer < 0) return Libav.errorText(answer)
    Libav.avBufferUnref(device)
    null
}

internal fun verdict(whole: Comparison, seeks: Comparison, opens: Boolean = true): String = when {
    !whole.same || !seeks.same -> "$BAD: the card's pictures are not the CPU's"
    whole.onCard == 0 && !opens -> NO_CARD
    whole.onCard == 0 -> DECLINED
    whole.onCard < whole.pictures -> "OK, and moved to the CPU part way"
    else -> "OK"
}

/** Seeks in both decoders to the same places and compares what comes out there. */
private fun afterSeeks(clip: Path, way: Int): Comparison = VideoDecoder.open(clip, HwAccel.OFF).use { cpu ->
    VideoDecoder.openOn(clip, HwAccel.AUTO, way).use { card ->
        val length = cpu.durationNanos() ?: 2_000_000_000L
        listOf(0.6, 0.2, 0.8, 0.0).map { part ->
            val target = (length * part).toLong()
            fun VideoDecoder.at(): () -> VideoDecoder.RgbaFrame? {
                seekTo(target)
                var left = PICTURES_AFTER_SEEK
                return next@{
                    if (left-- == 0) return@next null
                    var frame = nextFrame()
                    while (frame != null && frame.ptsNanos < target) frame = nextFrame()
                    frame
                }
            }
            compare(cpu.at(), card.at(), card::hardwareActive)
        }.reduce(Comparison::plus)
    }
}

private const val PICTURES_AFTER_SEEK = 5

/** What two decodes of one clip came to, picture by picture. */
internal class Comparison(
    val pictures: Int,
    val onCard: Int,
    /** Pictures only the CPU gave, and only the card. */
    val missing: Int,
    val extra: Int,
    /** The picture that differs most: by how much on average, by how much at one place, and when it is shown. */
    val worst: Double,
    val worstPoint: Int,
    val worstAtNanos: Long,
    val cpuMillis: Double,
    val cardMillis: Double,
) {
    val same: Boolean get() = pictures > 0 && missing == 0 && extra == 0 && worst < SAME_PICTURE

    fun describe(): String = buildList {
        if (pictures == 0) add("no pictures at all")
        if (missing > 0) add("$missing missing")
        if (extra > 0) add("$extra too many")
        add(
            if (worst == 0.0) {
                "the same to the last bit"
            } else {
                "%.3f of 255 off on average in the worst picture, %d at one point, at %.2f s".format(
                    Locale.ROOT, worst, worstPoint, worstAtNanos / 1e9,
                )
            },
        )
    }.joinToString()

    operator fun plus(other: Comparison): Comparison {
        val further = if (other.worst > worst) other else this
        return Comparison(
            pictures + other.pictures, onCard + other.onCard, missing + other.missing, extra + other.extra,
            further.worst, further.worstPoint, further.worstAtNanos, cpuMillis, cardMillis,
        )
    }
}

/**
 * Goes through both decodes side by side and matches pictures by their time,
 * so that one the card lost costs itself and not every one after it.
 */
internal fun compare(
    cpu: () -> VideoDecoder.RgbaFrame?,
    card: () -> VideoDecoder.RgbaFrame?,
    onCard: () -> Boolean,
): Comparison {
    var cpuNanos = 0L
    var cardNanos = 0L
    fun fromCpu(): VideoDecoder.RgbaFrame? {
        val started = System.nanoTime()
        return cpu().also { cpuNanos += System.nanoTime() - started }
    }
    fun fromCard(): VideoDecoder.RgbaFrame? {
        val started = System.nanoTime()
        return card().also { cardNanos += System.nanoTime() - started }
    }

    var pictures = 0
    var decodedOnCard = 0
    var missing = 0
    var extra = 0
    var worst = 0.0
    var worstPoint = 0
    var worstAt = 0L
    var expected = fromCpu()
    var given = fromCard()
    while (expected != null || given != null) {
        if (given == null || (expected != null && expected.ptsNanos < given.ptsNanos)) {
            missing++
            expected = fromCpu()
            continue
        }
        if (expected == null || given.ptsNanos < expected.ptsNanos) {
            extra++
            given = fromCard()
            continue
        }
        pictures++
        if (onCard()) decodedOnCard++
        val (mean, point) = difference(expected, given)
        if (mean > worst) {
            worst = mean
            worstPoint = point
            worstAt = expected.ptsNanos
        }
        expected = fromCpu()
        given = fromCard()
    }
    val shown = pictures.coerceAtLeast(1) * 1e6
    return Comparison(pictures, decodedOnCard, missing, extra, worst, worstPoint, worstAt, cpuNanos / shown, cardNanos / shown)
}

/** How far apart two pictures are, on average and at the worst point. All the way for two sizes. */
private fun difference(a: VideoDecoder.RgbaFrame, b: VideoDecoder.RgbaFrame): Pair<Double, Int> {
    if (a.width != b.width || a.height != b.height) return 255.0 to 255
    val bytes = a.width * a.height * 4
    var sum = 0L
    var point = 0
    for (i in 0 until bytes) {
        val apart = abs((a.rgba[i].toInt() and 0xFF) - (b.rgba[i].toInt() and 0xFF))
        sum += apart
        if (apart > point) point = apart
    }
    return sum.toDouble() / bytes to point
}

private fun wayName(deviceType: Int): String = when (deviceType) {
    LibavAbi.AV_HWDEVICE_TYPE_D3D11VA -> "D3D11VA"
    LibavAbi.AV_HWDEVICE_TYPE_DXVA2 -> "DXVA2"
    LibavAbi.AV_HWDEVICE_TYPE_VAAPI -> "VAAPI"
    LibavAbi.AV_HWDEVICE_TYPE_CUDA -> "CUDA"
    LibavAbi.AV_HWDEVICE_TYPE_VIDEOTOOLBOX -> "VideoToolbox"
    else -> "device type $deviceType"
}

private fun surfaceName(format: Int): String = when (format) {
    LibavAbi.AV_PIX_FMT_D3D11 -> "D3D11"
    LibavAbi.AV_PIX_FMT_DXVA2_VLD -> "DXVA2"
    LibavAbi.AV_PIX_FMT_VAAPI -> "VAAPI"
    LibavAbi.AV_PIX_FMT_CUDA -> "CUDA"
    LibavAbi.AV_PIX_FMT_VIDEOTOOLBOX -> "VideoToolbox"
    else -> "surface format $format"
}

// -- The graphics cards -----------------------------------------------------------

/**
 * The cards of this machine with their driver versions, asked of DXGI. On
 * Windows alone. A question that fails says so and costs only itself.
 */
private fun graphicsCards(): List<String> {
    if (Os.current() != Os.WINDOWS) return emptyList()
    return runCatching { Arena.ofConfined().use(::dxgiAdapters) }.getOrElse { listOf("not known (${it.message})") }
}

/**
 * Which card each way ends at. FFmpeg names none, so it is the system's choice,
 * and on a machine with two cards the ways need not agree: Direct3D 11 takes
 * the first card DXGI lists, and Direct3D 9, which DXVA2 is a part of, the one
 * the main screen hangs on.
 */
private fun decodingCards(): Map<Int, String> {
    if (Os.current() != Os.WINDOWS) return emptyMap()
    fun asked(question: (Arena) -> String) = runCatching { Arena.ofConfined().use(question) }.getOrElse { "a card not known (${it.message})" }
    return mapOf(
        LibavAbi.AV_HWDEVICE_TYPE_D3D11VA to asked { dxgiAdapters(it).firstOrNull() ?: "no card" },
        LibavAbi.AV_HWDEVICE_TYPE_DXVA2 to asked(::direct3D9Adapter),
    )
}

private val linker = Linker.nativeLinker()

/** Entry [index] of the table of functions a COM object starts with. */
private fun method(self: MemorySegment, index: Long, shape: FunctionDescriptor) =
    linker.downcallHandle(self.reinterpret(8).get(ADDRESS, 0).reinterpret((index + 1) * 8).getAtIndex(ADDRESS, index), shape)

private fun release(self: MemorySegment) {
    method(self, 2, FunctionDescriptor.of(JAVA_INT, ADDRESS)).invoke(self)
}

private fun direct3D9Adapter(arena: Arena): String {
    val create = linker.downcallHandle(
        SymbolLookup.libraryLookup("d3d9.dll", arena).find("Direct3DCreate9").orElseThrow(),
        FunctionDescriptor.of(ADDRESS, JAVA_INT),
    )
    val direct3D = create.invoke(D3D_SDK_VERSION) as MemorySegment
    if (direct3D == MemorySegment.NULL) return "no card"
    try {
        // Two names of 512 bytes, the driver's file and then the card's, and numbers after them.
        val identifier = arena.allocate(2_048, 8)
        val asked = method(direct3D, 5, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS))
            .invoke(direct3D, 0, 0, identifier) as Int
        return if (asked < 0) "no card" else identifier.getString(512, Charsets.ISO_8859_1)
    } finally {
        release(direct3D)
    }
}

private const val D3D_SDK_VERSION = 32

private fun dxgiAdapters(arena: Arena): List<String> {
    val create = linker.downcallHandle(
        SymbolLookup.libraryLookup("dxgi.dll", arena).find("CreateDXGIFactory1").orElseThrow(),
        FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS),
    )

    val out = arena.allocate(ADDRESS)
    val made = create.invoke(guid(arena, 0x770aae78, 0xf26f, 0x4dba, 0xa829253c83d1b387uL), out) as Int
    check(made >= 0) { "CreateDXGIFactory1 answered 0x${Integer.toHexString(made)}" }
    val factory = out.get(ADDRESS, 0)
    try {
        val enumerate = method(factory, 7, FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, ADDRESS))
        val device = guid(arena, 0x54ec77fa, 0x1377, 0x44e6, 0x8c3288fd5f44c84cuL)
        return generateSequence(0) { it + 1 }.take(16)
            .map { index -> if (enumerate.invoke(factory, index, out) as Int >= 0) out.get(ADDRESS, 0) else null }
            .takeWhile { it != null }.filterNotNull()
            .map { adapter ->
                try {
                    // 128 characters of name, then numbers this has no use for.
                    val description = arena.allocate(304, 8)
                    method(adapter, 8, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS)).invoke(adapter, description)
                    val name = (0 until 128L).map { description.getAtIndex(JAVA_CHAR, it) }.takeWhile { it != '\u0000' }.joinToString("")
                    val version = arena.allocate(JAVA_LONG)
                    val asked = method(adapter, 9, FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS))
                        .invoke(adapter, device, version) as Int
                    val v = version.get(JAVA_LONG, 0)
                    if (asked < 0) name else "$name, driver " + listOf(48, 32, 16, 0).joinToString(".") { "${v shr it and 0xFFFF}" }
                } finally {
                    release(adapter)
                }
            }.toList()
    } finally {
        release(factory)
    }
}

private fun guid(arena: Arena, first: Int, second: Int, third: Int, rest: ULong): MemorySegment = arena.allocate(16, 8).also {
    it.set(JAVA_INT, 0, first)
    it.set(JAVA_BYTE, 4, second.toByte())
    it.set(JAVA_BYTE, 5, (second shr 8).toByte())
    it.set(JAVA_BYTE, 6, third.toByte())
    it.set(JAVA_BYTE, 7, (third shr 8).toByte())
    // The last eight are bytes in the order they are written.
    for (i in 0 until 8) it.set(JAVA_BYTE, 8L + i, (rest shr (56 - 8 * i)).toByte())
}

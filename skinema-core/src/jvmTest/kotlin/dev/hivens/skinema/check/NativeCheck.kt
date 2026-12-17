package dev.hivens.skinema.check

import dev.hivens.skinema.ass.Ass
import dev.hivens.skinema.audio.JavaSoundSink
import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.libav.AudioDecoder
import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.Libav
import dev.hivens.skinema.libav.MediaSource
import dev.hivens.skinema.libav.SharedDemux
import dev.hivens.skinema.libav.VideoDecoder
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.JAVA_INT
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * What a consumer's GraalVM native build sees, built as a native image and
 * run: every path of this library that reaches the foreign linker, driven
 * once over one short file.
 *
 * A native image resolves only the foreign calls and reflective lookups the
 * metadata registers, so a missing entry is a failure at the call rather than
 * at the build -- which is why this program exists and why it runs rather than
 * only builds. It lives in the test source set, so it stays out of the
 * published jar and keeps `internal` access to the shared demuxer.
 *
 * Deliberately not a test: it has to run as a native image, where no test
 * framework does, and its result is an exit code.
 *
 * Usage: native-check <fixtures-dir>, holding fixture.mp4 and live.mkv as
 * :skinema-core:nativeCheckFixture writes them.
 */
fun main(args: Array<String>) {
    val dir = Path.of(args.firstOrNull() ?: fail("usage: native-check <fixtures-dir>"))
    val input = dir.resolve("fixture.mp4")
    val live = dir.resolve("live.mkv")
    for (file in listOf(input, live)) check(Files.isRegularFile(file)) { "no such file: $file" }

    // Touching the object binds every av* handle there is and builds the
    // get_format stub, so a downcall shape missing from the metadata fails
    // here, before anything is decoded.
    say("libav: " + Libav.versions.entries.joinToString { "${it.key.baseName} ${it.value}" })

    decodeFile(input)
    decodeSeekableStream(input)
    decodeForwardOnlyStream(live)
    renderSubtitles()
    openAudioLine()

    say("ok")
}

/** A file, decoded through a demuxer of its own: no upcalls, every downcall. */
private fun decodeFile(input: Path) {
    // AUTO rather than OFF: on a machine with a device this negotiates the
    // surface format through the get_format upcall, and on one without it
    // takes the software entry through the same call.
    VideoDecoder.open(input, HwAccel.AUTO).use { decoder ->
        val frame = decoder.nextFrame() ?: fail("the file decoded no frame")
        say("file: ${frame.width}x${frame.height}, hardware ${decoder.hardwareActive()}")
        decoder.seekTo(0)
        decoder.nextFrame() ?: fail("the file decoded no frame after a seek")
    }
    AudioDecoder.openOrNull(input)?.use { sound ->
        val chunk = sound.nextChunk() ?: fail("the file's sound decoded no chunk")
        say("file sound: ${chunk.byteCount} bytes of ${chunk.format}")
    } ?: say("file sound: none")
}

/** A seekable stream: the avio read and seek upcalls, and a demuxer that seeks through them. */
private fun decodeSeekableStream(input: Path) {
    val bytes = Files.readAllBytes(input)
    VideoDecoder.open(MemorySource(bytes), HwAccel.OFF).use { decoder ->
        decoder.nextFrame() ?: fail("the seekable stream decoded no frame")
        decoder.seekTo(0)
        decoder.nextFrame() ?: fail("the seekable stream decoded no frame after a seek")
        say("seekable stream: read and seek upcalls answered")
    }
}

/**
 * A forward-only stream, which is the shared demuxer: its native state lives
 * in a SHARED arena that the close releases, and that is what the jar's
 * native-image.properties unlocks SharedArenaSupport for. An image built
 * without it reaches this and dies.
 */
private fun decodeForwardOnlyStream(input: Path) {
    val bytes = Files.readAllBytes(input)
    val demux = SharedDemux.open(ForwardSource(bytes))
    try {
        VideoDecoder.openLane(demux, HwAccel.OFF).use { decoder ->
            decoder.nextFrame() ?: fail("the forward-only stream decoded no frame")
        }
        say("forward-only stream: a lane decoded, the shared arena closes next")
    } finally {
        demux.close()
    }
}

/**
 * libass: its own set of downcalls, and the no-op message callback that
 * silences it -- the one upcall with no method behind it.
 */
private fun renderSubtitles() {
    if (!Ass.available) {
        say("libass: absent, skipped")
        return
    }
    val library = Ass.libraryInit()
    if (library == MemorySegment.NULL) fail("ass_library_init returned NULL")
    try {
        Ass.setExtractFonts(library, true)
        val renderer = Ass.rendererInit(library)
        if (renderer == MemorySegment.NULL) fail("ass_renderer_init returned NULL")
        try {
            Ass.setFrameSize(renderer, 320, 240)
            Ass.setStorageSize(renderer, 320, 240)
            Arena.ofConfined().use { arena ->
                Ass.setFonts(renderer, arena.allocateFrom("sans-serif"))
                val track = Ass.newTrack(library)
                if (track == MemorySegment.NULL) fail("ass_new_track returned NULL")
                try {
                    val header = arena.allocateFrom(ASS_HEADER)
                    Ass.processCodecPrivate(track, header, ASS_HEADER.length)
                    val event = arena.allocateFrom(ASS_EVENT)
                    Ass.processChunk(track, event, ASS_EVENT.length, 0, 2_000)
                    val change = arena.allocate(JAVA_INT)
                    val images = Ass.renderFrame(renderer, track, 500, change)
                    say("libass: rendered ${if (images == MemorySegment.NULL) 0 else 1} image chain")
                } finally {
                    Ass.freeTrack(track)
                }
            }
        } finally {
            Ass.rendererDone(renderer)
        }
    } finally {
        Ass.libraryDone(library)
    }
}

/**
 * The JavaSound sink, which is the one part of this library that reaches into
 * the JDK's own native stack, and the only part whose metadata had to be
 * recorded rather than generated.
 *
 * Whether the refusal means anything cannot be read off the refusal. A machine
 * with no output device and an image with no audio backend in it answer the
 * same way, with the same IllegalArgumentException naming no matching line:
 * with no mixer there is nothing to refuse specifically. Reading the exception
 * class is therefore not a test, and a check that tried it passed on macOS
 * while the sink was in fact dead in the image there.
 *
 * So the caller says. SKINEMA_CHECK_REQUIRE_AUDIO=1 means this machine has a
 * line the JVM can open, and the image failing to open it is a failure rather
 * than a report. Nothing else here needs that qualifier, because every other
 * path depends on the metadata alone.
 */
private fun openAudioLine() {
    val outcome = runCatching { JavaSoundSink().use { it.open(PcmFormat.floor(48_000)) } }
    val refusal = outcome.exceptionOrNull() ?: run {
        say("audio line: open")
        return
    }
    val detail = "${refusal.javaClass.simpleName}: ${refusal.message}"
    if (System.getenv("SKINEMA_CHECK_REQUIRE_AUDIO") == "1") {
        fail("the audio line was held to open on this machine and did not ($detail)")
    }
    say("audio line: did not open ($detail)")
}

/** A stream a consumer hands over whole: seekable, so each side reads it through a cursor. */
private class MemorySource(private val data: ByteArray) : MediaSource {
    private var position = 0

    override fun read(dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= data.size) return -1
        val n = minOf(length, data.size - position)
        System.arraycopy(data, position, dst, offset, n)
        position += n
        return n
    }

    override fun seek(position: Long): Long {
        this.position = position.coerceIn(0, data.size.toLong()).toInt()
        return this.position.toLong()
    }

    override fun size(): Long = data.size.toLong()
}

/** The same bytes as a live stream: it answers -1 to a seek, so it is read once. */
private class ForwardSource(private val data: ByteArray) : MediaSource {
    private var position = 0

    override fun read(dst: ByteArray, offset: Int, length: Int): Int {
        if (position >= data.size) return -1
        val n = minOf(length, data.size - position)
        System.arraycopy(data, position, dst, offset, n)
        position += n
        return n
    }
}

private const val ASS_HEADER =
    "[Script Info]\nScriptType: v4.00+\nPlayResX: 320\nPlayResY: 240\n\n" +
        "[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, Alignment, MarginL, MarginR, MarginV\n" +
        "Style: Default,sans-serif,24,&H00FFFFFF,2,10,10,10\n\n" +
        "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n"

private const val ASS_EVENT = "0,0,Default,,0,0,0,,native image"

private fun say(line: String) = println("native-check: $line")

private fun fail(why: String): Nothing {
    System.err.println("native-check: $why")
    exitProcess(1)
}

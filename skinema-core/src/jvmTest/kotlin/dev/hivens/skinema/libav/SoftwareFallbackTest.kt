package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.invoke.MethodHandles
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * The fallback from a decoder picked for a device to the one software decode
 * uses, reached without a device.
 *
 * FFmpeg's own AV1 decoder has no software path: with no hwaccel behind it,
 * every packet is refused with ENOSYS. That is the same refusal a GPU without
 * AV1 decode produces, or a driver refusing a profile or a size, and the same
 * first-packet shape, measured for each. So opening that decoder as if a
 * device had picked it, with none opened, puts this path on every runner
 * rather than on the one machine that happens to have the right GPU.
 *
 * Every other decoder has a software path, and a device refuses those in
 * another place: its hwaccel initialises and then cannot decode the pictures,
 * so the open succeeds and every packet comes back as an error, with nothing
 * inside the decoder left to carry on. Measured on an Intel Iris Xe over VAAPI
 * with a 4:4:4 JPEG. No decoder does that with no device behind it, so here the
 * negotiation is refused instead ([takesNoFormat]), which fails every packet
 * as that device does.
 */
class SoftwareFallbackTest {

    private val dir: Path = Files.createTempDirectory("skinema-fallback-test")

    // Shared, because a decoder may call the stub below on threads of its own.
    private val stubs = Arena.ofShared()

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
        stubs.close()
    }

    /**
     * A get_format that takes none of the formats it is offered. avcodec reads
     * that as no format being acceptable and fails the packet it was decoding,
     * so a decoder opened with it refuses every packet while the same decoder
     * opened without it decodes the stream.
     */
    private val takesNoFormat: MemorySegment by lazy {
        Linker.nativeLinker().upcallStub(
            MethodHandles.dropArguments(
                MethodHandles.constant(Int::class.java, LibavAbi.AV_PIX_FMT_NONE),
                0, MemorySegment::class.java, MemorySegment::class.java,
            ),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS),
            stubs,
        )
    }

    /** Forward-only: every seek refused, size unknown. A live stream, and MediaSource's default. */
    private class ForwardOnlySource(private val data: ByteArray) : MediaSource {
        private var pos = 0
        override fun read(dst: ByteArray, offset: Int, length: Int): Int {
            if (pos >= data.size) return -1
            val n = minOf(length, data.size - pos)
            System.arraycopy(data, pos, dst, offset, n)
            pos += n
            return n
        }
    }

    /**
     * AV1 in matroska, which demuxes without seeking back, with a keyframe every
     * second, so a seek lands somewhere other than the start. Larger than the
     * 32 KiB I/O buffer, so the file is not simply held whole in memory.
     */
    private fun av1(name: String): Path {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeAv1Fixture()
        val mp4 = Fixtures.av1(dir.resolve("$name.mp4"), seconds = 8, size = "320x240", keyframeEvery = 10)
        return Fixtures.generate(dir.resolve("$name.mkv"), "-i", mp4.toString(), "-c", "copy")
    }

    private fun grid(d: VideoDecoder): List<Long> = generateSequence { d.nextFrame()?.ptsNanos }.toList()

    @Test
    fun `a refused AV1 stream decodes whole on libdav1d under AUTO`() {
        val video = av1("auto")
        val (softwareGrid, softwareFirst) = VideoDecoder.open(video, HwAccel.OFF).use { d ->
            val first = d.nextFrame()!!
            val pixels = first.rgba.copyOf()
            (listOf(first.ptsNanos) + grid(d)) to pixels
        }
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "av1").use { d ->
            assertTrue(d.usesDecoder("av1"), "the open must pick FFmpeg's own decoder, as a device would")
            val first = d.nextFrame()!!
            assertEquals(softwareGrid.first(), first.ptsNanos, "the fallback must start where the stream starts")
            assertContentEquals(softwareFirst, first.rgba, "and show the picture software decode shows")
            assertEquals(softwareGrid, listOf(first.ptsNanos) + grid(d), "every frame must come through the fallback")
            assertTrue(d.usesDecoder("libdav1d"), "the refusal must land on the software decoder")
            assertFalse(d.hardwareActive(), "a decoder moved to software is not on the GPU")
        }
    }

    @Test
    fun `REQUIRE refuses the stream instead of falling back`() {
        val video = av1("require")
        VideoDecoder.openWithoutDevice(video, HwAccel.REQUIRE, "av1").use { d ->
            val refusal = assertFailsWith<LibavException> { d.nextFrame() }
            assertTrue("REQUIRE" in refusal.message.orEmpty(), "the refusal must say why: ${refusal.message}")
        }
    }

    /**
     * A source that cannot seek back loses nothing, because nothing is read
     * twice: the fallback replays the packets the refused decoder was sent.
     *
     * This checks the outcome and does not tell the replay from the seek the
     * first version of the fallback made. The refusal comes on the first
     * packet, and FFmpeg's I/O layer still holds the bytes it was read from, so
     * seeking back to it is served from memory even here. Measured, a seeking
     * fallback passes this at 64x64 and at 640x480 alike. Where it would not
     * (more read before the refusal, a buffer already recycled) the seek either
     * lands past the start or fails outright, which is why the fallback does
     * not seek at all.
     */
    @Test
    fun `the fallback loses nothing on a source that cannot seek`() {
        val video = av1("stream")
        val softwareGrid = VideoDecoder.open(video, HwAccel.OFF).use(::grid)
        val bytes = Files.readAllBytes(video)
        VideoDecoder.openWithoutDevice(ForwardOnlySource(bytes), HwAccel.AUTO, "av1").use { d ->
            assertEquals(softwareGrid, grid(d), "a forward-only source must decode every frame through the fallback")
            assertTrue(d.usesDecoder("libdav1d"))
        }
    }

    /** A player starting at a position seeks before its first frame, so the refusal comes after the seek. */
    @Test
    fun `a refusal after a seek resumes where the seek landed`() {
        val video = av1("seek")
        // Between two keyframes, so a fallback that restarted from the top of
        // the file rather than from the seek's landing shows up in the grid.
        val target = 3_500_000_000L
        val softwareGrid = VideoDecoder.open(video, HwAccel.OFF).use { d ->
            d.seekTo(target)
            grid(d)
        }
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "av1").use { d ->
            d.seekTo(target)
            assertEquals(softwareGrid, grid(d), "the fallback must decode from the seek's landing, as software does")
            assertTrue(d.usesDecoder("libdav1d"))
        }
    }

    /**
     * The negative control: a device-picked decoder that CAN decode in
     * software does so itself. FFmpeg's own VP9 decoder is one, and it must
     * never be swapped out for libvpx behind the caller's back.
     */
    @Test
    fun `a device-picked decoder with a software path keeps decoding`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libvpx-vp9")
        val video = Fixtures.generate(
            dir.resolve("vp9.webm"),
            "-f", "lavfi", "-i", "testsrc2=size=64x64:rate=10", "-t", "1",
            "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
        )
        val softwareGrid = VideoDecoder.open(video, HwAccel.OFF).use(::grid)
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "vp9").use { d ->
            assertEquals(softwareGrid, grid(d))
            assertTrue(d.usesDecoder("vp9"), "native VP9 decodes in software and must not have been replaced")
        }
    }

    /**
     * What a context opened for a device must not have, whatever the machine.
     * A frame thread that meets a change of size destroys the device's decoding
     * context under the frames still to be handed out, and an Intel driver then
     * reads freed memory and ends the process. No runner has the device, so the
     * threads themselves are what is held here.
     */
    @Test
    fun `a decoder opened for a device has no frame threads, and one for software does`() {
        val video = h264("kinds", "-t", "1")
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264").use { d ->
            assertFalse(d.usesFrameThreads(), "a device's context must only ever change on the caller's thread")
        }
        // One processor means one thread, and there is nothing to tell apart.
        assumeTrue(Runtime.getRuntime().availableProcessors() > 1, "a single processor decodes on one thread either way")
        VideoDecoder.open(video, HwAccel.OFF).use { d ->
            assertTrue(d.usesFrameThreads(), "software decode keeps every thread it can have")
        }
    }

    /**
     * A device can decline a stream so that avcodec carries on in software
     * inside the same decoder, as it does for H.264 in 4:4:4. That decoder was
     * opened without frame threads, so it is opened again with them, and the
     * packets it had taken are sent once more. B-frames make that several
     * packets rather than one, since the first picture out waits for the ones
     * it is reordered with, and the source cannot seek back for any of them.
     */
    @Test
    fun `a stream the device declines decodes in software with every thread, and whole`() {
        Fixtures.assumeDecodeEnvironment()
        val video = Fixtures.generate(
            dir.resolve("declined.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=10", "-t", "4",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "medium", "-bf", "3", "-b_strategy", "0", "-g", "20",
        )
        val software = VideoDecoder.open(video, HwAccel.OFF).use(::decoded)
        assertEquals(40, software.grid.size, "the fixture is forty frames")
        VideoDecoder.openWithoutDevice(ForwardOnlySource(Files.readAllBytes(video)), HwAccel.AUTO, "h264").use { d ->
            val first = d.nextFrame()!!
            assertContentEquals(software.firstPicture, first.rgba, "the first picture must be the stream's first")
            assertEquals(software.grid, listOf(first.ptsNanos) + grid(d), "every packet taken before the move must be sent again, in order")
            assertTrue(d.usesDecoder("h264"), "it stays the decoder that showed it can")
            assertFalse(d.hardwareActive())
            if (Runtime.getRuntime().availableProcessors() > 1) {
                assertTrue(d.usesFrameThreads(), "software decode under AUTO must not stay on the device's one thread")
            }
        }
    }

    /** The same after a seek, which is how a player that starts in the middle meets it. */
    @Test
    fun `a stream declined after a seek resumes where the seek landed`() {
        val video = h264("declined-seek", "-t", "6")
        val target = 3_500_000_000L
        val softwareGrid = VideoDecoder.open(video, HwAccel.OFF).use { d ->
            d.seekTo(target)
            grid(d)
        }
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264").use { d ->
            d.seekTo(target)
            assertEquals(softwareGrid, grid(d))
        }
    }

    /**
     * The stream of the measurement: 4:4:4 JPEG in QuickTime. Its decoder has
     * no frame threads, so the refusal comes on the first packet.
     */
    private fun jpeg444(name: String): Path {
        Fixtures.assumeDecodeEnvironment()
        return Fixtures.generate(
            dir.resolve("$name.mov"),
            "-f", "lavfi", "-i", "testsrc2=size=304x176:rate=10", "-t", "2",
            "-pix_fmt", "yuvj444p", "-c:v", "mjpeg", "-q:v", "3",
        )
    }

    /**
     * H.264 in matroska, which demuxes without seeking back. Its decoder has a
     * software path of its own, and frame threads when it is opened for that.
     */
    private fun h264(name: String, vararg length: String): Path {
        Fixtures.assumeDecodeEnvironment()
        return Fixtures.generate(
            dir.resolve("$name.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=320x240:rate=10", *length,
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18", "-g", "10",
        )
    }

    private class Decoded(val grid: List<Long>, val firstPicture: ByteArray)

    private fun decoded(d: VideoDecoder): Decoded {
        val first = d.nextFrame()!!
        val picture = first.rgba.copyOf()
        return Decoded(listOf(first.ptsNanos) + grid(d), picture)
    }

    @Test
    fun `a refused stream decodes whole on the decoder it was opened with under AUTO`() {
        val video = jpeg444("same-auto")
        assertRefused(video, "mjpeg")
        val software = VideoDecoder.open(video, HwAccel.OFF).use(::decoded)
        assertEquals(20, software.grid.size, "the fixture is twenty frames")
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "mjpeg", takesNoFormat).use { d ->
            val fallback = decoded(d)
            assertEquals(software.grid, fallback.grid, "every frame must come through the fallback, from the first")
            assertContentEquals(software.firstPicture, fallback.firstPicture, "and show the picture software decode shows")
        }
    }

    /**
     * REQUIRE decodes nothing a device refused, which also makes it the proof
     * that the stand-in refuses at all. A decoder that stopped asking for a
     * format would decode in software from the start, and every AUTO test here
     * would pass on it without a fallback having happened.
     */
    private fun assertRefused(video: Path, decoder: String) {
        VideoDecoder.openWithoutDevice(video, HwAccel.REQUIRE, decoder, takesNoFormat).use { d ->
            val refusal = assertFailsWith<LibavException> { d.nextFrame() }
            assertTrue("REQUIRE" in refusal.message.orEmpty(), "the refusal must say why: ${refusal.message}")
        }
    }

    @Test
    fun `REQUIRE refuses a stream its own decoder could decode in software`() {
        assertRefused(jpeg444("same-require"), "mjpeg")
    }

    @Test
    fun `a decoder with a software path refused on a source that cannot seek loses nothing`() {
        val video = h264("threads", "-t", "4")
        assertRefused(video, "h264")
        val software = VideoDecoder.open(video, HwAccel.OFF).use(::decoded)
        assertEquals(40, software.grid.size, "the fixture is forty frames")
        val bytes = Files.readAllBytes(video)
        VideoDecoder.openWithoutDevice(ForwardOnlySource(bytes), HwAccel.AUTO, "h264", takesNoFormat).use { d ->
            val fallback = decoded(d)
            assertEquals(software.grid, fallback.grid, "every packet the refused decoder took must be replayed, in order")
            assertContentEquals(software.firstPicture, fallback.firstPicture, "and the first picture must be the first packet's")
        }
    }

    /**
     * A file of one frame is over by the time the software decoder has its
     * packet, so that decoder is fed from what was kept and then ended.
     */
    @Test
    fun `a refused file of a single frame still decodes`() {
        val video = h264("short", "-frames:v", "1")
        assertRefused(video, "h264")
        val software = VideoDecoder.open(video, HwAccel.OFF).use(::decoded)
        assertEquals(1, software.grid.size, "the fixture is one frame")
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264", takesNoFormat).use { d ->
            val fallback = decoded(d)
            assertEquals(software.grid, fallback.grid)
            assertContentEquals(software.firstPicture, fallback.firstPicture)
        }
    }

    /** The tag the alpha exclusion rests on, read off the container the way the open reads it. */
    @Test
    fun `webm alpha is read off the stream's own tag`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libvpx-vp9")
        val alpha = Fixtures.generate(
            dir.resolve("alpha.webm"),
            "-f", "lavfi", "-i", "color=c=red@0.5:size=16x16:rate=5,format=yuva420p", "-t", "1",
            "-c:v", "libvpx-vp9", "-pix_fmt", "yuva420p", "-deadline", "realtime", "-cpu-used", "8",
        )
        val plain = Fixtures.generate(
            dir.resolve("plain.webm"),
            "-f", "lavfi", "-i", "testsrc2=size=16x16:rate=5", "-t", "1",
            "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
        )
        assertTrue(videoStreamAlphaTagged(alpha), "a yuva420p webm must carry the alpha tag")
        assertFalse(videoStreamAlphaTagged(plain), "a plain webm must not")
    }

    private fun videoStreamAlphaTagged(file: Path): Boolean = Arena.ofConfined().use { arena ->
        val fmtCtx = openInput(arena, file).fmtCtx
        try {
            Libav.checkAv(Libav.avformatFindStreamInfo(fmtCtx), "avformat_find_stream_info")
            val index = Libav.checkAv(
                Libav.avFindBestStream(fmtCtx, LibavAbi.AVMEDIA_TYPE_VIDEO, MemorySegment.NULL),
                "av_find_best_stream",
            )
            VideoDecoder.alphaTagged(arena, streamAt(fmtCtx, index))
        } finally {
            val ptrPtr = arena.allocate(ADDRESS)
            ptrPtr.set(ADDRESS, 0, fmtCtx)
            Libav.avformatCloseInput(ptrPtr)
        }
    }
}

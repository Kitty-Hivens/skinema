package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A stream whose pictures change size or format while a device decodes them,
 * and a device that stops decoding part way.
 *
 * Most of it runs with no device, through [VideoDecoder.openWithoutDevice]. A
 * decoder opened that way can be told to take a software format for a device's
 * surfaces, and then everything around the device happens as it would: the
 * pictures in that format count as the device's, a negotiation can refuse the
 * others, and bringing a picture down fails, since there is nothing to bring
 * it down from.
 */
class ShapeChangeTest {

    private val dir: Path = Files.createTempDirectory("skinema-shape-change")
    private val stubs = Arena.ofShared()

    @AfterTest
    fun cleanup() {
        // The losses staged here are a verdict about the process otherwise.
        HwDecodeHealth.reset()
        dir.toFile().deleteRecursively()
        stubs.close()
    }

    /** Forward-only: every seek refused, size unknown. */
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

    private class Picture(val width: Int, val height: Int, val ptsNanos: Long, val rgba: ByteArray?)

    private val List<Picture>.grid get() = map { Triple(it.width, it.height, it.ptsNanos) }

    /** Everything [d] has to give. A picture that could not be brought down has no pixels. */
    private fun pictures(d: VideoDecoder): List<Picture> = generateSequence { d.nextFrame(convert = false) }.map {
        val rgba = try {
            d.convertLast(null).rgba.copyOf()
        } catch (_: LostPictureException) {
            null
        }
        Picture(it.width, it.height, it.ptsNanos, rgba)
    }.toList()

    private fun software(video: Path): List<Picture> = VideoDecoder.open(video, HwAccel.OFF).use(::pictures)

    private fun joined(name: String, parts: List<Path>): Path {
        val list = Files.writeString(dir.resolve("$name.txt"), parts.joinToString("\n") { "file '${it.fileName}'" })
        return Fixtures.generate(dir.resolve("$name.mkv"), "-f", "concat", "-safe", "0", "-i", list.toString(), "-c", "copy")
    }

    private fun h264(name: String, size: String, pixelFormat: String = "yuv420p"): Path = Fixtures.generate(
        dir.resolve("$name.ts"),
        "-f", "lavfi", "-i", "testsrc2=size=$size:rate=10", "-frames:v", "12", "-pix_fmt", pixelFormat,
        // Pictures handed out later than they are decoded are what a change can catch in the decoder.
        "-c:v", "libx264", "-preset", "medium", "-bf", "2", "-b_strategy", "0", "-g", "6", "-f", "mpegts",
    )

    private fun mjpeg(name: String, pixelFormat: String): Path = Fixtures.generate(
        dir.resolve("$name.mkv"),
        "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=10", "-frames:v", "5", "-pix_fmt", pixelFormat, "-c:v", "mjpeg", "-q:v", "3",
    )

    private fun vp9(name: String): Path = Fixtures.generate(
        dir.resolve("$name.webm"),
        "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=10", "-frames:v", "30", "-g", "10",
        "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
    )

    /** A get_format that takes the software entry, or nothing at all where [refused] is on offer. */
    private fun refusing(refused: Int): MemorySegment {
        val answer = object {
            @Suppress("unused", "UNUSED_PARAMETER")
            fun choose(ctx: MemorySegment, formats: MemorySegment): Int {
                val list = formats.reinterpret(Long.MAX_VALUE)
                val offered = generateSequence(0L) { it + 1 }.map { list.getAtIndex(JAVA_INT, it) }
                    .takeWhile { it != LibavAbi.AV_PIX_FMT_NONE }.toList()
                return if (refused in offered) LibavAbi.AV_PIX_FMT_NONE else offered.last()
            }
        }
        val type = MethodType.methodType(Int::class.java, MemorySegment::class.java, MemorySegment::class.java)
        return Linker.nativeLinker().upcallStub(
            MethodHandles.lookup().findVirtual(answer.javaClass, "choose", type).bindTo(answer),
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS), stubs,
        )
    }

    @Test
    fun `every change of shape gets a context of its own, and nothing else does`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val small = h264("small", "128x96")
        val large = h264("large", "192x144")
        val deep = h264("deep", "192x144", "yuv444p")
        val video = joined("changes", listOf(small, large, deep, small))
        val expected = software(video)
        assertEquals(48, expected.size, "the fixture is four stretches of twelve pictures")

        for (open in listOf<() -> VideoDecoder>(
            { VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264") },
            { VideoDecoder.openWithoutDevice(ForwardOnlySource(Files.readAllBytes(video)), HwAccel.AUTO, "h264") },
            { VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264", deviceFormat = LibavAbi.AV_PIX_FMT_YUV420P) },
        )) open().use { d ->
            assertEquals(expected.grid, generateSequence { d.nextFrame(convert = false) }.map { Triple(it.width, it.height, it.ptsNanos) }.toList())
            assertEquals(3, d.contextChanges)
        }

        val plain = joined("plain", listOf(small, small))
        VideoDecoder.openWithoutDevice(plain, HwAccel.AUTO, "h264").use { d ->
            repeat(2) {
                generateSequence { d.nextFrame(convert = false) }.forEach { assertEquals(128, it.width) }
                d.seekTo(500_000_000L)
            }
            assertEquals(0, d.contextChanges, "a keyframe alone is no change of shape")
        }
    }

    @Test
    fun `a seek across a change of shape is a change of shape`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val video = joined("seek", listOf(h264("seek-small", "128x96"), h264("seek-large", "192x144")))
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264").use { d ->
            assertEquals(128, d.nextFrame(convert = false)!!.width)
            d.seekTo(2_000_000_000L)
            assertEquals(192, d.nextFrame(convert = false)!!.width)
            assertEquals(1, d.contextChanges)
            d.seekTo(0L)
            assertEquals(128, d.nextFrame(convert = false)!!.width)
            assertEquals(2, d.contextChanges)
        }
    }

    /**
     * The change is met while the pictures before it are still on their way
     * out, and a seek then leaves the old context in place. Wherever it goes,
     * what that context decodes is still the old shape.
     */
    @Test
    fun `a seek in the middle of a change does not take it for done`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val video = joined("mid-change", listOf(h264("mid-small", "128x96"), h264("mid-large", "192x144")))
        for (read in 8..12) {
            VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264").use { d ->
                repeat(read) { assertEquals(128, d.nextFrame(convert = false)!!.width) }
                assertEquals(0, d.contextChanges)
                d.seekTo(2_000_000_000L)
                assertEquals(192, d.nextFrame(convert = false)!!.width)
                assertEquals(1, d.contextChanges, "after $read pictures")
            }
        }
    }

    /**
     * The way an mp4 moves to its next sample description, which the ffmpeg
     * command line does not write: it puts such headers into the packets. So it
     * is the question that is tested, on packets laid out here.
     */
    @Test
    fun `new headers beside a packet are told from anything else beside it`() {
        Fixtures.assumeDecodeEnvironment()
        Arena.ofConfined().use { arena ->
            fun packet(vararg beside: Pair<Int, Long>): MemorySegment {
                val packet = arena.allocate(LibavAbi.Packet.SIZEOF)
                if (beside.isEmpty()) return packet
                val entries = arena.allocate(LibavAbi.PacketSideData.SIZEOF * beside.size)
                beside.forEachIndexed { i, (type, size) ->
                    val at = i * LibavAbi.PacketSideData.SIZEOF
                    entries.set(ADDRESS, at + LibavAbi.PacketSideData.DATA, arena.allocate(16))
                    entries.set(JAVA_LONG, at + LibavAbi.PacketSideData.SIZE, size)
                    entries.set(JAVA_INT, at + LibavAbi.PacketSideData.TYPE, type)
                }
                packet.set(ADDRESS, LibavAbi.Packet.SIDE_DATA, entries)
                packet.set(JAVA_INT, LibavAbi.Packet.SIDE_DATA_ELEMS, beside.size)
                return packet
            }
            assertFalse(bringsNewHeaders(packet()))
            assertFalse(bringsNewHeaders(packet(LibavAbi.AV_PKT_DATA_DISPLAYMATRIX to 16L)))
            assertFalse(bringsNewHeaders(packet(LibavAbi.AV_PKT_DATA_NEW_EXTRADATA to 0L)))
            assertTrue(bringsNewHeaders(packet(LibavAbi.AV_PKT_DATA_NEW_EXTRADATA to 16L)))
            assertTrue(bringsNewHeaders(packet(LibavAbi.AV_PKT_DATA_DISPLAYMATRIX to 16L, LibavAbi.AV_PKT_DATA_NEW_EXTRADATA to 16L)))
        }
    }

    /**
     * AV1 is the codec whose decoder keeps the surfaces it has. With no device
     * its decoder refuses everything, so each stretch is offered, refused and
     * decoded by the software one.
     */
    @Test
    fun `an AV1 stream that changes size gets a context for each`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeAv1Fixture()
        val video = av1ChangingSize()
        val expected = software(video)
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "av1").use { d ->
            val actual = pictures(d)
            assertEquals(expected.grid, actual.grid)
            for ((a, b) in expected.zip(actual)) assertContentEquals(a.rgba, b.rgba)
            assertEquals(2, d.contextChanges)
        }
    }

    private fun av1ChangingSize(): Path {
        val parts = listOf("192x144", "320x240", "192x144").mapIndexed { i, size ->
            val mp4 = Fixtures.av1(dir.resolve("av1-$i.mp4"), size = size)
            Fixtures.generate(dir.resolve("av1-$i.mkv"), "-i", mp4.toString(), "-c", "copy")
        }
        return joined("av1", parts)
    }

    /**
     * Ungated, for the reason [GeometryChangeTest] gives. FFmpeg 9.1 hands the
     * device a larger AV1 picture with the surfaces of the smaller one, and an
     * Intel GPU answered that with a reset of its video engine. So where there
     * is a device, the surface is asked for before the pixels are.
     */
    @Test
    fun `no picture is decoded into a surface smaller than itself`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeAv1Fixture()
        val video = av1ChangingSize()
        val expected = software(video)
        VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            for (e in expected) {
                val picture = assertNotNull(d.nextFrame(convert = false))
                assertEquals(Triple(e.width, e.height, e.ptsNanos), Triple(picture.width, picture.height, picture.ptsNanos))
                d.surfaceSize()?.let { (width, height) ->
                    assertTrue(width >= e.width && height >= e.height, "a ${e.width}x${e.height} picture in a ${width}x$height surface")
                }
                assertClose(e.rgba!!, d.convertLast(null).rgba, "at ${e.ptsNanos}")
            }
            assertEquals(null, d.nextFrame())
        }
    }

    private fun assertClose(expected: ByteArray, actual: ByteArray, what: String) {
        assertEquals(expected.size, actual.size, what)
        val worst = expected.indices.maxOf { abs((expected[it].toInt() and 0xFF) - (actual[it].toInt() and 0xFF)) }
        assertTrue(worst <= 4, "off by $worst of 255 $what")
    }

    /**
     * Ungated: with no device both are the same decoder. The device decodes
     * green, blue and red exactly, into a surface laid out as YUV that says
     * nothing about it, and converting that once more was off by 135 levels.
     */
    @Test
    fun `a picture coded in RGB has its own colours`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libvpx-vp9")
        val video = Fixtures.generate(
            dir.resolve("rgb.webm"),
            "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=10", "-frames:v", "3",
            "-pix_fmt", "gbrp", "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
        )
        val expected = software(video)
        val actual = VideoDecoder.open(video, HwAccel.AUTO).use(::pictures)
        assertEquals(expected.grid, actual.grid)
        for ((e, a) in expected.zip(actual)) assertClose(e.rgba!!, a.rgba!!, "at ${e.ptsNanos}")
    }

    /** The report follows the pictures both ways, and so does the promise REQUIRE makes. */
    @Test
    fun `a stream that leaves the device and comes back is reported as it goes`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val taken = h264("taken", "128x96")
        val video = joined("back", listOf(taken, h264("declined", "128x96", "yuv444p"), taken))
        fun open(hardware: HwAccel) =
            VideoDecoder.openWithoutDevice(video, hardware, "h264", deviceFormat = LibavAbi.AV_PIX_FMT_YUV420P)

        open(HwAccel.AUTO).use { d ->
            val reported = generateSequence { d.nextFrame(convert = false) }.map { d.hardwareActive() }.toList()
            assertEquals(List(12) { true } + List(12) { false } + List(12) { true }, reported)
        }
        open(HwAccel.REQUIRE).use { d ->
            repeat(12) { assertNotNull(d.nextFrame(convert = false)) }
            repeat(3) { assertFailsWith<LibavException>("asking again must not get a software picture") { d.nextFrame(convert = false) } }
        }
    }

    /**
     * A JPEG is not watched for its shape, so the refusal comes with pictures
     * already handed out. On a source that cannot go back it is the packet kept
     * for this that is decoded again.
     */
    @Test
    fun `a device that refuses pictures part way hands over to software without a loss`() {
        Fixtures.assumeDecodeEnvironment()
        val video = joined("refused", listOf(mjpeg("taken", "yuvj420p"), mjpeg("not-taken", "yuvj444p"), mjpeg("taken-again", "yuvj420p")))
        val expected = software(video)
        assertEquals(15, expected.size, "the fixture is fifteen pictures")
        val refuses = refusing(LibavAbi.AV_PIX_FMT_YUVJ444P)
        for (open in listOf<(HwAccel) -> VideoDecoder>(
            { VideoDecoder.openWithoutDevice(video, it, "mjpeg", refuses, LibavAbi.AV_PIX_FMT_YUVJ420P) },
            { VideoDecoder.openWithoutDevice(ForwardOnlySource(Files.readAllBytes(video)), it, "mjpeg", refuses, LibavAbi.AV_PIX_FMT_YUVJ420P) },
        )) {
            open(HwAccel.AUTO).use { d ->
                val seen = generateSequence { d.nextFrame(convert = false) }
                    .map { Triple(it.width, it.height, it.ptsNanos) to d.hardwareActive() }.toList()
                assertEquals(expected.grid, seen.map { it.first })
                assertEquals(List(5) { true } + List(10) { false }, seen.map { it.second }, "the device had the first five")
            }
            open(HwAccel.REQUIRE).use { d ->
                repeat(5) { assertNotNull(d.nextFrame(convert = false)) }
                val refusal = assertFailsWith<LibavException> { d.nextFrame(convert = false) }
                assertTrue("REQUIRE" in refusal.message.orEmpty(), "the refusal must say why: ${refusal.message}")
            }
        }
    }

    /**
     * Three pictures in a row that cannot be brought down cost the device, and
     * the software decoder starts between two keyframes. VP9 answers every
     * packet there with an error, which used to end the player.
     */
    @Test
    fun `a device lost between two keyframes costs the lost pictures and no more`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libvpx-vp9")
        val video = vp9("lost")
        val expected = software(video)
        assertEquals(30, expected.size, "the fixture is thirty pictures")
        for (skipped in listOf(0, 5, 14)) {
            VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "vp9", deviceFormat = LibavAbi.AV_PIX_FMT_YUV420P).use { d ->
                repeat(skipped) { assertNotNull(d.nextFrame(convert = false)) }
                val rest = pictures(d)
                assertEquals(expected.drop(skipped).grid, rest.grid, "nothing may be missing or come twice after $skipped")
                assertEquals(3, rest.count { it.rgba == null }, "three pictures are what it takes to give the device up")
                for ((e, a) in expected.drop(skipped + 3).zip(rest.drop(3))) assertContentEquals(e.rgba, a.rgba, "at ${e.ptsNanos}")
                assertFalse(d.hardwareActive())
            }
            HwDecodeHealth.reset()
        }
    }

    /** The same after a seek, which goes back to where the seek asked and not to the pictures before it. */
    @Test
    fun `a device lost after a seek does not bring back what the seek passed`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libvpx-vp9")
        val video = vp9("lost-seek")
        val expected = VideoDecoder.open(video, HwAccel.OFF).use { d ->
            repeat(3) { d.nextFrame() }
            d.seekTo(2_500_000_000L)
            pictures(d)
        }
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "vp9", deviceFormat = LibavAbi.AV_PIX_FMT_YUV420P).use { d ->
            repeat(3) { d.nextFrame(convert = false) }
            d.seekTo(2_500_000_000L)
            assertEquals(expected.grid, pictures(d).grid)
        }
    }

    /** With no way back the pictures up to the next keyframe are gone, and playback is not. */
    @Test
    fun `a device lost on a source that cannot go back carries on from the next keyframe`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeEncoder("libvpx-vp9")
        val video = vp9("lost-forward")
        val expected = software(video)
        VideoDecoder.openWithoutDevice(
            ForwardOnlySource(Files.readAllBytes(video)), HwAccel.AUTO, "vp9", deviceFormat = LibavAbi.AV_PIX_FMT_YUV420P,
        ).use { d ->
            repeat(2) { assertNotNull(d.nextFrame(convert = false)) }
            assertEquals((expected.subList(2, 5) + expected.drop(10)).grid, pictures(d).grid)
        }
    }

    /** Between two keyframes a transport stream has nowhere to start from, so the way back is the keyframe's own time. */
    @Test
    fun `a device lost in a transport stream loses nothing either`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        val video = h264("lost-ts", "128x96")
        val expected = software(video)
        assertEquals(12, expected.size, "the fixture is twelve pictures")
        VideoDecoder.openWithoutDevice(video, HwAccel.AUTO, "h264", deviceFormat = LibavAbi.AV_PIX_FMT_YUV420P).use { d ->
            val actual = pictures(d)
            assertEquals(expected.grid, actual.grid)
            for ((e, a) in expected.drop(3).zip(actual.drop(3))) assertContentEquals(e.rgba, a.rgba, "at ${e.ptsNanos}")
        }
    }
}

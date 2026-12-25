package dev.hivens.skinema.libav

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Hardware-decode acceptance -- the manual acceptance the ROADMAP's M11 entry
 * calls for, on a dev box with a working device (VAAPI/NVDEC, D3D11VA,
 * VideoToolbox).
 *
 * Two switches, because they answer different questions.
 * SKINEMA_TEST_HWACCEL=1 runs these at all; SKINEMA_REQUIRE_HWACCEL=1 says
 * this machine decodes on the GPU, so falling back to software is a failure
 * rather than a skip. Splitting them is not ceremony: a hosted macOS runner
 * opens a VideoToolbox device and then decodes every frame on the CPU, so "a
 * device opened" and "the GPU decoded" are separate facts and only the second
 * is worth asserting. Running without the second switch still covers the
 * device open, the negotiation and the fallback on a backend no other machine
 * here has.
 */
class VideoDecoderHwTest {

    private val dir: Path = Files.createTempDirectory("skinema-hwdecode-test")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun assumeHwAcceptance() {
        Fixtures.assumeDecodeEnvironment()
        assumeTrue(
            System.getenv("SKINEMA_TEST_HWACCEL") == "1",
            "hardware-decode acceptance is opt-in (SKINEMA_TEST_HWACCEL=1) -- a GPU CI cannot run it",
        )
    }

    private fun testsrc(name: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "testsrc2=size=128x128:rate=10", "-t", "1",
        "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
    )

    private fun ptsGrid(video: Path, hardware: HwAccel): List<Long> =
        VideoDecoder.open(video, hardware).use { d ->
            generateSequence { d.nextFrame()?.ptsNanos }.toList()
        }

    @Test
    fun `software decode never reports hardware active`() {
        Fixtures.assumeDecodeEnvironment()
        val video = testsrc("software.mp4")
        VideoDecoder.open(video, HwAccel.OFF).use { d ->
            assertFalse(d.hardwareActive(), "OFF is pure software")
            assertEquals(10, generateSequence { d.nextFrame()?.ptsNanos }.count())
        }
    }

    @Test
    fun `AUTO decodes the same pts grid as software, hw or fallback`() {
        assumeHwAcceptance()
        val video = testsrc("auto.mp4")
        val software = ptsGrid(video, HwAccel.OFF)
        val auto = ptsGrid(video, HwAccel.AUTO)
        assertEquals(List(10) { it * 100_000_000L }, software)
        assertEquals(software, auto, "AUTO must decode the same grid as software, whichever backend it took")
    }

    @Test
    fun `AUTO stays pixel-faithful through whichever backend`() {
        assumeHwAcceptance()
        val video = Fixtures.generate(
            dir.resolve("red.mp4"),
            "-f", "lavfi", "-i", "color=c=red:size=64x64:rate=5", "-t", "1",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
        )
        VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            val frame = d.nextFrame()!!
            val i = (32 * 64 + 32) * 4
            val r = frame.rgba[i].toInt() and 0xFF
            val g = frame.rgba[i + 1].toInt() and 0xFF
            val b = frame.rgba[i + 2].toInt() and 0xFF
            assertTrue(r > 200, "red must dominate through hw or software, got $r")
            assertTrue(g < 60 && b < 60, "green/blue near zero, got g=$g b=$b")
            println("[hw-test] AUTO hardwareActive=${d.hardwareActive()}")
        }
    }

    /**
     * Frames must arrive on the device the decoder opened -- checked against
     * the frame, never against the request, because the request is what every
     * other signal reports: hardware decode was negotiated away on every open
     * for two months (the target lived on the opening thread, and a
     * frame-threaded decoder negotiates on a worker of its own) and nothing in
     * the suite could tell, because nothing looked at a frame.
     *
     * Whether the machine OWES an answer is a separate question from whether
     * the tests may run, exactly as with the audio device: SKINEMA_TEST_HWACCEL
     * runs them, SKINEMA_REQUIRE_HWACCEL says this machine has working
     * hardware decode and a fallback is a failure. Both are needed because a
     * device opening proves nothing: a hosted macOS runner opens a
     * VideoToolbox device (surface 157) and then decodes every frame in
     * software, which is the AUTO fallback working as promised.
     */
    private fun assertDecodedOnDevice(d: VideoDecoder, where: String) {
        val required = System.getenv("SKINEMA_REQUIRE_HWACCEL") == "1"
        val surface = d.negotiatedSurfaceFormat()
        if (surface == LibavAbi.AV_PIX_FMT_NONE) {
            assertFalse(required, "$where: SKINEMA_REQUIRE_HWACCEL is set but no device opened at all")
            return
        }
        val onDevice = d.lastFrameFormat() == surface
        if (required) {
            assertEquals(surface, d.lastFrameFormat(), "$where: a device is open, so frames must be its surfaces")
            return
        }
        assumeTrue(onDevice, "$where: a device opened but the hwaccel did not engage -- nothing on it to check")
    }

    @Test
    fun `an opened device decodes onto its own surfaces`() {
        assumeHwAcceptance()
        VideoDecoder.open(testsrc("surface.mp4"), HwAccel.AUTO).use { d ->
            assertTrue(d.nextFrame() != null, "AUTO must decode")
            assertDecodedOnDevice(d, "AUTO")
        }
    }

    @Test
    fun `a second decoder does not take the first one's surface`() {
        assumeHwAcceptance()
        val video = testsrc("shared.mp4")
        VideoDecoder.open(video, HwAccel.AUTO).use { hw ->
            // A software decoder opened between the first one's open and its
            // first decode -- a thumbnailer beside a player, or two opens in a
            // row on one thread. Nothing about it belongs to the hw decoder.
            VideoDecoder.open(video, HwAccel.OFF).use { software ->
                assertTrue(software.nextFrame() != null, "the software decoder must decode")
                assertEquals(
                    LibavAbi.AV_PIX_FMT_NONE, software.negotiatedSurfaceFormat(),
                    "OFF opens no device",
                )
            }
            assertTrue(hw.nextFrame() != null, "the hw decoder must still decode")
            assertDecodedOnDevice(hw, "AUTO beside a software decoder")
        }
    }

    @Test
    fun `hardwareActive answers for the frames rather than for the request`() {
        // Ungated on purpose: the property holds on any machine, with a
        // device or without one, and it is the property whose absence let a
        // GPU path that never engaged report that it had.
        Fixtures.assumeDecodeEnvironment()
        VideoDecoder.open(testsrc("truth.mp4"), HwAccel.AUTO).use { d ->
            assertTrue(d.nextFrame() != null, "AUTO must decode")
            val onDevice = d.negotiatedSurfaceFormat() != LibavAbi.AV_PIX_FMT_NONE &&
                d.lastFrameFormat() == d.negotiatedSurfaceFormat()
            assertEquals(onDevice, d.hardwareActive(), "the report must match where the frame came from")
        }
    }

    @Test
    fun `a stream the device cannot decode falls back and stops claiming hardware`() {
        assumeHwAcceptance()
        // 4:4:4 H.264: the decoder advertises a VAAPI config, so a device
        // opens, and then no consumer-grade driver can decode the profile --
        // avcodec asks for a format again without the hardware entry and
        // finishes on the CPU. AUTO promises exactly that fallback; what it
        // must not do is go on calling itself hardware.
        val video = Fixtures.generate(
            dir.resolve("high444.mp4"),
            "-f", "lavfi", "-i", "testsrc2=size=128x128:rate=10", "-t", "1",
            "-pix_fmt", "yuv444p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
        )
        VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            assertTrue(d.nextFrame() != null, "the fallback must still decode")
            assumeTrue(
                d.negotiatedSurfaceFormat() != LibavAbi.AV_PIX_FMT_NONE,
                "no device opened for this stream -- nothing to fall back from",
            )
            assumeTrue(
                d.lastFrameFormat() != d.negotiatedSurfaceFormat(),
                "this device decodes 4:4:4 after all -- no fallback to observe",
            )
            assertFalse(d.hardwareActive(), "a decoder handed software frames is not on the GPU")
        }
    }

    /**
     * REQUIRE promises that a file which cannot decode on the GPU surfaces as
     * a failure, and until now it could only say so at OPEN time -- where a
     * device accepting the stream looks like success. The fallback avcodec
     * takes when the hwaccel cannot initialise for a profile happens on the
     * first frame, past every check the open made, so REQUIRE quietly became
     * AUTO for exactly the streams it exists to refuse.
     */
    @Test
    fun `REQUIRE refuses a stream the device hands back to the CPU`() {
        assumeHwAcceptance()
        val video = Fixtures.generate(
            dir.resolve("high444-require.mp4"),
            "-f", "lavfi", "-i", "testsrc2=size=128x128:rate=10", "-t", "1",
            "-pix_fmt", "yuv444p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
        )
        // Whether this device falls back at all is a property of the driver,
        // so the AUTO run decides whether there is anything to assert.
        val fellBack = VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            d.nextFrame()
            d.negotiatedSurfaceFormat() != LibavAbi.AV_PIX_FMT_NONE &&
                d.lastFrameFormat() != d.negotiatedSurfaceFormat()
        }
        assumeTrue(fellBack, "this device decodes 4:4:4 -- no fallback for REQUIRE to refuse")

        VideoDecoder.open(video, HwAccel.REQUIRE).use { d ->
            assertFailsWith<LibavException>("REQUIRE must not decode this in software") { d.nextFrame() }
        }
    }

    /** A 4:4:4 JPEG, which a device can take and then refuse every picture of. See the tests that decode it. */
    private fun jpeg444(name: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "testsrc2=size=304x176:rate=10", "-t", "1",
        "-pix_fmt", "yuvj444p", "-c:v", "mjpeg", "-q:v", "3",
    )

    /**
     * What AUTO and REQUIRE owe a stream, whichever way the machine answers it:
     * AUTO decodes the software grid and reports where its frames came from,
     * and what AUTO decoded in software REQUIRE refuses.
     */
    private fun assertPolicyHolds(software: List<Long>, open: (HwAccel) -> VideoDecoder) {
        val onDevice = open(HwAccel.AUTO).use { d ->
            val first = assertNotNull(d.nextFrame(), "AUTO must decode")
            val fromDevice = d.negotiatedSurfaceFormat() != LibavAbi.AV_PIX_FMT_NONE &&
                d.lastFrameFormat() == d.negotiatedSurfaceFormat()
            assertEquals(fromDevice, d.hardwareActive(), "the report must match where the frame came from")
            val grid = listOf(first.ptsNanos) + generateSequence { d.nextFrame()?.ptsNanos }.toList()
            assertEquals(software, grid, "AUTO must decode every frame software decode does")
            fromDevice
        }
        if (onDevice) return
        assertFailsWith<LibavException>("REQUIRE must not decode in software what AUTO did") {
            open(HwAccel.REQUIRE).use { it.nextFrame() }
        }
    }

    /**
     * Ungated on purpose, like the report above: what is asserted holds with a
     * device or without one. Where it bites is a device that takes the stream,
     * lets the hwaccel initialise and then refuses each picture. Measured on an
     * Intel Iris Xe over VAAPI: the driver accepts a 4:4:4 JPEG and answers
     * every picture with `invalid parameter`, which avcodec hands on as an I/O
     * error instead of asking for a format again, since the hwaccel did
     * initialise. The JPEG decoder is the one software decode uses too, and
     * AUTO has to move to a context of it that has no device.
     */
    @Test
    fun `a JPEG the device takes and cannot decode plays under AUTO and fails under REQUIRE`() {
        Fixtures.assumeDecodeEnvironment()
        val video = jpeg444("jpeg444.mov")
        assertPolicyHolds(ptsGrid(video, HwAccel.OFF)) { VideoDecoder.open(video, it) }
    }

    /** Forward-only: every seek refused, size unknown, which is MediaSource's default. */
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

    /** The same for a stream read forward only, whose packets come from a lane and cannot be read again. */
    @Test
    fun `a JPEG the device cannot decode loses nothing on a stream read forward only`() {
        Fixtures.assumeDecodeEnvironment()
        val video = jpeg444("jpeg444.mkv")
        val bytes = Files.readAllBytes(video)
        val demuxes = mutableListOf<SharedDemux>()
        try {
            assertPolicyHolds(ptsGrid(video, HwAccel.OFF)) { hardware ->
                val demux = SharedDemux.open(ForwardOnlySource(bytes)).also { demuxes += it }
                VideoDecoder.openLane(demux, hardware)
            }
        } finally {
            demuxes.forEach { it.close() }
        }
    }

    /** A decode of [video]: whether the frames came off a device, and the samples of each picture in its planes. */
    private fun planes(video: Path, hardware: HwAccel): Pair<Boolean, List<ByteArray>> =
        VideoDecoder.open(video, hardware).use { d ->
            val pictures = generateSequence { d.nextFrame(convert = false) }.map { d.convertLastToPlanes(ByteArray(d.planeBytesOfLast())).rgba }.toList()
            d.hardwareActive() to pictures
        }

    /**
     * Ungated like the JPEG above it. An Intel driver over VAAPI stretches a
     * 4:2:0 JPEG with an odd side by a pixel to fit a surface of the picture's
     * own size, off by up to 200 levels along every edge, and gives back nothing
     * for one a single sample wide or tall. It is given a surface with even
     * sides. The even size at the head of the list says what this machine's
     * device does with a JPEG at all, and the odd ones have to stay on it:
     * sending them to the CPU would make every picture right as well.
     */
    @Test
    fun `a JPEG with an odd side is the software picture and stays on the device`() {
        Fixtures.assumeDecodeEnvironment()
        var evenOnDevice: Boolean? = null
        for ((width, height) in listOf(128 to 96, 127 to 96, 128 to 95, 127 to 95, 333 to 187, 3 to 3, 2 to 1, 1 to 1)) {
            val video = Fixtures.generate(
                dir.resolve("odd-${width}x$height.mov"),
                "-f", "lavfi", "-i", "testsrc2=size=640x480:rate=10", "-frames:v", "4",
                "-vf", "crop=$width:$height:0:0:exact=1", "-pix_fmt", "yuvj420p", "-c:v", "mjpeg", "-q:v", "2",
            )
            val software = planes(video, HwAccel.OFF).second
            assertEquals(4, software.size, "the fixture is four pictures")
            val (onDevice, pictures) = planes(video, HwAccel.AUTO)
            assertEquals(evenOnDevice ?: onDevice.also { evenOnDevice = it }, onDevice, "${width}x$height decodes where an even size does")
            assertEquals(software.size, pictures.size, "${width}x$height lost a picture")
            for ((expected, actual) in software.zip(pictures)) {
                assertEquals(expected.size, actual.size, "${width}x$height")
                val worst = expected.indices.maxOf { abs((expected[it].toInt() and 0xFF) - (actual[it].toInt() and 0xFF)) }
                // Two decoders may round the same transform a level apart.
                assertTrue(worst <= 2, "${width}x$height is off by $worst of 255 somewhere")
            }
        }
    }

    @Test
    fun `the downloaded picture is the software picture`() {
        assumeHwAcceptance()
        // A whole frame of colour bars, not one pixel of a flat colour: the
        // GPU hands back NV12 and the software decoder YUV420P, so the two
        // reach RGBA through different swscale conversions, and a chroma or
        // matrix mistake in that pair shows up in the picture rather than in
        // any error. Bars keep the two apart cleanly -- large saturated areas
        // a matrix error moves wholesale, and only seven chroma edges, which
        // is where the paths legitimately differ. Measured 0.75 of 255 mean
        // here against the ~18 a wrong matrix costs (the encode side measured
        // that one), so the bar sits between them rather than beside either.
        val video = Fixtures.generate(
            dir.resolve("pattern.mp4"),
            "-f", "lavfi", "-i", "smptebars=size=128x128:rate=10", "-t", "1",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
        )
        val software = VideoDecoder.open(video, HwAccel.OFF).use { it.nextFrame()!!.rgba.copyOf() }
        val hardware = VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            val rgba = d.nextFrame()!!.rgba.copyOf()
            assertDecodedOnDevice(d, "picture comparison")
            rgba
        }
        assertEquals(software.size, hardware.size, "both paths must produce the same RGBA buffer")
        var sum = 0L
        var worst = 0
        for (i in software.indices) {
            val diff = kotlin.math.abs((software[i].toInt() and 0xFF) - (hardware[i].toInt() and 0xFF))
            sum += diff
            if (diff > worst) worst = diff
        }
        val mean = sum.toDouble() / software.size
        assertTrue(mean < 4.0, "mean channel difference must be small, got $mean (worst $worst)")
    }

    /**
     * AV1 reaches the device at all. It never did: software decode prefers
     * libdav1d, which has no hardware config, and that preference was the only
     * decoder the device was ever offered.
     */
    /**
     * The same over a run of frames, because a device's pictures come down two
     * ways and the first one only ever takes one of them: see [HwDownload]. A
     * mapped surface read with the wrong stride, or past its picture, shows
     * here and nowhere else.
     */
    @Test
    fun `every downloaded picture is the software picture, mapped or transferred`() {
        assumeHwAcceptance()
        val video = Fixtures.generate(
            dir.resolve("moving.mp4"),
            "-f", "lavfi", "-i", "testsrc2=size=322x182:rate=10", "-t", "2",
            "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18",
        )
        val frames = 16
        val software = VideoDecoder.open(video, HwAccel.OFF).use { d -> List(frames) { d.nextFrame()!!.rgba.copyOf() } }
        VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            for (i in 0 until frames) {
                val hardware = d.nextFrame()!!.rgba
                if (i == 0) assertDecodedOnDevice(d, "picture comparison")
                assertEquals(software[i].size, hardware.size, "frame $i")
                var sum = 0L
                for (j in hardware.indices) sum += kotlin.math.abs((software[i][j].toInt() and 0xFF) - (hardware[j].toInt() and 0xFF))
                val mean = sum.toDouble() / hardware.size
                assertTrue(mean < 4.0, "frame $i differs from the software picture by $mean of 255 on average")
            }
            assumeTrue(d.mappedPictures() > 0, "this device was not mapped from, so only the transfer was compared")
        }
    }

    @Test
    fun `AV1 decodes on the device through FFmpeg's own decoder`() {
        assumeHwAcceptance()
        Fixtures.assumeAv1Fixture()
        val video = Fixtures.av1(dir.resolve("av1.mp4"), size = "128x128")
        val software = ptsGrid(video, HwAccel.OFF)
        VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            assertTrue(d.nextFrame() != null, "AUTO must decode AV1")
            assertDecodedOnDevice(d, "AV1")
            // No guard: holds with a device or without one, and after a
            // refusal too, which lands on libdav1d with hardwareActive false.
            assertEquals(d.hardwareActive(), d.usesDecoder("av1"), "frames on the device come from FFmpeg's own decoder, and only those")
        }
        assertEquals(software, ptsGrid(video, HwAccel.AUTO), "AV1 under AUTO must decode the software pts grid")
    }

    /**
     * The one decoder here with no software path. FFmpeg's own AV1 decoder
     * decodes only through a hwaccel, so a stream the device accepts and the
     * driver cannot decode (4:4:4, which consumer AV1 hardware does not do)
     * fails on its first packet instead of falling back the way H.264 does.
     * AUTO has to move it to libdav1d, and REQUIRE has to refuse it.
     */
    @Test
    fun `an AV1 stream the device refuses moves to libdav1d, or fails under REQUIRE`() {
        assumeHwAcceptance()
        Fixtures.assumeEncoder("libaom-av1")
        val video = Fixtures.generate(
            dir.resolve("av1-444.mkv"),
            "-f", "lavfi", "-i", "testsrc2=size=128x128:rate=10", "-t", "1",
            "-pix_fmt", "yuv444p", "-c:v", "libaom-av1", "-cpu-used", "8", "-crf", "40",
        )
        val software = ptsGrid(video, HwAccel.OFF)
        VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            val grid = generateSequence { d.nextFrame()?.ptsNanos }.toList()
            assertEquals(software, grid, "the fallback must still decode every frame")
            assumeTrue(
                d.negotiatedSurfaceFormat() != LibavAbi.AV_PIX_FMT_NONE,
                "no device opened for this stream, so nothing to fall back from",
            )
            assumeTrue(!d.usesDecoder("av1"), "this device decodes 4:4:4 AV1, so there is no refusal to observe")
            assertTrue(d.usesDecoder("libdav1d"), "the refusal must land on the software decoder")
            assertFalse(d.hardwareActive(), "a decoder moved to software is not on the GPU")
        }
        VideoDecoder.open(video, HwAccel.REQUIRE).use { d ->
            assertFailsWith<LibavException>("REQUIRE must not decode this in software") { d.nextFrame() }
        }
    }

    @Test
    fun `8-bit VP9 decodes on the device through FFmpeg's own decoder`() {
        assumeHwAcceptance()
        Fixtures.assumeEncoder("libvpx-vp9")
        val video = Fixtures.generate(
            dir.resolve("vp9.webm"),
            "-f", "lavfi", "-i", "testsrc2=size=128x128:rate=10", "-t", "1",
            "-c:v", "libvpx-vp9", "-deadline", "realtime", "-cpu-used", "8",
        )
        VideoDecoder.open(video, HwAccel.AUTO).use { d ->
            assertTrue(d.nextFrame() != null, "AUTO must decode VP9")
            assertDecodedOnDevice(d, "VP9")
            // No guard either way. A device opens only for FFmpeg's own decoder,
            // which keeps it even when it then decodes in software. With no
            // device the choice is the software one.
            val deviceOpened = d.negotiatedSurfaceFormat() != LibavAbi.AV_PIX_FMT_NONE
            assertTrue(d.usesDecoder(if (deviceOpened) "vp9" else "libvpx-vp9"), "deviceOpened=$deviceOpened")
        }
        assertEquals(ptsGrid(video, HwAccel.OFF), ptsGrid(video, HwAccel.AUTO), "VP9 under AUTO must decode the software pts grid")
    }

    @Test
    fun `REQUIRE fails closed on a stream no device can decode`() {
        assumeHwAcceptance()
        // A machine WITH a working GPU still has to refuse here, and that is
        // the half nothing exercised: where a device opens, the throw never
        // fires, and where none opens the whole suite skips. A still image
        // has no hardware config for any device type at all, so the refusal
        // is reached without pretending the machine lacks a GPU.
        val png = Fixtures.generate(
            dir.resolve("still.png"),
            "-f", "lavfi", "-i", "color=c=blue:size=64x64", "-frames:v", "1",
        )
        assertFailsWith<LibavException>("REQUIRE must refuse what no device can take") {
            VideoDecoder.open(png, HwAccel.REQUIRE).close()
        }
        // And the same file decodes when nothing was required of it, so the
        // refusal is about the request rather than the file being unreadable.
        VideoDecoder.open(png, HwAccel.AUTO).use { d ->
            assertTrue(d.nextFrame() != null, "AUTO must fall back and decode it")
            assertFalse(d.hardwareActive(), "there is no device for this stream to be on")
        }
    }

    @Test
    fun `REQUIRE either decodes on the GPU or fails closed`() {
        assumeHwAcceptance()
        val video = testsrc("require.mp4")
        val decoder = try {
            VideoDecoder.open(video, HwAccel.REQUIRE)
        } catch (e: LibavException) {
            // No usable device on this machine: REQUIRE fails closed by contract.
            println("[hw-test] REQUIRE unavailable, failed closed: ${e.message}")
            return
        }
        decoder.use { d ->
            // The first frame, not the open, is where a device that accepted
            // the stream can still hand decoding back to the CPU -- so it is
            // the other place REQUIRE fails closed, and macOS runners take it
            // every time: VideoToolbox opens and every frame comes back in
            // software. Asked before hardwareActive is read, because that
            // report is the REQUEST until a frame has come back from
            // somewhere.
            val first = try {
                d.nextFrame()
            } catch (e: LibavException) {
                println("[hw-test] REQUIRE failed closed on the first frame: ${e.message}")
                return@use
            }
            assertTrue(first != null, "hw decode must yield a first frame")
            assertTrue(d.hardwareActive(), "a REQUIRE decoder that kept a frame must be on the GPU")
            // Read while a frame is still held: end of stream releases it, and
            // its format goes with it.
            assertDecodedOnDevice(d, "REQUIRE")
            assertEquals(9, generateSequence { d.nextFrame()?.ptsNanos }.count(), "hw decode must yield every frame")
            println("[hw-test] REQUIRE engaged hardware decode, 10 frames")
        }
    }
}

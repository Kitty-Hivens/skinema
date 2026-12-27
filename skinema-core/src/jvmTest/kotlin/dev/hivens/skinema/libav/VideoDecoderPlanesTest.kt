package dev.hivens.skinema.libav

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A decoded picture handed out in the planes it was decoded into, on the
 * decoder alone: which pictures can leave that way, what the description
 * beside them says, and whether the samples are the picture.
 *
 * Software decode throughout. A device brings a picture down as NV12, which
 * [PlaneCopierTest] takes through the same copy on frames built by hand.
 */
class VideoDecoderPlanesTest {

    private val dir: Path = Files.createTempDirectory("skinema-planes-test")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun h264(name: String, source: String, pixFmt: String = "yuv420p", vararg more: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", source, "-t", "1",
        "-pix_fmt", pixFmt, "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18", *more,
    )

    /** The first frame of [video], asked for the way the player asks: decoded, not yet turned into a picture. */
    private fun <T> onFirstFrame(video: Path, block: (VideoDecoder, VideoDecoder.RgbaFrame) -> T): T =
        VideoDecoder.open(video).use { decoder ->
            block(decoder, assertNotNull(decoder.nextFrame(convert = false), "the fixture must decode"))
        }

    @Test
    fun `an eight-bit 4-2-0 picture leaves in its planes`() {
        Fixtures.assumeDecodeEnvironment()
        onFirstFrame(h264("planes.mp4", "testsrc2=size=128x96:rate=10")) { decoder, raw ->
            assertEquals(128 to 96, raw.width to raw.height)
            assertEquals(YuvPlanes.byteCount(128, 96), decoder.planeBytesOfLast())

            val target = ByteArray(decoder.planeBytesOfLast())
            val frame = decoder.convertLastToPlanes(target)

            assertSame(target, frame.rgba, "the planes go into the caller's array")
            assertEquals(128 to 96, frame.width to frame.height)
            assertEquals(raw.ptsNanos, frame.ptsNanos)
            assertNotNull(decoder.planesOfLastConversion(), "and the decoder says what they mean")
        }
    }

    /**
     * The samples are the picture: converted the plain way, they are what the
     * decoder's own conversion of the same frame gives. A plane out of place,
     * a row a sample over or a matrix read wrongly moves whole regions of a
     * test pattern by tens, where the two conversions round apart by a level
     * or two.
     */
    @Test
    fun `the planes convert to the picture the decoder would have made`() {
        Fixtures.assumeDecodeEnvironment()
        onFirstFrame(h264("same.mp4", "testsrc2=size=128x96:rate=10")) { decoder, _ ->
            val target = ByteArray(decoder.planeBytesOfLast())
            decoder.convertLastToPlanes(target)
            val planes = assertNotNull(decoder.planesOfLastConversion())
            val fromPlanes = ByteArray(128 * 96 * 4)
            planes.toRgba(128, 96, target, fromPlanes)

            val direct = decoder.convertLast(null).rgba
            assertEquals(fromPlanes.size, direct.size)
            var sum = 0L
            var worst = 0
            for (i in direct.indices) {
                val off = abs((direct[i].toInt() and 0xFF) - (fromPlanes[i].toInt() and 0xFF))
                sum += off
                if (off > worst) worst = off
            }
            val mean = sum.toDouble() / direct.size
            assertTrue(mean < 1.0 && worst <= 6, "the two differ by $mean of 255 on average and by $worst at most")
        }
    }

    @Test
    fun `an RGBA conversion after one in planes leaves no description behind`() {
        Fixtures.assumeDecodeEnvironment()
        onFirstFrame(h264("forget.mp4", "testsrc2=size=64x64:rate=10")) { decoder, _ ->
            decoder.convertLastToPlanes(ByteArray(decoder.planeBytesOfLast()))
            assertNotNull(decoder.planesOfLastConversion())
            decoder.convertLast(null)
            assertNull(decoder.planesOfLastConversion(), "the last conversion made RGBA, and that is what this answers for")
        }
    }

    /**
     * The player sizes its array from [VideoDecoder.planeBytesOfLast], so this
     * is a caller's mistake rather than a stream's. It gets a picture all the
     * same, the way [VideoDecoder.convertLast] answers an array of the wrong
     * size, and is told that it is RGBA.
     */
    @Test
    fun `an array that is not the planes' size gets RGBA in the decoder's own`() {
        Fixtures.assumeDecodeEnvironment()
        onFirstFrame(h264("wrong.mp4", "testsrc2=size=64x64:rate=10")) { decoder, _ ->
            val target = ByteArray(16)
            val frame = decoder.convertLastToPlanes(target)
            assertNotSame(target, frame.rgba)
            assertEquals(64 * 64 * 4, frame.rgba.size)
            assertNull(decoder.planesOfLastConversion())
        }
    }

    @Test
    fun `a matrix the stream declares reaches the description`() {
        Fixtures.assumeDecodeEnvironment()
        fun described(name: String, vararg tagging: String): YuvPlanes =
            onFirstFrame(h264(name, "color=c=0x28B428:size=64x64:rate=5", "yuv420p", *tagging)) { decoder, _ ->
                decoder.convertLastToPlanes(ByteArray(decoder.planeBytesOfLast()))
                assertNotNull(decoder.planesOfLastConversion())
            }

        // 64x64 is far below the size at which an undeclared matrix is taken
        // for BT.709, so each of these is the tag and not the geometry.
        val bt709 = described("tag709.mp4", "-colorspace", "bt709")
        assertEquals(0.2126f to 0.0722f, bt709.kr to bt709.kb)
        val bt601 = described("tag601.mp4", "-colorspace", "smpte170m")
        assertEquals(0.299f to 0.114f, bt601.kr to bt601.kb)
        val untagged = described("untagged.mp4")
        assertEquals(0.299f to 0.114f, untagged.kr to untagged.kb, "a small picture that declares nothing is BT.601")

        assertTrue(!bt709.fullRange, "H.264 from a studio range source is studio range")
        assertEquals(0.25f to 0f, bt709.chromaShiftX to bt709.chromaShiftY, "and its chroma sits beside the left luma sample")
    }

    /**
     * Full range comes two ways, and both have to be read: the pixel format
     * that means it, which is what a JPEG decodes to, and the range field on
     * an ordinary 4:2:0 frame, which is all that VP9 carries it in.
     */
    @Test
    fun `full range is read from the format and from the frame`() {
        Fixtures.assumeDecodeEnvironment()
        val jpeg = Fixtures.generate(
            dir.resolve("full.mov"),
            "-f", "lavfi", "-i", "color=c=0x141414:size=64x64:rate=5", "-t", "1",
            "-pix_fmt", "yuvj420p", "-c:v", "mjpeg", "-q:v", "2",
        )
        onFirstFrame(jpeg) { decoder, _ ->
            val target = ByteArray(decoder.planeBytesOfLast())
            assertEquals(YuvPlanes.byteCount(64, 64), target.size, "a JPEG picture is eight-bit 4:2:0 too")
            decoder.convertLastToPlanes(target)
            val planes = assertNotNull(decoder.planesOfLastConversion())
            assertTrue(planes.fullRange, "the format alone says full range")
            assertEquals(0f to 0f, planes.chromaShiftX to planes.chromaShiftY, "and JPEG chroma sits between the luma samples")
            // Read as studio range, a grey of 20 would come out near 5.
            val luma = target[32 * 64 + 32].toInt() and 0xFF
            assertTrue(abs(luma - 20) <= 3, "the samples are the stream's own, got luma $luma")
        }

        if (Fixtures.hasCliEncoder("libvpx-vp9") && Fixtures.libraryHasDecoder("vp9")) {
            val vp9 = Fixtures.generate(
                dir.resolve("full.webm"),
                "-f", "lavfi", "-i", "color=c=0x141414:size=64x64:rate=5", "-t", "1",
                "-vf", "scale=out_range=full,format=yuv420p", "-color_range", "pc",
                "-c:v", "libvpx-vp9", "-lossless", "1", "-deadline", "realtime", "-cpu-used", "8",
            )
            onFirstFrame(vp9) { decoder, _ ->
                decoder.convertLastToPlanes(ByteArray(decoder.planeBytesOfLast()))
                assertTrue(assertNotNull(decoder.planesOfLastConversion()).fullRange, "the frame's range field says full range")
            }
        }
    }

    /**
     * Everything else is asked for as RGBA before any array is sized for it:
     * the answer is zero bytes, and a conversion made anyway is RGBA.
     */
    @Test
    fun `a picture that is not eight-bit 4-2-0 has no planes to hand out`() {
        Fixtures.assumeDecodeEnvironment()
        val ran = mutableListOf<String>()
        for (pixFmt in listOf("yuv444p", "yuv422p", "yuv420p10le")) {
            // An x264 built for one bit depth cannot make all three, which is
            // the runner's business. The first of them any build can.
            val video = runCatching { h264("$pixFmt.mkv", "testsrc2=size=64x64:rate=10", pixFmt) }.getOrNull() ?: continue
            ran += pixFmt
            onFirstFrame(video) { decoder, _ ->
                assertEquals(0, decoder.planeBytesOfLast(), "$pixFmt cannot stay in planes")
                val frame = decoder.convertLastToPlanes(ByteArray(YuvPlanes.byteCount(64, 64)))
                assertEquals(64 * 64 * 4, frame.rgba.size, "$pixFmt must still come out as a picture")
                assertNull(decoder.planesOfLastConversion(), "$pixFmt came out as RGBA")
            }
        }
        assertTrue("yuv444p" in ran, "no fixture could be built, ran $ran")
    }

    /**
     * HDR is tone-mapped on its way to RGBA, and planes handed out raw would
     * skip that. It is the transfer that decides, not the depth: nothing stops
     * a stream from carrying PQ in eight bits, and such a picture is 4:2:0 in
     * every other respect.
     */
    @Test
    fun `an eight-bit picture in an HDR transfer has no planes to hand out`() {
        Fixtures.assumeDecodeEnvironment()
        // Tagged on the frames, by a filter: the CLI takes the transfer from
        // the frames it encodes and lets an output option lose to them.
        val video = h264(
            "pq8.mp4", "color=c=0x808080:size=64x64:rate=5", "yuv420p",
            "-vf", "setparams=color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc",
        )
        onFirstFrame(video) { decoder, _ ->
            assertEquals(0, decoder.planeBytesOfLast(), "a PQ picture goes through the tone mapper")
            val frame = decoder.convertLastToPlanes(ByteArray(YuvPlanes.byteCount(64, 64)))
            assertEquals(64 * 64 * 4, frame.rgba.size)
            assertNull(decoder.planesOfLastConversion(), "and a conversion asked for anyway makes RGBA")
        }
    }

    /** One description for a stream of frames alike, since the player hands it on with every frame. */
    @Test
    fun `frames that are alike share one description`() {
        Fixtures.assumeDecodeEnvironment()
        VideoDecoder.open(h264("alike.mp4", "testsrc2=size=64x64:rate=10")).use { decoder ->
            val target = ByteArray(YuvPlanes.byteCount(64, 64))
            val seen = generateSequence { decoder.nextFrame(convert = false) }.map {
                decoder.convertLastToPlanes(target)
                assertNotNull(decoder.planesOfLastConversion())
            }.toList()
            assertEquals(10, seen.size)
            assertTrue(seen.all { it === seen.first() }, "ten frames of one stream were described ${seen.distinct().size} times")
        }
    }
}

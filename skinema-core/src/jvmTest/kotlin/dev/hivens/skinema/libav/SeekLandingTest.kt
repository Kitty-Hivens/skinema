package dev.hivens.skinema.libav

import dev.hivens.skinema.audio.PcmEncoding
import dev.hivens.skinema.audio.SoundCrop
import dev.hivens.skinema.audio.cropAt
import dev.hivens.skinema.audio.cropFrom
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Where a seek lands against where it was asked to, held against a decode of
 * the same file that never seeked. What the demuxers answer differs by
 * container, and each one here gave something else than it was asked for.
 */
class SeekLandingTest {

    private val dir: Path = Files.createTempDirectory("skinema-seek-landing")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    /** Fifty pictures at 25 a second, a keyframe every ten, and pictures shown before the keyframe they are decoded after. */
    private fun video(name: String, vararg codec: String): Path = Fixtures.generate(
        dir.resolve(name), "-f", "lavfi", "-i", "testsrc2=size=128x96:rate=25", "-frames:v", "50", "-pix_fmt", "yuv420p", *codec,
    )

    private val openGop = arrayOf("-c:v", "libx264", "-preset", "veryfast", "-g", "10", "-bf", "3", "-x264-params", "open-gop=1:scenecut=0")

    private fun times(d: VideoDecoder): List<Long> = generateSequence { d.nextFrame(convert = false)?.ptsNanos }.toList()

    /**
     * Asked for each picture's own time and for the end, the decoder has to
     * start at or before it and go on without a gap. That is all an exact seek
     * needs, since it decodes forward from there.
     */
    private fun assertLandsBefore(video: Path) {
        val all = VideoDecoder.open(video).use(::times)
        assertEquals(50, all.size, "${video.fileName}: the fixture is fifty pictures")
        VideoDecoder.open(video).use { d ->
            for (target in all + (all.last() + 40_000_000L)) {
                d.seekTo(target)
                val after = times(d)
                assertTrue(after.isNotEmpty(), "${video.fileName}: nothing follows a seek to $target")
                assertTrue(after.first() <= target, "${video.fileName}: a seek to $target starts at ${after.first()}")
                // Pictures shown before the keyframe, which refer to what came
                // before it, may be left out. What is there runs to the end.
                assertEquals(all.takeLast(after.size), after, "${video.fileName}: after a seek to $target")
            }
            d.seekTo(0L)
            assertEquals(all, times(d), "${video.fileName}: a second lap is the whole file")
        }
    }

    @Test
    fun `a seek in a transport stream lands at or before its target`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        assertLandsBefore(video("h264.ts", "-c:v", "libx264", "-preset", "veryfast", "-g", "10", "-bf", "2"))
        assertLandsBefore(video("mpeg2.ts", "-c:v", "mpeg2video", "-g", "10", "-bf", "2", "-q:v", "4"))
        assertLandsBefore(video("one-gop.ts", "-c:v", "libx264", "-preset", "veryfast", "-g", "250"))
    }

    @Test
    fun `a seek between a keyframe and the pictures shown before it lands before both`() {
        Fixtures.assumeDecodeEnvironment()
        assertLandsBefore(video("open.mp4", *openGop))
        assertLandsBefore(video("open.mkv", *openGop))
        assertLandsBefore(video("closed.mp4", "-c:v", "libx264", "-preset", "veryfast", "-g", "10", "-bf", "2"))
    }

    /** The last pictures of these say nothing of when they are shown. Taken for zero they were never on time. */
    @Test
    fun `a picture without a time comes right after the one before it`() {
        Fixtures.assumeDecodeEnvironment()
        Fixtures.assumeFormats()
        for (file in listOf(
            video("ps.mpg", "-c:v", "mpeg2video", "-g", "10", "-bf", "2", "-q:v", "4"),
            video("reordered.avi", "-c:v", "libx264", "-preset", "veryfast", "-g", "10", "-bf", "2"),
        )) {
            val all = VideoDecoder.open(file).use(::times)
            assertEquals(50, all.size, "${file.fileName}")
            for ((a, b) in all.zipWithNext()) assertTrue(b - a in 30_000_000L..50_000_000L, "${file.fileName}: $b after $a")
        }
    }

    // Noise substitution off: an encoder that uses it leaves the decoder to make
    // the noise up, and no two decodes of one file are then the same.
    private val aac = arrayOf("-c:a", "aac", "-aac_pns", "0")

    /** Six seconds that never repeat, so that a sound off by a sample is another sound. */
    private fun sound(name: String, vararg codec: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "aevalsrc=0.4*sin(2*PI*t*(200+300*t))+0.2*sin(2*PI*1731*t)|0.3*sin(2*PI*t*(900-60*t)):s=48000:d=6", *codec,
    )

    /** The first channel of [bytes]. */
    private fun samples(crop: SoundCrop): FloatArray {
        val width = crop.format.encoding.bytesPerSample
        val bytes = ByteBuffer.wrap(crop.remainder).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(crop.remainder.size / crop.format.bytesPerFrame) { i ->
            val at = i * crop.format.bytesPerFrame
            when (crop.format.encoding) {
                PcmEncoding.F32LE -> bytes.getFloat(at)
                PcmEncoding.S16LE -> bytes.getShort(at) / 32768f
                PcmEncoding.S32LE -> bytes.getInt(at) / 2147483648f
                else -> error("${crop.format.encoding} (width $width) is not what this fixture decodes to")
            }
        }
    }

    /** Everything from [first] to the end of the file. */
    private fun rest(d: AudioDecoder, first: SoundCrop): FloatArray {
        val pieces = mutableListOf(samples(first))
        while (true) {
            val chunk = d.nextChunk() ?: break
            pieces += samples(SoundCrop(chunk.ptsNanos, chunk.pcm.copyOf(chunk.byteCount), chunk.format))
        }
        val all = FloatArray(pieces.sumOf { it.size })
        var at = 0
        for (piece in pieces) {
            piece.copyInto(all, at)
            at += piece.size
        }
        return all
    }

    /**
     * A codec that builds a sample from more than one packet gives the first
     * ones after a seek wrong, unless the seek starts far enough ahead. AAC was
     * near silent for ten milliseconds, at every seek and at the start of each
     * file that follows another without a gap.
     */
    private fun assertSoundsAsDecoded(file: Path) {
        val whole = AudioDecoder.openOrNull(file)!!.use { d -> rest(d, assertNotNull(cropFrom(d, 0L))) }
        for (ms in listOf(0L, 1L, 500L, 1_234L, 3_777L, 5_700L)) {
            // A decoder each. FFmpeg's Ogg demuxer mislabels the last page for
            // one that has read to the end before, which is not asked here.
            AudioDecoder.openOrNull(file)!!.use { d ->
                val crop = assertNotNull(cropAt(d, ms * 1_000_000L), "${file.fileName}: no sound at $ms ms")
                val heard = rest(d, crop)
                val at = (crop.anchorNanos * crop.sampleRate / 1e9).let { Math.round(it).toInt() }
                assertTrue(heard.size in (whole.size - at - 2)..(whole.size - at + 2), "${file.fileName}: ${heard.size} samples from $ms ms")
                val worst = (0 until minOf(heard.size, whole.size - at)).maxOf { abs(heard[it] - whole[at + it]) }
                assertTrue(worst < 0.002f, "${file.fileName}: off by $worst after a seek to $ms ms")
            }
        }
    }

    @Test
    fun `the sound after a seek is the sound of the file from its first sample`() {
        Fixtures.assumeDecodeEnvironment()
        assertSoundsAsDecoded(sound("aac.m4a", *aac))
        assertSoundsAsDecoded(sound("plain.wav", "-c:a", "pcm_s16le"))
        assertSoundsAsDecoded(sound("flac.flac", "-c:a", "flac"))
        if (Fixtures.hasCliEncoder("libmp3lame")) assertSoundsAsDecoded(sound("mp3.mp3", "-c:a", "libmp3lame", "-b:a", "128k"))
        if (Fixtures.hasCliEncoder("libopus")) assertSoundsAsDecoded(sound("opus.opus", "-c:a", "libopus"))
        if (Fixtures.hasCliEncoder("libvorbis")) assertSoundsAsDecoded(sound("vorbis.ogg", "-c:a", "libvorbis"))
    }

    /**
     * FFmpeg's FLAC demuxer refuses a stretch of positions close to the end,
     * where it looks for a frame past the one it wants. The refusal used to end
     * the player. Where the stretch lies depends on the file, so all of it is
     * asked for.
     */
    @Test
    fun `a FLAC takes a seek anywhere up to its end`() {
        Fixtures.assumeDecodeEnvironment()
        val file = sound("refusing.flac", "-c:a", "flac")
        AudioDecoder.openOrNull(file)!!.use { d ->
            val end = assertNotNull(d.durationNanos)
            for (before in 0L..300L) {
                val target = end - before * 1_000_000L
                val crop = cropAt(d, target)
                if (before > 1L) assertEquals(target, assertNotNull(crop, "nothing $before ms before the end").anchorNanos, 1_000_000L)
            }
        }
    }

    private fun assertEquals(expected: Long, actual: Long, within: Long) =
        assertTrue(abs(expected - actual) <= within, "expected $expected, got $actual")

    /**
     * What an encoder puts in front of the first sample has times below zero.
     * A seek to the start has Matroska hand it out with the rest, where the
     * open leaves it out. To the millisecond the file's times are kept in.
     */
    @Test
    fun `a seek to the start leaves out what the open does`() {
        Fixtures.assumeDecodeEnvironment()
        val files = listOf(sound("lead-in.mkv", *aac)) +
            if (Fixtures.hasCliEncoder("libmp3lame")) listOf(sound("lead-in-mp3.mkv", "-c:a", "libmp3lame")) else emptyList()
        for (file in files) {
            val opened = AudioDecoder.openOrNull(file)!!.use { d -> rest(d, assertNotNull(cropFrom(d, 0L))) }
            val sought = AudioDecoder.openOrNull(file)!!.use { d -> rest(d, assertNotNull(cropAt(d, 0L))) }
            val more = sought.size - opened.size
            assertTrue(more in 0..48, "${file.fileName}: $more samples more than from the open")
            val worst = opened.indices.maxOf { abs(opened[it] - sought[more + it]) }
            assertTrue(worst < 0.002f, "${file.fileName}: off by $worst")
        }
    }
}

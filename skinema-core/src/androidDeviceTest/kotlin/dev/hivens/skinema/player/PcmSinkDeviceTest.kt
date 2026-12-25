@file:OptIn(UnstableApi::class)

package dev.hivens.skinema.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import dev.hivens.skinema.android.PcmSinkAudioSink
import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.audio.PcmEncoding
import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.audio.PcmSink
import dev.hivens.skinema.libav.DeviceFixtures
import dev.hivens.skinema.libav.MediaInput
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A consumer's sink behind the Android player. The double plays in real time:
 * its position advances with the clock while started and freezes while
 * stopped, and a write blocks once a short buffer is full, the way a line does.
 */
class PcmSinkDeviceTest {

    private class PacedSink(
        // After this many writes every write blocks until the sink is closed:
        // a device that stopped taking sound and never said so.
        private val stuckAfter: Int = Int.MAX_VALUE,
        private val accepts: (PcmFormat) -> Boolean = { true },
    ) : PcmSink {
        // How loud each channel was, summed over everything written.
        val channelEnergy = DoubleArray(8)
        @Volatile var closed = false
        private var writes = 0

        @Volatile var format: PcmFormat? = null
        @Volatile var lastVolume = -1f
        @Volatile var bytes = 0L
        @Volatile var starts = 0
        @Volatile var stops = 0
        val offered = mutableListOf<PcmFormat>()
        private var written = 0L
        private var playedBefore = 0L
        private var startedAt = 0L
        private var running = false
        private val lock = Any()

        private fun played(): Long = synchronized(lock) {
            val f = format ?: return 0L
            val live = if (running) (System.nanoTime() - startedAt) * f.sampleRate / 1_000_000_000L else 0L
            minOf(written, playedBefore + live)
        }

        /** What the line open now has played, as time. */
        fun playedNanos(): Long = format?.let { played() * 1_000_000_000L / it.sampleRate } ?: 0L

        // Frames written and not yet played when the sink was opened again.
        @Volatile var droppedByOpen = 0L

        // A start or stop with no line open: a call out of the contract's order.
        @Volatile var outOfOrder = 0

        override fun open(format: PcmFormat) {
            synchronized(offered) { offered += format }
            if (!accepts(format)) throw IllegalArgumentException("refused $format")
            droppedByOpen += synchronized(lock) { written } - played()
            synchronized(lock) {
                this.format = format
                written = 0; playedBefore = 0; running = true; startedAt = System.nanoTime()
            }
            // Every new line at full gain, which the contract allows: the
            // player owes the volume to each one.
            lastVolume = 1f
        }

        override fun write(data: ByteArray, offset: Int, length: Int) {
            val f = format ?: return
            if (++writes > stuckAfter) {
                while (!closed) Thread.sleep(5)
                throw IllegalStateException("closed under a write")
            }
            measure(data, offset, length, f)
            val frames = length / f.bytesPerFrame
            while (written - played() > f.sampleRate / 10) Thread.sleep(2)
            synchronized(lock) { written += frames }
            bytes += length
        }

        override fun stop() {
            if (format == null) outOfOrder++
            synchronized(lock) {
                if (running) { playedBefore = played(); running = false }
            }
            stops++
        }

        override fun start() {
            if (format == null) outOfOrder++
            synchronized(lock) {
                if (!running) { startedAt = System.nanoTime(); running = true }
            }
            starts++
        }

        override fun flush() {
            synchronized(lock) {
                playedBefore = played()
                // Counted from here on, or a line flushed while it runs would
                // count what it has played so far a second time.
                startedAt = System.nanoTime()
                written = playedBefore
            }
        }

        override fun framePosition(): Long = played()

        override fun setVolume(volume: Float) {
            lastVolume = volume
        }

        override fun close() {
            closed = true
        }

        private fun measure(data: ByteArray, offset: Int, length: Int, f: PcmFormat) {
            val b = ByteBuffer.wrap(data, offset, length).order(ByteOrder.LITTLE_ENDIAN)
            var channel = 0
            while (b.remaining() >= f.encoding.bytesPerSample) {
                val v = when (f.encoding) {
                    PcmEncoding.S16LE -> b.short / 32768.0
                    PcmEncoding.S32LE -> b.int / 2147483648.0
                    PcmEncoding.F32LE -> b.float.toDouble()
                    else -> { b.get(); 0.0 }
                }
                if (channel < channelEnergy.size) channelEnergy[channel] += v * v
                channel = (channel + 1) % f.channels
            }
        }
    }

    private val players = mutableListOf<VideoPlayer>()

    @AfterTest
    fun closeAll() = players.forEach { it.close() }

    private fun awaitTrue(timeoutMillis: Long = 5_000, what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (!condition()) {
            if (System.nanoTime() > deadline) fail("timed out waiting for $what")
            Thread.sleep(10)
        }
    }

    /** How far the player's clock and the device went over the same time. */
    private class Stretch(val clock: Long, val device: Long) {
        override fun toString() = "the clock moved ${clock / 1_000_000} ms while the device played ${device / 1_000_000} ms"
    }

    /**
     * Both of them over about [millis], from before [begin]. The clock is held
     * to what the device played and not to the length of the sleep, which a
     * busy emulator can stretch by a third.
     */
    private fun stretch(p: VideoPlayer, sink: PacedSink, millis: Long, begin: () -> Unit = {}): Stretch {
        val clock = p.positionNanos()
        val device = sink.playedNanos()
        begin()
        Thread.sleep(millis)
        return Stretch(p.positionNanos() - clock, sink.playedNanos() - device)
    }

    @Test
    fun soundGoesToTheSinkAndTheSinkIsTheClock() {
        val sink = PacedSink()
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("long-with-sound.mp4")), loop = false, audio = true, sink = sink, volume = 0.4f).also { players += it }
        awaitTrue(what = "Playing") { p.state == VideoPlayer.State.Playing }
        awaitTrue(what = "a frame") { p.acquireFrame() != null }
        val accepted = sink.format ?: fail("the sink was opened")
        assertEquals(accepted, p.activeAudioFormat)
        assertEquals(48_000, accepted.sampleRate)
        awaitTrue(what = "the volume") { sink.lastVolume == 0.4f }
        val second = stretch(p, sink, 1_000)
        assertTrue(second.device > 500_000_000L, "the device plays: $second")
        assertTrue(abs(second.clock - second.device) < 300_000_000L, "the device is the clock: $second")
        assertTrue(sink.bytes > 0)
        assertEquals(0, sink.outOfOrder, "starts or stops with no line open")
    }

    @Test
    fun aSwitchToASoundOfAnotherShapeReopensTheSinkAndKeepsPlaying() {
        val sink = PacedSink()
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("two-sounds.mp4")), loop = false, audio = true, sink = sink, volume = 0.4f).also { players += it }
        awaitTrue(what = "Playing") { p.state == VideoPlayer.State.Playing }
        awaitTrue(what = "two sound tracks") { p.audioTracks.size == 2 }
        awaitTrue(what = "the first line") { sink.format?.channels == 2 }
        Thread.sleep(500)
        p.selectAudioTrack(p.audioTracks[1].streamIndex)
        // Reopened while playing: a line opened and then left stopped takes a
        // short buffer and blocks, and the clock stands with it.
        awaitTrue(what = "the second line") { sink.format?.channels == 1 }
        assertEquals(44_100, sink.format?.sampleRate)
        awaitTrue(what = "the volume on the new line") { sink.lastVolume == 0.4f }
        Thread.sleep(300)
        val after = stretch(p, sink, 800)
        assertTrue(after.device > 400_000_000L, "the new line plays: $after")
        assertTrue(abs(after.clock - after.device) < 300_000_000L, "and is the clock: $after")
    }

    @Test
    fun aRateChangeLeavesThePositionWhereItWas() {
        val sink = PacedSink()
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("long-with-sound.mp4")), loop = false, audio = true, sink = sink).also { players += it }
        awaitTrue(what = "Playing") { p.state == VideoPlayer.State.Playing }
        Thread.sleep(1_500)
        // A second and a half played at 1x, counted again at 2x, would put the
        // clock that far ahead at once.
        val faster = stretch(p, sink, 150) { p.setRate(2f) }
        assertTrue(faster.clock in 0L..2 * faster.device + 400_000_000L, "around a change to 2x $faster")
        // And counted at half speed, behind where it stood: the clock would
        // hold still until the device caught up.
        Thread.sleep(300)
        val slower = stretch(p, sink, 400) { p.setRate(0.5f) }
        assertTrue(slower.clock in 50_000_000L..slower.device / 2 + 400_000_000L, "around a change to 0.5x $slower")
    }

    @Test
    fun aSinkThatStopsTakingSoundFailsThePlayerByName() {
        val sink = PacedSink(stuckAfter = 20)
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("long-with-sound.mp4")), loop = true, audio = true, sink = sink).also { players += it }
        // Stuck in a write, the stop and the flush behind it never reach the
        // sink; the watchdog closes it under the write and the player fails.
        awaitTrue(10_000, "Failed") { p.state is VideoPlayer.State.Failed }
        assertTrue(sink.closed, "the sink was closed under its write")
    }

    @Test
    fun multichannelVorbisReachesTheSinkInTheOrderTheLayoutNames() {
        val sink = PacedSink()
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("centre-5.1.ogg")), loop = false, audio = true, sink = sink).also { players += it }
        awaitTrue(what = "Ended") { p.state == VideoPlayer.State.Ended }
        assertEquals(6, sink.format?.channels, "the sink took the six channels")
        // The sound is in the centre alone, which "5.1" puts third. The
        // platform decoder hands it out second, in Vorbis order.
        val e = sink.channelEnergy
        val others = e.indices.filter { it != 2 && it < 6 }.maxOf { e[it] }
        assertTrue(e[2] > 10 * others, "the centre channel carries the sound: ${e.take(6)}")
    }

    // -- The adapter alone, fed the way ExoPlayer feeds it ----------------------

    private val stereo48k: Format = Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
        .setChannelCount(2).setSampleRate(48_000).build()

    /** Hands [seconds] of silence stamped [ptsUs] to [adapter], waiting for room as ExoPlayer does. */
    private fun feed(adapter: PcmSinkAudioSink, seconds: Double, ptsUs: Long) {
        val bytes = (48_000 * seconds).toInt() * 4
        val buffer = ByteBuffer.wrap(ByteArray(bytes))
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!adapter.handleBuffer(buffer, ptsUs, 1)) {
            if (System.nanoTime() > deadline) fail("the adapter took no sound for 5 s")
            Thread.sleep(5)
        }
    }

    @Test
    fun aGapInTheTimesReachesTheClockAtTheFrameItHappensOn() {
        val sink = PacedSink()
        val adapter = PcmSinkAudioSink(sink, ChannelPreference.Source) {}
        try {
            adapter.configure(AudioSink.AudioSinkConfig.Builder(stereo48k).build())
            adapter.play()
            // Half a second, then half a second more stamped a full second in:
            // the next lap of a loop whose sound is shorter than its picture.
            feed(adapter, 0.5, 0L)
            feed(adapter, 0.5, 1_000_000L)
            awaitTrue(what = "0.3 s played") { sink.framePosition() >= 14_400 }
            val before = adapter.getCurrentPositionUs(false)
            assertTrue(before in 250_000L..450_000L, "before the gap the clock read $before us")
            awaitTrue(what = "0.7 s played") { sink.framePosition() >= 33_600 }
            val after = adapter.getCurrentPositionUs(false)
            assertTrue(after in 1_150_000L..1_400_000L, "past the gap the clock read $after us")
        } finally {
            adapter.release()
        }
    }

    @Test
    fun aPlayBeforeTheFormatIsKnownLeavesTheLineRunningOnceItOpens() {
        val sink = PacedSink()
        val adapter = PcmSinkAudioSink(sink, ChannelPreference.Source) {}
        try {
            // A renderer enabled while the player plays is started before its
            // decoder has said what it puts out.
            adapter.play()
            adapter.configure(AudioSink.AudioSinkConfig.Builder(stereo48k).build())
            feed(adapter, 0.3, 0L)
            awaitTrue(what = "the device playing") { sink.framePosition() >= 4_800 }
            assertEquals(0, sink.outOfOrder, "starts or stops with no line open")
        } finally {
            adapter.release()
        }
    }

    @Test
    fun theNextFileGoesOnThroughTheSameLineWithNothingInBetween() {
        val sink = PacedSink()
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("sine-aac.m4a")), loop = false, audio = true, sink = sink).also { players += it }
        awaitTrue(what = "Playing") { p.state == VideoPlayer.State.Playing }
        val next = MediaInput.File(DeviceFixtures.path("chapters.m4a"))
        p.setNextSource(next)
        awaitTrue(what = "the next file named") { p.nextSource == next || p.sourceFailure != null }
        val states = mutableListOf<VideoPlayer.State>()
        awaitTrue(10_000, "the next file") {
            p.state.let { if (states.lastOrNull() != it) states += it }
            p.source == next
        }
        assertEquals(null, p.sourceFailure)
        assertEquals(null, p.nextSource)
        assertEquals(listOf<VideoPlayer.State>(VideoPlayer.State.Playing), states, "the player never stopped")
        assertEquals(1, synchronized(sink.offered) { sink.offered.count { it == sink.offered.first() } }, "the line was opened once for the shape both have")
        val at = p.positionNanos()
        assertTrue(at < 700_000_000L, "the next file from its start, at $at")
        awaitTrue(10_000, "Ended") { p.state == VideoPlayer.State.Ended }
        // An aac encoder adds two thousand frames or so to each file, and the
        // files say which. A second of sound each is what is left.
        val frames = sink.bytes / (sink.format ?: fail("the sink was opened")).bytesPerFrame
        assertTrue(frames in 95_000..97_100, "two seconds of sound, got $frames frames")
    }

    @Test
    fun whatTheEncoderAddedIsLeftOutAtBothEndsOfEachFile() {
        val sink = PacedSink()
        val adapter = PcmSinkAudioSink(sink, ChannelPreference.Source) {}
        try {
            val padded = stereo48k.buildUpon().setEncoderDelay(1_000).setEncoderPadding(500).build()
            adapter.configure(AudioSink.AudioSinkConfig.Builder(padded).build())
            adapter.play()
            feed(adapter, 0.25, 0L)
            feed(adapter, 0.25, 250_000L)
            adapter.configure(AudioSink.AudioSinkConfig.Builder(padded).build())
            adapter.handleDiscontinuity()
            feed(adapter, 0.5, 500_000L)
            adapter.playToEndOfStream()
            awaitTrue(what = "all of it played") { adapter.isEnded }
            assertEquals(2L * (24_000 - 1_500), sink.bytes / 4, "both files without their padding")
        } finally {
            adapter.release()
        }
    }

    @Test
    fun aFileOfAnotherShapeWaitsForTheLastSampleOfTheOneBefore() {
        val sink = PacedSink()
        val adapter = PcmSinkAudioSink(sink, ChannelPreference.Source) {}
        try {
            adapter.configure(AudioSink.AudioSinkConfig.Builder(stereo48k).build())
            adapter.play()
            feed(adapter, 0.4, 0L)
            val other = stereo48k.buildUpon().setSampleRate(44_100).build()
            adapter.configure(AudioSink.AudioSinkConfig.Builder(other).build())
            adapter.handleDiscontinuity()
            feed(adapter, 0.2, 400_000L)
            awaitTrue(what = "the second line") { sink.format?.sampleRate == 44_100 }
            assertEquals(0L, sink.droppedByOpen, "frames of the first file the second open cut off")
        } finally {
            adapter.release()
        }
    }

    @Test
    fun aSameShapeInTheMiddleKeepsTheStretcher() {
        val sink = PacedSink()
        val adapter = PcmSinkAudioSink(sink, ChannelPreference.Source) {}
        try {
            adapter.configure(AudioSink.AudioSinkConfig.Builder(stereo48k).build())
            adapter.setPlaybackParameters(PlaybackParameters(2f))
            adapter.play()
            feed(adapter, 1.0, 0L)
            // What Media3 does between two files of a playlist.
            adapter.configure(AudioSink.AudioSinkConfig.Builder(stereo48k).build())
            adapter.handleDiscontinuity()
            feed(adapter, 1.0, 1_000_000L)
            adapter.playToEndOfStream()
            awaitTrue(what = "all of it played") { adapter.isEnded }
            val frames = sink.bytes / 4
            assertTrue(frames in 45_000..51_000, "two seconds at double speed are one, got $frames frames")
            assertEquals(1, synchronized(sink.offered) { sink.offered.size }, "on one line")
        } finally {
            adapter.release()
        }
    }

    @Test
    fun aRefusingSinkIsWalkedDownToTheFloor() {
        val sink = PacedSink { it == PcmFormat.floor(it.sampleRate) }
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("sine-aac.m4a")), loop = false, audio = true, sink = sink).also { players += it }
        awaitTrue(what = "Playing") { p.state == VideoPlayer.State.Playing }
        assertEquals(PcmFormat.floor(48_000), p.activeAudioFormat)
        assertTrue(sink.offered.size > 1, "more than one shape was offered: ${sink.offered}")
        awaitTrue(what = "Ended") { p.state == VideoPlayer.State.Ended }
    }

    @Test
    fun pauseStopsTheSinkAndResumeStartsIt() {
        val sink = PacedSink()
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("long-with-sound.mp4")), loop = false, audio = true, sink = sink).also { players += it }
        awaitTrue(what = "Playing") { p.state == VideoPlayer.State.Playing }
        Thread.sleep(300)
        // Counted from here: the adapter stops the device once right after
        // opening it, which says nothing about the pause.
        val stopsBefore = sink.stops
        p.pause()
        awaitTrue(what = "Paused") { p.state == VideoPlayer.State.Paused }
        awaitTrue(what = "the sink stopped") { sink.stops > stopsBefore }
        val stood = p.positionNanos()
        Thread.sleep(400)
        assertTrue(p.positionNanos() - stood < 60_000_000, "time stood still while paused")
        val startsBefore = sink.starts
        p.resume()
        awaitTrue(what = "the sink started") { sink.starts > startsBefore }
        awaitTrue(what = "time moving") { p.positionNanos() - stood > 200_000_000 }
    }

    @Test
    fun doubleSpeedPlaysTwiceTheMediaThroughTheSameDevice() {
        val sink = PacedSink()
        val p = VideoPlayer(MediaInput.File(DeviceFixtures.path("long-with-sound.mp4")), loop = false, audio = true, sink = sink).also { players += it }
        awaitTrue(what = "Playing") { p.state == VideoPlayer.State.Playing }
        p.setRate(2f)
        Thread.sleep(400)
        val double = stretch(p, sink, 800)
        assertTrue(double.device > 400_000_000L, "the device plays: $double")
        assertTrue(abs(double.clock - 2 * double.device) < 400_000_000L, "at 2x $double")
    }
}

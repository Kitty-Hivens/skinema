package dev.hivens.skinema.audio

import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.FloatControl
import javax.sound.sampled.SourceDataLine
import kotlin.math.log10
import kotlin.math.max

/**
 * [PcmSink] over a javax.sound.sampled [SourceDataLine]. One line per
 * player; the OS audio server mixes simultaneous players (ROADMAP.md
 * section 3), so there is deliberately no mixer here. [open] throws on
 * machines without an audio device -- the pipeline degrades to silent
 * playback on a wall clock.
 */
class JavaSoundSink : PcmSink {

    // Volatile: a track switch reopens the line on the audio thread while
    // the pacer reads framePosition through it on every pace iteration.
    @Volatile
    private var line: SourceDataLine? = null

    // Volatile: set from a consumer thread (setVolume goes straight to the
    // sink, not through the audio thread's queue) and read by the audio
    // thread every time it opens a line -- a track switch, a device
    // reconnect. Without the edge a muted player came back at full volume
    // on the new line.
    @Volatile
    private var volume = 1f

    // Set where the line has no gain control, which on JavaSound is any line
    // wider than 16 bits or two channels, and so most of what a lossy codec
    // decodes into. Owned by the audio thread.
    private var sampleGain: SampleGain? = null
    private var gainSliceBytes = 0

    // What the line's own counter gained from sound that was never played.
    //
    // The backend derives the position from what the Java layer handed over
    // minus what is still queued (openjdk PLATFORM_API_LinuxOS_ALSA_PCM.c,
    // estimatePositionFromAvail). A flush drops the queue, and from then on
    // it can no longer say how much of it reached the DAC, so it reports the
    // whole of it as played: the count steps forward by the discarded tail,
    // measured here at 130 and 177 ms on a 200 ms line. Left in, this
    // interface's "frames played" would mean "frames handed over" across
    // every seek -- and the mastered clock is anchored on it.
    private var playedBias = 0L

    /**
     * Holds the line and the bias together, because they are one fact and
     * were read as two.
     *
     * A flush bumps the backend's own counter first -- it reports the
     * discarded tail as played -- and only then stores the compensation. A
     * reader that took the counter before the flush and the bias after it
     * paired a post-flush count with a pre-flush correction and returned a
     * position up to a whole line buffer too high: measured 180 ms, which the
     * mastered clock then latched into its monotonic floor. The mirror case
     * around [open] pairs a fresh line's counter with the old line's bias and
     * returns a large NEGATIVE position.
     */
    private val positionLock = Any()

    override fun open(format: PcmFormat) {
        // Built before the old line is dropped, so a format this backend cannot
        // express refuses without taking the sound that is already playing with
        // it. The player answers the throw by asking for something narrower.
        val lineFormat = javaSoundFormat(format)
        // A reopen (track switch, a narrower retry) drops the old line first;
        // without this the previous line keeps the device and its buffered tail.
        line?.let {
            it.stop()
            it.flush()
            it.close()
        }
        val fresh = AudioSystem.getSourceDataLine(lineFormat).apply {
            // A deliberately small buffer. The default can run to half a
            // second, and everything queued in it is past the point of no
            // return: it keeps sounding after stop() on some backends
            // (the not-abrupt pause), plays at the old gain after a volume
            // change, holds the blocking writes that gate the audio
            // thread's commands, and -- because the device reports no
            // progress until the buffer first drains -- sets how long the
            // clock (and the video with it) stalls after a seek flush.
            //
            // 200 ms is the floor that does NOT underrun under load: 100 ms
            // measured cleaner on an idle machine but glitched intermittently
            // with the build daemon running, and an underrun freezes the
            // clock (and video) exactly like the stall it was meant to cut.
            // A deterministic 200 ms hold beats a load-dependent freeze.
            open(lineFormat, (format.sampleRate / 5) * format.bytesPerFrame)
            start()
        }
        // Published together, or a reader pairs the fresh line's counter --
        // which restarts at zero -- with the bias the old line accumulated,
        // and answers with a large negative position.
        synchronized(positionLock) {
            line = fresh
            playedBias = 0L
        }
        sampleGain = if (fresh.isControlSupported(FloatControl.Type.MASTER_GAIN)) null else SampleGain(format)
        gainSliceBytes = (format.sampleRate / 100).coerceAtLeast(1) * format.bytesPerFrame
        applyVolume()
    }

    /**
     * The blocking write, made to keep the promise [PcmSink.write] makes.
     *
     * A JavaSound write does not raise when it cannot finish. Both its
     * specification and its implementation say it returns the count written
     * so far -- when the line is closed, stopped or flushed under it, and
     * also when the backend gives up on the device (`DAUDIO_Write` answering
     * negative breaks the loop and the partial count comes back). Discarding
     * that count made a vanished device look like a completed write: the tail
     * accounting was credited frames no device ever saw, the watchdog had no
     * outstanding write to time out so it never fired, and -- since the
     * blocking write IS this pipeline's pacing -- the audio thread ran the
     * rest of the file at decode speed against a line accepting nothing,
     * while the frame position it masters stood still and took the picture
     * with it.
     */
    override fun write(data: ByteArray, offset: Int, length: Int) {
        val l = line ?: return
        val gain = sampleGain
        if (gain == null || gain.passes(volume)) {
            writeFully(l, data, offset, length)
            return
        }
        // In short slices, because a write can carry a second of sound and the
        // volume is read once for each.
        var at = 0
        while (at < length) {
            val n = minOf(gainSliceBytes, length - at)
            writeFully(l, gain.apply(data, offset + at, n, volume), 0, n)
            at += n
        }
    }

    private fun writeFully(l: SourceDataLine, data: ByteArray, offset: Int, length: Int) {
        var written = 0
        while (written < length) {
            val n = l.write(data, offset + written, length - written)
            if (n <= 0) throw IllegalStateException("the audio line took $written of $length bytes")
            written += n
        }
    }

    override fun stop() {
        line?.stop()
    }

    override fun start() {
        line?.start()
    }

    override fun flush() = synchronized(positionLock) {
        val l = line ?: return@synchronized
        // Read across the flush rather than compute the queue depth: the one
        // number wanted is what the backend's own counter gained, and asking
        // it twice is exact where an occupancy estimate would be a second
        // guess on top of the first. All three callers -- a seek, a track
        // switch, a rate change -- freeze the line first, so nothing drains
        // between the two readings.
        val before = l.longFramePosition
        l.flush()
        playedBias += l.longFramePosition - before
    }

    override fun framePosition(): Long =
        synchronized(positionLock) { line?.let { it.longFramePosition - playedBias } ?: 0L }

    override fun setVolume(volume: Float) {
        // NaN before the clamp, which does not catch it: both of coerceIn's
        // comparisons are false for NaN, so it passes through to a gain
        // control that takes it without complaint and silences the line.
        if (volume.isNaN()) return
        this.volume = volume.coerceIn(0f, 1f)
        applyVolume()
    }

    private fun applyVolume() {
        val l = line ?: return
        if (!l.isControlSupported(FloatControl.Type.MASTER_GAIN)) return
        val gain = l.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
        // Perceptual mapping: linear volume to decibels, floored so that
        // volume 0 is effectively silence rather than -infinity.
        val db = (20f * log10(max(volume, 1e-4f))).coerceIn(gain.minimum, gain.maximum)
        gain.value = db
    }

    /**
     * Closes the line, and is called from the audio thread OR from its
     * watchdog while a write is blocked inside this same line -- that is the
     * rescue for a device that stopped consuming.
     *
     * That rescue works because a JavaSound write is a polling loop: it takes
     * the native monitor for one non-blocking write at a time and waits out
     * the rest on a different monitor, so [SourceDataLine.stop] gets the
     * monitor within one iteration and its own notify releases the writer.
     * If a stronger lever is ever needed, it is `flush()` rather than
     * `stop()`: flush raises the loop's exit flag and notifies BEFORE it asks
     * for the native monitor at all. Nothing in Java helps against a native
     * call that never returns.
     */
    override fun close() {
        val closing = line
        closing?.let {
            it.stop()
            it.flush()
            it.close()
        }
        // Only drop the reference if it still points at the line just closed.
        // The watchdog closes the line to free a stuck write, and the audio
        // thread it frees goes straight into recovery -- which can have a
        // fresh line open and anchored before this returns. Clearing the
        // field unconditionally discarded that one: writes became no-ops, so
        // nothing paced the decode any more, and the frame position the clock
        // masters read zero for good.
        synchronized(positionLock) { if (line === closing) line = null }
    }

    private companion object {
        /**
         * The line format for a [PcmFormat], or a throw when this backend has
         * no way to express it.
         *
         * JavaSound names encodings rather than carrying arbitrary ones, and
         * the one it has no name for is 64-bit float: `PCM_FLOAT` is defined
         * for 32 bits and no mixer advertises a double-width line. Refusing it
         * here is how the player learns to ask for something narrower, which is
         * the whole of the negotiation.
         *
         * The channel count goes through untouched. A mixer that has no line
         * for six channels answers the [AudioSystem.getSourceDataLine] call
         * with its own refusal, which is the same signal by another route.
         */
        fun javaSoundFormat(format: PcmFormat): AudioFormat {
            val encoding = when (format.encoding) {
                PcmEncoding.U8 -> AudioFormat.Encoding.PCM_UNSIGNED
                PcmEncoding.S16LE, PcmEncoding.S32LE -> AudioFormat.Encoding.PCM_SIGNED
                PcmEncoding.F32LE -> AudioFormat.Encoding.PCM_FLOAT
                PcmEncoding.F64LE -> throw IllegalArgumentException(
                    "JavaSound has no 64-bit float line; ask for a narrower encoding",
                )
            }
            val bits = format.encoding.bytesPerSample * 8
            return AudioFormat(
                encoding,
                format.sampleRate.toFloat(),
                bits,
                format.channels,
                format.bytesPerFrame,
                format.sampleRate.toFloat(),
                false,
            )
        }
    }
}

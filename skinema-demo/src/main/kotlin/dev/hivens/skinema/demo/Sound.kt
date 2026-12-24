package dev.hivens.skinema.demo

import dev.hivens.libsound.AudioBackend
import dev.hivens.libsound.AudioFormat
import dev.hivens.libsound.AudioSink
import dev.hivens.libsound.ChannelLayout
import dev.hivens.libsound.LatencyProfile
import dev.hivens.libsound.SinkConfig
import dev.hivens.libsound.audio.AudioBackends
import dev.hivens.skinema.audio.JavaSoundSink
import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.audio.PcmSink
import java.util.concurrent.atomic.AtomicLong
import dev.hivens.libsound.PcmEncoding as LibsoundEncoding

/**
 * Where the demo's sound goes, and how often it broke on the way.
 *
 * The counts are what tells a player that fell behind from an audio server that
 * did: a gap heard while both stand still was made after the samples left here.
 */
class Sound private constructor(val name: String, private val backend: AudioBackend?) {

    /** Writes that found the line with nothing left to play: the player came late. */
    val ranEmpty = AtomicLong()

    /** Cycles the audio server says it missed. Null where the sink cannot say. */
    val serverMissed: AtomicLong? = backend?.let { AtomicLong() }

    /** A sink for one player, which closes it. */
    fun sink(): PcmSink {
        if (backend == null) return Watched(JavaSoundSink())
        val sink = LibsoundSink(backend)
        return Watched(sink, sink::underruns)
    }

    private inner class Watched(private val sink: PcmSink, private val underruns: () -> Long = { 0L }) : PcmSink by sink {

        private var frameBytes = 1

        // Where the line will stand once it has played all it was given, or
        // null before the first write behind an open or a flush. A line that is
        // empty then has run out of nothing.
        private var playedOutAt: Long? = null
        private var underrunsSeen = 0L

        override fun open(format: PcmFormat) {
            sink.open(format)
            frameBytes = format.bytesPerFrame
            playedOutAt = null
        }

        override fun flush() {
            sink.flush()
            playedOutAt = null
        }

        override fun write(data: ByteArray, offset: Int, length: Int) {
            val expected = playedOutAt
            val position = sink.framePosition()
            val underrunsNow = underruns()
            if (expected != null) {
                if (position >= expected) ranEmpty.incrementAndGet()
                serverMissed?.addAndGet((underrunsNow - underrunsSeen).coerceAtLeast(0))
            }
            underrunsSeen = underrunsNow
            playedOutAt = (expected ?: position) + length / frameBytes
            sink.write(data, offset, length)
        }
    }

    companion object {
        fun javaSound() = Sound("JavaSound", null)

        fun libsound(): Sound {
            val backend = checkNotNull(AudioBackends.open(APPLICATION)) { "libsound found no way to play sound here" }
            return Sound("libsound, ${backend.name}", backend)
        }
    }
}

private const val APPLICATION = "skinema demo"

/**
 * skinema's sound through libsound: the whole of what a consumer with an audio
 * library of its own writes to be the player's `sink`.
 */
private class LibsoundSink(private val backend: AudioBackend) : PcmSink {

    // Volatile: the clock's readers and the watchdog's close come from other
    // threads than the one that opens.
    @Volatile
    private var sink: AudioSink? = null

    fun underruns(): Long = sink?.underrunCount() ?: 0L

    override fun open(format: PcmFormat) {
        // A libsound sink is closed for good, and the player opens this one again
        // after closing it to get a dead device off a write.
        val target = sink ?: backend.createSink(SinkConfig(APPLICATION, latency = LatencyProfile.RELAXED)).also { sink = it }
        target.open(format.forLibsound())
    }

    override fun write(data: ByteArray, offset: Int, length: Int) =
        checkNotNull(sink) { "the sink is closed" }.write(data, offset, length)

    override fun stop() {
        sink?.stop()
    }

    override fun start() {
        sink?.start()
    }

    override fun flush() {
        sink?.flush()
    }

    override fun framePosition(): Long = sink?.framePosition() ?: 0L

    override fun setVolume(volume: Float) {
        sink?.setVolume(volume)
    }

    override fun close() {
        val closing = sink
        closing?.close()
        // The write this freed may have opened another one by now.
        if (sink === closing) sink = null
    }
}

private fun PcmFormat.forLibsound() = AudioFormat(
    sampleRate = sampleRate,
    channels = channels,
    encoding = LibsoundEncoding.valueOf(encoding.name),
    layout = ChannelLayout.of(layout)?.takeIf { it.channels == channels } ?: ChannelLayout.unspecified(channels),
    significantBits = significantBits,
)

package dev.hivens.skinema.audio

import dev.hivens.skinema.libav.AudioDecoder
import dev.hivens.skinema.libav.ResolvedInput
import dev.hivens.skinema.libav.openSound

/** The samples a file starts sounding with, cut to the position asked for. */
internal class SoundCrop(
    val anchorNanos: Long,
    val remainder: ByteArray,
    /** The shape [remainder] is in. */
    val format: PcmFormat,
    /** Frames cut off the front of the decoder's last chunk, or -1 where [remainder] is not that chunk's. */
    private val skippedFrames: Int = -1,
) {
    val sampleRate: Int get() = format.sampleRate

    /**
     * The same samples in [agreed], and [d] left putting out that shape from
     * here on. Taken from the frame [d] still holds, so a stream that reads
     * forward only loses nothing to a device that took less than it offered.
     */
    fun narrowedTo(agreed: PcmFormat, d: AudioDecoder): SoundCrop {
        val chunk = d.convertLastAs(agreed)
        if (skippedFrames < 0) return cropAt(d, anchorNanos) ?: error("the file cropped at its start and then would not crop again")
        return SoundCrop(
            anchorNanos,
            chunk.pcm.copyOfRange(skippedFrames * chunk.format.bytesPerFrame, chunk.byteCount),
            chunk.format,
            skippedFrames,
        )
    }
}

/**
 * Positions [d] at the chunk covering [targetNanos] and crops the leading
 * samples; null when the stream ends before the target.
 */
internal fun cropAt(d: AudioDecoder, targetNanos: Long): SoundCrop? {
    // targetNanos and the chunk times below are both on the zero-origin
    // timeline (AudioDecoder normalizes both directions), so no
    // start_time handling belongs here. The times are the stream's own, which
    // may start below zero: taken as zero, what lies before the first sample
    // would pass for it.
    d.seekTo(targetNanos)
    return cropFrom(d, targetNanos)
}

/** [cropAt] for a decoder that stands at or before the target already. */
internal fun cropFrom(d: AudioDecoder, targetNanos: Long): SoundCrop? {
    while (true) {
        val chunk = d.nextChunk() ?: return null
        // The frame size is the chunk's own: a decoder that has not been
        // narrowed yet hands over the file's shape, and this runs on both.
        val chunkFrame = chunk.format.bytesPerFrame
        val samples = chunk.byteCount / chunkFrame
        val chunkEnd = chunk.streamNanos + samples * 1_000_000_000L / chunk.sampleRate
        if (chunkEnd <= targetNanos) continue

        val skipSamples = ((targetNanos - chunk.streamNanos).coerceAtLeast(0) * chunk.sampleRate / 1_000_000_000L)
            .toInt()
            .coerceAtMost(samples)
        val anchorNanos = chunk.streamNanos + skipSamples * 1_000_000_000L / chunk.sampleRate
        // Copied out because the decoder reuses chunk.pcm.
        return SoundCrop(
            anchorNanos = anchorNanos,
            remainder = chunk.pcm.copyOfRange(skipSamples * chunkFrame, chunk.byteCount),
            format = chunk.format,
            skippedFrames = skipSamples,
        )
    }
}

/**
 * A file's sound, opened and decoded to its first samples before its turn.
 * One thread has it at a time: whoever prepared it, then the audio thread.
 */
internal class PreparedSound(val input: ResolvedInput, val decoder: AudioDecoder, var crop: SoundCrop) : AutoCloseable {
    override fun close() = decoder.close()
}

/** The sound of [input] from its start, or null when it has none to play. Throws what the open threw. */
internal fun prepareSound(input: ResolvedInput): PreparedSound? {
    val decoder = input.openSound(null, movable = true) ?: return null
    val crop = try {
        // From where the open left it. A seek to the start is not that: what
        // the container says of the encoder's lead-in may be a rounded time,
        // where the open counts it out in samples.
        cropFrom(decoder, 0L)
    } catch (t: Throwable) {
        decoder.close()
        throw t
    }
    if (crop == null) {
        decoder.close()
        return null
    }
    return PreparedSound(input, decoder, crop)
}

package dev.hivens.skinema.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Gain applied to the samples themselves, for a line with no control of its own.
 *
 * A new gain is reached over the length of one [apply] rather than at once: a
 * step in the middle of a wave is a click, and a slider being dragged is a run
 * of them. The first sound of all has nothing to come from and starts at the
 * gain it is given, or a player opened at zero would be heard. Owned by the
 * thread that writes.
 */
internal class SampleGain(private val format: PcmFormat) {

    private var gain = Float.NaN

    private var scaled = ByteArray(0)

    /**
     * Whether the next samples go out at [target] as they are and need no [apply].
     * To be asked before every one of them: it is what tells the gain that sound
     * went past it, and that the way down starts from full.
     */
    fun passes(target: Float): Boolean {
        if (gain.isNaN()) gain = target
        return gain == 1f && target == 1f
    }

    /**
     * The [length] bytes of [data] at [offset], brought from the gain of the last
     * call to [target]. The answer starts at zero and is reused by the next call.
     */
    fun apply(data: ByteArray, offset: Int, length: Int, target: Float): ByteArray {
        if (scaled.size < length) scaled = ByteArray(length)
        val from = ByteBuffer.wrap(data, offset, length).slice().order(ByteOrder.LITTLE_ENDIAN)
        val to = ByteBuffer.wrap(scaled).order(ByteOrder.LITTLE_ENDIAN)
        val frames = length / format.bytesPerFrame
        val width = format.encoding.bytesPerSample
        val start = if (gain.isNaN()) target else gain
        var at = 0
        for (frame in 0 until frames) {
            val g = start + (target - start) * (frame + 1) / frames
            repeat(format.channels) {
                when (format.encoding) {
                    PcmEncoding.U8 -> to.put(at, (((from.get(at).toInt() and 0xFF) - 128) * g + 128).roundToInt().toByte())
                    PcmEncoding.S16LE -> to.putShort(at, (from.getShort(at) * g).roundToInt().toShort())
                    // Through a double: a float carries 24 of the 32 bits.
                    PcmEncoding.S32LE -> to.putInt(at, (from.getInt(at) * g.toDouble()).roundToLong().toInt())
                    PcmEncoding.F32LE -> to.putFloat(at, from.getFloat(at) * g)
                    PcmEncoding.F64LE -> to.putDouble(at, from.getDouble(at) * g)
                }
                at += width
            }
        }
        gain = target
        return scaled
    }
}

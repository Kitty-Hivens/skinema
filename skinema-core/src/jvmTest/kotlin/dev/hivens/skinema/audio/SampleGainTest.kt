package dev.hivens.skinema.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SampleGainTest {

    private fun format(encoding: PcmEncoding, channels: Int = 1) =
        PcmFormat(48_000, channels, if (channels == 1) "mono" else "stereo", encoding, encoding.bytesPerSample * 8)

    private fun bytes(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
        ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()

    private fun ByteArray.le() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

    @Test
    fun `every encoding is halved around its own silence`() {
        val half = 0.5f
        val u8 = SampleGain(format(PcmEncoding.U8)).apply(byteArrayOf(0, 128.toByte(), 228.toByte()), 0, 3, half)
        assertEquals(listOf(64, 128, 178), u8.take(3).map { it.toInt() and 0xFF })

        val s16 = SampleGain(format(PcmEncoding.S16LE))
            .apply(bytes(4) { putShort(-32768).putShort(20000) }, 0, 4, half).le()
        assertEquals(listOf<Short>(-16384, 10000), listOf(s16.getShort(0), s16.getShort(2)))

        val s32 = SampleGain(format(PcmEncoding.S32LE))
            .apply(bytes(8) { putInt(Int.MIN_VALUE).putInt(0x40000002) }, 0, 8, half).le()
        assertEquals(listOf(Int.MIN_VALUE / 2, 0x20000001), listOf(s32.getInt(0), s32.getInt(4)))

        val f32 = SampleGain(format(PcmEncoding.F32LE)).apply(bytes(4) { putFloat(-0.5f) }, 0, 4, half).le()
        assertEquals(-0.25f, f32.getFloat(0))

        val f64 = SampleGain(format(PcmEncoding.F64LE)).apply(bytes(8) { putDouble(0.5) }, 0, 8, half).le()
        assertEquals(0.25, f64.getDouble(0))
    }

    @Test
    fun `zero is silence`() {
        val s32 = SampleGain(format(PcmEncoding.S32LE)).apply(bytes(8) { putInt(Int.MAX_VALUE).putInt(-1) }, 0, 8, 0f)
        assertContentEquals(ByteArray(8), s32.copyOf(8))
    }

    @Test
    fun `a new gain is reached without a step and held from there`() {
        val frames = 480
        val loud = 1_000_000_000
        val pcm = bytes(frames * 8) { repeat(frames * 2) { putInt(loud) } }
        val gain = SampleGain(format(PcmEncoding.S32LE, channels = 2))
        assertTrue(gain.passes(1f), "full volume from the start needs no gain")
        val ramp = gain.apply(pcm, 0, pcm.size, 0.2f).le()
        var last = loud
        for (frame in 0 until frames) {
            val left = ramp.getInt(frame * 8)
            assertEquals(left, ramp.getInt(frame * 8 + 4), "both channels of frame $frame move together")
            assertTrue(left < last && last - left < loud / 400, "frame $frame steps from $last to $left")
            last = left
        }
        val held = gain.apply(pcm, 0, pcm.size, 0.2f).le()
        assertTrue((0 until frames * 2).all { abs(held.getInt(it * 4) - 200_000_000) < 100 })
    }

    @Test
    fun `it reads from the offset it is given`() {
        val pcm = bytes(8) { putShort(1).putShort(2).putShort(300).putShort(400) }
        val out = SampleGain(format(PcmEncoding.S16LE)).apply(pcm, 4, 4, 0.5f).le()
        assertEquals(listOf<Short>(150, 200), listOf(out.getShort(0), out.getShort(2)))
    }

    @Test
    fun `full volume leaves the samples alone once it is reached`() {
        val gain = SampleGain(format(PcmEncoding.S16LE))
        assertTrue(gain.passes(1f), "nothing has been played at another one")
        val pcm = bytes(4) { putShort(100).putShort(100) }
        gain.apply(pcm, 0, 4, 0.5f)
        assertFalse(gain.passes(1f), "the way up is still to be walked")
        gain.apply(pcm, 0, 4, 1f)
        assertTrue(gain.passes(1f))
        assertFalse(gain.passes(0.5f))
    }
}

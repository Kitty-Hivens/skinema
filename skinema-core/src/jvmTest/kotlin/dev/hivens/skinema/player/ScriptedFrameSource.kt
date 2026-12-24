package dev.hivens.skinema.player

import dev.hivens.skinema.libav.FrameSource
import dev.hivens.skinema.libav.LostPictureException
import dev.hivens.skinema.libav.VideoDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * [FrameSource] over a synthetic pts grid -- no natives, no files. Built
 * for queue/pacing tests that need deterministic decode behavior:
 * [blockAt] turns one frame's decode into a latch wait (a hiccup with no
 * wall-clock guessing), [maxStartedIndex] records how far decode ran.
 *
 * Tests MUST open the latch (in a finally) before closing the player:
 * the decode thread parks inside [nextFrame], and close() can only join
 * it once the latch counts down.
 */
class ScriptedFrameSource(
    private val frameCount: Int,
    private val periodNanos: Long = 100_000_000L,
    private val width: Int = 4,
    private val height: Int = 4,
    /** Keyframe spacing in frames; seeks land on these (at-or-before). */
    private val keyframeEvery: Int = 1,
    /**
     * What a container would declare a lap to be worth. Null (the default) is
     * a source that cannot say, which is also what makes the lap wait a no-op:
     * the player has nothing to measure the tail against and turns at once. A
     * test that needs the wait itself has to declare one.
     */
    private val declaredDurationNanos: Long? = null,
    /**
     * The index whose decode throws instead of producing a frame; -1 (the
     * default) never throws. At 0 it is a file that opens and then refuses
     * its first frame.
     */
    private val failAt: Int = -1,
    /**
     * Indices whose CONVERSION raises [LostPictureException] while the decode
     * itself succeeds, which is the shape of a device that decoded a frame and
     * could not hand it back. Distinct from [failAt] on purpose: that one is a
     * decode that produced nothing, this one is a frame that exists and whose
     * pixels cannot be fetched, and the player owes them different answers.
     */
    private val losePicturesAt: Set<Int> = emptySet(),
    /**
     * Whether this source claims hardware decode until its first lost picture,
     * after which it claims software. What a real decoder does when enough
     * downloads in a row fail, and the only way for a test to watch the player
     * notice: a lost picture is published nowhere, so the player's own
     * [VideoPlayer.hardwareActive] is the only thing that can report it.
     */
    private val hardwareUntilFirstLoss: Boolean = false,
    /** How long a conversion takes, for a machine that decodes faster than it can make pictures. */
    private val convertMillis: Long = 0L,
) : FrameSource {

    /** Conversions that raised instead of producing pixels. */
    val lostPictures = AtomicInteger(0)

    override fun hardwareActive(): Boolean = hardwareUntilFirstLoss && lostPictures.get() == 0

    override fun durationNanos(): Long? = declaredDurationNanos

    private var index = 0
    private var lastIndex = 0
    private val rgbaHeap = ByteArray(width * height * 4)

    /** Highest frame index whose decode has started. */
    val maxStartedIndex = AtomicInteger(-1)

    /** Total nextFrame calls that found a frame; a chase shows up here. */
    val decodeCount = AtomicInteger(0)

    /** Total pixel conversions; a stray preview or re-convert shows up here. */
    val convertCount = AtomicInteger(0)

    @Volatile
    private var gateIndex = -1

    @Volatile
    private var gate: CountDownLatch? = null

    /** The next decode of frame [index] parks until the latch opens. */
    fun blockAt(index: Int): CountDownLatch {
        val latch = CountDownLatch(1)
        gate = latch
        gateIndex = index
        return latch
    }

    override fun nextFrame(target: ByteArray?, convert: Boolean): VideoDecoder.RgbaFrame? {
        if (index >= frameCount) return null
        val i = index
        maxStartedIndex.updateAndGet { maxOf(it, i) }
        decodeCount.incrementAndGet()
        if (i == gateIndex) gate?.await()
        if (i == failAt) throw IllegalStateException("scripted decode failure at frame $i")
        lastIndex = i
        index++
        return if (convert) fill(target, i) else VideoDecoder.RgbaFrame(width, height, i * periodNanos, NO_PIXELS)
    }

    override fun convertLast(target: ByteArray?): VideoDecoder.RgbaFrame {
        if (lastIndex in losePicturesAt) {
            lostPictures.incrementAndGet()
            throw LostPictureException("scripted lost picture at frame $lastIndex")
        }
        if (convertMillis > 0) Thread.sleep(convertMillis)
        return fill(target, lastIndex)
    }

    /** Seeks asked for; a lap that turns without producing anything shows up here. */
    val seekCount = AtomicInteger(0)

    override fun seekTo(ptsNanos: Long) {
        seekCount.incrementAndGet()
        // At-or-before on the keyframe grid; also reopens a drained
        // stream, per the FrameSource contract.
        val frame = (ptsNanos / periodNanos).toInt()
        index = (frame / keyframeEvery * keyframeEvery).coerceIn(0, frameCount)
    }

    /** Set by [close]; a teardown that never ran shows up here. */
    val closed = AtomicBoolean(false)

    override fun close() {
        closed.set(true)
    }

    private fun fill(target: ByteArray?, i: Int): VideoDecoder.RgbaFrame {
        convertCount.incrementAndGet()
        val out = target?.takeIf { it.size == rgbaHeap.size } ?: rgbaHeap
        out.fill((i % 251).toByte())
        return VideoDecoder.RgbaFrame(width, height, i * periodNanos, out)
    }

    private companion object {
        val NO_PIXELS = ByteArray(0)
    }
}

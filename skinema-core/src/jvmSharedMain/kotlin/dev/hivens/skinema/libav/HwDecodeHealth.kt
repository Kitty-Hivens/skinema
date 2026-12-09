package dev.hivens.skinema.libav

import java.util.concurrent.atomic.AtomicInteger

/**
 * Whether this process should still be offering decode work to a device.
 *
 * A device can accept a stream, decode it for a while, and then stop handing
 * frames back. The decoder answers that by moving the file it is on to
 * software (see [LostPictureException]), which keeps that playback alive but
 * says nothing about the next file: a machine whose driver cannot hold a
 * decode session together will lose the next one the same way, and retrying
 * per file means paying the failure again on every open, each time at the
 * cost of a visible stall and a few lost pictures.
 *
 * So the losses are counted for the process, and past [LOSSES_BEFORE_DISABLED]
 * no further decoder is offered a device. `AUTO` then opens byte-for-byte as a
 * software decoder, which is the answer it already gives on a machine with no
 * device at all. `REQUIRE` fails, and says which of the two reasons it was.
 *
 * Counted rather than latched on the first loss, which is the shape a browser
 * uses (Firefox writes a pref and never tries again in that profile). One
 * refused surface is not evidence about a machine, and under the defect this
 * was built for it arrives on ordinary timeline scrubbing, so a single loss
 * disabling hardware decode for the life of the process would take the GPU
 * away from people whose GPU works.
 *
 * No time window, and that is deliberate. A loss is rare once a lost picture
 * costs a picture instead of a session, so a count reaching three is a
 * statement about the machine rather than about a bad minute. A window would
 * also mean a long-running consumer rediscovering a broken driver forever,
 * which is the cost the count exists to stop.
 */
internal object HwDecodeHealth {

    /**
     * Device losses this process will absorb before it stops asking. Three,
     * so that one bad surface and one unlucky file both still get a device.
     */
    private const val LOSSES_BEFORE_DISABLED = 3

    private val losses = AtomicInteger(0)

    /** Whether a decoder opening now should be offered a device at all. */
    val offersDevice: Boolean get() = losses.get() < LOSSES_BEFORE_DISABLED

    /** How many times a device has stopped returning frames mid-stream here. */
    val lossCount: Int get() = losses.get()

    /**
     * Records a device that stopped returning frames, and answers whether that
     * loss is the one that turns hardware decode off for the process.
     */
    fun deviceLost(): Boolean = losses.incrementAndGet() >= LOSSES_BEFORE_DISABLED

    /** For tests, which must not inherit a count from whatever ran before them. */
    internal fun reset() {
        losses.set(0)
    }
}

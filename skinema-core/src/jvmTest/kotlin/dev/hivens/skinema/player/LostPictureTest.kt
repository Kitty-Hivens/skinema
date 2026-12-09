package dev.hivens.skinema.player

import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.core.AudioClock
import dev.hivens.skinema.libav.MediaInput
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the player owes a picture the device decoded and could not hand back.
 *
 * A download off the device can fail for a frame whose decode the device never
 * finished, and the frame is gone when that happens. Ending playback as well
 * was the old answer and it was ours rather than the driver's: measured on an
 * Intel Iris Xe, one refused surface in several hundred decoded frames killed
 * a player part way through a run of exact seeks, where dropping that one
 * picture would have cost nothing anybody could see (issue 116).
 *
 * Scripted rather than run against a GPU, deliberately. A runner without a
 * device cannot make a download fail, and a test that waits for a rare driver
 * fault would either skip forever or fail at random. What is testable
 * everywhere is the decision: a lost picture commits no frame, costs no
 * session, and leaves the player playing. The device actually stopping is
 * [ExactSeekRunOnHardwareTest]'s question.
 */
class LostPictureTest {

    private val frames = AtomicLong(0)
    private val clock = AudioClock(48_000) { frames.get() }

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private fun player(source: ScriptedFrameSource) = VideoPlayer(
        MediaInput.File(Path.of("scripted")), false, false, clock, null, 1, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
    ) { source }

    /**
     * Walks media time forward by [nanos], in steps small enough that every
     * frame comes due in its turn, polling as it goes, and answers the highest
     * pts that reached the screen.
     *
     * A jump rather than a walk is what the first version of these tests did,
     * and it measured nothing at all: a clock that leapt ahead puts the player
     * into a catch-up run, and a catch-up run decodes WITHOUT converting, so
     * the source was never asked for the pixels the test had staged to fail.
     * The step stays under the chase threshold for the same reason.
     *
     * Relative rather than absolute, because a landing re-anchors the clock
     * while the device counter this drives stands still: walking to an absolute
     * media time would step time BACKWARD after a seek and strand the whole
     * queue in the future.
     */
    private fun walkBy(p: VideoPlayer, nanos: Long, stepNanos: Long = 100_000_000L): Long {
        var seen = -1L
        var walked = 0L
        val start = frames.get()
        while (walked < nanos) {
            walked = minOf(nanos, walked + stepNanos)
            frames.set(start + 48_000L * walked / 1_000_000_000L)
            val due = p.positionNanos()
            val until = System.currentTimeMillis() + 500
            while (System.currentTimeMillis() < until) {
                p.acquireFrame()?.let { if (it.ptsNanos > seen) seen = it.ptsNanos }
                if (seen >= due) break
                Thread.sleep(5)
            }
        }
        return seen
    }

    @Test
    fun `a lost picture during playback does not stop the player`() {
        // Frame 3 decodes and refuses its pixels; everything around it is fine.
        val source = ScriptedFrameSource(frameCount = 60, losePicturesAt = setOf(3))
        player(source).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")

            val seen = walkBy(p, 600_000_000L)
            assertEquals(1, source.lostPictures.get(), "the scripted loss must actually have fired")
            assertTrue(
                seen > 300_000_000L,
                "the picture must get past the frame that was lost, saw ${seen}ns, state=${p.state}",
            )
            assertFalse(p.state is VideoPlayer.State.Failed, "a lost frame is not a failed session")
            assertTrue(p.state is VideoPlayer.State.Playing, "state=${p.state}")
        }
    }

    /**
     * The landing is the case that used to be fatal in the field, because it is
     * the one a hand on a scrubber produces over and over. The player has
     * already committed to the frame by then: the position is announced, the
     * sound has been told where to rejoin. Losing the picture must cost the
     * picture and leave all of that standing.
     */
    @Test
    fun `a seek landing that loses its own picture still resolves the seek`() {
        // Keyframes every ten frames, and the one the landing falls on refuses
        // its pixels. The landing is frame 10, at 1000ms.
        val source = ScriptedFrameSource(frameCount = 60, keyframeEvery = 10, losePicturesAt = setOf(10))
        player(source).use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")

            p.seek(1_000_000_000L, exact = true)
            // Waited for the loss itself, not for a state: the player is
            // already Playing when the press is submitted, so asking whether it
            // is Playing synchronises with nothing and the asserts below run
            // before the landing has been attempted at all.
            assertTrue(
                awaitTrue { source.lostPictures.get() == 1 },
                "the landing's own conversion must be the one that failed, losses=${source.lostPictures.get()}",
            )
            assertTrue(
                awaitTrue { p.state is VideoPlayer.State.Playing },
                "the seek must resolve rather than fail the player, state=${p.state}",
            )

            // And the file goes on: the frames after the lost landing arrive.
            val seen = walkBy(p, 400_000_000L)
            assertTrue(
                seen >= 1_100_000_000L,
                "decoding must carry on past a lost landing, saw ${seen}ns, state=${p.state}",
            )
            assertFalse(p.state is VideoPlayer.State.Failed, "state=${p.state}")
        }
    }

    /**
     * A lost picture is published nowhere, so [VideoPlayer.hardwareActive] is
     * the only channel through which a consumer can learn that the session
     * stopped decoding on the device. Read on the way out of a lost conversion
     * rather than left to the next frame, because the lost one may be the last
     * the file has.
     */
    @Test
    fun `the player reports software decode once the source gives the device up`() {
        val source = ScriptedFrameSource(
            frameCount = 60,
            losePicturesAt = setOf(3),
            hardwareUntilFirstLoss = true,
        )
        player(source).use { p ->
            assertTrue(awaitTrue { p.hardwareActive }, "the open must report the device, state=${p.state}")

            walkBy(p, 600_000_000L)
            assertEquals(1, source.lostPictures.get(), "the scripted loss must actually have fired")
            assertFalse(
                p.hardwareActive,
                "the player must report software decode once the picture was lost",
            )
            assertTrue(p.state is VideoPlayer.State.Playing, "and keep playing, state=${p.state}")
        }
    }

    /**
     * Every picture of a lap lost is a lap that produced nothing, whatever the
     * decoder attempted. A looping player must end there rather than turn,
     * because the next lap has nothing to come of either and turning one costs
     * a demuxer restart on a source that cannot seek.
     */
    @Test
    fun `a looping lap whose every picture is lost ends instead of spinning`() {
        val source = ScriptedFrameSource(frameCount = 3, losePicturesAt = setOf(0, 1, 2))
        VideoPlayer(
            MediaInput.File(Path.of("scripted")), true, false, clock, null, 1, null, WhenUnwatched.Freeze, false, 1f, ChannelPreference.Source,
        ) { source }.use { p ->
            assertTrue(
                awaitTrue { p.state is VideoPlayer.State.Ended },
                "a lap with no picture in it must end, state=${p.state}",
            )
            // The wrap is what this guards against: a lap that turns on
            // attempts rather than on pictures restarts forever at full speed.
            assertTrue(source.seekCount.get() <= 1, "the lap must not keep turning, seeks=${source.seekCount.get()}")
        }
    }
}

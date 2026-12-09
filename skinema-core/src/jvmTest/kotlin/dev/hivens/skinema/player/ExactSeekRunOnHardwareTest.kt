package dev.hivens.skinema.player

import dev.hivens.skinema.libav.Fixtures
import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.MediaInput
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * One cell of the matrix that nothing else filled: a RUN of exact seeks on a real device.
 *
 * Both axes were covered apart. `HardwarePlaybackTest` sends one exact seek down the GPU path and
 * checks it lands. `PlayerStormTest` sends hundreds of mixed commands, exact seeks among them, at a
 * player built with the default `HwAccel.OFF`, so every one of them decodes in software. Nothing
 * sent many exact seeks at a player that is decoding on a device, and that pairing is exactly what
 * a consumer measured failing in September 2026 on 0.8.2: a timeline scrubbed by hand died
 * somewhere between the third press and the hundredth, while the same presses asked inexactly ran
 * clean and the same file in software ran clean.
 *
 * What the gap hid is the cheapest kind of defect to have missed. The device occasionally does not
 * finish decoding a surface, roughly one in several hundred frames on the hardware this was
 * measured on, and the download of that surface fails. Treating that as fatal turned a lost frame
 * into a dead player, so the failure rate of a scrub was the failure rate of a GPU times how many
 * frames an exact landing decodes. Measured here at a keyframe a second: dead at press 48 of 100
 * before, and 100 of 100 after, with the device still engaged throughout and one refused surface in
 * the log to show it happened (issue 116).
 *
 * So what this asserts is not that downloads never fail. It is that a run of exact seeks leaves a
 * player that still plays, whether the device held or the session had to move to the CPU, which is
 * the only promise a driver cannot break for us. [LostPictureTest] covers the decision itself
 * without a device. Opt-in with the rest of the hardware suites, since a runner without a GPU would
 * decode this in software and prove nothing.
 */
class ExactSeekRunOnHardwareTest {

    private val dir: Path = Files.createTempDirectory("skinema-exact-seek-run")

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun assumeHwAcceptance() {
        Fixtures.assumeDecodeEnvironment()
        assumeTrue(
            System.getenv("SKINEMA_TEST_HWACCEL") == "1",
            "hardware-decode acceptance is opt-in (SKINEMA_TEST_HWACCEL=1), since a GPU-less CI cannot run it",
        )
    }

    /**
     * Ten seconds at a size a device will take, with a keyframe a second, so an exact landing costs
     * a real decode-forward run and downloads the frames it passes. A tiny fixture with keyframes
     * everywhere would make every exact seek as cheap as an inexact one and prove nothing.
     */
    private fun video(name: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "testsrc2=size=640x480:rate=25", "-t", "10",
        "-pix_fmt", "yuv420p", "-c:v", "libx264", "-preset", "ultrafast", "-crf", "18", "-g", "$KEYFRAME_GAP",
    )

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    @Test
    fun `a hundred exact seeks on the device leave a player that still plays`() = run(exact = true)

    /**
     * The control, and the reason the defect took three months to arrive here: asked this way the
     * same presses never touched it, because an inexact landing converts the keyframe it lands on
     * and decodes nothing on the way, so it passes a fraction of the frames through the device.
     */
    @Test
    fun `a hundred inexact seeks on the device leave a player that still plays`() = run(exact = false)

    private fun run(exact: Boolean) {
        assumeHwAcceptance()
        VideoPlayer(MediaInput.File(video("seek-${if (exact) "exact" else "inexact"}.mp4")), loop = true, hardware = HwAccel.AUTO).use { player ->
            assertTrue(awaitTrue { player.acquireFrame() != null }, "playback must start")
            assumeTrue(
                player.hardwareActive,
                "this fixture decoded in software on this machine, so the run would measure the wrong path",
            )

            val rng = Random(20261209)
            var survived = 0
            var failure: VideoPlayer.State.Failed? = null
            for (press in 1..PRESSES) {
                player.seek(rng.nextLong(0, 9_500) * 1_000_000L, exact = exact)
                // What a hand does: a press, then a moment of watching before the next one.
                repeat(6) {
                    player.acquireFrame()
                    (player.state as? VideoPlayer.State.Failed)?.let { failure = it }
                    Thread.sleep(25)
                }
                if (failure != null) break
                survived = press
            }

            // Printed whatever happens, because the interesting part is not the pass: a run that
            // ends with hardwareActive false survived by moving to the CPU, which is a legitimate
            // outcome and the one worth knowing about when a driver starts refusing surfaces.
            println(
                "[seek-run] exact=$exact survived $survived of $PRESSES, " +
                    "hardwareActive=${player.hardwareActive} (device given up: ${!player.hardwareActive})",
            )
            failure?.let { throw AssertionError("the player died after $survived seeks (exact=$exact) on the device", it.cause) }
            assertEquals(PRESSES, survived, "every press must leave a player that is still alive")

            // Alive is not enough: a player that stopped answering looks alive from outside.
            player.seek(1_000_000_000L, exact = exact)
            player.resume()
            assertTrue(
                awaitTrue { player.state is VideoPlayer.State.Playing },
                "the player must come back to Playing, state=${player.state}",
            )
            var frames = 0
            val until = System.currentTimeMillis() + 1_500
            while (System.currentTimeMillis() < until) {
                if (player.acquireFrame() != null) frames++
                Thread.sleep(5)
            }
            assertTrue(frames > 5, "the picture must flow after the run, saw $frames frames")
        }
    }

    private companion object {
        /** The range the failure was measured in: between the third press and the hundredth. */
        const val PRESSES = 100

        /**
         * Frames between keyframes in the fixture, which is what sets how many frames an exact
         * landing decodes and throws away. Overridable because the press count the player dies at
         * is only meaningful next to it: if the ceiling is in decoded device frames rather than in
         * seeks, a denser fixture survives proportionally more presses and a sparser one fewer.
         * Run with SKINEMA_DEBUG_SEEK=1 to get the per-landing `decoded=` counts to sum.
         */
        val KEYFRAME_GAP: Int = System.getenv("SKINEMA_PROBE_KEYFRAME_GAP")?.toIntOrNull() ?: 25
    }
}

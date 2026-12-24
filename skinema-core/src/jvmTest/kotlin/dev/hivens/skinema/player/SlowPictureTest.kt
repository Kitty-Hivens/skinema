package dev.hivens.skinema.player

import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.core.PlaybackClock
import dev.hivens.skinema.libav.MediaInput
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A machine that decodes in time and cannot turn every frame into a picture:
 * a GPU whose frames take longer to download and convert than they last.
 */
class SlowPictureTest {

    /**
     * Fifty frames a second, and a picture that takes 50 ms to make. One frame
     * in three or four can be shown, and each of those in its own time. Shown
     * late instead, they fall a quarter of a second behind within half a
     * second and stay there.
     */
    @Test
    fun `pictures that cannot all be made are shown on time, not all late`() {
        val period = 20_000_000L
        val source = ScriptedFrameSource(frameCount = 400, periodNanos = period, convertMillis = 50)
        VideoPlayer(
            MediaInput.File(Path.of("scripted")), false, false, PlaybackClock(), null, 1, null, WhenUnwatched.KeepTime, false, 1f, ChannelPreference.Source,
        ) { source }.use { p ->
            val settled = System.nanoTime() + 1_500_000_000L
            val until = settled + 1_500_000_000L
            val late = mutableListOf<Long>()
            while (System.nanoTime() < until) {
                val frame = p.acquireFrame()
                if (frame != null && System.nanoTime() >= settled) late += (p.positionNanos() - frame.ptsNanos) / 1_000_000
                Thread.sleep(1)
            }
            assertTrue(late.size >= 10, "pictures must keep coming, ${late.size} did in a second and a half")
            val onTime = late.count { it < 100 }
            assertTrue(onTime * 5 >= late.size * 4, "most pictures must be near their time, and they were this late, in ms: $late")
        }
    }
}

package dev.hivens.skinema.player

import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.core.MediaClock
import dev.hivens.skinema.libav.MediaInput
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A player whose clock gets ahead of what it can show: a machine that decodes
 * in time and cannot turn every frame into a picture, or a file played faster
 * than that. Time here is the test's own, moved a stride at a time.
 */
class SlowPictureTest {

    /** A clock that stands where it is put. */
    private class HandClock : MediaClock {
        private val now = AtomicLong(0)

        @Volatile
        override var isPaused = true
            private set

        override fun start(atMediaNanos: Long) {
            now.set(atMediaNanos)
            isPaused = false
        }

        override fun pause() {
            isPaused = true
        }

        override fun resume() {
            isPaused = false
        }

        override fun seek(mediaNanos: Long) = now.set(mediaNanos)

        override fun mediaNanos(): Long = now.get()

        fun advance(nanos: Long) {
            now.addAndGet(nanos)
        }
    }

    private fun awaitTrue(deadlineMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(5)
        }
        return condition()
    }

    /**
     * Time moves three and a half frames at a stride. Each stride leaves one
     * frame more than a frame late, one that is still within its own time, and
     * one that is early. Made into pictures all the same, the late ones are a
     * quarter of everything shown, and each of them goes up after the frame
     * that should have replaced it was due.
     */
    @Test
    fun `a frame that would go up after its successor is due is not made into a picture`() {
        val period = 20_000_000L
        val clock = HandClock()
        val lateAtPicture = Collections.synchronizedList(mutableListOf<Long>())
        val source = ScriptedFrameSource(
            frameCount = 400,
            periodNanos = period,
            onConvert = { index -> lateAtPicture += clock.mediaNanos() - index * period },
        )
        VideoPlayer(
            MediaInput.File(Path.of("scripted")), false, false, clock, null, 1, null, WhenUnwatched.KeepTime, false, 1f, ChannelPreference.Source,
        ) { source }.use { p ->
            assertTrue(awaitTrue { p.acquireFrame() != null }, "playback must start")
            // The clock is started behind the first picture, and a stride taken
            // before that would be taken back.
            assertTrue(awaitTrue { p.state is VideoPlayer.State.Playing }, "state=${p.state}")
            repeat(30) {
                clock.advance(period * 7 / 2)
                val firstNotDue = (clock.mediaNanos() / period).toInt() + 1
                assertTrue(
                    awaitTrue { source.maxStartedIndex.get() >= firstNotDue },
                    "the player must get as far as frame $firstNotDue, and is at ${source.maxStartedIndex.get()}",
                )
                p.acquireFrame()
            }
        }
        // The first two have no frame before them to give a period.
        val judged = lateAtPicture.drop(2)
        assertTrue(judged.size >= 30, "a picture must be made at every stride, ${judged.size} were in thirty")
        // Not none: a machine that stalls between two pictures for longer than
        // the guard waits is owed one whatever its time.
        val late = judged.count { it > period }
        assertTrue(late * 10 <= judged.size, "$late of ${judged.size} pictures were made more than a frame late, in ms: ${judged.map { it / 1_000_000 }}")
    }
}

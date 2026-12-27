package dev.hivens.skinema.libav

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Where a file's times start over and what its parts are placed by, with packets made up by hand. */
class StretchWalkTest {

    private val ms = 1_000_000L

    private fun picture(at: Long, pos: Long, shown: Long = at) = PacketTime(0, steady = true, sound = false, at * ms, shown * ms, 40 * ms, pos)
    private fun sound(at: Long, pos: Long) = PacketTime(1, steady = true, sound = true, at * ms, at * ms, 20 * ms, pos)
    private fun words(at: Long, pos: Long) = PacketTime(2, steady = false, sound = false, at * ms, at * ms, 0L, pos)

    /** Places [packets] in turn and answers with when each is shown on the timeline, in milliseconds. */
    private fun StretchWalk.play(vararg packets: PacketTime): List<Long> = packets.mapIndexed { i, packet ->
        val stretch = stretchOf(packet) ?: run {
            startOver(packet, packets.drop(i + 1))
            assertNotNull(stretchOf(packet), "nothing was settled at the byte ${packet.pos}")
        }
        (packet.shownAt + stretch.offsetNanos) / ms
    }

    @Test
    fun `times that rise are left alone`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(picture(0, 0), sound(0, 10), picture(40, 20), sound(20, 30), words(9_000, 35), picture(80, 40))
        assertEquals(listOf(0L, 0L, 40L, 20L, 9_000L, 80L), times)
        assertEquals(false, stretches.startsOver)
        assertNull(stretches.reachedNanos)
    }

    /** Sound lies between two pictures by a second or two in some files, and a picture stands still for longer in others. */
    @Test
    fun `streams far apart and pictures seconds apart are no seam`() {
        val stretches = Stretches()
        StretchWalk(stretches).play(picture(0, 0), picture(5_000, 10), sound(0, 20), sound(20, 30), picture(14_000, 40), sound(4_100, 50))
        assertEquals(false, stretches.startsOver)
    }

    /** A caption may be read a minute ahead of the picture it belongs to, or long after. */
    @Test
    fun `words say nothing of the clock`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(picture(0, 0), words(60_000, 10), picture(40, 20), words(20, 30), picture(80, 40))
        assertEquals(listOf(0L, 60_000L, 40L, 20L, 80L), times)
        assertEquals(false, stretches.startsOver)
    }

    /**
     * The last sound of the old part is still to come when the picture has
     * started over. It is not the sound of the new part, and that one goes on
     * from where it ends.
     */
    @Test
    fun `a sound from before the seam that comes late is counted as the end of it`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(
            picture(400, 0), sound(400, 10), picture(440, 20), sound(420, 30),
            picture(10, 100), sound(440, 90), sound(460, 95), sound(0, 110), picture(50, 120), sound(20, 130),
        )
        assertEquals(listOf(490L, 440L, 460L, 480L, 530L, 500L), times.takeLast(6))
        assertEquals(2, stretches.all.size)
    }

    @Test
    fun `times that fall start a stretch placed by the sound`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(
            picture(1_000, 0), sound(1_000, 10), picture(1_040, 20), sound(1_020, 30), sound(1_040, 40), sound(1_060, 45), sound(1_080, 46),
            picture(30, 100), sound(0, 110), picture(70, 120), sound(20, 130),
        )
        assertEquals(listOf(1_130L, 1_100L, 1_170L, 1_120L), times.takeLast(4))
        assertTrue(stretches.startsOver)
        assertEquals(1_210L * ms, stretches.reachedNanos)
    }

    /** A sound that was over long before the picture says nothing of where the picture ended. */
    @Test
    fun `a sound long over does not place the next stretch`() {
        val times = StretchWalk(Stretches()).play(
            picture(1_000, 0), sound(1_000, 10), picture(2_000, 20), picture(3_000, 30),
            picture(0, 100), sound(0, 110),
        )
        assertEquals(listOf(3_040L, 3_040L), times.takeLast(2))
    }

    @Test
    fun `without a sound the picture goes on from itself`() {
        val times = StretchWalk(Stretches()).play(
            picture(1_000, 0, shown = 1_080), picture(1_040, 10, shown = 1_120), picture(1_080, 20, shown = 1_160),
            picture(0, 100, shown = 80), picture(40, 110, shown = 120),
        )
        assertEquals(listOf(1_200L, 1_240L), times.takeLast(2))
    }

    /** What FFmpeg makes of a clock that starts over far below: it adds what the clock's bits hold. */
    @Test
    fun `a leap of hours is a seam as well`() {
        val day = 26 * 3_600_000L
        val times = StretchWalk(Stretches()).play(picture(0, 0), picture(40, 10), picture(day, 100), picture(day + 40, 110))
        assertEquals(listOf(0L, 40L, 80L, 120L), times)
    }

    /** A packet is found when it ends. The last picture before the seam may come after the first sound past it. */
    @Test
    fun `a packet from before the seam keeps its place when it comes late`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(
            picture(1_000, 0), sound(1_000, 10), sound(1_020, 30), sound(1_040, 40), sound(1_060, 50),
            sound(0, 110), picture(1_040, 45), picture(10, 120), sound(20, 130),
        )
        assertEquals(listOf(1_080L, 1_040L, 1_090L, 1_100L), times.takeLast(4))
        assertEquals(2, stretches.all.size)
    }

    /** And one that starts a little before the packet the seam was found by belongs past it. */
    @Test
    fun `a packet that starts just before the one a seam was found by belongs past it`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(
            picture(1_000, 0), sound(1_000, 10), picture(1_040, 20), sound(1_020, 30), sound(1_040, 40), sound(1_060, 50),
            sound(0, 110), picture(10, 100), sound(20, 130), picture(50, 140),
        )
        assertEquals(listOf(1_080L, 1_090L, 1_100L, 1_130L), times.takeLast(4))
        assertEquals(2, stretches.all.size)
        assertEquals(100L, stretches.all.last().from)
    }

    @Test
    fun `every reader of a file places a stretch alike, whoever comes first`() {
        val stretches = Stretches()
        val file = arrayOf(
            picture(1_000, 0), sound(1_000, 10), picture(1_040, 20), sound(1_020, 30), sound(1_040, 40), sound(1_060, 50),
            picture(30, 100), sound(0, 110), picture(70, 120), sound(20, 130),
        )
        val first = StretchWalk(stretches).play(*file)
        val settled = stretches.all
        assertEquals(first, StretchWalk(stretches).play(*file))
        assertSame(settled, stretches.all)
        // One that starts in the middle, as after a seek, has only the byte to go by.
        assertEquals(first.takeLast(3), StretchWalk(stretches).play(*file.takeLast(3).toTypedArray()))
    }

    @Test
    fun `a stretch found between two known ones moves what comes after it`() {
        val stretches = Stretches()
        val first = stretches.all.single()
        assertTrue(stretches.split(first, null, from = 1_000, offsetNanos = 100, beginsNanos = 100))
        val last = stretches.all.last()
        stretches.reach(130)
        assertEquals(false, stretches.split(first, null, from = 500, offsetNanos = 50, beginsNanos = 50), "somebody else was there first")
        assertTrue(stretches.split(first, last, from = 500, offsetNanos = 50, beginsNanos = 40))
        assertEquals(listOf(0L, 50L, 150L), stretches.all.map { it.offsetNanos })
        assertEquals(listOf(40L, 150L), stretches.all.drop(1).map { it.beginsNanos })
        assertEquals(500L, stretches.at(999).from)
        assertEquals(1_000L, stretches.showing(150).from)
        assertEquals(180L, stretches.reachedNanos, "what was read is in the last one, and moves with it")
        // Found past everything read so far, a seam moves nothing.
        assertTrue(stretches.split(stretches.all.last(), null, from = 2_000, offsetNanos = 300, beginsNanos = 200))
        assertEquals(180L, stretches.reachedNanos)
    }
}

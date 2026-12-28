package dev.hivens.skinema.libav

import kotlin.test.Test
import kotlin.test.assertEquals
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
        (packet.shownAt + stretchOf(packet, packets.asSequence().drop(i + 1)).offsetNanos) / ms
    }

    @Test
    fun `times that rise are left alone`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(picture(0, 0), sound(0, 10), picture(40, 20), sound(20, 30), words(9_000, 35), picture(80, 40))
        assertEquals(listOf(0L, 0L, 40L, 20L, 9_000L, 80L), times)
        assertEquals(false, stretches.startsOver)
        assertNull(stretches.reachedNanos)
    }

    /** All of these are in files with one clock, and 0.10.2 played them as they are. */
    @Test
    fun `odd times of a good file are no seam`() {
        fun assertLeftAlone(what: String, vararg packets: PacketTime) {
            val stretches = Stretches()
            assertEquals(packets.map { it.shownAt / ms }, StretchWalk(stretches).play(*packets), what)
            assertEquals(false, stretches.startsOver, what)
        }
        assertLeftAlone("streams far apart", picture(0, 0), picture(5_000, 10), sound(0, 20), sound(20, 30), picture(14_000, 40), sound(4_100, 50))
        assertLeftAlone(
            "a sound that is over, but for its last packet at the end of the file",
            picture(0, 0), sound(0, 10), picture(40, 20), sound(20, 30), picture(80, 40), picture(16_000, 50), sound(16_020, 60), picture(16_040, 70),
        )
        assertLeftAlone("a picture every quarter of an hour", picture(0, 0), picture(900_000, 10), picture(1_800_000, 20), picture(2_700_000, 30))
        assertLeftAlone("pictures out of order after a seek", picture(1_000, 0), picture(880, 10), picture(920, 20), picture(1_040, 30))
        assertLeftAlone("a header that states half a second a picture", *Array(20) { PacketTime(0, true, false, it * 40 * ms, it * 40 * ms, 500 * ms, it * 10L) })
        assertLeftAlone("a picture alone with five minutes missing", picture(0, 0), picture(40, 10), picture(300_000, 20), picture(300_040, 30), picture(300_080, 40))
        // Two programs with clocks of their own, a day apart.
        assertLeftAlone("two programs", picture(0, 0), sound(80_000_000, 10), picture(40, 20), sound(80_000_020, 30), picture(80, 40))
    }

    @Test
    fun `one bad time is not a seam, whichever way it is bad`() {
        for (bad in listOf(0L, 5_000L, 90_000L, 90_000_000L)) {
            val stretches = Stretches()
            val times = StretchWalk(stretches).play(
                picture(2_000, 0), sound(2_000, 10), picture(2_040, 20), picture(bad, 30), sound(2_020, 40), picture(2_120, 50), sound(2_040, 60), picture(2_160, 70),
            )
            assertEquals(listOf(2_000L, 2_000L, 2_040L, bad, 2_020L, 2_120L, 2_040L, 2_160L), times)
            assertEquals(false, stretches.startsOver, "a picture at $bad")
        }
    }

    /** With nobody else to ask, the packet after it is what tells. */
    @Test
    fun `one bad time in a picture alone is not a seam either`() {
        for (bad in listOf(0L, 1_200L, 5_000L, 90_000L, 90_000_000L)) {
            val stretches = Stretches()
            val times = StretchWalk(stretches).play(
                picture(2_000, 0), picture(2_040, 10), picture(bad, 20), picture(2_120, 30), picture(2_160, 40),
                picture(0, 100), picture(40, 110),
            )
            assertEquals(listOf(2_000L, 2_040L, bad, 2_120L, 2_160L, 2_200L, 2_240L), times, "and a seam behind it is where it was")
            assertEquals(2, stretches.all.size)
        }
    }

    /** The file is as long as what is in it, and not as the one time that is wrong. */
    @Test
    fun `a bad time does not make a joined file longer`() {
        val stretches = Stretches()
        StretchWalk(stretches).play(
            picture(2_000, 0), picture(2_040, 10), picture(0, 100), picture(40, 110), picture(90_000_000, 120), picture(120, 130), picture(160, 140),
        )
        assertEquals(2_280L * ms, stretches.reachedNanos)
    }

    @Test
    fun `a stretch goes on from the last picture by how far pictures are apart, whatever the header says`() {
        fun lying(at: Long, pos: Long) = PacketTime(0, true, false, at * ms, at * ms, 500 * ms, pos)
        val times = StretchWalk(Stretches()).play(lying(2_000, 0), lying(2_040, 10), lying(2_080, 20), lying(0, 100), lying(40, 110))
        assertEquals(listOf(2_120L, 2_160L), times.takeLast(2))
    }

    /** A clock that starts over does so for everything there is. */
    @Test
    fun `a stream that jumps alone is no seam`() {
        val stretches = Stretches()
        StretchWalk(stretches).play(
            picture(2_000, 0), sound(2_000, 10), picture(2_040, 20), sound(2_020, 30),
            picture(0, 40), sound(2_040, 50), picture(40, 60), sound(2_060, 70),
        )
        assertEquals(false, stretches.startsOver)
    }

    /** Whether pictures a minute apart are all there is or a clock was set ahead cannot be told from them alone. */
    @Test
    fun `a leap of minutes is a seam where the sound leaps along, and not in a file whose timeline was shown`() {
        val packets = arrayOf(
            picture(0, 0), sound(0, 10), picture(40, 20), sound(20, 30), sound(40, 35), sound(60, 36),
            picture(600_000, 40), sound(600_000, 50), picture(600_040, 60),
        )
        assertEquals(listOf(80L, 80L, 120L), StretchWalk(Stretches()).play(*packets).takeLast(3))
        val looked = Stretches().also { it.surveyOnce {} }
        assertEquals(600_000L, StretchWalk(looked).play(*packets)[6])
        assertEquals(false, looked.startsOver)
    }

    /** Parts made alike all start at the same time, so the time does not say which of them a packet is in. */
    @Test
    fun `a seam found ahead of a known one starts a stretch of its own`() {
        val stretches = Stretches()
        fun part(at: Long, last: Long) = Array(((last - 1_000) / 40 + 1).toInt()) { picture(1_000 + it * 40L, at + it) }
        val first = part(0, 2_000)
        val third = part(200, 4_000)
        // A reader that came past the second part by a seek, and knows the third.
        StretchWalk(stretches).play(*first, *third)
        val times = StretchWalk(stretches).play(*first, *part(100, 3_000), *third)
        assertEquals(3, stretches.all.size)
        assertTrue(times.zipWithNext().all { (a, b) -> b > a }, "$times")
        assertEquals(listOf(Long.MIN_VALUE, 100L, 200L), stretches.all.map { it.from })
        assertTrue(times.zipWithNext { a, b -> b - a }.all { it == 40L }, "each goes on from the end of the one before: $times")
    }

    /** What a camera has not sent yet cannot be waited for without the picture standing still. */
    @Test
    fun `no more is read ahead than it takes to tell`() {
        fun taken(before: List<PacketTime>, first: PacketTime, behind: List<PacketTime>): Int {
            val walk = StretchWalk(Stretches())
            before.forEach { walk.stretchOf(it, emptySequence()) }
            var taken = 0
            walk.stretchOf(first, behind.asSequence().onEach { taken++ })
            return taken
        }
        val pictures = List(200) { picture(it * 40L, 1_000L + it * 10) }
        assertEquals(1, taken(listOf(picture(9_000, 0), picture(9_040, 10)), pictures[0], pictures.drop(1)), "a picture alone")
        val heard = listOf(picture(9_000, 0), sound(9_000, 5), picture(9_040, 10))
        assertEquals(2, taken(heard, pictures[0], listOf(pictures[1], sound(0, 1_015)) + pictures.drop(2)), "with a sound")
        assertEquals(51, taken(heard, pictures[0], pictures.drop(1)), "with a sound that ended there, two seconds")
    }

    /** Two readers come to one seam at a time. The slower one takes what it finds settled. */
    @Test
    fun `a seam another reader settles meanwhile is settled once`() {
        val stretches = Stretches()
        val before = arrayOf(picture(1_000, 0), sound(1_000, 10), picture(1_040, 20), sound(1_020, 30))
        val past = arrayOf(picture(0, 100), sound(0, 110), picture(40, 120), sound(20, 130))
        val slow = StretchWalk(stretches)
        slow.play(*before)
        var met = false
        val behind = sequence {
            for (packet in past.drop(1)) {
                if (!met) StretchWalk(stretches).play(*before, *past)
                met = true
                yield(packet)
            }
        }
        val placed = slow.stretchOf(past[0], behind)
        assertEquals(2, stretches.all.size)
        assertSame(stretches.all.last(), placed)
    }

    /** A caption may be read a minute ahead of the picture it belongs to, or long after. */
    @Test
    fun `words say nothing of the clock`() {
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(picture(0, 0), words(60_000, 10), picture(40, 20), words(20, 30), picture(80, 40))
        assertEquals(listOf(0L, 60_000L, 40L, 20L, 80L), times)
        assertEquals(false, stretches.startsOver)
        // At the end of a file there is no picture left to say otherwise.
        assertEquals(listOf(0L, 40L, 60_000L, 20L, 40L), StretchWalk(stretches).play(picture(0, 0), picture(40, 10), words(60_000, 20), words(20, 30), words(40, 40)))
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
            picture(1_400, 0), sound(1_400, 10), picture(1_440, 20), sound(1_420, 30),
            picture(10, 100), sound(1_440, 90), sound(1_460, 95), sound(0, 110), picture(50, 120), sound(20, 130),
        )
        assertEquals(listOf(1_490L, 1_440L, 1_460L, 1_480L, 1_530L, 1_500L), times.takeLast(6))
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
            picture(1_000, 0), sound(1_000, 10), picture(2_960, 20), picture(3_000, 30),
            picture(0, 100), sound(0, 110), picture(40, 120),
        )
        assertEquals(listOf(3_040L, 3_040L, 3_080L), times.takeLast(3))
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
        assertTrue(stretches.split(first, null, Stretch(1_000, offsetNanos = 100, beginsNanos = 100)))
        val last = stretches.all.last()
        stretches.reach(130, 1_010)
        assertEquals(false, stretches.split(first, null, Stretch(500, offsetNanos = 50, beginsNanos = 50)), "somebody else was there first")
        assertTrue(stretches.split(first, last, Stretch(500, offsetNanos = 50, beginsNanos = 40)))
        assertEquals(listOf(0L, 50L, 150L), stretches.all.map { it.offsetNanos })
        assertEquals(listOf(40L, 150L), stretches.all.drop(1).map { it.beginsNanos })
        assertEquals(1_000L, stretches.showing(150).from)
        assertEquals(180L, stretches.reachedNanos, "what was read is in the last one, and moves with it")
        // Found past everything read so far, a seam moves nothing.
        assertTrue(stretches.split(stretches.all.last(), null, Stretch(2_000, offsetNanos = 300, beginsNanos = 200)))
        assertEquals(180L, stretches.reachedNanos)
    }

    /** A sound that was over in no time says little of the clock by falling, and all by being where the new one is. */
    @Test
    fun `a stream that did not fall far is where the new clock has it`() {
        val stretches = Stretches()
        val pictures = Array(150) { picture(it * 40L, it * 10L) }
        val times = StretchWalk(stretches).play(sound(0, 1), sound(20, 2), *pictures, picture(0, 5_000), sound(0, 5_010), picture(40, 5_020), sound(20, 5_030))
        assertEquals(2, stretches.all.size)
        assertEquals(listOf(6_000L, 6_000L, 6_040L, 6_020L), times.takeLast(4))
    }

    @Test
    fun `parts of a fifth of a second are parts, where the sound says so too`() {
        val parts = (0 until 5).flatMap { p ->
            (0 until 5).flatMap { listOf(picture(it * 40L, p * 1_000L + it * 20), sound(it * 40L, p * 1_000L + it * 20 + 10), sound(it * 40L + 20, p * 1_000L + it * 20 + 15)) }
        }
        val stretches = Stretches()
        val times = StretchWalk(stretches).play(*parts.toTypedArray())
        assertEquals(5, stretches.all.size)
        assertEquals((0 until 25).map { it * 40L }, times.filterIndexed { i, _ -> i % 3 == 0 })
        // A picture alone may have been guessed wrong after a seek.
        val alone = Stretches()
        StretchWalk(alone).play(*parts.filter { !it.sound }.toTypedArray())
        assertEquals(1, alone.all.size)
    }

    /** The picture is sent ahead of its sound, so a clock started over shows in it first. */
    @Test
    fun `a clock that starts over at a moment takes each stream at its own byte`() {
        val stretches = Stretches()
        val before = (0 until 50).flatMap { listOf(picture(it * 40L + 800, it * 100L), sound(it * 40L, it * 100L + 10), sound(it * 40L + 20, it * 100L + 20)) }
        // The clock goes from three seconds to zero. The picture gets there 800 ms before the sound.
        val over = (0 until 75).flatMap {
            val clock = it * 40L
            val heard = clock + 2_000 - if (clock >= 800) 2_800 else 0
            listOf(picture(clock, 5_000L + it * 100L), sound(heard, 5_010L + it * 100L), sound(heard + 20, 5_020L + it * 100L))
        }
        val times = StretchWalk(stretches).play(*(before + over).toTypedArray())
        assertEquals(2, stretches.all.size)
        val pictures = times.filterIndexed { i, _ -> i % 3 == 0 }
        val sounds = times.filterIndexed { i, _ -> i % 3 != 0 }
        assertTrue(pictures.zipWithNext { a, b -> b - a }.all { it == 40L }, "$pictures")
        assertTrue(sounds.zipWithNext { a, b -> b - a }.all { it == 20L }, "$sounds")
    }

    /** A camera at a gate. */
    @Test
    fun `a picture a second starts over like any other`() {
        val parts = (0 until 3).flatMap { p -> (0 until 20).map { picture(it * 1_000L, p * 1_000L + it * 10) } }
        val stretches = Stretches()
        assertEquals((0 until 60).map { it * 1_000L }.size, StretchWalk(stretches).play(*parts.toTypedArray()).distinct().size)
        assertEquals(3, stretches.all.size)
    }

    /** Its going away and its coming back are both jumps, and coming back it meets the others, which are on the clock they always were. */
    @Test
    fun `a sound that goes astray for a while and comes back starts nothing`() {
        for ((off, looked) in listOf(1_491_000L, -1_500L, 1_456L, 46_000L, 93_000L).flatMap { listOf(it to false, it to true) }) {
            val stretches = Stretches().also { if (looked) it.surveyOnce {} }
            val packets = (0 until 100).flatMap {
                val sound = 2_000 + it * 40L + if (it in 20..29) off else 0
                listOf(picture(2_000 + it * 40L, it * 100L), sound(sound, it * 100L + 10), sound(sound + 20, it * 100L + 20))
            }
            assertEquals(packets.map { it.shownAt / ms }, StretchWalk(stretches).play(*packets.toTypedArray()), "off by $off, looked over: $looked")
            assertEquals(false, stretches.startsOver, "off by $off, looked over: $looked")
        }
    }

    /** Nothing is known then of the clock it was on, but the picture is, and goes on as it did. */
    @Test
    fun `a sound that was astray where a seek landed comes back and starts nothing`() {
        for (off in listOf(745_000L, -40_000L, 5_000L)) {
            val stretches = Stretches().also { it.surveyOnce {} }
            val packets = (0 until 100).flatMap {
                val sound = 60_000 + it * 40L + if (it < 10) off else 0
                listOf(picture(60_000 + it * 40L, it * 100L), sound(sound, it * 100L + 10), sound(sound + 20, it * 100L + 20))
            }
            assertEquals(packets.map { it.shownAt / ms }, StretchWalk(stretches).play(*packets.toTypedArray()), "off by $off")
            assertEquals(false, stretches.startsOver, "off by $off")
        }
    }

    /** Each damaged by itself, so they go to different places. */
    @Test
    fun `streams that jump to different times are on no new clock`() {
        val stretches = Stretches()
        StretchWalk(stretches).play(
            picture(9_000, 0), sound(9_000, 10), picture(9_040, 20), sound(9_020, 30),
            sound(47_731_000, 40), sound(47_731_020, 50), picture(754_000, 60), picture(754_040, 70), sound(47_731_040, 80), picture(754_080, 90),
        )
        assertEquals(false, stretches.startsOver)
        val slightly = Stretches()
        StretchWalk(slightly).play(
            picture(4_500, 0), sound(4_418, 10), sound(4_086, 20), picture(3_163, 30), sound(4_106, 40), picture(4_580, 50),
        )
        assertEquals(false, slightly.startsOver)
    }

    @Test
    fun `two bad times close together are no seam`() {
        val stretches = Stretches()
        val bad = 3_355_000L
        val times = StretchWalk(stretches).play(
            picture(2_000, 0), sound(2_000, 10), picture(2_040, 20), sound(bad, 30), sound(bad + 20, 40), sound(2 * bad, 50), sound(2 * bad + 20, 60),
            picture(2_080, 70), sound(2_100, 80), picture(2_120, 90), sound(2_120, 100),
        )
        assertEquals(false, stretches.startsOver)
        assertEquals(listOf(2_080L, 2_100L, 2_120L, 2_120L), times.takeLast(4))
    }
}

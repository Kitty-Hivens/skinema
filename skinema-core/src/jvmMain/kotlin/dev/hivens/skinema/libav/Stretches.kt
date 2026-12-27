package dev.hivens.skinema.libav

import kotlin.math.abs

/**
 * A run of a file whose times rise together. [from] is the byte it starts at,
 * [offsetNanos] what its times take to go on from the run before it, and
 * [beginsNanos] when it starts on the timeline of the whole file.
 */
internal class Stretch(val from: Long, val offsetNanos: Long, val beginsNanos: Long)

/**
 * The stretches of one input, shared by everything that reads it. The picture,
 * the sound and the subtitles each have a demuxer of their own and come to a
 * seam at different moments, and a seek goes back over one: whoever is there
 * first settles where the times go on, and the rest find it by the byte.
 */
internal class Stretches {

    /** In the order of the file, never empty. */
    @Volatile
    var all: List<Stretch> = listOf(Stretch(Long.MIN_VALUE, 0L, Long.MIN_VALUE))
        private set

    /** How far anybody has read a file whose times start over: to its end, where it was surveyed. */
    @Volatile
    var reachedNanos: Long? = null
        private set

    private var surveyed = false

    /** Runs [survey] for the first reader that asks, and has the others wait for what it finds. */
    @Synchronized
    fun surveyOnce(survey: () -> Unit) {
        if (surveyed) return
        surveyed = true
        survey()
    }

    /** Whether the times start over anywhere, as far as anybody has read. */
    val startsOver: Boolean get() = all.size > 1

    fun at(pos: Long): Stretch = all.last { it.from <= pos }

    fun after(stretch: Stretch): Stretch? = all.let { it.getOrNull(it.indexOf(stretch) + 1) }

    /** The stretch shown at [nanos] of the timeline. */
    fun showing(nanos: Long): Stretch = all.last { it.beginsNanos <= nanos }

    /**
     * Splits [stretch] at the byte [from]. False when somebody else was there
     * between the look and the split, and then there is something new to look
     * at. What follows was placed by the end of [stretch] and moves with it.
     */
    @Synchronized
    fun split(stretch: Stretch, following: Stretch?, from: Long, offsetNanos: Long, beginsNanos: Long): Boolean {
        val now = all
        val index = now.indexOf(stretch)
        if (index < 0 || now.getOrNull(index + 1) !== following) return false
        val moved = offsetNanos - stretch.offsetNanos
        all = now.take(index + 1) + Stretch(from, offsetNanos, beginsNanos) +
            now.drop(index + 1).map { Stretch(it.from, it.offsetNanos + moved, it.beginsNanos + moved) }
        // Only where it is in one of those: whoever finds a seam has read up to it.
        if (following != null) reachedNanos = reachedNanos?.let { if (it >= following.beginsNanos) it + moved else it }
        return true
    }

    fun reach(nanos: Long) {
        if (nanos <= (reachedNanos ?: Long.MIN_VALUE)) return
        synchronized(this) { reachedNanos = maxOf(nanos, reachedNanos ?: nanos) }
    }

    /** Has [stretch] start at [from], where a packet of it was found ahead of the one it was found by. */
    @Synchronized
    fun startEarlier(stretch: Stretch, from: Long) {
        all = all.map { if (it === stretch && from < it.from) Stretch(from, it.offsetNanos, it.beginsNanos) else it }
    }
}

/** What placing a packet goes by. Times in nanoseconds, as the file has them. */
internal class PacketTime(
    val stream: Int,
    /** Of a picture or a sound. Anything else comes seconds apart and says nothing about the clock. */
    val steady: Boolean,
    val sound: Boolean,
    val decodedAt: Long,
    val shownAt: Long,
    val lasts: Long,
    val pos: Long,
)

/**
 * One reader's way through the [Stretches]: holds each packet against the ones
 * before it and says which stretch it is in.
 *
 * Times start over in a stream where they fall, or leap further than
 * [LEAP_NANOS]. The leap is there for FFmpeg: a clock that starts over far
 * below where it was looks to it like one that ran out of bits, and it adds
 * what the bits hold, which for a transport stream is twenty six hours. Both
 * bounds are those of FFmpeg's own command line tool.
 */
internal class StretchWalk(private val stretches: Stretches) {

    /** Where a stream stands: the stretch its last packet was in, when the next is due and when what it had ends. */
    private class Progress(val stretch: Stretch, val dueNanos: Long, val endNanos: Long)

    private val streams = HashMap<Int, Progress>()

    /** Forgets where the streams stood: the demuxer is somewhere else now. */
    fun moved() = streams.clear()

    /** The stretch [packet] is in, or null where the times start over with it. */
    fun stretchOf(packet: PacketTime): Stretch? {
        val here = stretches.at(packet.pos)
        if (!packet.steady) return here
        val before = streams[packet.stream]
        // The seam was settled already, by another reader or on another lap.
        val stretch = if (before != null && before.stretch !== here && before.stretch.from != here.from) here else goesOnIn(packet, here)
        if (stretch != null) note(packet, stretch)
        return stretch
    }

    /** Whether [packet] follows from what was read so far, at the offset of [here]. */
    private fun follows(packet: PacketTime, here: Stretch): Boolean {
        val due = streams[packet.stream]?.dueNanos
        val front = streams.values.maxOfOrNull { it.dueNanos } ?: return true
        val at = packet.decodedAt + here.offsetNanos
        val fell = if (due != null) at < due - FALL_NANOS else at < front - LEAP_NANOS
        return !fell && at <= front + LEAP_NANOS
    }

    private fun goesOnIn(packet: PacketTime, here: Stretch): Stretch? {
        if (follows(packet, here)) return here
        // Packets are found in the order they end and not the order they
        // start, so one that starts a little before the seam comes after it.
        val next = stretches.after(here) ?: return null
        if (abs(packet.decodedAt + next.offsetNanos - next.beginsNanos) > OVERLAP_NANOS) return null
        stretches.startEarlier(next, packet.pos)
        return stretches.at(packet.pos)
    }

    /**
     * Whether [packet], read after [first], is of the stretch [first] starts.
     * Its byte says so where that is behind the seam. Ahead of the seam it is
     * told by whether it goes on from what came before: the last packet of the
     * old stretch is there, and so is one of the new that ended later.
     */
    private fun isPast(first: PacketTime, packet: PacketTime): Boolean =
        packet.pos >= first.pos || !follows(packet, stretches.at(packet.pos))

    /** Whether [packet], read after [first], is the sound the stretch [first] starts is placed by. */
    fun places(first: PacketTime, packet: PacketTime): Boolean =
        packet.sound && isPast(first, packet) && abs(packet.decodedAt - first.decodedAt) < OVERLAP_NANOS

    /**
     * Starts a stretch at [first], a packet [stretchOf] had no answer for.
     * [behind] is what was read after it, up to the first sound of the new
     * stretch where there is one.
     *
     * The sound decides, because it is played without a look at its times and
     * everything else is shown by it: a stretch placed by the picture would
     * leave the two apart by what one outlasts the other, and by as much again
     * at every seam. Where a sound is long over when the picture ends, or there
     * is none, whatever ends last decides.
     */
    fun startOver(first: PacketTime, behind: List<PacketTime>) {
        val here = stretches.at(first.pos)
        val following = stretches.after(here)
        val ends = HashMap<Int, Long>()
        for ((stream, progress) in streams) ends[stream] = progress.endNanos
        // The rest of the old stretch, handed out by the demuxer after the seam.
        for (late in behind) {
            if (late.steady && !isPast(first, late)) ends.merge(late.stream, late.shownAt + late.lasts + here.offsetNanos, ::maxOf)
        }
        val last = ends.values.maxOrNull() ?: return
        val sound = if (first.sound) first else behind.firstOrNull { places(first, it) }
        val soundEnd = sound?.let { ends[it.stream] }?.takeIf { last - it <= OVERLAP_NANOS }
        val offset = if (sound != null && soundEnd != null) soundEnd - sound.shownAt else last - first.shownAt
        val begins = minOf(first.shownAt, sound?.shownAt ?: first.shownAt) + offset
        stretches.split(here, following, minOf(first.pos, sound?.pos ?: first.pos), offset, begins)
    }

    /** Takes [packet] as it is, in the stretch its byte is in. */
    fun accept(packet: PacketTime): Stretch = stretches.at(packet.pos).also { note(packet, it) }

    private fun note(packet: PacketTime, stretch: Stretch) {
        val before = streams[packet.stream]?.takeIf { it.stretch.from == stretch.from }
        val end = packet.shownAt + packet.lasts + stretch.offsetNanos
        streams[packet.stream] = Progress(
            stretch,
            packet.decodedAt + packet.lasts + stretch.offsetNanos,
            // Pictures come in the order they are decoded, and the last is not the one shown last.
            maxOf(end, before?.endNanos ?: end),
        )
        if (stretches.startsOver) stretches.reach(end)
    }

    companion object {
        const val FALL_NANOS = 100_000_000L
        const val LEAP_NANOS = 10_000_000_000L

        /** How far the streams of a stretch may start and end apart. */
        const val OVERLAP_NANOS = 1_000_000_000L
    }
}

package dev.hivens.skinema.libav

import kotlin.math.abs

/**
 * A run of a file whose times rise together. [offsetNanos] is what its times
 * take to go on from the run before it, and [beginsNanos] when it starts on the
 * timeline of the whole file.
 *
 * [starts] has the byte each stream of it starts at. Where files were joined
 * that is one place for all, but for what lies between two packets. A clock that
 * is started over does so at a moment, and the picture is sent up to a second
 * ahead of the sound that goes with it, so there the old and the new lie over
 * each other in the file. [from] is the first of them, and stands for a stream
 * nobody had heard.
 */
internal class Stretch(
    val from: Long,
    val offsetNanos: Long,
    val beginsNanos: Long,
    val starts: Map<Int, Long> = emptyMap(),
    /**
     * Placed by the end of another stretch than the one before it, since that
     * one was found later. Whoever reads from there into this one knows better.
     */
    val loose: Boolean = false,
) {
    fun startOf(stream: Int): Long = starts[stream] ?: from

    /** The same [by] later. */
    fun later(by: Long, loose: Boolean) = Stretch(from, offsetNanos + by, beginsNanos + by, starts, loose)
}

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

    /** The byte that was at. Up to there everything the last stretch shows has been read. */
    @Volatile
    var reachedByte = 0L
        private set

    /** Whether the file was looked over before anything was shown of it. */
    @Volatile
    var surveyed = false
        private set

    /** Runs [survey] for the first reader that asks, and has the others wait for what it finds. */
    @Synchronized
    fun surveyOnce(survey: () -> Unit) {
        if (surveyed) return
        survey()
        surveyed = true
    }

    /** Whether the times start over anywhere, as far as anybody has read. */
    val startsOver: Boolean get() = all.size > 1

    fun after(stretch: Stretch): Stretch? = all.let { it.getOrNull(it.indexOf(stretch) + 1) }

    /** The stretch shown at [nanos] of the timeline. */
    fun showing(nanos: Long): Stretch = all.last { it.beginsNanos <= nanos }

    /**
     * Has [fresh] start in [stretch]. False when somebody else was there
     * between the look and the split, and then there is something new to look
     * at. What follows was placed by the end of [stretch] and moves along, for
     * as long as the end of the new one is not known.
     */
    @Synchronized
    fun split(stretch: Stretch, following: Stretch?, fresh: Stretch): Boolean {
        val index = all.indexOf(stretch)
        if (index < 0 || all.getOrNull(index + 1) !== following) return false
        val behind = moved(index + 1, fresh.offsetNanos - stretch.offsetNanos, loose = true)
        all = all.take(index + 1) + fresh + behind
        return true
    }

    /** Puts a loose [stretch] where it belongs, and what follows it along. False when somebody else did. */
    @Synchronized
    fun place(stretch: Stretch, offsetNanos: Long): Boolean {
        val index = all.indexOf(stretch)
        if (index < 0) return false
        val behind = moved(index, offsetNanos - stretch.offsetNanos, loose = false)
        all = all.take(index) + behind
        return true
    }

    /** The stretches from the one at [index] on, [by] later. Only the first of them has another one before it. */
    private fun moved(index: Int, by: Long, loose: Boolean): List<Stretch> {
        val first = all.getOrNull(index) ?: return emptyList()
        // Only where it is in one of those: whoever finds a seam has read up to it.
        reachedNanos = reachedNanos?.let { if (it >= first.beginsNanos) it + by else it }
        return all.drop(index).map { it.later(by, if (it === first) loose else it.loose) }
    }

    fun reach(nanos: Long, byte: Long) {
        if (nanos <= (reachedNanos ?: Long.MIN_VALUE)) return
        synchronized(this) {
            if (nanos <= (reachedNanos ?: Long.MIN_VALUE)) return
            reachedNanos = nanos
            reachedByte = maxOf(byte, reachedByte)
        }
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
 * One reader's way through the [Stretches]: says which stretch a packet is in,
 * and finds where a new one starts.
 *
 * Most files have one stretch, and among them are many whose times look odd at
 * some place: a sound that ends long before the picture, a picture every ten
 * seconds, two programs with clocks of their own, a packet with its time
 * damaged. Taken for a seam, any of those puts the rest of a good file
 * somewhere else, which is worse than a seam not found. So a stream is held
 * against nothing but itself, and a jump of its times is a seam only when the
 * packets after it bear that out. See [settle].
 */
internal class StretchWalk(private val stretches: Stretches) {

    /**
     * Where a stream stands in a stretch, in times as the file has them: a
     * stretch may be moved along the timeline by another reader.
     */
    private class Progress(
        /** The stretch, by its byte. */
        val from: Long,
        /** Its last packet. */
        val atNanos: Long,
        /** Where that would be, had the stream not jumped away from the clock it was on. The same where it did not. */
        val homeNanos: Long,
        /** From the one to the other, where that is no jump. */
        val stepNanos: Long,
        /** What was shown last, and for how long as far as is known. Pictures come in the order they are decoded. */
        val shownNanos: Long,
        val lastsNanos: Long,
        /** How many packets had been read by then. */
        val heard: Long,
    ) {
        val endNanos: Long get() = shownNanos + lastsNanos
    }

    private enum class Verdict { SETTLED, BAD_TIME, ASK_AGAIN }

    private val streams = HashMap<Int, Progress>()
    private var heard = 0L

    /** Forgets where the streams stood: the demuxer is somewhere else now. */
    fun moved() = streams.clear()

    /**
     * The stretch [packet] is in. [behind] is what comes after it in the file,
     * and is read where the times of its stream jump. Whatever is taken from it
     * has to be handed in here in turn.
     */
    fun stretchOf(packet: PacketTime, behind: Sequence<PacketTime>): Stretch {
        while (true) {
            // One look at the list. Between two, another reader may have found
            // the very seam this packet is at.
            val now = stretches.all
            val index = now.indexOfLast { it.startOf(packet.stream) <= packet.pos }
            val here = now[index]
            if (!packet.steady) return here
            // No past to hold it against where this is null.
            val before = streams[packet.stream]
            val jumps = before != null && before.from == here.from && jumps(packet, before)
            // One time stamp that is wrong takes a stream away for as long as it
            // goes by that one. When it comes back that is a jump as well, and
            // not to a new clock.
            val back = before != null && before.homeNanos != before.atNanos && abs(packet.decodedAt - before.homeNanos) <= FALL_NANOS
            val verdict = when {
                before == null -> Verdict.SETTLED
                jumps && !back -> settle(packet, before, here, now.getOrNull(index + 1), null, behind.iterator())
                // A seam that is known, by another reader or from another lap,
                // but not how far it is from what comes before it.
                here.loose && now.getOrNull(index - 1)?.from == before.from ->
                    settle(packet, before, now[index - 1], null, here, behind.iterator())
                else -> Verdict.SETTLED
            }
            when (verdict) {
                // Another reader was at this seam in the meantime, and what it
                // settled is what counts.
                Verdict.ASK_AGAIN -> continue
                // Held against it, the next good time would jump as well.
                Verdict.BAD_TIME -> return here
                Verdict.SETTLED -> return stretches.all.last { it.startOf(packet.stream) <= packet.pos }.also { note(packet, it, back) }
            }
        }
    }

    /**
     * Whether the times of a stream start over with [packet], as far as the
     * stream alone can tell. They fall, or they leap ahead. The leap is there
     * for FFmpeg: a clock that starts over far below where it was looks to it
     * like one that ran out of bits, and it adds what the bits hold, which for a
     * transport stream is twenty six hours.
     *
     * Held against the time of the packet before and not against its end, since
     * how long a packet lasts is what a header says of it, and headers are wrong.
     */
    private fun jumps(packet: PacketTime, before: Progress): Boolean {
        val by = packet.decodedAt - before.atNanos
        // A short part falls no further than it is long. Half a second is what a
        // stream has to fall to be heard alone, and [settle] knows.
        // Past a survey a smaller leap is one it did not find. The timeline was
        // shown with it, and closed now, every place behind it would become
        // another one.
        return by < -STIR_NANOS || by > if (stretches.surveyed) HOUR_NANOS else LEAP_NANOS
    }

    /**
     * Decides whether there is a seam at [first], a packet that [jumps] from
     * where its stream [own] stood in [here], and splits that ahead of
     * [following] where there is. With [known] there is one, which starts that
     * stretch, and only its place is asked for.
     *
     * A clock that starts over does so for all there is. So the packet after it
     * in the same stream has to stay where it went, or it was one bad time, and
     * every other stream has to go to the new clock as well. One that is still on
     * the old when the first has run on for two seconds proves there is no seam.
     * One that was heard lately and has no more packets says nothing: the part
     * before may have been its last.
     *
     * With no other stream to ask, a leap of less than an hour is left alone, for
     * it may be all there is between two pictures, and so is a fall of less than
     * half a second, for FFmpeg may have guessed a time wrong after a seek.
     */
    private fun settle(
        first: PacketTime,
        own: Progress,
        here: Stretch,
        following: Stretch?,
        known: Stretch?,
        behind: Iterator<PacketTime>,
    ): Verdict {
        val by = first.decodedAt - own.atNanos
        val lately = streams.filter { (stream, it) -> stream != first.stream && it.from == here.from && heard - it.heard < LATELY_PACKETS }.keys
        val ends = HashMap<Int, Long>()
        for ((stream, it) in streams) if (it.from == here.from) ends[stream] = it.endNanos
        val slight = by in -FALL_NANOS..0
        val jumped = LinkedHashMap<Int, PacketTime>()
        // Those that went on as they were, and how far.
        val stayed = HashMap<Int, Long>()
        var last = first
        var stays = false
        while (!(stays && jumped.keys.containsAll(lately)) && behind.hasNext()) {
            val packet = behind.next()
            if (!packet.steady || packet.stream in jumped) continue
            if (packet.stream == first.stream) {
                val step = packet.decodedAt - last.decodedAt
                if (known == null) {
                    // Back on the old clock, after one packet or after a few.
                    if (abs(step + by) < abs(step)) return if (stays) Verdict.SETTLED else Verdict.BAD_TIME
                    // Off again before the others could be heard.
                    if (step < -STIR_NANOS || step > LEAP_NANOS) if (jumped.isEmpty()) return Verdict.BAD_TIME else break
                }
                stays = true
                last = packet
                // Whoever has not been heard by now is not in the new stretch.
                if (packet.decodedAt - first.decodedAt > SILENT_NANOS) break
                continue
            }
            val before = streams[packet.stream]?.takeIf { it.from == here.from }
            // Where the packet would be by the new clock and by the old one.
            val off = abs(packet.decodedAt - last.decodedAt)
            val nearer = off < SILENT_NANOS && off < abs(packet.decodedAt - (last.decodedAt - by))
            val on = if (before == null) 0L else packet.decodedAt - (stayed[packet.stream] ?: before.atNanos)
            val isNew = when {
                known != null -> packet.pos >= known.startOf(packet.stream)
                before == null -> nearer
                // As far as the first, or it is another matter.
                slight -> abs(on - by) <= STIR_NANOS
                // Goes on from where it was, and so far off nothing else could
                // look like that. Then the first came to its clock, and not it to
                // that of the first: a seek had landed on a time that was wrong.
                abs(by) >= SILENT_NANOS && heard - before.heard < LATELY_PACKETS && on in 0..maxOf(FALL_NANOS, 2 * before.stepNanos) -> false
                else -> nearer || on < -FALL_NANOS || on > LEAP_NANOS && off < LEAP_NANOS / 2
            }
            if (isNew) {
                jumped[packet.stream] = packet
            } else if (before != null) {
                stayed[packet.stream] = packet.decodedAt
                // What was left of the old stretch.
                ends.merge(packet.stream, packet.shownAt + lasting(packet, before.stepNanos), ::maxOf)
            }
        }
        if (known == null) {
            if (!jumped.keys.containsAll(stayed.keys)) return Verdict.SETTLED
            if (jumped.isEmpty() && (!stays || slight || by in 1..HOUR_NANOS)) return Verdict.SETTLED
        }

        // The sound decides, because it is played without a look at its times
        // and everything else is shown by it: a stretch placed by the picture
        // would leave the two apart by what one outlasts the other, and by as
        // much again at every seam. Where a sound is long over when the picture
        // ends, or there is none, whatever ends last decides.
        val lastEnd = ends.values.max()
        val all = jumped.values + first
        val sound = all.filter { it.sound }.minByOrNull { it.stream }
        val soundEnd = sound?.let { ends[it.stream] }?.takeIf { lastEnd - it <= OVERLAP_NANOS }
        val offset = here.offsetNanos + if (sound != null && soundEnd != null) soundEnd - sound.shownAt else lastEnd - first.shownAt
        val settled = if (known != null) {
            stretches.place(known, offset)
        } else {
            val starts = all.associate { it.stream to it.pos }
            stretches.split(here, following, Stretch(starts.values.min(), offset, all.minOf { it.shownAt } + offset, starts))
        }
        return if (settled) Verdict.SETTLED else Verdict.ASK_AGAIN
    }

    private fun note(packet: PacketTime, stretch: Stretch, back: Boolean) {
        val before = streams[packet.stream]?.takeIf { it.from == stretch.from }
        val at = packet.decodedAt
        val shown = packet.shownAt
        val step = before?.let { at - it.atNanos }?.takeIf { it > 0 } ?: before?.stepNanos ?: 0L
        // Shown last, or what was is so far ahead that it was a bad time.
        val isLast = before == null || shown >= before.shownNanos || before.shownNanos - at > SILENT_NANOS
        val on = if (before == null) 0L else at - before.atNanos
        val home = when {
            before == null || back -> at
            // Pictures a second apart are far apart and still where they belong.
            on in 0..maxOf(FALL_NANOS, 2 * before.stepNanos) -> before.homeNanos + on
            else -> before.homeNanos
        }
        val now = Progress(
            stretch.from, at, home, step,
            if (isLast) shown else before.shownNanos,
            if (isLast) lasting(packet, step) else before.lastsNanos,
            ++heard,
        )
        streams[packet.stream] = now
        if (stretches.startsOver) stretches.reach(now.endNanos + stretch.offsetNanos, packet.pos)
    }

    /**
     * How long [packet] lasts, [step] behind the one before it. A header may
     * state too much, and a step may be a gap, so the lesser of the two.
     */
    private fun lasting(packet: PacketTime, step: Long): Long = when {
        step <= 0L -> packet.lasts
        packet.lasts <= 0L -> step
        else -> minOf(packet.lasts, step)
    }

    companion object {
        /** How far a stream falls to be asked about at all. */
        const val STIR_NANOS = 100_000_000L

        /** Further back than pictures are put in order, and than a guess of FFmpeg's after a seek is off. */
        const val FALL_NANOS = 500_000_000L
        const val LEAP_NANOS = 60_000_000_000L
        const val HOUR_NANOS = 3_600_000_000_000L

        /** How many packets ago a stream may have been heard and still be waited for at a seam. */
        const val LATELY_PACKETS = 128L

        /** How long it is waited for, on the new clock. */
        const val SILENT_NANOS = 2_000_000_000L

        /** How far the streams of a stretch may end apart for the sound to place the next. */
        const val OVERLAP_NANOS = 1_000_000_000L
    }
}

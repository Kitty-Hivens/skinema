package dev.hivens.skinema.libav

import dev.hivens.skinema.core.nanosToPts
import dev.hivens.skinema.core.ptsToNanos
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import kotlin.math.abs

/**
 * Reads the packets of one demuxer and puts them on one timeline.
 *
 * A transport stream may have its times start over on the way: files joined end
 * to end, a recording across a restart of the broadcaster's clock. The demuxer
 * hands them on as they are, and held against a clock that ran on, everything
 * after the seam is late by the length of what came before it. Here the times
 * are changed as a packet is read, before anybody looks at them, so the rest of
 * the library knows of one timeline that rises. What is asked of a demuxer in
 * return, a seek above all, goes through here as well.
 *
 * Only for the containers this happens in. For any other one it is av_read_frame
 * and av_seek_frame and nothing else.
 */
internal class PacketTimes(private val fmtCtx: MemorySegment, val stretches: Stretches) {

    private val watched = keepsClock(fmtCtx)
    private val walk = StretchWalk(stretches)

    // Read ahead to see whether a jump of the times is a seam, and still to be
    // handed out. As the demuxer gave them, oldest first.
    private class Waiting(val packet: MemorySegment, val time: PacketTime?)

    private val ahead = ArrayDeque<Waiting>()

    /** What comes after the packet in hand, read ahead for as far as it is asked for, and kept. */
    private val behind: Sequence<PacketTime> = sequence {
        var i = 0
        while (true) {
            if (i == ahead.size && !readAhead()) return@sequence
            ahead[i++].time?.let { yield(it) }
        }
    }

    private class Track(val num: Int, val den: Int, val type: Int) {
        val isSteady = type == LibavAbi.AVMEDIA_TYPE_VIDEO || type == LibavAbi.AVMEDIA_TYPE_AUDIO
    }

    private val tracks = HashMap<Int, Track>()

    // Where the demuxer is, by the last packet that says so.
    private var lastPos = 0L

    // The same for each stream. A sound frame that is found to have ended when
    // the next one starts comes without a byte, and is the rest of its own
    // stream: at a seam it is of the old stretch, with the new one read already.
    private val lastPosOf = HashMap<Int, Long>()

    /** Moves the next packet of the demuxer into [packet]: 0, or what av_read_frame answers. */
    fun read(packet: MemorySegment): Int {
        if (!watched) return Libav.avReadFrame(fmtCtx, packet)
        val waiting = ahead.removeFirstOrNull()
        val placed = if (waiting != null) {
            Libav.avPacketMoveRef(packet, waiting.packet)
            free(waiting.packet)
            waiting.time
        } else {
            val ret = Libav.avReadFrame(fmtCtx, packet)
            if (ret < 0) return ret
            timeOf(packet)
        }
        val time = placed ?: return 0
        val offset = walk.stretchOf(time, behind).offsetNanos
        if (offset != 0L) {
            val shift = inUnits(offset, trackOf(time.stream))
            shift(packet, LibavAbi.Packet.PTS, shift)
            shift(packet, LibavAbi.Packet.DTS, shift)
        }
        return 0
    }

    /**
     * av_seek_frame with AVSEEK_FLAG_BACKWARD, to [ts] of the timeline in units
     * of [stream]. In a file whose times start over it goes by the byte: FFmpeg
     * looks for a time by halving the file and takes the times for rising.
     */
    fun seek(stream: Int, ts: Long): Int {
        forget()
        if (!goesByByte) return Libav.avSeekFrame(fmtCtx, stream, ts, LibavAbi.AVSEEK_FLAG_BACKWARD)
        val target = trackOf(stream).let { ptsToNanos(ts, it.num, it.den) }
        val stretch = stretches.showing(target)
        var low = stretch.startOf(stream).coerceAtLeast(0L)
        // Past what was read there may be a seam nobody knows, and times that do
        // not rise. What was shown is not there, and what is up next is read on to.
        val known = stretches.reachedByte.takeIf { target - StretchWalk.SILENT_NANOS <= (stretches.reachedNanos ?: Long.MIN_VALUE) }
        var high = stretches.after(stretch)?.startOf(stream) ?: known ?: size()
        while (high - low > CLOSE_BYTES) {
            val middle = low + (high - low) / 2
            val found = firstOf(stream, middle, high)
            if (found == null || found.decodedAt + stretch.offsetNanos > target) high = middle else low = middle
        }
        return toByte(low)
    }

    /** Whether a [seek] leaves the demuxer at a byte, and the first packets after it may be the rest of something. */
    val goesByByte: Boolean get() = stretches.startsOver

    /** For a caller that moved the demuxer by other means. */
    fun forget() {
        while (ahead.isNotEmpty()) free(ahead.removeFirst().packet)
        walk.moved()
        lastPosOf.clear()
        lastPos = 0L
    }

    /**
     * How long the file is, where the container states [stated] and starts at
     * [startNanos]. What it states is the length of one stretch, so a file whose
     * times start over is as long as anybody has read of it, and before all of it
     * was looked over no shorter than it says.
     */
    fun lengthNanos(stated: Long?, startNanos: Long): Long? {
        if (!stretches.startsOver) return stated
        val reached = (stretches.reachedNanos ?: return stated) - startNanos
        return if (stretches.surveyed || stated == null) reached else maxOf(reached, stated)
    }

    /**
     * Finds where the times start over before anything is read, and leaves the
     * demuxer at the start of the file. The length the demuxer states is that
     * of one stretch, and a seek goes wrong until the others are known.
     *
     * A small file is read through. A large one is asked for its time at places
     * spread evenly, and where that does not rise as it should the gap is halved
     * until it can be read. One that has a seam and is not too large for it is
     * read through after all, since a stretch shorter than the gaps can be
     * missed, and is then found only when it is played.
     */
    fun survey() {
        if (!watched) return
        val size = size()
        if (size <= 0) return
        val seams = if (size <= SMALL_BYTES) listOf(0L to size) else seamsOf(size)
        if (seams.isNotEmpty() && size <= JOINED_BYTES) {
            readBetween(0L, size)
        } else {
            var left = JOINED_BYTES
            for ((from, until) in seams) {
                left -= until - from
                if (left < 0) break
                readBetween(from, until)
            }
            if (stretches.startsOver) readBetween(size - SEAM_BYTES, size)
        }
        forget()
        Libav.checkAv(toByte(0L), "av_seek_frame(after the survey)")
    }

    /** The parts of the file to be read for a seam, in its order. */
    private fun seamsOf(size: Long): List<Pair<Long, Long>> {
        val stream = (0 until fmtCtx.get(JAVA_INT, LibavAbi.FormatContext.NB_STREAMS)).firstOrNull { trackOf(it).isSteady } ?: return emptyList()
        val asked = ArrayList<PacketTime>()
        for (place in (0 until SURVEY_PLACES).map { size / SURVEY_PLACES * it } + (size - CLOSE_BYTES)) {
            // Nothing from here to the end, so nothing at any later place, and
            // finding that out is as slow as reading what is there.
            val found = firstOf(stream, place, size) ?: break
            if (found.pos > (asked.lastOrNull()?.pos ?: -1L)) asked += found
        }
        val pace = asked.zipWithNext { a, b -> (b.decodedAt - a.decodedAt).toDouble() / (b.pos - a.pos) }.filter { it > 0 }.sorted()
        val usual = pace.getOrNull(pace.size / 2) ?: return emptyList()
        val seams = ArrayList<Pair<Long, Long>>()
        fun search(a: PacketTime, b: PacketTime) {
            val passed = b.decodedAt - a.decodedAt
            val falls = passed < -StretchWalk.FALL_NANOS
            if (!falls && passed <= StretchWalk.LEAP_NANOS + SURVEY_SLACK * usual * (b.pos - a.pos)) return
            val middle = firstOf(stream, a.pos + (b.pos - a.pos) / 2, b.pos)?.takeIf { it.pos > a.pos }
            // A leap is in one of the halves. Time that passes in both alike is
            // a part of the file with fewer bytes to a second.
            if (!falls && middle != null && abs((middle.decodedAt - a.decodedAt) - (b.decodedAt - middle.decodedAt)) < StretchWalk.LEAP_NANOS) return
            if (middle == null || b.pos - a.pos <= SEAM_BYTES) {
                val from = (a.pos - SEAM_BYTES).coerceAtLeast(0L)
                val before = seams.lastOrNull()
                if (before != null && before.second >= from) seams[seams.size - 1] = before.first to b.pos else seams += from to b.pos
            } else {
                search(a, middle)
                search(middle, b)
            }
        }
        for ((a, b) in asked.zipWithNext()) search(a, b)
        return seams
    }

    /** Reads what starts between two bytes, for what [read] makes of it on the way. */
    private fun readBetween(from: Long, until: Long) {
        forget()
        if (toByte(from.coerceAtLeast(0L)) < 0) return
        val packet = Libav.avPacketAlloc().reinterpret(LibavAbi.Packet.SIZEOF)
        try {
            while (read(packet) >= 0) {
                Libav.avPacketUnref(packet)
                if (lastPos > until) return
            }
        } finally {
            free(packet)
        }
    }

    private fun readAhead(): Boolean {
        if (ahead.size >= AHEAD_PACKETS) return false
        val packet = Libav.avPacketAlloc()
        if (packet == MemorySegment.NULL) throw LibavException("av_packet_alloc(ahead) returned NULL")
        val sized = packet.reinterpret(LibavAbi.Packet.SIZEOF)
        // An error comes again at the next read, which is whose it is.
        if (Libav.avReadFrame(fmtCtx, sized) < 0) {
            free(sized)
            return false
        }
        ahead.addLast(Waiting(sized, timeOf(sized)))
        return true
    }

    /**
     * The first packet of [stream] that starts between the bytes [from] and
     * [until]. Of any picture or sound for a stream that has a packet now and
     * then: the wait for one of its own could take the rest of the file.
     */
    private fun firstOf(stream: Int, from: Long, until: Long): PacketTime? {
        if (toByte(from) < 0) return null
        val steady = trackOf(stream).isSteady
        val packet = Libav.avPacketAlloc().reinterpret(LibavAbi.Packet.SIZEOF)
        try {
            while (Libav.avReadFrame(fmtCtx, packet) >= 0) {
                val time = timeOf(packet)
                Libav.avPacketUnref(packet)
                if (time == null) continue
                if (time.pos >= until) return null
                if (time.stream == stream || (!steady && time.steady)) return time
            }
            return null
        } finally {
            free(packet)
        }
    }

    private fun toByte(pos: Long): Int {
        lastPos = pos
        return Libav.avSeekFrame(fmtCtx, -1, pos, LibavAbi.AVSEEK_FLAG_BYTE)
    }

    private fun size(): Long = fmtCtx.get(ADDRESS, LibavAbi.FormatContext.PB)
        .let { if (it == MemorySegment.NULL) 0L else Libav.avioSeek(it, 0L, LibavAbi.AVSEEK_SIZE) }

    /** Null for a packet that says nothing of its time. */
    private fun timeOf(packet: MemorySegment): PacketTime? {
        val stream = packet.get(JAVA_INT, LibavAbi.Packet.STREAM_INDEX)
        val pos = packet.get(JAVA_LONG, LibavAbi.Packet.POS)
        if (pos >= 0) {
            lastPos = pos
            lastPosOf[stream] = pos
        }
        val pts = packet.get(JAVA_LONG, LibavAbi.Packet.PTS)
        val dts = packet.get(JAVA_LONG, LibavAbi.Packet.DTS)
        val decoded = if (dts != LibavAbi.AV_NOPTS_VALUE) dts else pts
        if (decoded == LibavAbi.AV_NOPTS_VALUE) return null
        val unit = trackOf(stream)
        return PacketTime(
            stream,
            steady = unit.isSteady,
            sound = unit.type == LibavAbi.AVMEDIA_TYPE_AUDIO,
            decodedAt = ptsToNanos(decoded, unit.num, unit.den),
            shownAt = ptsToNanos(if (pts != LibavAbi.AV_NOPTS_VALUE) pts else decoded, unit.num, unit.den),
            lasts = ptsToNanos(packet.get(JAVA_LONG, LibavAbi.Packet.DURATION).coerceAtLeast(0L), unit.num, unit.den),
            pos = lastPosOf[stream] ?: lastPos,
        )
    }

    // A transport stream may get streams as it goes, so they are looked up as they come.
    private fun trackOf(stream: Int): Track = tracks.getOrPut(stream) {
        val s = streamAt(fmtCtx, stream)
        val codecpar = s.get(ADDRESS, LibavAbi.Stream.CODECPAR).reinterpret(LibavAbi.CodecParameters.SIZEOF)
        Track(
            s.get(JAVA_INT, LibavAbi.Stream.TIME_BASE),
            s.get(JAVA_INT, LibavAbi.Stream.TIME_BASE + 4),
            codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_TYPE),
        )
    }

    private fun inUnits(nanos: Long, track: Track): Long =
        if (nanos < 0) -nanosToPts(-nanos, track.num, track.den) else nanosToPts(nanos, track.num, track.den)

    private fun shift(packet: MemorySegment, field: Long, by: Long) {
        val at = packet.get(JAVA_LONG, field)
        if (at != LibavAbi.AV_NOPTS_VALUE) packet.set(JAVA_LONG, field, at + by)
    }

    private fun free(packet: MemorySegment) = Arena.ofConfined().use { a ->
        val ptrPtr = a.allocate(ADDRESS)
        ptrPtr.set(ADDRESS, 0, packet)
        Libav.avPacketFree(ptrPtr)
    }

    private companion object {
        /** The demuxers of the two MPEG containers a clock is part of: transport and program streams. */
        val CONTAINERS = setOf("mpegts", "mpeg")

        /** How close to its target a seek by the byte gets before the rest is read. */
        const val CLOSE_BYTES = 256L shl 10

        /** More than two seconds of a picture and several sounds. See [StretchWalk.SILENT_NANOS]. */
        const val AHEAD_PACKETS = 1024

        /** Up to where a file is read through at the open whatever it is, and where one with a seam is. */
        const val SMALL_BYTES = 8L shl 20
        const val JOINED_BYTES = 256L shl 20
        const val SURVEY_PLACES = 24

        /** How much faster than usual a place may pass and still be one with fewer bytes to a second. */
        const val SURVEY_SLACK = 3.0

        /** What is read on either side of a seam, and of the end. */
        const val SEAM_BYTES = 4L shl 20

        fun keepsClock(fmtCtx: MemorySegment): Boolean {
            val format = fmtCtx.get(ADDRESS, LibavAbi.FormatContext.IFORMAT)
            if (format == MemorySegment.NULL) return false
            return format.reinterpret(LibavAbi.InputFormat.SIZEOF).get(ADDRESS, LibavAbi.InputFormat.NAME)
                .reinterpret(Long.MAX_VALUE).getString(0) in CONTAINERS
        }
    }
}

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

    // Read on past a seam to find its sound, and still to be handed out. As
    // the demuxer gave them, oldest first.
    private val ahead = ArrayDeque<MemorySegment>()

    private class Track(val num: Int, val den: Int, val type: Int) {
        val isSteady = type == LibavAbi.AVMEDIA_TYPE_VIDEO || type == LibavAbi.AVMEDIA_TYPE_AUDIO
    }

    private val tracks = HashMap<Int, Track>()

    // What a packet without a place of its own is taken to be at.
    private var lastPos = 0L

    /** Moves the next packet of the demuxer into [packet]: 0, or what av_read_frame answers. */
    fun read(packet: MemorySegment): Int {
        if (!watched) return Libav.avReadFrame(fmtCtx, packet)
        val waiting = ahead.removeFirstOrNull()
        if (waiting != null) {
            Libav.avPacketMoveRef(packet, waiting)
            free(waiting)
        } else {
            val ret = Libav.avReadFrame(fmtCtx, packet)
            if (ret < 0) return ret
        }
        val time = timeOf(packet) ?: return 0
        var stretch = walk.stretchOf(time)
        // Again where another reader came to the same seam in the meantime:
        // what it settled is then what counts.
        repeat(2) {
            if (stretch == null) {
                walk.startOver(time, soundFrom(time))
                stretch = walk.stretchOf(time)
            }
        }
        val offset = (stretch ?: walk.accept(time)).offsetNanos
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
        if (!stretches.startsOver) return Libav.avSeekFrame(fmtCtx, stream, ts, LibavAbi.AVSEEK_FLAG_BACKWARD)
        val target = trackOf(stream).let { ptsToNanos(ts, it.num, it.den) }
        val stretch = stretches.showing(target)
        var low = stretch.from.coerceAtLeast(0L)
        var high = stretches.after(stretch)?.from ?: size()
        while (high - low > CLOSE_BYTES) {
            val middle = low + (high - low) / 2
            val found = firstOf(stream, middle, high)
            if (found == null || found.decodedAt + stretch.offsetNanos > target) high = middle else low = middle
        }
        return toByte(low)
    }

    /** For a caller that moved the demuxer by other means. */
    fun forget() {
        while (ahead.isNotEmpty()) free(ahead.removeFirst())
        walk.moved()
        lastPos = 0L
    }

    /**
     * How long the file is, where the container states [stated] and starts at
     * [startNanos]. What it states is the length of one stretch, so a file whose
     * times start over is as long as anybody has read of it.
     */
    fun lengthNanos(stated: Long?, startNanos: Long): Long? {
        if (!stretches.startsOver) return stated
        val reached = stretches.reachedNanos ?: return stated
        return reached - startNanos
    }

    /**
     * Finds where the times start over before anything is read, and leaves the
     * demuxer at the start of the file. The length the demuxer states is that
     * of one stretch, and a seek goes wrong until the others are known.
     *
     * A small file is read through. A large one is asked for its time at places
     * spread evenly, and where that does not rise as it should the place is
     * halved until what is left can be read. A stretch shorter than the gaps
     * between those places can be missed, and is found when it is played.
     */
    fun survey() {
        if (!watched) return
        val size = size()
        if (size <= 0) return
        if (size <= READ_THROUGH_BYTES) readBetween(0L, size) else seamsOf(size).forEach { (from, until) -> readBetween(from, until) }
        if (stretches.startsOver && size > READ_THROUGH_BYTES) readBetween(size - SEAM_BYTES, size)
        forget()
        Libav.checkAv(toByte(0L), "av_seek_frame(after the survey)")
    }

    private fun seamsOf(size: Long): List<Pair<Long, Long>> {
        val stream = (0 until fmtCtx.get(JAVA_INT, LibavAbi.FormatContext.NB_STREAMS)).firstOrNull { trackOf(it).isSteady } ?: return emptyList()
        val asked = (0 until SURVEY_PLACES).mapNotNull { firstOf(stream, size / SURVEY_PLACES * it, size) }.distinctBy { it.pos }
        val pace = asked.zipWithNext { a, b -> (b.decodedAt - a.decodedAt).toDouble() / (b.pos - a.pos) }.filter { it > 0 }.sorted()
        val usual = pace.getOrNull(pace.size / 2) ?: return emptyList()
        fun isOdd(a: PacketTime, b: PacketTime): Boolean {
            val passed = b.decodedAt - a.decodedAt
            return passed < -StretchWalk.FALL_NANOS || passed > StretchWalk.LEAP_NANOS + SURVEY_SLACK * usual * (b.pos - a.pos)
        }
        val seams = ArrayList<Pair<Long, Long>>()
        fun search(a: PacketTime, b: PacketTime) {
            if (!isOdd(a, b)) return
            val middle = if (b.pos - a.pos <= SEAM_BYTES) null else firstOf(stream, a.pos + (b.pos - a.pos) / 2, b.pos)
            if (middle == null) {
                seams += (a.pos - SEAM_BYTES).coerceAtLeast(0L) to b.pos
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

    /** The first packet of a sound from the seam at [first] on, read ahead for. Null where none comes. */
    private fun soundFrom(first: PacketTime): PacketTime? {
        if (isSound(first)) return first
        fun isIt(time: PacketTime) =
            isSound(time) && walk.isPast(first, time) && abs(time.decodedAt - first.decodedAt) < StretchWalk.OVERLAP_NANOS
        ahead.forEach { waiting -> timeOf(waiting)?.takeIf(::isIt)?.let { return it } }
        while (ahead.size < AHEAD_PACKETS) {
            val packet = Libav.avPacketAlloc()
            if (packet == MemorySegment.NULL) throw LibavException("av_packet_alloc(ahead) returned NULL")
            val sized = packet.reinterpret(LibavAbi.Packet.SIZEOF)
            // An error comes again at the next read, which is whose it is.
            if (Libav.avReadFrame(fmtCtx, sized) < 0) {
                free(sized)
                return null
            }
            ahead.addLast(sized)
            timeOf(sized)?.takeIf(::isIt)?.let { return it }
        }
        return null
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
        val pos = packet.get(JAVA_LONG, LibavAbi.Packet.POS)
        if (pos >= 0) lastPos = pos
        val pts = packet.get(JAVA_LONG, LibavAbi.Packet.PTS)
        val dts = packet.get(JAVA_LONG, LibavAbi.Packet.DTS)
        val decoded = if (dts != LibavAbi.AV_NOPTS_VALUE) dts else pts
        if (decoded == LibavAbi.AV_NOPTS_VALUE) return null
        val stream = packet.get(JAVA_INT, LibavAbi.Packet.STREAM_INDEX)
        val unit = trackOf(stream)
        return PacketTime(
            stream,
            steady = unit.isSteady,
            decodedAt = ptsToNanos(decoded, unit.num, unit.den),
            shownAt = ptsToNanos(if (pts != LibavAbi.AV_NOPTS_VALUE) pts else decoded, unit.num, unit.den),
            lasts = ptsToNanos(packet.get(JAVA_LONG, LibavAbi.Packet.DURATION).coerceAtLeast(0L), unit.num, unit.den),
            pos = lastPos,
        )
    }

    private fun isSound(time: PacketTime): Boolean = trackOf(time.stream).type == LibavAbi.AVMEDIA_TYPE_AUDIO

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

        const val AHEAD_PACKETS = 256

        const val READ_THROUGH_BYTES = 8L shl 20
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

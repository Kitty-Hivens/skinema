package dev.hivens.skinema.libav

import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG

/** What the pictures of a stretch of video are, which is what a device's decoding context is made for. */
internal data class PictureShape(val width: Int, val height: Int, val pixelFormat: Int)

/**
 * Reads what pictures a packet starts before any decoder has it, through
 * libavcodec's own parser for the codec.
 *
 * A decoder that meets the change itself is too late for a device. FFmpeg 9.1's
 * AV1 decoder keeps the surfaces it has when only the size changes, and the
 * device writes the larger picture past the end of the smaller surface: on an
 * Intel GPU that reset the video engine and lost pictures. The H.264, HEVC and
 * MPEG-2 decoders do make new surfaces, and end the device's context while
 * pictures decoded in it are still waiting for their turn to be handed out.
 *
 * Only those four codecs are read. VP8 and VP9 make their new surfaces between
 * two pictures by themselves, and a JPEG has nothing before it to lose.
 */
internal class PictureShapeReader private constructor(
    private val parser: MemorySegment,
    private val context: MemorySegment,
    arena: Arena,
) : AutoCloseable {

    private val out = arena.allocate(ADDRESS)
    private val outSize = arena.allocate(JAVA_INT)

    /**
     * The shape [packet] starts, or null where it starts none: it is not a
     * keyframe, or its headers do not read. A change of shape needs a keyframe
     * in every one of these codecs, so nothing else is looked into.
     */
    fun startedBy(packet: MemorySegment): PictureShape? {
        if (!isKeyPacket(packet)) return null
        val none = LibavAbi.AV_NOPTS_VALUE
        Libav.avParserParse2(
            parser, context, out, outSize,
            packet.get(ADDRESS, LibavAbi.Packet.DATA), packet.get(JAVA_INT, LibavAbi.Packet.SIZE),
            none, none, -1L,
        )
        // The MPEG-2 parser leaves this at -1, and the container's word stands.
        if (parser.get(JAVA_INT, LibavAbi.CodecParserContext.KEY_FRAME) == 0) return null
        val width = parser.get(JAVA_INT, LibavAbi.CodecParserContext.WIDTH)
        val height = parser.get(JAVA_INT, LibavAbi.CodecParserContext.HEIGHT)
        if (width <= 0 || height <= 0) return null
        return PictureShape(width, height, parser.get(JAVA_INT, LibavAbi.CodecParserContext.FORMAT))
    }

    override fun close() {
        Libav.avParserClose(parser)
        out.set(ADDRESS, 0, context)
        Libav.avcodecFreeContext(out)
    }

    companion object {
        private val READ = setOf(
            LibavAbi.AV_CODEC_ID_MPEG2VIDEO, LibavAbi.AV_CODEC_ID_H264, LibavAbi.AV_CODEC_ID_HEVC, LibavAbi.AV_CODEC_ID_AV1,
        )

        /**
         * A reader for the stream [codecpar] describes, or null for a codec
         * that is not read, or a build without its parser. To be closed before
         * [arena] is.
         */
        fun of(codecpar: MemorySegment, arena: Arena): PictureShapeReader? {
            val codecId = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_ID)
            if (codecId !in READ) return null
            val parser = Libav.avParserInit(codecId)
            if (parser == MemorySegment.NULL) return null
            // The parser takes the stream's headers from a context and writes
            // what it learns back into it, so it gets one of its own.
            val context = Libav.avcodecAllocContext3(MemorySegment.NULL)
            if (context == MemorySegment.NULL || Libav.avcodecParametersToContext(context, codecpar) < 0) {
                Libav.avParserClose(parser)
                if (context != MemorySegment.NULL) {
                    Libav.avcodecFreeContext(arena.allocate(ADDRESS).also { it.set(ADDRESS, 0, context) })
                }
                return null
            }
            val sized = parser.reinterpret(LibavAbi.CodecParserContext.SIZEOF)
            // Packets come from a demuxer, one picture each.
            sized.set(
                JAVA_INT, LibavAbi.CodecParserContext.FLAGS,
                sized.get(JAVA_INT, LibavAbi.CodecParserContext.FLAGS) or LibavAbi.PARSER_FLAG_COMPLETE_FRAMES,
            )
            return PictureShapeReader(sized, context, arena)
        }
    }
}

internal fun isKeyPacket(packet: MemorySegment): Boolean =
    packet.get(JAVA_INT, LibavAbi.Packet.FLAGS) and LibavAbi.Packet.FLAG_KEY != 0

/**
 * Whether [packet] brings the stream new headers beside its data, which is how
 * an mp4 moves to its next sample description. The pictures that follow are
 * described there and not in the packet, so a parser cannot say what they are.
 */
internal fun bringsNewHeaders(packet: MemorySegment): Boolean {
    val sideData = packet.get(ADDRESS, LibavAbi.Packet.SIDE_DATA)
    if (sideData == MemorySegment.NULL) return false
    val count = packet.get(JAVA_INT, LibavAbi.Packet.SIDE_DATA_ELEMS)
    val entry = Libav.avPacketSideDataGet(sideData, count, LibavAbi.AV_PKT_DATA_NEW_EXTRADATA)
    return entry != MemorySegment.NULL &&
        entry.reinterpret(LibavAbi.PacketSideData.SIZEOF).get(JAVA_LONG, LibavAbi.PacketSideData.SIZE) > 0
}

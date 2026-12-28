package dev.hivens.skinema.libav

import dev.hivens.skinema.core.nanosToPts
import dev.hivens.skinema.core.ptsToNanos
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_BYTE
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.foreign.ValueLayout.JAVA_SHORT
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One open video file: demux + decode + RGBA conversion, pull-style via
 * [nextFrame]. Best video stream only, blocking calls, software decode
 * unless a [HwAccel] policy asks otherwise -- and the RGBA that comes out
 * is the same either way, since a hardware frame is mapped back to system
 * memory here. The backing Arena is confined: the thread that called
 * [open] owns the session, which is the design intent (one decode thread).
 * A player's own decoders come from [openMovable] instead, since it opens the
 * file that plays next on a thread beside the one that will decode it.
 */
actual class VideoDecoder private constructor(
    private val arena: Arena,
    private var fmtCtx: MemorySegment,
    // Replaced when the pictures change shape under a device, and when decoding
    // moves off the device. See [replaceContext].
    private var codecCtx: MemorySegment,
    private val packet: MemorySegment,
    private val frame: MemorySegment,
    actual val streamIndex: Int,
    actual val timeBaseNum: Int,
    actual val timeBaseDen: Int,
    private val startTimeNanos: Long,
    private val duration: Long?,
    private val tags: Map<String, String>,
    private val chapters: List<Chapter>,
    private val coverArt: ByteArray?,
    private val rotationDegrees: Int,
    private val subtitleTracks: List<SubtitleTrack>,
    private val videoSize: Pair<Int, Int>?,
    // AV_PIX_FMT_NONE for software; otherwise the GPU surface format decoded
    // frames arrive in, downloaded to a CPU frame before conversion.
    private val hwPixFmt: Int,
    // The policy the caller asked for, kept because REQUIRE has to be
    // enforced past the open: a device can accept the stream and then hand
    // decoding back to the CPU on the first frame.
    private val hardware: HwAccel,
    // AVBufferRef* to the hw device this decoder owns, unref'd at close; NULL
    // for software, and released early when the device is given up.
    private var hwDeviceCtx: MemorySegment,
    // The AVCodec decoding right now.
    private var decoder: MemorySegment,
    // What a device was offered, for as long as it may be offered pictures.
    // Null for plain software decode, and once the device is given up.
    private var device: DeviceDecoding?,
    // The custom byte source backing this decoder (freed at close, after the
    // format context); null for a file-Path decoder.
    private val avioSource: AvioSource?,
    // The file this decoder can reopen to restart a demuxer that cannot seek;
    // null when the bytes come from a MediaSource, which seeks on its own.
    private val reopenPath: String?,
    // Where packets come from when a shared demuxer reads a forward-only
    // stream for every side. Null when this decoder has a demuxer of its own.
    private val lane: SharedDemux.Lane? = null,
    // The demuxer's packets on one timeline, whatever the file's own times do.
    // Null where a lane hands them out, which are on one already.
    private var packets: PacketTimes? = null,
) : FrameSource {

    // The container's duration when it declares one, otherwise what a full
    // decode revealed. Animated WebP declares none -- FFmpeg reports N/A --
    // so the only honest number comes from having played it once, which a
    // looping player pays for anyway.
    actual override fun durationNanos(): Long? = (packets?.lengthNanos(duration, startTimeNanos) ?: duration) ?: observedDuration

    @Volatile
    private var observedDuration: Long? = null
    private var lastFrameEndNanos = 0L
    actual override fun tags(): Map<String, String> = tags
    actual override fun chapters(): List<Chapter> = chapters
    actual override fun coverArt(): ByteArray? = coverArt
    actual override fun rotationDegrees(): Int = rotationDegrees
    actual override fun subtitleTracks(): List<SubtitleTrack> = subtitleTracks
    actual override fun videoSize(): Pair<Int, Int>? = videoSize
    actual override fun hardwareActive(): Boolean = hwPixFmt != LibavAbi.AV_PIX_FMT_NONE && !hwFellBack

    /**
     * Whether a decoder that opened a device ended up decoding without it.
     * avcodec asks for a format again with the hardware entry removed when
     * the hwaccel cannot initialise for this stream -- an unsupported
     * profile, a driver that refuses the geometry -- and decodes on the CPU
     * from there. That fallback is legal ([HwAccel.AUTO] promises it); saying
     * it is hardware is not, and a report derived from the REQUEST rather
     * than from a frame is how a negotiation that never chose the GPU went
     * unnoticed for two months.
     *
     * Set as well when this decoder moves to software itself, because the
     * device refused the pictures or stopped handing them back. See
     * [moveDecodingToSoftware].
     */
    @Volatile
    private var hwFellBack = false

    /**
     * Read off every frame, since a stream can leave the device and come back:
     * a stretch in a profile the device does not decode, between two that it
     * does.
     */
    private fun noteHwEngagement() {
        if (hwPixFmt == LibavAbi.AV_PIX_FMT_NONE) return
        val inSoftware = !isOnDevice()
        if (hwFellBack != inSoftware) hwFellBack = inSoftware
        if (!inSoftware) return
        // REQUIRE says a file that cannot decode on the GPU fails, and until
        // now it could only say that at open time -- where the device
        // accepting the stream looks like success. The fallback avcodec takes
        // when the hwaccel cannot initialise for a profile happens on the
        // FIRST FRAME, past every check the open made, so REQUIRE quietly
        // became AUTO for exactly the streams it exists to refuse: 4:4:4
        // H.264 on a device that advertises a config no consumer driver
        // honours is the case that reaches it.
        if (hardware == HwAccel.REQUIRE) {
            throw LibavException(
                "the device opened but decoded this stream in software (HwAccel.REQUIRE)",
            )
        }
    }

    /** Whether the last decoded frame is a surface of the device. */
    private fun isOnDevice(): Boolean = hwPixFmt != LibavAbi.AV_PIX_FMT_NONE &&
        frame.get(JAVA_INT, LibavAbi.Frame.FORMAT) == hwPixFmt &&
        // Only a stand-in for a device has none of a pool to show for it, and
        // that one is told from a software frame by the context it came from.
        (forDevice || surfacePool() != null)

    /** Parks or unparks the lane a forward-only stream feeds this decoder from. Nothing for a demuxer of its own. */
    internal fun parkLane(parked: Boolean) {
        lane?.parked = parked
    }

    /** The GPU surface a device was opened for; AV_PIX_FMT_NONE for software. */
    internal fun negotiatedSurfaceFormat(): Int = hwPixFmt

    /**
     * What the last decoded frame actually arrived in. The pair with
     * [negotiatedSurfaceFormat] is the only proof the negotiation took: a
     * decoder that loses it decodes in software and says nothing, because
     * every other signal is read off the request rather than off a frame.
     */
    internal fun lastFrameFormat(): Int = frame.get(JAVA_INT, LibavAbi.Frame.FORMAT)

    /** How large the surface the last decoded frame lies in is, or null for a frame that is on no device. */
    internal fun surfaceSize(): Pair<Int, Int>? = surfacePool()?.let {
        it.get(JAVA_INT, LibavAbi.HwFramesContext.WIDTH) to it.get(JAVA_INT, LibavAbi.HwFramesContext.HEIGHT)
    }

    /** Whether the decoder in use is the one FFmpeg names [name]. An AVCodec is otherwise opaque here. */
    internal fun usesDecoder(name: String): Boolean = Arena.ofConfined().use { a ->
        Libav.avcodecFindDecoderByName(a.allocateFrom(name)).address() == decoder.address()
    }

    /** Whether the decoder in use hands packets to frame threads. See [decoderContext]. */
    internal fun usesFrameThreads(): Boolean = codecCtx.reinterpret(LibavAbi.CodecContext.SIZEOF)
        .get(JAVA_INT, LibavAbi.CodecContext.ACTIVE_THREAD_TYPE) and LibavAbi.FF_THREAD_FRAME != 0

    // Whether the context in use was opened for the device, whatever it then
    // turned out to do. See [decoderContext].
    private var forDevice = device != null

    // Whether any frame has come out of the context in use. Until one has,
    // every packet it took is kept, and moving off the device costs nothing.
    private var frameSeen = false

    // References to the packets sent since the demuxer was last positioned,
    // kept only while a context opened for a device has yet to produce a frame:
    // they are what a fallback hands the software decoder, so that nothing
    // has to be read twice. NULL-free, oldest first.
    private val heldPackets = ArrayDeque<MemorySegment>()

    // A reference to the last packet sent, when that was a keyframe and the
    // context is the device's. NULL otherwise. A device that refuses pictures
    // part way through a stream does it on one of these, and it is where
    // software decode can start on a source that cannot go back.
    private var keyJustSent = MemorySegment.NULL

    // Set when more packets went in without a frame than [HELD_PACKET_LIMIT]
    // allows. The fallback is then off, since it could no longer start the
    // software decoder where the demuxer was positioned.
    private var heldOverflowed = false

    // Packets the context in use is still owed, sent ahead of anything new
    // from the demuxer. Oldest first.
    private val replayPackets = ArrayDeque<MemorySegment>()

    // What the pictures of the stream are, read off the packets while a device
    // may be offered them. Null where the codec needs no watching.
    private val shapes: PictureShapeReader? = if (device != null) PictureShapeReader.of(codecParameters(), arena) else null

    // What the context in use decodes, once it has been sent a keyframe.
    private var shape: PictureShape? = null

    // What the one after it will, while [changingContext]. Apart, because a
    // seek in the middle of the change leaves the old context in place.
    private var nextShape: PictureShape? = null

    // Set while a context is giving out its last pictures because the next
    // packet, which waits in [replayPackets], starts another shape.
    private var changingContext = false

    /** How many times the pictures changed shape and were given a context of their own. */
    internal var contextChanges = 0
        private set

    // Where decoding stands, in the stream's own units: the last picture
    // received, or what a seek asked for. Null where the picture had no time.
    private var standsAt: Long? = nanosToPts(startTimeNanos, timeBaseNum, timeBaseDen)

    // The time of the last picture received since the demuxer was positioned.
    private var lastReceivedNanos: Long? = null

    // Set when a software decoder took over part way: pictures up to this time
    // were handed out already, and come again only because it had to start from
    // a keyframe before them.
    private var skipThroughNanos: Long? = null
    private var lastSkippedNanos = Long.MIN_VALUE

    // Set from such a takeover until the first picture. A decoder that starts
    // between two keyframes answers every packet up to the next one with an
    // error, and none of those is news.
    private var settling = false

    private val packetScratch: MemorySegment by lazy { arena.allocate(ADDRESS) }

    /** A packet of its own over the data of [packet], or NULL where there is no memory for one. */
    private fun reference(packet: MemorySegment): MemorySegment {
        val clone = Libav.avPacketClone(packet)
        return if (clone == MemorySegment.NULL) clone else clone.reinterpret(LibavAbi.Packet.SIZEOF)
    }

    private fun freePacket(p: MemorySegment) {
        packetScratch.set(ADDRESS, 0, p)
        Libav.avPacketFree(packetScratch)
    }

    private fun forgetHeldPackets() {
        while (heldPackets.isNotEmpty()) freePacket(heldPackets.removeFirst())
    }

    private fun forgetKeyJustSent() {
        if (keyJustSent != MemorySegment.NULL) freePacket(keyJustSent)
        keyJustSent = MemorySegment.NULL
    }

    /** Drops what a fallback kept or is still owed: the demuxer moved, so none of it is next any more. */
    private fun dropPacketsInFlight() {
        forgetHeldPackets()
        forgetKeyJustSent()
        while (replayPackets.isNotEmpty()) freePacket(replayPackets.removeFirst())
        forgetLanding()
        heldOverflowed = false
        changingContext = false
    }

    /** Keeps a reference to [sent] while a fallback may still need it. */
    private fun holdForFallback(sent: MemorySegment) {
        if (!forDevice) return
        forgetKeyJustSent()
        if (!frameSeen && !heldOverflowed) {
            // A clone that cannot be allocated is a fallback that cannot be
            // made faithfully, which is the same state as too many packets.
            val clone = if (heldPackets.size < HELD_PACKET_LIMIT) reference(sent) else MemorySegment.NULL
            if (clone != MemorySegment.NULL) {
                heldPackets.addLast(clone)
                return
            }
            forgetHeldPackets()
            heldOverflowed = true
        }
        if (isKeyPacket(sent)) keyJustSent = reference(sent)
    }

    /** The stream's parameters, from whichever demuxer feeds this decoder. */
    private fun codecParameters(): MemorySegment = lane?.codecpar
        ?: streamAt(fmtCtx, streamIndex).get(ADDRESS, LibavAbi.Stream.CODECPAR).reinterpret(LibavAbi.CodecParameters.SIZEOF)

    /**
     * Whether decoding goes on after the decoder answered with the error
     * [ret]. False leaves the error to be raised.
     *
     * A device refuses a stream it accepted in one of two places. Where the
     * hwaccel cannot initialise (a GPU with no AV1 decode, a profile or a size
     * the driver does not do), avcodec asks for a format again and decodes on
     * in software inside the same decoder. That needs a decoder with a
     * software path, and FFmpeg's native AV1 decoder has none: it decodes only
     * through a hwaccel, and its first packet fails instead. Where the hwaccel
     * does initialise and the device then refuses the pictures, avcodec has no
     * answer for any decoder, since as far as it can tell the hwaccel works,
     * and every packet comes back as an error. Measured on an Intel Iris Xe
     * over VAAPI with a 4:4:4 JPEG: the driver takes the stream and answers
     * each picture with an invalid parameter, which arrives here as an I/O
     * error on the packet.
     *
     * AUTO promises the file plays either way, so it moves to the decoder
     * software decode uses, which in the second case is the same decoder with
     * no device behind it. Before the first frame that decoder is sent the
     * packets the refused one took, so nothing is read again and a source that
     * cannot seek loses nothing. Later on it takes over where decoding stands.
     * See [takeOverInSoftware]. A stream that is damaged rather than refused
     * fails there as it does with no device at all. REQUIRE promises the
     * opposite and fails.
     */
    private fun decodesOnAfter(ret: Int): Boolean {
        val offered = device
        if (!forDevice || offered == null) return settling
        if (hardware == HwAccel.REQUIRE) {
            throw LibavException(
                "the device opened but could not decode this stream (HwAccel.REQUIRE): ${Libav.errorText(ret)} ($ret)",
            )
        }
        if (frameSeen || heldOverflowed) takeOverInSoftware(offered.software) else startOverInSoftware(offered.software)
        return true
    }

    /**
     * Opens the decoder in use again with no device, when its first frame
     * shows that it decodes in software: avcodec asked for a format again
     * without the hardware entry and carried on by itself. True when it did,
     * and that frame comes again from the new context. It stays the same
     * decoder, since this one has shown it can decode the stream.
     *
     * The frame is a good one and so would the rest be. What is wrong with
     * them is their cost, because a context opened for a device has no frame
     * threads (see [decoderContext]). Measured on 1080p H.264 in 4:4:4 over
     * eight cores, staying in it takes two to three and a half times as long.
     * Only before the first frame of a context is out, while every packet it
     * took is still held.
     */
    private fun leftTheDevice(): Boolean {
        if (!forDevice || isOnDevice()) return false
        // REQUIRE has an answer of its own to such a frame. See [noteHwEngagement].
        if (hardware == HwAccel.REQUIRE || heldOverflowed) return false
        startOverInSoftware(decoder)
        return true
    }

    /** Moves to [software] and owes it every packet the decoder before it was sent. */
    private fun startOverInSoftware(software: MemorySegment) {
        moveDecodingToSoftware(software)
        while (heldPackets.isNotEmpty()) replayPackets.addFirst(heldPackets.removeLast())
    }

    /**
     * Moves to [software] with pictures already handed out, and has it carry
     * on after the last of them.
     *
     * A decoder can only start from a keyframe. A source that can seek goes
     * back to the one before, and what is decoded again up to where the stream
     * stood is not handed out a second time. A source that reads forward only
     * starts from the packet the device refused, where that was a keyframe, and
     * otherwise from the next one, which loses the pictures up to it.
     */
    private fun takeOverInSoftware(software: MemorySegment, deviceLost: Boolean = false) {
        moveDecodingToSoftware(software, deviceLost)
        settling = true
        skipThroughNanos = lastReceivedNanos
        lastSkippedNanos = Long.MIN_VALUE
        val from = standsAt
        if (from != null && canSeek()) {
            val pending = ArrayList(replayPackets)
            replayPackets.clear()
            if (land(from) >= 0) {
                pending.forEach(::freePacket)
                forgetHeldPackets()
                forgetKeyJustSent()
                heldOverflowed = false
                changingContext = false
                return
            }
            replayPackets.addAll(pending)
        }
        forgetHeldPackets()
        if (changingContext) shape = nextShape
        changingContext = false
        if (keyJustSent != MemorySegment.NULL) replayPackets.addFirst(keyJustSent)
        keyJustSent = MemorySegment.NULL
    }

    /** Whether the demuxer is this decoder's own and its bytes can be gone back to. */
    private fun canSeek(): Boolean {
        if (lane != null) return false
        val pb = fmtCtx.get(ADDRESS, LibavAbi.FormatContext.PB)
        if (pb == MemorySegment.NULL) return false
        val seekable = pb.reinterpret(LibavAbi.AvioContext.SEEKABLE + Int.SIZE_BYTES).get(JAVA_INT, LibavAbi.AvioContext.SEEKABLE)
        return seekable and LibavAbi.AvioContext.AVIO_SEEKABLE_NORMAL != 0
    }

    /** Whether the frame just received was handed out before a takeover. Ends the takeover with the first that was not. */
    private fun handedOutBefore(): Boolean {
        settling = false
        val through = skipThroughNanos ?: return false
        val at = framePtsNanos
        // Times that run backwards are another stretch of the stream, whatever
        // they say about this one, and a picture without a time says nothing.
        if (timestampOf(frame) != null && at in lastSkippedNanos..through) {
            lastSkippedNanos = at
            return true
        }
        skipThroughNanos = null
        return false
    }

    /**
     * Lets the device go from the pictures ahead and rebuilds the session on
     * [software], keeping the demuxer and every buffer where they are. The
     * device itself is kept only to be offered pictures of another shape, which
     * takes a codec whose shapes are read, and not when [deviceLost].
     */
    private fun moveDecodingToSoftware(software: MemorySegment, deviceLost: Boolean = false) {
        replaceContext(software, forDevice = false)
        hwFellBack = true
        if (deviceLost || shapes == null) giveUpDevice()
    }

    private fun giveUpDevice() {
        device = null
        // The context that used it released its own reference as it was freed.
        if (hwDeviceCtx != MemorySegment.NULL) {
            packetScratch.set(ADDRESS, 0, hwDeviceCtx)
            Libav.avBufferUnref(packetScratch)
            hwDeviceCtx = MemorySegment.NULL
        }
    }

    /**
     * Puts a new context on [next] in place of the one in use. It is built and
     * opened before the old one goes, so a failure here leaves the decoder as
     * it was rather than holding no context.
     */
    private fun replaceContext(next: MemorySegment, forDevice: Boolean) {
        val replacement = decoderContext(next, codecParameters(), forDevice)
        try {
            if (forDevice) checkNotNull(device).wire(replacement, hwDeviceCtx)
            Libav.checkAv(Libav.avcodecOpen2(replacement, next), "avcodec_open2(replacement)")
        } catch (t: Throwable) {
            packetScratch.set(ADDRESS, 0, replacement)
            Libav.avcodecFreeContext(packetScratch)
            throw t
        }
        packetScratch.set(ADDRESS, 0, codecCtx)
        Libav.avcodecFreeContext(packetScratch)
        codecCtx = replacement
        decoder = next
        this.forDevice = forDevice
        draining = false
    }

    /**
     * Whether [packet] starts pictures of another shape than the context in use
     * was made for, while there is a device to offer them to.
     */
    private fun changesShape(packet: MemorySegment): Boolean {
        if (device == null) return false
        val started = shapes?.startedBy(packet) ?: return false
        val before = shape
        if (before == null || (started == before && !bringsNewHeaders(packet))) {
            shape = started
            return false
        }
        nextShape = started
        return true
    }

    /**
     * Has the context in use give out what it still holds, and keeps [next] for
     * the one that comes after it. See [PictureShapeReader] for what goes wrong
     * on a device otherwise. The new context is offered to the device again,
     * also where the last one had moved to software, so each stretch of a
     * stream is treated as a file of its own would be.
     */
    private fun finishContextBefore(next: MemorySegment) {
        val kept = reference(next)
        if (kept == MemorySegment.NULL) throw LibavException("av_packet_clone returned NULL")
        replayPackets.addLast(kept)
        changingContext = true
        draining = true
        Libav.checkAv(Libav.avcodecSendPacket(codecCtx, MemorySegment.NULL), "avcodec_send_packet(flush)")
    }

    /** The other half: the context has given out its last picture, and the next takes its place. */
    private fun startContextAfter() {
        changingContext = false
        shape = nextShape
        forgetHeldPackets()
        forgetKeyJustSent()
        heldOverflowed = false
        frameSeen = false
        contextChanges++
        val offered = checkNotNull(device)
        try {
            replaceContext(offered.decoder, forDevice = true)
        } catch (t: LibavException) {
            if (hardware == HwAccel.REQUIRE) throw t
            moveDecodingToSoftware(offered.software)
        }
    }

    actual class RgbaFrame internal constructor(
        actual val width: Int,
        actual val height: Int,
        /** Presentation time in nanoseconds from stream start. */
        actual val ptsNanos: Long,
        /**
         * RGBA8888, row-major, tightly packed (stride = width * 4). The
         * array is reused: contents are valid only until the next
         * [nextFrame] call. Consumers that keep a frame must copy.
         */
        actual val rgba: ByteArray,
    )

    private var draining = false

    // Hardware decode: when [hwPixFmt] is set, decoded frames land in GPU
    // memory and are brought down into this reused frame before conversion;
    // allocated on the first hw frame.
    private var swFrame = MemorySegment.NULL

    // Mapping is asked of VAAPI alone. It is the one device this was measured
    // and its pictures compared on, D3D11 cannot map, and VideoToolbox's
    // transfer is a mapping and a copy already.
    private val download = HwDownload(mayMap = hwPixFmt == LibavAbi.AV_PIX_FMT_VAAPI)

    // How the picture in [swFrame] came down. Null for one decoded in software.
    private var broughtDownBy: HwDownload.Way? = null

    // Every picture that is not tone-mapped reaches RGBA through this.
    private val rgba = RgbaConverter()

    // A picture handed out in its planes goes through this instead. See
    // [planeBytesOfLast].
    private val planeCopier = PlaneCopier()

    // What the planes of the last conversion mean, null when it made RGBA.
    private var planesConverted: YuvPlanes? = null

    // One description for a stream of frames alike.
    private val planeDescriptions = PlaneDescriptions()

    // The picture shape that last broke the promise [planeBytesOfLast] made.
    private val refusedPlanes = RefusedPlanes()

    // Whether the last conversion kept planes. See [convertCurrentFrame].
    private var keptPlanes = false

    // HDR (PQ/HLG) path: a parallel swscale context outputs 16-bit RGBA64
    // so the transfer is inverted before 8-bit quantization, then a pure-
    // Kotlin ToneMapper writes the SDR 8-bit result into its OWN hdrOutHeap
    // -- never the array [rgba] keeps, whose size it caches and returns
    // early on (a shared buffer would mis-size a later SDR frame). Built
    // lazily on the first HDR frame; hdrFallback latches the SDR path if the
    // 16-bit context cannot be created.
    private var hdrCtx = MemorySegment.NULL
    private var hdrWidth = 0
    private var hdrHeight = 0
    private var hdrFormat = Int.MIN_VALUE
    private var hdrColorspace = Int.MIN_VALUE
    private var hdrRange = Int.MIN_VALUE
    private var hdrTrc = Int.MIN_VALUE
    /** The same, for the tone-mapping path's own geometry-sized buffers. */
    private var hdrArena: Arena? = null
    private var hdrNative = MemorySegment.NULL
    private var hdrDstData = MemorySegment.NULL
    private var hdrDstStride = MemorySegment.NULL
    private var hdrShorts = ShortArray(0)
    private var hdrOutHeap = ByteArray(0)
    private var toneMapper: ToneMapper? = null
    private var hdrFallback = false

    /**
     * Decodes and converts the next frame; null at end of stream. When
     * [target] is provided and matches the frame's RGBA size it receives
     * the pixels (the caller's buffer pool); otherwise an internal reused
     * buffer backs the result.
     */
    actual override fun nextFrame(target: ByteArray?, convert: Boolean): RgbaFrame? {
        while (true) {
            when (val ret = Libav.avcodecReceiveFrame(codecCtx, frame)) {
                0 -> {
                    if (!frameSeen) {
                        if (leftTheDevice()) continue
                        frameSeen = true
                        forgetHeldPackets()
                    }
                    placePicture()
                    if (handedOutBefore()) continue
                    noteWhereDecodingStands()
                    noteFrameEnd()
                    noteHwEngagement()
                    if (!convert) return metadataOnlyFrame()
                    // A picture the device could not hand back is skipped here
                    // rather than raised. The caller asked for the next frame,
                    // and the next frame is what it gets, so a consumer that
                    // converts inline never learns that a device hiccuped. The
                    // receive at the top of this loop releases the surface that
                    // was refused.
                    try {
                        return convertCurrentFrame(target)
                    } catch (_: LostPictureException) {
                        continue
                    }
                }
                LibavAbi.AVERROR_EAGAIN -> feedOnePacket()
                LibavAbi.AVERROR_EOF -> {
                    if (changingContext) {
                        startContextAfter()
                        continue
                    }
                    if (observedDuration == null && lastFrameEndNanos > 0) {
                        observedDuration = lastFrameEndNanos
                    }
                    return null
                }
                else -> if (!decodesOnAfter(ret)) Libav.checkAv(ret, "avcodec_receive_frame")
            }
        }
    }

    actual override fun convertLast(target: ByteArray?): RgbaFrame = convertCurrentFrame(target)

    /**
     * How many bytes the planes of the most recent [nextFrame] result take, or
     * zero when that picture has to become RGBA: anything but eight-bit 4:2:0,
     * and HDR, which is tone-mapped on its way there.
     *
     * Reads no pixels. A picture still on a device is judged by the layout its
     * pool holds it in, so asking costs no download. That judgement can be
     * wrong, and then [convertLastToPlanes] answers with RGBA: the shape it
     * was wrong about is remembered, and zero is the answer for it from then
     * on.
     */
    internal fun planeBytesOfLast(): Int {
        val format = systemMemoryFormat()
        if (!keepsPlanes(format) || isHdrTransfer(frame.get(JAVA_INT, LibavAbi.Frame.COLOR_TRC))) return 0
        val width = frame.get(JAVA_INT, LibavAbi.Frame.WIDTH)
        val height = frame.get(JAVA_INT, LibavAbi.Frame.HEIGHT)
        if (refusedPlanes.covers(format, width, height)) return 0
        return YuvPlanes.byteCount(width, height)
    }

    /**
     * [convertLast] for a consumer that draws from planes: the picture is
     * copied into [target] as [YuvPlanes] lays it out, unconverted, and
     * [planesOfLastConversion] says what the samples mean.
     *
     * [target] holds [planeBytesOfLast] bytes. Where the picture turns out to
     * need RGBA after all (a device that brought it down in a layout its pool
     * did not name) the result is RGBA in a buffer of this decoder's, as
     * [convertLast] answers a target of the wrong size, and
     * [planesOfLastConversion] is null.
     */
    internal fun convertLastToPlanes(target: ByteArray): RgbaFrame = convertCurrentFrame(target, keepPlanes = true)

    /** What the bytes of the last conversion are: null for RGBA. */
    internal fun planesOfLastConversion(): YuvPlanes? = planesConverted

    /** The layout the decoded frame has in system memory, or will have once it is brought down from a device. */
    private fun systemMemoryFormat(): Int {
        if (!isOnDevice()) return frame.get(JAVA_INT, LibavAbi.Frame.FORMAT)
        return surfacePool()?.get(JAVA_INT, LibavAbi.HwFramesContext.SW_FORMAT) ?: LibavAbi.AV_PIX_FMT_NONE
    }

    /** The pool the decoded frame's surface was drawn from, or null for a frame that has none. */
    private fun surfacePool(): MemorySegment? {
        val pool = frame.get(ADDRESS, LibavAbi.Frame.HW_FRAMES_CTX)
        if (pool == MemorySegment.NULL) return null
        return pool.reinterpret(LibavAbi.BufferRef.SIZEOF).get(ADDRESS, LibavAbi.BufferRef.DATA)
            .reinterpret(LibavAbi.HwFramesContext.SIZEOF)
    }

    /**
     * The frame's A53 payload, copied out because the frame owns it and the
     * next receive frees it.
     *
     * Asked per frame while anything is looking for captions, which is one
     * downcall answering NULL on files that have none -- against a decode,
     * that is not a cost worth a flag. The copy only happens when a file
     * actually carries captions, and then it is tens of bytes.
     */
    actual override fun captionBytes(): ByteArray? {
        val sd = Libav.avFrameGetSideData(frame, LibavAbi.AV_FRAME_DATA_A53_CC)
        if (sd == MemorySegment.NULL) return null
        val view = sd.reinterpret(LibavAbi.FrameSideData.SIZEOF)
        val size = view.get(JAVA_LONG, LibavAbi.FrameSideData.SIZE)
        if (size <= 0) return null
        val data = view.get(ADDRESS, LibavAbi.FrameSideData.DATA)
        if (data == MemorySegment.NULL) return null
        return data.reinterpret(size).toArray(JAVA_BYTE)
    }

    // When the picture before this one was shown and for how long, since the
    // demuxer was positioned. What a picture without a time is placed by.
    private var previousPtsNanos: Long? = null
    private var previousStepNanos = 0L

    // When the picture just received is shown. See [placePicture].
    private var framePtsNanos = 0L

    /**
     * Settles when the picture just received is shown. Mostly it says so. Some
     * carry no time, the last ones of an MPEG program stream and of an AVI with
     * reordered pictures among them, and those come right behind the one before.
     * Taken for zero, they were late by the whole file and never shown.
     */
    private fun placePicture() {
        val stated = timestampOf(frame)?.let(::normalised)
        val before = previousPtsNanos
        val at = stated ?: before?.plus(previousStepNanos) ?: 0L
        val duration = frame.get(JAVA_LONG, LibavAbi.Frame.DURATION)
        if (duration > 0) {
            previousStepNanos = ptsToNanos(duration, timeBaseNum, timeBaseDen)
        } else if (before != null && at > before) {
            previousStepNanos = at - before
        }
        previousPtsNanos = at
        framePtsNanos = at
    }

    /** Kept for a software decoder that may have to take over from here. */
    private fun noteWhereDecodingStands() {
        standsAt = timestampOf(frame)
        lastReceivedNanos = if (standsAt == null) null else framePtsNanos
    }

    /**
     * Where the frame just received stops being shown. Read off the frame
     * rather than inferred from the gap to the next one, because the last
     * frame of a stream has no next one -- and on a format whose frames carry
     * unequal durations that gap is not a constant to extrapolate from.
     */
    private fun noteFrameEnd() {
        val d = frame.get(JAVA_LONG, LibavAbi.Frame.DURATION)
        val end = framePtsNanos + if (d > 0) ptsToNanos(d, timeBaseNum, timeBaseDen) else 0L
        if (end > lastFrameEndNanos) lastFrameEndNanos = end
    }

    /**
     * The decoded frame's pts and geometry without touching its pixels.
     * Reads the raw decoded [frame] -- a hw frame carries both -- with NO
     * GPU->CPU transfer, keeping the convert=false drop-run cheap on the
     * hardware path too.
     */
    private fun metadataOnlyFrame(): RgbaFrame = RgbaFrame(
        width = frame.get(JAVA_INT, LibavAbi.Frame.WIDTH),
        height = frame.get(JAVA_INT, LibavAbi.Frame.HEIGHT),
        ptsNanos = framePtsNanos,
        rgba = NO_PIXELS,
    )

    /**
     * Positions the demuxer at the last keyframe at-or-before [ptsNanos]
     * and resets decoder state. Frames then resume from that keyframe --
     * a caller wanting the exact target decodes forward until the frame's
     * pts reaches it (what VideoPlayer does). Also reopens a drained
     * stream, which is how looping works.
     */
    actual override fun seekTo(ptsNanos: Long) {
        // Re-apply the container start_time the timeline was normalized
        // against before handing the target to the demuxer.
        seekToUnit(nanosToPts(ptsNanos + startTimeNanos, timeBaseNum, timeBaseDen))
    }

    /**
     * One whole time-base unit earlier, which is the smallest step that
     * actually moves the demuxer. [nanosToPts] rounds to the nearest unit, so
     * a target expressed a nanosecond earlier maps to the very same unit --
     * and AVSEEK_FLAG_BACKWARD then lands on the keyframe standing on it,
     * which for a step backward is the frame it is trying to get behind.
     */
    actual override fun seekBefore(ptsNanos: Long) {
        val unit = nanosToPts(ptsNanos + startTimeNanos, timeBaseNum, timeBaseDen) - 1
        seekToUnit(unit.coerceAtLeast(0))
    }

    private fun seekToUnit(ts: Long) {
        dropPacketsInFlight()
        standsAt = ts
        lastReceivedNanos = null
        previousPtsNanos = null
        skipThroughNanos = null
        val shared = lane
        if (shared != null) {
            // A forward-only stream cannot go back. What a reposition can still
            // mean is starting over from the newest keyframe already read, which
            // is where a picture rejoining a clock that ran on wants to be. With
            // no keyframe queued the packets there continue what the decoder
            // already holds, and flushing it would leave them nothing to refer
            // to, so it carries on instead.
            if (shared.skipToLatestKeyframe()) Libav.avcodecFlushBuffers(codecCtx)
            draining = false
            return
        }
        Libav.checkAv(land(ts), "av_seek_frame")
        Libav.avcodecFlushBuffers(codecCtx)
        settling = false
        draining = false
    }

    // The keyframe a seek landed on, read to see that it was one, and next in
    // line ahead of the demuxer. NULL when there is none.
    private var landedOn = MemorySegment.NULL

    private fun forgetLanding() {
        if (landedOn != MemorySegment.NULL) freePacket(landedOn)
        landedOn = MemorySegment.NULL
    }

    /**
     * Positions the demuxer at a keyframe at or before [ts]: what
     * av_seek_frame is asked for with AVSEEK_FLAG_BACKWARD and does not always
     * do. Negative where the demuxer refuses the seek itself.
     *
     * MPEG-TS lands on whatever packet is there, and decoding then starts at
     * the next keyframe, after the target: a lap of a looping file lost its
     * beginning, and a seek past the last keyframe found nothing. An mp4 is
     * searched by the time a picture is decoded at, which for a keyframe with
     * pictures shown before it comes ahead of its own, so a target between the
     * two got that keyframe as well. So the packet landed on is read and
     * looked at, and a landing that is not one is followed by an earlier one.
     */
    private fun land(ts: Long): Int {
        val demuxer = checkNotNull(packets)
        var at = ts
        var back = nanosToPts(LANDING_STEP_NANOS, timeBaseNum, timeBaseDen).coerceAtLeast(1)
        val start = nanosToPts(startTimeNanos, timeBaseNum, timeBaseDen)
        // The first picture is decoded some pictures ahead of being shown, and
        // it is by that time that a container may be searched.
        val ahead = nanosToPts(BEFORE_THE_START_NANOS, timeBaseNum, timeBaseDen)
        while (true) {
            forgetLanding()
            restartStage = 0
            val seeked = demuxer.seek(streamIndex, at)
            avioSource?.throwIfFailed() // a source error inside the seek upcall, as itself
            // An earlier place refused leaves the first one, which was not.
            if (seeked < 0) return if (at == ts) seeked else demuxer.seek(streamIndex, ts)
            // Nothing comes before the start, so what is there is it.
            if (at < start) return seeked
            val missed = missedBy(ts) ?: return seeked
            at = if (missed < at) missed else (at - back).also { back *= 2 }
            if (at < start) at = minOf(at, start - ahead)
        }
    }

    /**
     * Reads up to the keyframe the demuxer stands before. Null where that is at
     * or before [ts], and it is then in [landedOn]. Otherwise a place to look
     * from next: right before the keyframe the demuxer went straight to, or
     * [ts] itself where there was none to go by.
     */
    private fun missedBy(ts: Long): Long? {
        var first = true
        while (true) {
            if (checkNotNull(packets).read(packet) < 0) {
                avioSource?.throwIfFailed()
                return ts
            }
            if (!decodablePacket(packet, streamIndex)) {
                Libav.avPacketUnref(packet)
                continue
            }
            val pts = packet.get(JAVA_LONG, LibavAbi.Packet.PTS)
            val dts = packet.get(JAVA_LONG, LibavAbi.Packet.DTS)
            val shown = if (pts != LibavAbi.AV_NOPTS_VALUE) pts else dts
            val decoded = if (dts != LibavAbi.AV_NOPTS_VALUE) dts else pts
            if (shown == LibavAbi.AV_NOPTS_VALUE && checkNotNull(packets).goesByByte) {
                // The rest of a picture the byte lies in. It has no start and no time.
                Libav.avPacketUnref(packet)
                first = false
                continue
            }
            // A container without times has nothing to be held against.
            if (shown == LibavAbi.AV_NOPTS_VALUE || (isKeyPacket(packet) && shown <= ts)) {
                landedOn = reference(packet)
                Libav.avPacketUnref(packet)
                if (landedOn == MemorySegment.NULL) throw LibavException("av_packet_clone returned NULL")
                return null
            }
            val key = isKeyPacket(packet)
            Libav.avPacketUnref(packet)
            if (key || decoded > ts) return if (key && first) minOf(shown, decoded) - 1 else ts
            first = false
        }
    }

    /** The next packet of the stream's demuxer, or of the lane: 0, or what av_read_frame answers. */
    private fun readPacket(): Int {
        val landed = landedOn
        if (landed != MemorySegment.NULL) {
            Libav.avPacketMoveRef(packet, landed)
            forgetLanding()
            return 0
        }
        return lane?.take(packet) ?: checkNotNull(packets).read(packet)
    }

    /**
     * How far the restart escalation has gone for the seek in flight: 0 before
     * either escape, 1 after the byte rewind, 2 after the demuxer replacement.
     *
     * Armed by every seek and disarmed by the first packet that follows one,
     * which is what keeps an ordinary end of stream an end of stream: a seek
     * that landed somewhere real reads something, and from that packet on a
     * read that fails is the file running out. It used to be armed only by a
     * seek to zero, on the same reasoning applied one step too early -- so
     * the loop wrap worked and every other seek did not. Measured on animated
     * WebP, whose demuxer answers a seek, reports success and stays drained:
     * a scrub to any position but the beginning handed back nothing at all,
     * for the rest of the session.
     */
    private var restartStage = 2

    /**
     * Restarts the demuxer by moving the byte stream back to the beginning.
     *
     * Not every demuxer implements seeking: FFmpeg 9's animated-WebP demuxer
     * accepts av_seek_frame, reports success and leaves the stream drained,
     * which silently turns looping -- seekTo(0) is the loop primitive -- into
     * a single play. Rewinding the bytes and flushing the demuxer's own state
     * restarts it. Reached only after a seek to zero found nothing to read, so
     * a demuxer that seeks properly never takes this path.
     */
    private fun rewindToStart(): Boolean {
        val pb = fmtCtx.get(ADDRESS, LibavAbi.FormatContext.PB)
        if (pb == MemorySegment.NULL) return false
        val sought = Libav.avioSeek(pb, 0L, 0)
        // That seek runs the source's own upcall, which stashes rather than
        // raises: without this the refusal reads only as "not restartable"
        // and the cause is deferred to whatever asks next.
        avioSource?.throwIfFailed()
        if (sought < 0) return false
        Libav.checkAv(Libav.avformatFlush(fmtCtx), "avformat_flush(rewind)")
        packets?.forget()
        Libav.avcodecFlushBuffers(codecCtx)
        dropPacketsInFlight()
        draining = false
        return true
    }

    /**
     * Restarts by replacing the demuxer outright, for the formats where
     * neither seeking nor rewinding the bytes brings one back: FFmpeg 9's
     * animated-WebP demuxer accepts a seek, reports success and stays
     * drained, and flushing it does not help either.
     *
     * Only the demuxer is replaced. The codec context outlives it -- it is
     * independent once opened, and the file has not changed, so the stream it
     * was configured for is the same stream. The hardware device, the frame
     * and packet buffers and the arena are all untouched.
     *
     * Not reachable from a MediaSource decoder: that one seeks through the
     * consumer's own callbacks, and reopening a path it never had is not a
     * thing this can do.
     */
    // Allocated once, not per reopen. A looping animated WebP takes this path
    // on every lap, and a fresh scratch slot and path string each time is a
    // slow leak out of an arena that only frees when the session does.
    private val reopenScratch: MemorySegment by lazy { arena.allocate(ADDRESS) }
    private val reopenPathNative: MemorySegment by lazy { arena.allocateFrom(reopenPath!!) }

    private fun reopenDemuxer(): Boolean {
        val path = reopenPath ?: return false
        val ptrPtr = reopenScratch
        val stretches = packets?.stretches ?: Stretches()
        packets?.forget()
        packets = null
        ptrPtr.set(ADDRESS, 0, fmtCtx)
        Libav.avformatCloseInput(ptrPtr)

        // avformat_close_input freed the context; the field still points at
        // it, and close() frees whatever it finds there. Drop the handle
        // before anything can leave this function -- the throw below above
        // all, which a deleted or unmounted file reaches on a format that
        // takes this path every lap. Left dangling it was a double free, and
        // a double free here takes the JVM down rather than raising.
        fmtCtx = MemorySegment.NULL
        val ctxOut = ptrPtr
        if (Libav.avformatOpenInput(ctxOut, reopenPathNative) < 0) {
            // The old context is gone either way; a decoder that cannot
            // reopen its own file is finished, and saying so beats handing
            // back a silently empty stream.
            throw LibavException("reopening $path to restart a non-seekable demuxer failed")
        }
        fmtCtx = ctxOut.get(ADDRESS, 0).reinterpret(LibavAbi.FormatContext.SIZEOF)
        Libav.checkAv(Libav.avformatFindStreamInfo(fmtCtx), "avformat_find_stream_info(reopen)")
        packets = PacketTimes(fmtCtx, stretches)
        Libav.avcodecFlushBuffers(codecCtx)
        dropPacketsInFlight()
        draining = false
        return true
    }

    /**
     * Feeds exactly one packet of this video stream to the decoder; on
     * input EOF sends the flush packet instead, switching to draining.
     */
    private fun feedOnePacket() {
        if (draining) {
            // receive_frame answered EAGAIN after the flush packet -- the
            // decoder contract says that cannot happen; fail loudly rather
            // than spin.
            throw LibavException("decoder demanded input while draining")
        }
        val owed = replayPackets.firstOrNull()
        if (owed != null) {
            val sent = Libav.avcodecSendPacket(codecCtx, owed)
            // A full decoder takes it on the next ask, once a frame has left.
            if (sent == LibavAbi.AVERROR_EAGAIN) return
            replayPackets.removeFirst()
            holdForFallback(owed)
            freePacket(owed)
            if (sent < 0 && decodesOnAfter(sent)) return
            Libav.checkAv(sent, "avcodec_send_packet(replay)")
            return
        }
        while (true) {
            val ret = readPacket()
            // A seek to the start that found nothing to read gets two
            // escapes, cheapest first: rewind the byte stream, then replace
            // the demuxer. Each is tried once, so a demuxer that seeks
            // properly never reaches either and a broken one cannot spin.
            if (ret < 0 && restartStage < 2) {
                // A source that RAISED is not a stream that ended, and here
                // the two look identical: AvioSource turns any throwable out
                // of the consumer's read into AVERROR_EOF to get off the
                // native stack, and the escalation below answers an EOF by
                // rewinding the byte stream to zero. Asked before escalating
                // rather than after it, so the cause surfaces where it
                // happened instead of against whatever asks next.
                //
                // Unproven, deliberately recorded as such: a container the
                // rewind cannot revive -- mp4 was tried -- fails again at
                // once and the error comes out promptly either way, and no
                // reproduction was found for the one format the rewind does
                // revive. The ordering is right on its own terms; no
                // behaviour difference was demonstrated.
                avioSource?.throwIfFailed()
                restartStage++
                val restarted = if (restartStage == 1) rewindToStart() else reopenDemuxer()
                if (restarted) continue
            }
            if (ret < 0) {
                // The demuxer stopped: a real EOF, or our AvioSource caught a
                // MediaSource exception and signalled EOF to get off the native
                // stack. Resurface that here so it fails closed, not silently.
                avioSource?.throwIfFailed()
                draining = true
                Libav.checkAv(Libav.avcodecSendPacket(codecCtx, MemorySegment.NULL), "avcodec_send_packet(flush)")
                return
            }
            restartStage = 2
            if (!decodablePacket(packet, streamIndex)) {
                Libav.avPacketUnref(packet)
                continue
            }
            if (changesShape(packet)) {
                finishContextBefore(packet)
                Libav.avPacketUnref(packet)
                return
            }
            // Before the send, so the packet a refusal happens on is kept too.
            holdForFallback(packet)
            val sent = Libav.avcodecSendPacket(codecCtx, packet)
            Libav.avPacketUnref(packet)
            if (sent < 0 && decodesOnAfter(sent)) return
            Libav.checkAv(sent, "avcodec_send_packet")
            return
        }
    }

    private fun convertCurrentFrame(target: ByteArray?, keepPlanes: Boolean = false): RgbaFrame {
        val started = System.nanoTime()
        planesConverted = null
        // The two ways down are told apart by what a picture cost to its final
        // bytes, and planes cost less than RGBA. Timings taken on either side
        // of a change of reader say nothing about the way.
        if (keepPlanes != keptPlanes) {
            keptPlanes = keepPlanes
            download.restartSampling()
        }
        val src = mapHwFrame()
        val way = broughtDownBy
        try {
            val converted = (if (keepPlanes && target != null) inPlanes(src, target) else null) ?: convert(src, target)
            if (way != null) download.took(way, System.nanoTime() - started)
            return converted
        } finally {
            // A mapping holds the surface, and the device its picture, until
            // it is let go.
            if (way == HwDownload.Way.MAPPED) Libav.avFrameUnref(swFrame)
        }
    }

    /** [src] copied into [target] plane by plane, or null where it has to become RGBA. */
    private fun inPlanes(src: MemorySegment, target: ByteArray): RgbaFrame? {
        val width = src.get(JAVA_INT, LibavAbi.Frame.WIDTH)
        val height = src.get(JAVA_INT, LibavAbi.Frame.HEIGHT)
        val format = src.get(JAVA_INT, LibavAbi.Frame.FORMAT)
        // An array sized for some other picture is the caller's doing, and
        // says nothing about this one.
        if (target.size != YuvPlanes.byteCount(width, height)) return null
        val kept = keepsPlanes(format) && !isHdrTransfer(src.get(JAVA_INT, LibavAbi.Frame.COLOR_TRC)) &&
            planeCopier.copy(src, width, height, format, target)
        if (!kept) {
            refusedPlanes.note(systemMemoryFormat(), width, height)
            return null
        }
        planesConverted = describePlanes(src, width, height, format)
        return RgbaFrame(width, height, framePtsNanos, target)
    }

    /**
     * What the samples of [src] mean, read off the frame the way
     * [RgbaConverter] reads the matrix and the range for its own conversion.
     */
    private fun describePlanes(src: MemorySegment, width: Int, height: Int, format: Int): YuvPlanes = planeDescriptions.of(
        swsCoefficientsFor(src.get(JAVA_INT, LibavAbi.Frame.COLORSPACE), width, height),
        usesFullRange(format, src.get(JAVA_INT, LibavAbi.Frame.COLOR_RANGE)),
        src.get(JAVA_INT, LibavAbi.Frame.CHROMA_LOCATION),
    )

    private fun convert(src: MemorySegment, target: ByteArray?): RgbaFrame {
        val width = src.get(JAVA_INT, LibavAbi.Frame.WIDTH)
        val height = src.get(JAVA_INT, LibavAbi.Frame.HEIGHT)
        val format = src.get(JAVA_INT, LibavAbi.Frame.FORMAT)
        val trc = src.get(JAVA_INT, LibavAbi.Frame.COLOR_TRC)
        if (!hdrFallback && isHdrTransfer(trc) && ensureHdr(src, width, height, format, trc)) {
            return toneMappedFrame(src, width, height, target)
        }
        return RgbaFrame(width, height, framePtsNanos, rgba.convert(src, width, height, format, target))
    }

    /**
     * The frame to read pixels and colour metadata from: the decoded
     * [frame] for software, or -- when hardware decode put it in GPU
     * memory -- a CPU copy downloaded with av_hwframe_transfer_data into
     * the reused [swFrame]. A frame the decoder produced in software anyway
     * (a per-frame hw fallback, a non-hw stream) passes straight through,
     * so swscale always sees a readable software format.
     */
    private fun mapHwFrame(): MemorySegment {
        broughtDownBy = null
        if (!isOnDevice()) return frame
        if (swFrame == MemorySegment.NULL) {
            swFrame = Libav.avFrameAlloc().reinterpret(LibavAbi.Frame.SIZEOF)
            if (swFrame == MemorySegment.NULL) throw LibavException("av_frame_alloc(sw) returned NULL")
        }
        Libav.avFrameUnref(swFrame)
        var mappingRefused = false
        if (download.next() == HwDownload.Way.MAPPED) {
            if (mapSurface()) {
                lostPicturesInARow = 0
                broughtDownBy = HwDownload.Way.MAPPED
                return swFrame
            }
            Libav.avFrameUnref(swFrame)
            mappingRefused = true
        }
        val transferred = Libav.avHwframeTransferData(swFrame, frame)
        if (transferred < 0) lostPicture(transferred)
        // The transfer took what the mapping would not, so it was the way that
        // was refused and not the picture. Where both fail the picture is lost,
        // and the next one is mapped again.
        if (mappingRefused) download.refuseMapping()
        lostPicturesInARow = 0
        // Transfer copies pixels only. The pts, colourspace, range and transfer
        // characteristics ride along so HDR detection and the YUV matrix
        // still read the right values off the downloaded frame.
        Libav.avFrameCopyProps(swFrame, frame)
        broughtDownBy = HwDownload.Way.TRANSFER
        return swFrame
    }

    /**
     * Maps the surface of the decoded frame into [swFrame], in the layout its
     * pool holds it in and as the surface itself: a mapping that copies is the
     * transfer under another name. The frame's properties come with it. False
     * where the device will not, with [swFrame] to be unreferenced.
     */
    private fun mapSurface(): Boolean {
        val frames = surfacePool() ?: return false
        swFrame.set(JAVA_INT, LibavAbi.Frame.FORMAT, frames.get(JAVA_INT, LibavAbi.HwFramesContext.SW_FORMAT))
        return Libav.avHwframeMap(swFrame, frame, LibavAbi.AV_HWFRAME_MAP_READ or LibavAbi.AV_HWFRAME_MAP_DIRECT) >= 0
    }

    /** Pictures brought down by mapping, for a test to know the device took that way at all. */
    internal fun mappedPictures(): Int = download.mappedPictures

    // Downloads that failed since the last one that worked. Reset by every
    // success, because a device that hands back a frame is a device that is
    // answering, whatever it did a moment ago.
    private var lostPicturesInARow = 0

    /**
     * Answers a download the device refused. Never returns.
     *
     * This used to be a [Libav.checkAv], fatal by design: the argument was that
     * decoding on the device has nothing to fall back to mid-stream. The first
     * half is true and the conclusion was not. What the driver refuses is the
     * SYNCHRONISATION of one surface, measured as
     * `vaSyncSurface -> VA_STATUS_ERROR_OPERATION_FAILED` on an Intel Iris Xe,
     * which means the device never finished decoding that picture. The picture
     * is lost either way. Ending the session as well is a second loss, and it
     * is ours rather than the driver's: every other player on the machine drops
     * the frame and plays on.
     *
     * Retrying the same download is not among the options and was measured not
     * to be: the surface's decode job has already failed, so asking the driver
     * to synchronise it again cannot produce the picture.
     *
     * One loss costs a picture. Enough of them in a row is a device that has
     * stopped answering rather than one bad surface, and the session moves to
     * the CPU at that point, which is what a browser does with a decoder it
     * cannot keep alive. [HwDecodeHealth] carries that verdict to the next file.
     *
     * [HwAccel.REQUIRE] fails instead, as it promises everywhere else: a caller
     * who demanded the device asked to be told rather than quietly served.
     */
    private fun lostPicture(ret: Int): Nothing {
        val detail = "${Libav.errorText(ret)} ($ret)"
        if (hardware == HwAccel.REQUIRE) {
            throw LibavException(
                "a frame could not be downloaded from the device (HwAccel.REQUIRE): $detail",
            )
        }
        lostPicturesInARow++
        if (lostPicturesInARow < LOST_PICTURES_BEFORE_SOFTWARE) {
            throw LostPictureException("a frame could not be downloaded from the device: $detail")
        }
        val lost = lostPicturesInARow
        lostPicturesInARow = 0
        takeOverInSoftware(device?.software ?: decoder, deviceLost = true)
        val processDisabled = HwDecodeHealth.deviceLost()
        throw LostPictureException(
            "the device stopped returning frames ($lost in a row, last was $detail), so this file " +
                if (processDisabled) {
                    "and the rest of this process decode in software"
                } else {
                    "decodes in software from here"
                },
        )
    }

    /** The time [src] carries, in the stream's own units, or null for a picture without one. */
    private fun timestampOf(src: MemorySegment): Long? =
        src.get(JAVA_LONG, LibavAbi.Frame.PTS).takeIf { it != LibavAbi.AV_NOPTS_VALUE }
            ?: src.get(JAVA_LONG, LibavAbi.Frame.BEST_EFFORT_TIMESTAMP).takeIf { it != LibavAbi.AV_NOPTS_VALUE }

    // Normalize to a zero origin: a nonzero container start_time (TS,
    // IPTV) offsets every pts, while duration is the unoffset span.
    private fun normalised(pts: Long): Long = (ptsToNanos(pts, timeBaseNum, timeBaseDen) - startTimeNanos).coerceAtLeast(0L)

    /** PQ and HLG are the only transfers the tone-mapper handles. */
    private fun isHdrTransfer(trc: Int): Boolean =
        trc == LibavAbi.AVCOL_TRC_SMPTE2084 || trc == LibavAbi.AVCOL_TRC_ARIB_STD_B67

    /**
     * Prepares the HDR path for the current frame: a parallel swscale
     * context that outputs 16-bit RGBA64 (so the transfer can be inverted
     * before 8-bit quantization), the matching BT.2020 colourspace details,
     * the staging buffers, and a [ToneMapper] for the transfer. Returns
     * false -- and latches [hdrFallback] -- if the 16-bit context cannot be
     * built, so playback degrades to the (washed-out) SDR path instead of
     * failing. Rebuilds on any geometry/format/colour change, like [RgbaConverter].
     */
    private fun ensureHdr(src: MemorySegment, width: Int, height: Int, format: Int, trc: Int): Boolean {
        val colorspace = src.get(JAVA_INT, LibavAbi.Frame.COLORSPACE)
        val range = src.get(JAVA_INT, LibavAbi.Frame.COLOR_RANGE)
        if (hdrCtx != MemorySegment.NULL && width == hdrWidth && height == hdrHeight && format == hdrFormat &&
            trc == hdrTrc && colorspace == hdrColorspace && range == hdrRange
        ) {
            return true
        }
        if (hdrCtx != MemorySegment.NULL) {
            Libav.swsFreeContext(hdrCtx)
            hdrCtx = MemorySegment.NULL
        }
        val ctx = Libav.swsGetContext(
            width, height, format, width, height, LibavAbi.AV_PIX_FMT_RGBA64LE, LibavAbi.SWS_BILINEAR,
        )
        if (ctx == MemorySegment.NULL) return fallBackFromHdr("sws_getContext(RGBA64) refused")
        // The 16-bit context needs the same matrix + range as the 8-bit one;
        // swscale converts the matrix, never the transfer (that is the
        // ToneMapper's job). Without this the YUV->RGB range is wrong and
        // every decoded nit is off.
        val coefficients = Libav.swsGetCoefficients(swsCoefficientsFor(colorspace, width, height))
        val srcFullRange = if (usesFullRange(format, range)) 1 else 0
        if (Libav.swsSetColorspaceDetails(ctx, coefficients, srcFullRange, coefficients, 1, 0, SWS_UNIT, SWS_UNIT) < 0) {
            Libav.swsFreeContext(ctx)
            return fallBackFromHdr("sws_setColorspaceDetails(RGBA64) refused")
        }
        hdrCtx = ctx
        val pixels = width.toLong() * height
        hdrArena?.close()
        val sized = Arena.ofConfined().also { hdrArena = it }
        hdrNative = sized.allocate(pixels * 8 + SWS_WRITE_PADDING) // RGBA64 (4ch x 2B) + swscale block spill
        hdrShorts = ShortArray((pixels * 4).toInt())
        hdrOutHeap = ByteArray((pixels * 4).toInt())
        hdrDstData = sized.allocate(ADDRESS, 8)
        hdrDstData.setAtIndex(ADDRESS, 0, hdrNative)
        hdrDstStride = sized.allocate(JAVA_INT, 8)
        hdrDstStride.setAtIndex(JAVA_INT, 0, width * 8)
        toneMapper = ToneMapper(
            if (trc == LibavAbi.AVCOL_TRC_ARIB_STD_B67) ToneMapper.HdrTransfer.HLG else ToneMapper.HdrTransfer.PQ,
        )
        // Cached last, for the reason RgbaConverter gives.
        hdrWidth = width
        hdrHeight = height
        hdrFormat = format
        hdrTrc = trc
        hdrColorspace = colorspace
        hdrRange = range
        return true
    }

    /**
     * Never executed by any test, and that is a measured statement rather than
     * an omission -- so do not spend another afternoon trying to reach it.
     *
     * Both callers fire only when swscale refuses the 16-bit setup, and no
     * supported input makes it refuse: every real HDR stream is YUV, which is
     * exactly the case sws_setColorspaceDetails accepts. Manufacturing the
     * other side does not work either -- an RGB source tagged PQ loses the tag
     * on the way into a container (ffmpeg normalises such a stream to gbr with
     * an unknown transfer), so the HDR branch is never entered at all and the
     * file decodes through the ordinary path.
     *
     * Reaching it would take a test-only injection point in the decode path.
     * That was weighed and declined: this is a boolean latch, a message and a
     * return, and a seam through the hot path costs more than it covers.
     */
    private fun fallBackFromHdr(reason: String): Boolean {
        hdrFallback = true
        System.err.println("[skinema] HDR tone-mapping unavailable ($reason); playing through the SDR path")
        return false
    }

    /** swscale to 16-bit RGBA, then the pure-Kotlin tone-map to 8-bit RGBA. */
    private fun toneMappedFrame(src: MemorySegment, width: Int, height: Int, target: ByteArray?): RgbaFrame {
        Libav.checkAv(
            Libav.swsScale(
                hdrCtx,
                src.asSlice(LibavAbi.Frame.DATA),
                src.asSlice(LibavAbi.Frame.LINESIZE),
                0,
                height,
                hdrDstData,
                hdrDstStride,
            ),
            "sws_scale(tone-map)",
        )
        MemorySegment.copy(hdrNative, JAVA_SHORT, 0, hdrShorts, 0, hdrShorts.size)
        val out = target?.takeIf { it.size == hdrOutHeap.size } ?: hdrOutHeap
        checkNotNull(toneMapper).toneMap(hdrShorts, out, width * height)
        return RgbaFrame(width, height, framePtsNanos, out)
    }

    /**
     * Idempotent, which AutoCloseable requires and this did not honour. The
     * scaler contexts are released before the arena is touched and were not
     * cleared, so a second call freed them again: a double free that aborts
     * the JVM rather than throwing. The later frees are shielded by the arena
     * refusing a closed session, which is why only the first two ever bit --
     * and why the guard belongs here rather than on each of them.
     */
    private val closed = AtomicBoolean(false)

    actual override fun close() {
        if (!closed.compareAndSet(false, true)) return
        dropPacketsInFlight()
        shapes?.close()
        rgba.close()
        planeCopier.close()
        hdrArena?.close()
        if (hdrCtx != MemorySegment.NULL) Libav.swsFreeContext(hdrCtx)
        // The free functions take T** and null the pointer; one scratch slot.
        val ptrPtr = arena.allocate(ADDRESS)
        ptrPtr.set(ADDRESS, 0, frame)
        Libav.avFrameFree(ptrPtr)
        if (swFrame != MemorySegment.NULL) {
            ptrPtr.set(ADDRESS, 0, swFrame)
            Libav.avFrameFree(ptrPtr)
        }
        ptrPtr.set(ADDRESS, 0, packet)
        Libav.avPacketFree(ptrPtr)
        ptrPtr.set(ADDRESS, 0, codecCtx)
        Libav.avcodecFreeContext(ptrPtr)
        // The codec held its own ref to the hw device (released just above);
        // release the one this decoder kept.
        if (hwDeviceCtx != MemorySegment.NULL) {
            ptrPtr.set(ADDRESS, 0, hwDeviceCtx)
            Libav.avBufferUnref(ptrPtr)
        }
        val shared = lane
        if (shared != null) {
            shared.release()
        } else {
            packets?.forget()
            ptrPtr.set(ADDRESS, 0, fmtCtx)
            Libav.avformatCloseInput(ptrPtr)
            // After the demuxer let go of the pb, release the custom AVIO (if any).
            avioSource?.free(ptrPtr)
        }
        arena.close()
    }

    actual companion object {

        private val NO_PIXELS = ByteArray(0)

        /** How much earlier a second landing is looked for, doubled for each one after it. See [land]. */
        private const val LANDING_STEP_NANOS = 500_000_000L
        private const val BEFORE_THE_START_NANOS = 10_000_000_000L

        /**
         * How many packets a decoder opened for a device may take without a
         * frame before the fallback stops keeping them. A decoder with no
         * frame threads refuses on the first packet (measured on native AV1
         * and on JPEG, whatever refused it), and a decoder opened for a
         * device has none ([decoderContext]). What puts more packets ahead of
         * the first frame is reordering, sixteen pictures at most in H.264 and
         * HEVC, which falls inside the bound. A recording that starts between
         * two keyframes does not: 80 packets went in before its first frame.
         * Such a stream still plays whole where the device declines it, only on
         * the device's one thread, and where the device refuses it the software
         * decoder takes over by a seek. The bound is there so a decoder that
         * swallows packets for good cannot grow the list for good.
         */
        private const val HELD_PACKET_LIMIT = 32

        /**
         * Refused downloads in a row before the session gives up on the device.
         *
         * Three, which at an ordinary frame rate is about a tenth of a second
         * of missing picture: enough to tell one surface the device never
         * finished from a device that has stopped answering, and short enough
         * that the viewer of the second case sees a stutter rather than a
         * freeze. One would make every hiccup cost the GPU for the rest of the
         * file, and the measured defect produces single refusals on ordinary
         * scrubbing.
         */
        private const val LOST_PICTURES_BEFORE_SOFTWARE = 3

        /**
         * The native vp8/vp9 decoders ignore the webm alpha side-channel
         * (BlockAdditional), silently flattening transparent video to
         * opaque. libvpx decodes those streams straight to yuva420p, so
         * prefer it when present; absent libvpx (a build without it), the
         * default decoder still plays the stream -- just without alpha.
         *
         * This is the software choice. libvpx has no hardware config, so under
         * a hardware policy [hardwareCandidates] offers the device FFmpeg's own
         * decoder beside it.
         */
        private fun pickDecoder(arena: Arena, codecpar: MemorySegment, defaultDecoder: MemorySegment): MemorySegment {
            val libvpxName = when (codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_ID)) {
                LibavAbi.AV_CODEC_ID_VP8 -> "libvpx"
                LibavAbi.AV_CODEC_ID_VP9 -> "libvpx-vp9"
                else -> return defaultDecoder
            }
            // libvpx is preferred for ONE reason -- the webm alpha
            // side-channel, which the native decoders drop -- and that is an
            // eight-bit yuva420p feature. Past those two formats the
            // preference only costs: libvpx decodes ten and twelve bits only
            // when it was configured with --enable-vp9-highbitdepth, the
            // shipped bundle was not, and forcing it there refused the stream
            // outright where FFmpeg's own decoder, compiled in beside it,
            // reads it. Ten-bit VP9 did not play at all.
            val format = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.FORMAT)
            if (format != LibavAbi.AV_PIX_FMT_YUV420P && format != LibavAbi.AV_PIX_FMT_YUVA420P) {
                return defaultDecoder
            }
            val libvpx = Libav.avcodecFindDecoderByName(arena.allocateFrom(libvpxName))
            return if (libvpx == MemorySegment.NULL) defaultDecoder else libvpx
        }

        /**
         * The decoders worth offering a device, in order: the one software
         * decode uses, then FFmpeg's own decoder for the codec when that is a
         * different one.
         *
         * Hardware decode lives in FFmpeg's own decoders (a hwaccel is a
         * hook inside them) and never in a wrapper around an external
         * library. So wherever software decode prefers a library, the device
         * has to be offered the native decoder instead, or it is never asked:
         * AV1 goes to libdav1d and 8-bit VP8/VP9 to libvpx, neither of which
         * has a hardware config, and AUTO decoded both on the CPU on every
         * machine. FFmpeg names its own decoder after the codec, which is how
         * it is found without walking the whole decoder list.
         *
         * A stream carrying webm alpha keeps libvpx alone. The alpha plane
         * travels beside the picture and only libvpx reads it. The native
         * decoders drop it on the GPU exactly as they do on the CPU, and a
         * transparent clip turning opaque is worse than one decoding in
         * software. REQUIRE then has no device-capable decoder and fails,
         * which is what it promises for a stream the GPU cannot play as is.
         */
        internal fun hardwareCandidates(
            arena: Arena,
            software: MemorySegment,
            codecName: String,
            alphaTagged: Boolean,
        ): List<MemorySegment> {
            if (alphaTagged) return listOf(software)
            val native = Libav.avcodecFindDecoderByName(arena.allocateFrom(codecName))
            if (native == MemorySegment.NULL || native.address() == software.address()) return listOf(software)
            return listOf(software, native)
        }

        /** Whether the stream declares webm alpha (matroska's AlphaMode, surfaced as a stream tag). */
        internal fun alphaTagged(arena: Arena, stream: MemorySegment): Boolean =
            dictValue(stream.get(ADDRESS, LibavAbi.Stream.METADATA), arena.allocateFrom("alpha_mode")) == "1"

        /**
         * The decoder to open and the device behind it. [offered] is null for
         * software, where [decoder] is the one software decode uses.
         */
        private class HwSetup(
            val pixFmt: Int,
            val deviceCtx: MemorySegment,
            val decoder: MemorySegment,
            val offered: DeviceDecoding? = null,
        )

        private fun softwareOnly(decoder: MemorySegment) =
            HwSetup(LibavAbi.AV_PIX_FMT_NONE, MemorySegment.NULL, decoder)

        /**
         * The platform's hw device types, best first (see [HwAccel]).
         *
         * The list is forward-looking: the prebuilt natives bundle currently
         * carries only VAAPI (Linux), DXVA2 + D3D11VA (Windows) and
         * VideoToolbox (macOS) -- NVDEC/CUDA and QSV need extra SDKs and are a
         * build follow-up (ROADMAP M11). CUDA stays listed so a consumer's own
         * bundle (custom FEATURES) or a system FFmpeg that builds it works
         * unchanged; against the stock bundle a type that was not built simply
         * fails to open and the next one is tried, or AUTO falls to software.
         * So on an NVIDIA-only Linux box with the stock bundle, AUTO decodes in
         * software (hardwareActive = false) -- the contract holds, the bundle
         * just has no driver it can use yet.
         */
        internal fun preferredHwTypes(): IntArray = when (Os.current()) {
            // VAAPI before NVDEC on Linux: Intel/AMD, no proprietary driver.
            Os.LINUX -> intArrayOf(LibavAbi.AV_HWDEVICE_TYPE_VAAPI, LibavAbi.AV_HWDEVICE_TYPE_CUDA)
            // The older of the two first. Both gave the same pictures on the
            // two cards tried, D3D11VA took no codec DXVA2 did not, and it
            // was mostly the slower one.
            Os.WINDOWS -> intArrayOf(LibavAbi.AV_HWDEVICE_TYPE_DXVA2, LibavAbi.AV_HWDEVICE_TYPE_D3D11VA)
            Os.MAC -> intArrayOf(LibavAbi.AV_HWDEVICE_TYPE_VIDEOTOOLBOX)
        }

        /**
         * The hw surface format a decoder exposes for [deviceType] through
         * the hw_device_ctx method, or AV_PIX_FMT_NONE when it offers none.
         */
        internal fun decoderHwPixFmt(decoder: MemorySegment, deviceType: Int): Int {
            var i = 0
            while (true) {
                val config = Libav.avcodecGetHwConfig(decoder, i)
                if (config == MemorySegment.NULL) return LibavAbi.AV_PIX_FMT_NONE
                val sized = config.reinterpret(LibavAbi.CodecHWConfig.SIZEOF)
                val methods = sized.get(JAVA_INT, LibavAbi.CodecHWConfig.METHODS)
                val type = sized.get(JAVA_INT, LibavAbi.CodecHWConfig.DEVICE_TYPE)
                if (methods and LibavAbi.AV_CODEC_HW_CONFIG_METHOD_HW_DEVICE_CTX != 0 && type == deviceType) {
                    return sized.get(JAVA_INT, LibavAbi.CodecHWConfig.PIX_FMT)
                }
                i++
            }
        }

        /**
         * Tries each of [deviceTypes], best first, against [candidates]
         * in order, until one decoder has a config for the type and the
         * device opens. No device touches a codec context here.
         * [DeviceDecoding.wire] hands it over once the context for the chosen
         * decoder exists.
         * When none opens the answer is AV_PIX_FMT_NONE and the first
         * candidate, so AUTO without a device is byte-for-byte the software
         * path. REQUIRE throws instead.
         */
        private fun openHwDevice(
            arena: Arena,
            candidates: List<MemorySegment>,
            hardware: HwAccel,
            deviceTypes: IntArray = preferredHwTypes(),
        ): HwSetup {
            // A process that has already watched devices stop returning frames
            // does not ask again. Checked before the platform loop rather than
            // inside it, because the verdict is about the machine and not about
            // one device type. REQUIRE names this reason apart from the ordinary
            // no-device one: a caller debugging a refusal needs to know it is
            // being refused by a history rather than by the hardware.
            if (!HwDecodeHealth.offersDevice) {
                if (hardware == HwAccel.REQUIRE) {
                    throw LibavException(
                        "hardware decode is off for this process after ${HwDecodeHealth.lossCount} devices " +
                            "stopped returning frames mid-stream (HwAccel.REQUIRE)",
                    )
                }
                return softwareOnly(candidates.first())
            }
            for (type in deviceTypes) {
                val decoder = candidates.firstOrNull { decoderHwPixFmt(it, type) != LibavAbi.AV_PIX_FMT_NONE } ?: continue
                val hwPixFmt = decoderHwPixFmt(decoder, type)
                val deviceOut = arena.allocate(ADDRESS)
                if (Libav.avHwdeviceCtxCreate(deviceOut, type) < 0) continue
                // The surface to negotiate for, travelling with the context so
                // the upcall finds it whichever thread avcodec calls it on.
                // Freed with the session arena, which outlives every context.
                val surface = arena.allocate(JAVA_INT)
                surface.set(JAVA_INT, 0, hwPixFmt)
                return HwSetup(
                    hwPixFmt, deviceOut.get(ADDRESS, 0), decoder,
                    DeviceDecoding(decoder, candidates.first(), surface, Libav.getFormatUpcall()),
                )
            }
            if (hardware == HwAccel.REQUIRE) {
                throw LibavException("no hardware decoder available for this file (HwAccel.REQUIRE)")
            }
            return softwareOnly(candidates.first())
        }

        /**
         * A codec context for [decoder] over [codecpar], not yet opened.
         *
         * One opened [forDevice] decodes without frame threads. Those run
         * ahead of the frames handed out, and when the stream changes size or
         * profile the thread that meets the change destroys the device's
         * decoding context there and then. The frames still to be handed out
         * were decoded in it, and bringing one down asks the driver about a
         * context that is gone. On an Intel GPU over VAAPI that reads freed
         * memory and takes the process with it: 18 of 36 runs of an H.264 file
         * that changes size, with each frame held for four milliseconds, and
         * HEVC and VP9 files as well. Without frame threads the context goes
         * on the caller's own thread, between two frames, and none of 120 runs
         * ended early.
         *
         * It costs a device nothing, since the threads of a hwaccel take turns
         * at it anyway: a 4K file decoded in the same time either way.
         */
        private fun decoderContext(
            decoder: MemorySegment,
            codecpar: MemorySegment,
            forDevice: Boolean,
        ): MemorySegment = Arena.ofConfined().use { arena ->
            val ctx = Libav.avcodecAllocContext3(decoder)
            if (ctx == MemorySegment.NULL) throw LibavException("avcodec_alloc_context3 returned NULL")
            try {
                Libav.checkAv(Libav.avcodecParametersToContext(ctx, codecpar), "avcodec_parameters_to_context")
                // The context defaults to a single decode thread; "auto"
                // sizes to the machine. On 1080p AV1 that is the difference
                // between a multi-second seek landing and a sub-second one.
                Libav.checkAv(
                    Libav.avOptSet(ctx, arena.allocateFrom("threads"), arena.allocateFrom("auto")),
                    "av_opt_set(threads)",
                )
                if (forDevice) {
                    Libav.checkAv(
                        Libav.avOptSet(ctx, arena.allocateFrom("thread_type"), arena.allocateFrom("slice")),
                        "av_opt_set(thread_type)",
                    )
                }
            } catch (t: Throwable) {
                val ptrPtr = arena.allocate(ADDRESS)
                ptrPtr.set(ADDRESS, 0, ctx)
                Libav.avcodecFreeContext(ptrPtr)
                throw t
            }
            ctx
        }

        /** Opens [path] and prepares a decoder for its best video stream. */
        actual fun open(path: Path, hardware: HwAccel): VideoDecoder = open(path, hardware, Stretches())

        /**
         * [open] for a session that may be opened on one thread and decoded on
         * another, handed over once: never used by two at a time. What a player
         * needs to have the next file ready before the current one ends.
         */
        internal fun openMovable(path: Path, hardware: HwAccel, stretches: Stretches = Stretches()): VideoDecoder =
            open(path, hardware, Arena.ofShared(), stretches)

        /** [openMovable] over a custom byte source. */
        internal fun openMovable(source: MediaSource, hardware: HwAccel, stretches: Stretches = Stretches()): VideoDecoder =
            open(source, hardware, Arena.ofShared(), stretches)

        /** [open] beside the other readers of the same file, who share [stretches]. */
        internal fun open(path: Path, hardware: HwAccel, stretches: Stretches): VideoDecoder =
            open(path, hardware, Arena.ofConfined(), stretches)

        /** The same over a custom byte source. */
        internal fun open(source: MediaSource, hardware: HwAccel, stretches: Stretches): VideoDecoder =
            open(source, hardware, Arena.ofConfined(), stretches)

        private fun open(path: Path, hardware: HwAccel, arena: Arena, stretches: Stretches): VideoDecoder {
            val opened = openInput(arena, path)
            return openVideo(
                arena, opened.fmtCtx, opened.avioSource, hardware, path.toString(), path.toString(),
                stretches = stretches, survey = true,
            )
        }

        /**
         * Opens a decoder over a custom byte [source] instead of a file --
         * the segment/stream feeding seam. skinema does no I/O of its own;
         * the demuxer pulls bytes through [source]'s callbacks, so
         * --disable-network is untouched.
         */
        actual fun open(source: MediaSource, hardware: HwAccel): VideoDecoder = open(source, hardware, Stretches())

        private fun open(source: MediaSource, hardware: HwAccel, arena: Arena, stretches: Stretches): VideoDecoder {
            val opened = openInput(arena, source)
            return openVideo(arena, opened.fmtCtx, opened.avioSource, hardware, "the stream", stretches = stretches)
        }

        /**
         * [open] with one type of device to try and no other. A machine has
         * several ways to the same card, and the first that opens hides the
         * rest. Test seam only.
         */
        internal fun openOn(path: Path, hardware: HwAccel, deviceType: Int): VideoDecoder {
            val arena = Arena.ofConfined()
            val opened = openInput(arena, path)
            return openVideo(
                arena, opened.fmtCtx, opened.avioSource, hardware, path.toString(), path.toString(),
                survey = true, deviceTypes = intArrayOf(deviceType),
            )
        }

        /**
         * Opens with [deviceDecoder] picked for a device while no device is
         * actually opened for it, which is what a refused stream looks like
         * from the inside: a decoder chosen because a device could drive it,
         * that then cannot. FFmpeg's own AV1 decoder refuses every packet
         * without a hwaccel, so this reaches the software fallback on any
         * machine, and no other way does without a GPU. Test seam only.
         *
         * A decoder with a software path of its own decodes with no device
         * behind it, which is what a device that declines the stream looks
         * like. For one that takes it and then refuses the pictures [getFormat]
         * stands in: a get_format callback of the caller's, installed where
         * a device open installs its own. One that takes none of the formats
         * it is offered fails every packet the way a hwaccel that initialised
         * and then cannot decode the stream does.
         *
         * [deviceFormat] names a software format to take for the device's
         * surfaces. Pictures in it count as the device's, and none of them can
         * be brought down, which is what a device that is lost looks like.
         */
        internal fun openWithoutDevice(
            path: Path,
            hardware: HwAccel,
            deviceDecoder: String,
            getFormat: MemorySegment = MemorySegment.NULL,
            deviceFormat: Int = LibavAbi.AV_PIX_FMT_NONE,
        ): VideoDecoder {
            val arena = Arena.ofConfined()
            val opened = openInput(arena, path)
            return openVideo(
                arena, opened.fmtCtx, opened.avioSource, hardware, path.toString(), path.toString(),
                deviceDecoder, getFormat, deviceFormat,
            )
        }

        /** [openWithoutDevice] over a custom byte source. */
        internal fun openWithoutDevice(
            source: MediaSource,
            hardware: HwAccel,
            deviceDecoder: String,
            getFormat: MemorySegment = MemorySegment.NULL,
            deviceFormat: Int = LibavAbi.AV_PIX_FMT_NONE,
        ): VideoDecoder {
            val arena = Arena.ofConfined()
            val opened = openInput(arena, source)
            return openVideo(
                arena, opened.fmtCtx, opened.avioSource, hardware, "the stream",
                deviceDecoder = deviceDecoder, deviceGetFormat = getFormat, deviceFormat = deviceFormat,
            )
        }

        /**
         * A decoder for the picture of a forward-only stream, taking its
         * packets from a lane of [demux] rather than from a demuxer of its own.
         * Same refusals as an open: no picture, a picture this build cannot
         * decode, or a hardware policy the machine cannot meet.
         */
        internal fun openLane(demux: SharedDemux, hardware: HwAccel, movable: Boolean = false): VideoDecoder {
            val index = demux.bestVideo
            val info = demux.streams.getOrNull(index)
                ?: throw NoVideoStreamException("the stream carries no video this build can decode")
            if (info.attachedPicture) throw NoVideoStreamException("the only video stream of the stream is an attached picture")
            val arena = if (movable) Arena.ofShared() else Arena.ofConfined()
            val lane = try {
                demux.lane(index)
            } catch (t: Throwable) {
                arena.close()
                throw t
            }
            var codecCtx = MemorySegment.NULL
            var hwDevice = MemorySegment.NULL
            var packet = MemorySegment.NULL
            var frame = MemorySegment.NULL
            try {
                val codecpar = lane.codecpar
                val codecId = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_ID)
                val found = Libav.avcodecFindDecoder(codecId)
                if (found == MemorySegment.NULL) throw NoVideoStreamException("the stream carries no video this build can decode")
                val software = pickDecoder(arena, codecpar, found)
                val hw = if (hardware == HwAccel.OFF) {
                    softwareOnly(software)
                } else {
                    val codecName = Libav.avcodecGetName(codecId).reinterpret(Long.MAX_VALUE).getString(0)
                    openHwDevice(arena, hardwareCandidates(arena, software, codecName, info.alphaTagged), hardware)
                }
                hwDevice = hw.deviceCtx
                codecCtx = decoderContext(hw.decoder, codecpar, forDevice = hw.offered != null)
                hw.offered?.wire(codecCtx, hwDevice)
                Libav.checkAv(Libav.avcodecOpen2(codecCtx, hw.decoder), "avcodec_open2")
                packet = Libav.avPacketAlloc().reinterpret(LibavAbi.Packet.SIZEOF)
                frame = Libav.avFrameAlloc().reinterpret(LibavAbi.Frame.SIZEOF)
                if (packet == MemorySegment.NULL || frame == MemorySegment.NULL) {
                    throw LibavException("av_packet_alloc/av_frame_alloc returned NULL")
                }
                val width = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.WIDTH)
                val height = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.HEIGHT)
                if (width <= 0 || height <= 0) throw LibavException("the stream has a video stream with no dimensions")
                return VideoDecoder(
                    arena, MemorySegment.NULL, codecCtx, packet, frame, index, info.timeBaseNum, info.timeBaseDen,
                    demux.startTimeNanos,
                    info.durationNanos,
                    demux.tags,
                    demux.chapters,
                    demux.coverArt,
                    info.rotationDegrees,
                    demux.subtitleTracks,
                    width to height,
                    hw.pixFmt,
                    hardware,
                    hwDevice,
                    hw.decoder,
                    hw.offered,
                    null,
                    null,
                    lane,
                )
            } catch (t: Throwable) {
                val ptrPtr = arena.allocate(ADDRESS)
                if (codecCtx != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, codecCtx)
                    Libav.avcodecFreeContext(ptrPtr)
                }
                if (packet != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, packet)
                    Libav.avPacketFree(ptrPtr)
                }
                if (frame != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, frame)
                    Libav.avFrameFree(ptrPtr)
                }
                if (hwDevice != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, hwDevice)
                    Libav.avBufferUnref(ptrPtr)
                }
                lane.release()
                arena.close()
                throw t
            }
        }

        /** Shared tail: an opened [fmtCtx] -> a video decoder, or fail-closed. */
        private fun openVideo(
            arena: Arena,
            fmtCtx: MemorySegment,
            avioSource: AvioSource?,
            hardware: HwAccel,
            label: String,
            reopenPath: String? = null,
            // See [openWithoutDevice]. Null everywhere but there.
            deviceDecoder: String? = null,
            // The same. NULL everywhere but there.
            deviceGetFormat: MemorySegment = MemorySegment.NULL,
            deviceFormat: Int = LibavAbi.AV_PIX_FMT_NONE,
            stretches: Stretches = Stretches(),
            // Not for a source of the caller's: it may be a server away, and
            // each place looked at is a request to it.
            survey: Boolean = false,
            // See [openOn]. The platform's own everywhere but there.
            deviceTypes: IntArray = preferredHwTypes(),
        ): VideoDecoder {
            var packets: PacketTimes? = null
            var codecCtx = MemorySegment.NULL
            var hwDevice = MemorySegment.NULL
            // Declared out here so the catch can release them: every throw
            // past their allocation -- the no-dimensions guard, the metadata
            // readers, the duration arithmetic -- used to leak both.
            var packet = MemorySegment.NULL
            var frame = MemorySegment.NULL
            try {
                Libav.checkAv(Libav.avformatFindStreamInfo(fmtCtx), "avformat_find_stream_info")
                val times = PacketTimes(fmtCtx, stretches)
                packets = times

                val decoderOut = arena.allocate(ADDRESS)
                val best = Libav.avFindBestStream(fmtCtx, LibavAbi.AVMEDIA_TYPE_VIDEO, decoderOut)
                // No stream, or a stream nothing here can decode: both mean
                // there is no picture to show, and the bundle carrying a
                // deliberately narrow decoder set is a supported configuration
                // -- such a file played its sound before and must keep doing
                // so. Anything else negative is a genuine failure.
                if (best == LibavAbi.AVERROR_STREAM_NOT_FOUND || best == LibavAbi.AVERROR_DECODER_NOT_FOUND) {
                    throw NoVideoStreamException("$label carries no video this build can decode")
                }
                val streamIndex = Libav.checkAv(best, "av_find_best_stream(video)")
                val stream = streamAt(fmtCtx, streamIndex)
                if (stream.get(JAVA_INT, LibavAbi.Stream.DISPOSITION) and LibavAbi.AV_DISPOSITION_ATTACHED_PIC != 0) {
                    // The only "video" is the cover art (an mp3/flac with a
                    // picture): playing it would end the player at its one
                    // frame while the sound runs on. Refuse, so the player
                    // takes the frameless path; the cover ships as bytes.
                    throw NoVideoStreamException("the only video stream of $label is an attached picture")
                }
                val timeBaseNum = stream.get(JAVA_INT, LibavAbi.Stream.TIME_BASE)
                val timeBaseDen = stream.get(JAVA_INT, LibavAbi.Stream.TIME_BASE + 4)
                val codecpar = stream.get(ADDRESS, LibavAbi.Stream.CODECPAR)
                    .reinterpret(LibavAbi.CodecParameters.SIZEOF)

                val software = pickDecoder(arena, codecpar, decoderOut.get(ADDRESS, 0))
                // The device is opened before the context, because which
                // decoder the context is for depends on it. REQUIRE turns "no
                // device" into a throw; AUTO falls through to software.
                val hw = when {
                    hardware == HwAccel.OFF -> {
                        softwareOnly(software)
                    }
                    deviceDecoder != null -> {
                        val picked = Libav.avcodecFindDecoderByName(arena.allocateFrom(deviceDecoder))
                        if (picked == MemorySegment.NULL) throw LibavException("no decoder named $deviceDecoder")
                        HwSetup(
                            deviceFormat, MemorySegment.NULL, picked,
                            DeviceDecoding(picked, software, MemorySegment.NULL, deviceGetFormat),
                        )
                    }
                    else -> {
                        val codecName = Libav.avcodecGetName(codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_ID))
                            .reinterpret(Long.MAX_VALUE).getString(0)
                        val candidates = hardwareCandidates(arena, software, codecName, alphaTagged(arena, stream))
                        openHwDevice(arena, candidates, hardware, deviceTypes)
                    }
                }
                hwDevice = hw.deviceCtx
                codecCtx = decoderContext(hw.decoder, codecpar, forDevice = hw.offered != null)
                hw.offered?.wire(codecCtx, hwDevice)
                Libav.checkAv(Libav.avcodecOpen2(codecCtx, hw.decoder), "avcodec_open2")

                packet = Libav.avPacketAlloc().reinterpret(LibavAbi.Packet.SIZEOF)
                frame = Libav.avFrameAlloc().reinterpret(LibavAbi.Frame.SIZEOF)
                if (packet == MemorySegment.NULL || frame == MemorySegment.NULL) {
                    throw LibavException("av_packet_alloc/av_frame_alloc returned NULL")
                }

                val startTimeNanos = formatStartTimeNanos(fmtCtx)
                val duration = containerDurationNanos(fmtCtx, stream, timeBaseNum, timeBaseDen)
                val codedWidth = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.WIDTH)
                val codedHeight = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.HEIGHT)
                // A video stream still without dimensions once stream info has
                // been probed is one nothing can decode. Truncated and
                // malformed files reach here looking healthy -- the container
                // parses, the stream is found, the codec is known -- and would
                // otherwise open cleanly and then hand back no frames at all,
                // which reads as an empty video rather than a broken file.
                if (codedWidth <= 0 || codedHeight <= 0) {
                    throw LibavException("$label has a video stream with no dimensions -- truncated or corrupt")
                }
                val tags = containerTags(fmtCtx, arena)
                val chapters = containerChapters(fmtCtx, arena, startTimeNanos)
                val coverArt = attachedCoverArt(fmtCtx)
                val subtitleTracks = enumerateSubtitleTracks(fmtCtx, arena)
                // Last, since the demuxer learns of streams that start late as it
                // reads, and those another reader's would not know.
                if (survey) stretches.surveyOnce(times::survey)
                return VideoDecoder(
                    arena, fmtCtx, codecCtx, packet, frame, streamIndex, timeBaseNum, timeBaseDen,
                    startTimeNanos,
                    duration,
                    tags,
                    chapters,
                    coverArt,
                    displayRotationDegrees(codecpar),
                    subtitleTracks,
                    (codedWidth to codedHeight).takeIf { codedWidth > 0 && codedHeight > 0 },
                    hw.pixFmt,
                    hardware,
                    hwDevice,
                    hw.decoder,
                    hw.offered,
                    avioSource,
                    reopenPath,
                    packets = times,
                )
            } catch (t: Throwable) {
                val ptrPtr = arena.allocate(ADDRESS)
                if (codecCtx != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, codecCtx)
                    Libav.avcodecFreeContext(ptrPtr)
                }
                if (packet != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, packet)
                    Libav.avPacketFree(ptrPtr)
                }
                if (frame != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, frame)
                    Libav.avFrameFree(ptrPtr)
                }
                // free_context released the codec's ref; release ours.
                if (hwDevice != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, hwDevice)
                    Libav.avBufferUnref(ptrPtr)
                }
                packets?.forget()
                if (fmtCtx != MemorySegment.NULL) {
                    ptrPtr.set(ADDRESS, 0, fmtCtx)
                    Libav.avformatCloseInput(ptrPtr)
                }
                avioSource?.free(ptrPtr)
                arena.close()
                throw avioSource?.behind(t) ?: t
            }
        }
    }
}

/**
 * What a device was offered: [decoder], the one its hwaccel lives in, and
 * [software], the one software decode uses and where decoding goes when the
 * device will not have the pictures. The two are the same decoder unless the
 * device had to be offered FFmpeg's own in place of a library.
 *
 * [surface] is an int holding the surface format to negotiate for, NULL where
 * no device was opened (see [VideoDecoder.openWithoutDevice]), and [getFormat]
 * the callback that negotiates, NULL for avcodec's own.
 */
internal class DeviceDecoding(
    val decoder: MemorySegment,
    val software: MemorySegment,
    private val surface: MemorySegment,
    private val getFormat: MemorySegment,
) {
    /**
     * Hands [deviceCtx] and the negotiation to [ctx], before avcodec_open2. The
     * context gets a reference of its own, which goes when it is freed.
     *
     * av_buffer_ref answers NULL when it cannot allocate, and a NULL written
     * into hw_device_ctx opens the codec with no device while the surface
     * format still names a GPU one: the negotiation pins a format nothing can
     * back and every receive fails, for a reason nothing reports. So that is
     * refused here, before anything is written.
     */
    fun wire(ctx: MemorySegment, deviceCtx: MemorySegment) {
        val sized = ctx.reinterpret(LibavAbi.CodecContext.SIZEOF)
        if (deviceCtx != MemorySegment.NULL) {
            val reference = Libav.avBufferRef(deviceCtx)
            if (reference == MemorySegment.NULL) throw LibavException("av_buffer_ref(device) returned NULL")
            sized.set(ADDRESS, LibavAbi.CodecContext.HW_DEVICE_CTX, reference)
        }
        if (surface != MemorySegment.NULL) sized.set(ADDRESS, LibavAbi.CodecContext.OPAQUE, surface)
        if (getFormat != MemorySegment.NULL) sized.set(ADDRESS, LibavAbi.CodecContext.GET_FORMAT, getFormat)
    }
}

/**
 * An opened demuxer, and the AVIO source feeding it when the bytes come from
 * a consumer rather than a file. What both decoders hand to their own tail.
 */
internal class OpenedInput(val fmtCtx: MemorySegment, val avioSource: AvioSource?)

/**
 * Opens [path] into a format context allocated from [arena]. A failure closes
 * the arena on the way out, so no caller is ever handed a half-open session
 * to unwind.
 */
internal fun openInput(arena: Arena, path: Path): OpenedInput {
    val fmtCtx = try {
        val ctxOut = arena.allocate(ADDRESS)
        Libav.checkAv(
            Libav.avformatOpenInput(ctxOut, arena.allocateFrom(path.toString())),
            "avformat_open_input($path)",
        )
        ctxOut.get(ADDRESS, 0).reinterpret(LibavAbi.FormatContext.SIZEOF)
    } catch (t: Throwable) {
        arena.close()
        throw t
    }
    return OpenedInput(fmtCtx, null)
}

/**
 * The same over a custom byte [source]. The format context is allocated here
 * rather than by avformat_open_input, which is what AVFMT_FLAG_CUSTOM_IO
 * announces to the demuxer -- skinema does no I/O of its own, so the bytes
 * arrive through the consumer's callbacks.
 *
 * A failure releases the AVIO context, its buffer and the source before
 * closing the arena: the failed open frees the format context itself, and
 * the rest is ours. A caller whose arena outlives the open (the subtitle
 * side keeps its renderer in it) passes [closeArenaOnFailure] false.
 */
internal fun openInput(
    arena: Arena,
    source: MediaSource,
    closeArenaOnFailure: Boolean = true,
    /** Whether [source] can move, where the caller has asked it already; null asks. */
    seekable: Boolean? = null,
): OpenedInput {
    var avioSource: AvioSource? = null
    val fmtCtx = try {
        val avio = AvioSource(arena, source, seekable ?: SharedSource.canSeek(source))
        avioSource = avio
        val ctx = Libav.avformatAllocContext()
        if (ctx == MemorySegment.NULL) throw LibavException("avformat_alloc_context returned NULL")
        val sized = ctx.reinterpret(LibavAbi.FormatContext.SIZEOF)
        sized.set(ADDRESS, LibavAbi.FormatContext.PB, avio.context)
        sized.set(
            JAVA_INT, LibavAbi.FormatContext.FLAGS,
            sized.get(JAVA_INT, LibavAbi.FormatContext.FLAGS) or LibavAbi.AVFMT_FLAG_CUSTOM_IO,
        )
        val ctxOut = arena.allocate(ADDRESS)
        ctxOut.set(ADDRESS, 0, sized)
        // url NULL: the input is the custom pb, not a path.
        Libav.checkAv(Libav.avformatOpenInput(ctxOut, MemorySegment.NULL), "avformat_open_input(custom source)")
        ctxOut.get(ADDRESS, 0).reinterpret(LibavAbi.FormatContext.SIZEOF)
    } catch (t: Throwable) {
        avioSource?.free(arena.allocate(ADDRESS))
        if (closeArenaOnFailure) arena.close()
        throw avioSource?.behind(t) ?: t
    }
    return OpenedInput(fmtCtx, avioSource)
}

/**
 * Whether a demuxed packet is one the decoder for [streamIndex] can be given.
 *
 * A packet from another stream is not ours, and an empty packet is not a
 * packet: avcodec_send_packet reads a NULL one as the flush signal and
 * refuses a zero-length one that still carries a data pointer with EINVAL,
 * which the feed loops turned into a decode failure. Formats emit them --
 * Theora writes one per repeated frame, so nine of the ten packets of a
 * static clip are empty and playback died on the second. FFmpeg reports one
 * frame for that file and so does this, by skipping an empty packet the way
 * a packet from another stream is skipped.
 */
internal fun decodablePacket(packet: MemorySegment, streamIndex: Int): Boolean =
    packet.get(JAVA_INT, LibavAbi.Packet.STREAM_INDEX) == streamIndex &&
        packet.get(JAVA_INT, LibavAbi.Packet.SIZE) != 0

/**
 * The SWS_CS_* coefficient table for a frame's declared matrix. Streams
 * that declare nothing take the convention players agree on: HD geometry
 * means BT.709, smaller means BT.601.
 */
internal fun swsCoefficientsFor(colorspace: Int, width: Int, height: Int): Int = when (colorspace) {
    LibavAbi.AVCOL_SPC_BT709 -> LibavAbi.SWS_CS_ITU709
    LibavAbi.AVCOL_SPC_FCC -> LibavAbi.SWS_CS_FCC
    LibavAbi.AVCOL_SPC_BT470BG, LibavAbi.AVCOL_SPC_SMPTE170M -> LibavAbi.SWS_CS_ITU601
    LibavAbi.AVCOL_SPC_SMPTE240M -> LibavAbi.SWS_CS_SMPTE240M
    LibavAbi.AVCOL_SPC_BT2020_NCL, LibavAbi.AVCOL_SPC_BT2020_CL -> LibavAbi.SWS_CS_BT2020
    else -> if (width >= 1280 || height >= 720) LibavAbi.SWS_CS_ITU709 else LibavAbi.SWS_CS_ITU601
}

/**
 * Clockwise degrees the consumer must rotate frames for correct display,
 * normalized to 0/90/180/270 -- phone footage carries its orientation as
 * a display-matrix on the stream, and the pixels arrive sideways.
 * av_display_rotation_get reports the matrix's COUNTERclockwise rotation;
 * display applies the inverse. Snapped to the quarter grid: free-angle
 * matrices exist in theory, never in the consumer's files (ROADMAP
 * section 8).
 */
private const val DISPLAY_MATRIX_BYTES = 9L * Int.SIZE_BYTES

internal fun displayRotationDegrees(codecpar: MemorySegment): Int {
    val sideData = codecpar.get(ADDRESS, LibavAbi.CodecParameters.CODED_SIDE_DATA)
    val count = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.NB_CODED_SIDE_DATA)
    if (sideData == MemorySegment.NULL || count == 0) return 0
    val entry = Libav.avPacketSideDataGet(sideData, count, LibavAbi.AV_PKT_DATA_DISPLAYMATRIX)
    if (entry == MemorySegment.NULL) return 0
    val sized = entry.reinterpret(LibavAbi.PacketSideData.SIZEOF)
    val matrix = sized.get(ADDRESS, LibavAbi.PacketSideData.DATA)
    if (matrix == MemorySegment.NULL) return 0
    // av_display_rotation_get takes int32_t[9] and reads all thirty-six
    // bytes unconditionally. The pointer arrives from the container with no
    // length attached and reinterpret does not give it one, so a truncated
    // or hostile entry reads past whatever FFmpeg allocated. FFmpeg guards
    // its own callers the same way (libavutil/dump.c).
    if (sized.get(JAVA_LONG, LibavAbi.PacketSideData.SIZE) < DISPLAY_MATRIX_BYTES) return 0
    val ccw = Libav.avDisplayRotationGet(matrix)
    if (ccw.isNaN()) return 0
    val quarters = Math.round(-ccw / 90.0).toInt()
    return ((quarters % 4) + 4) * 90 % 360
}

/**
 * The container start_time as a non-negative nanosecond offset, 0 when
 * unset. A nonzero start_time (TS captures, some IPTV) means pts are
 * measured from it; subtracting this normalizes the timeline to zero so
 * position runs 0..duration. The same constant shifts every stream, so
 * relative A/V offsets are preserved -- which is why it is the CONTAINER
 * start_time (the min across streams), not each stream's own.
 */
internal fun formatStartTimeNanos(fmtCtx: MemorySegment): Long {
    val startUs = fmtCtx.get(JAVA_LONG, LibavAbi.FormatContext.START_TIME)
    if (startUs == LibavAbi.AV_NOPTS_VALUE) return 0L
    return (startUs * 1_000L).coerceAtLeast(0L)
}

/**
 * Container-reported duration: the AVFormatContext value (microseconds)
 * when present, the stream's own (its time_base) as the fallback, null
 * when the container does not know. Unknowns appear as AV_NOPTS or
 * non-positive values depending on the demuxer; both read as null.
 *
 * The playable SPAN, so that the zero-based position runs 0..span. That is
 * what the value usually already is, and for one family of containers it is
 * not. FFmpeg only computes a duration of its own when the demuxer left one
 * unset, and it computes `end_time - start_time` (libavformat/demux.c,
 * update_stream_timings) -- a span by construction. A demuxer that DID set
 * one is taken verbatim and start_time is never subtracted from it, and
 * Matroska's is the last timestamp rather than the length: measured on a
 * five-second clip muxed with a ten-second offset, mkv and webm declare
 * 15 s where mp4 and mpegts declare 5.
 *
 * The tell is the per-stream duration. Where a container states one, it
 * states a length in that stream's own time base, and the format-level value
 * agrees with it; where none is stated -- matroska -- the format-level value
 * came from the container verbatim and carries the offset with it.
 *
 * The residual: a matroska file whose Duration element really is a length
 * (the spec's reading, and what mkvmerge writes) AND which also carries a
 * nonzero start_time would be understated here by that offset. It is the
 * cheaper way to be wrong. Overstating holds the end of every lap open until
 * media time reaches a mark it never will -- ten seconds of frozen picture
 * per lap, on the measurement above -- while understating ends the lap on
 * time and costs a progress bar the last moments of its travel.
 */
internal fun containerDurationNanos(
    fmtCtx: MemorySegment,
    stream: MemorySegment,
    timeBaseNum: Int,
    timeBaseDen: Int,
): Long? {
    val container = fmtCtx.get(JAVA_LONG, LibavAbi.FormatContext.DURATION)
    if (container != LibavAbi.AV_NOPTS_VALUE && container > 0) {
        val nanos = container * 1_000L
        val start = formatStartTimeNanos(fmtCtx)
        if (start > 0 && nanos > start && !anyStreamDeclaresDuration(fmtCtx)) return nanos - start
        return nanos
    }
    val own = stream.get(JAVA_LONG, LibavAbi.Stream.DURATION)
    if (own != LibavAbi.AV_NOPTS_VALUE && own > 0) return ptsToNanos(own, timeBaseNum, timeBaseDen)
    return null
}

/** Whether any stream states a length of its own -- see [containerDurationNanos]. */
private fun anyStreamDeclaresDuration(fmtCtx: MemorySegment): Boolean {
    for (i in 0 until fmtCtx.get(JAVA_INT, LibavAbi.FormatContext.NB_STREAMS)) {
        val d = streamAt(fmtCtx, i).get(JAVA_LONG, LibavAbi.Stream.DURATION)
        if (d != LibavAbi.AV_NOPTS_VALUE && d > 0) return true
    }
    return false
}

/** The stream at [index] of an opened format context. */
internal fun streamAt(fmtCtx: MemorySegment, index: Int): MemorySegment {
    val streams = fmtCtx.get(ADDRESS, LibavAbi.FormatContext.STREAMS)
        .reinterpret((index + 1L) * ADDRESS.byteSize())
    return streams.getAtIndex(ADDRESS, index.toLong()).reinterpret(LibavAbi.Stream.SIZEOF)
}

/** A single value out of an AVDictionary; null for NULL dict or absent key. */
internal fun dictValue(dict: MemorySegment, key: MemorySegment): String? {
    if (dict == MemorySegment.NULL) return null
    val entry = Libav.avDictGet(dict, key)
    if (entry == MemorySegment.NULL) return null
    val value = entry.reinterpret(LibavAbi.DictEntry.SIZEOF).get(ADDRESS, LibavAbi.DictEntry.VALUE)
    return if (value == MemorySegment.NULL) null else value.reinterpret(Long.MAX_VALUE).getString(0)
}

/** What FFmpeg calls the demuxer that opened [fmtCtx], empty where none did. */
internal fun demuxerName(fmtCtx: MemorySegment): String {
    val format = fmtCtx.get(ADDRESS, LibavAbi.FormatContext.IFORMAT)
    if (format == MemorySegment.NULL) return ""
    return format.reinterpret(LibavAbi.InputFormat.SIZEOF).get(ADDRESS, LibavAbi.InputFormat.NAME)
        .reinterpret(Long.MAX_VALUE).getString(0)
}

/**
 * The container's format-level tags (title, artist, ...), demuxer-cased.
 *
 * Ogg has no such level. Each of its streams carries a comment header, and what
 * a song or a film is called is in the one of the stream the file is about: the
 * picture where there is one, and the sound otherwise. Elsewhere a stream's own
 * tags are about the stream (its language, the name of a track) and stay out.
 */
internal fun containerTags(fmtCtx: MemorySegment, arena: Arena): Map<String, String> {
    val own = dictionary(fmtCtx.get(ADDRESS, LibavAbi.FormatContext.METADATA), arena)
    if (own.isNotEmpty() || demuxerName(fmtCtx) != "ogg") return own
    val streams = (0 until fmtCtx.get(JAVA_INT, LibavAbi.FormatContext.NB_STREAMS)).map { streamAt(fmtCtx, it) }
        .filter { it.get(JAVA_INT, LibavAbi.Stream.DISPOSITION) and LibavAbi.AV_DISPOSITION_ATTACHED_PIC == 0 }
    fun first(type: Int) = streams.firstOrNull {
        it.get(ADDRESS, LibavAbi.Stream.CODECPAR).reinterpret(LibavAbi.CodecParameters.SIZEOF)
            .get(JAVA_INT, LibavAbi.CodecParameters.CODEC_TYPE) == type
    }
    val about = first(LibavAbi.AVMEDIA_TYPE_VIDEO) ?: first(LibavAbi.AVMEDIA_TYPE_AUDIO) ?: return own
    return dictionary(about.get(ADDRESS, LibavAbi.Stream.METADATA), arena)
}

/** All of an AVDictionary, empty for NULL. */
private fun dictionary(dict: MemorySegment, arena: Arena): Map<String, String> {
    if (dict == MemorySegment.NULL) return emptyMap()
    val emptyKey = arena.allocateFrom("")
    val tags = mutableMapOf<String, String>()
    var entry = MemorySegment.NULL
    while (true) {
        entry = Libav.avDictGet(dict, emptyKey, entry, LibavAbi.AV_DICT_IGNORE_SUFFIX)
        if (entry == MemorySegment.NULL) return tags
        val sized = entry.reinterpret(LibavAbi.DictEntry.SIZEOF)
        val key = sized.get(ADDRESS, LibavAbi.DictEntry.KEY)
        val value = sized.get(ADDRESS, LibavAbi.DictEntry.VALUE)
        if (key != MemorySegment.NULL && value != MemorySegment.NULL) {
            tags[key.reinterpret(Long.MAX_VALUE).getString(0)] = value.reinterpret(Long.MAX_VALUE).getString(0)
        }
    }
}

/** The container's chapter list, titles included, on the zero-based timeline. */
internal fun containerChapters(fmtCtx: MemorySegment, arena: Arena, startTimeNanos: Long): List<Chapter> {
    val count = fmtCtx.get(JAVA_INT, LibavAbi.FormatContext.NB_CHAPTERS)
    if (count == 0) return emptyList()
    val titleKey = arena.allocateFrom("title")
    val array = fmtCtx.get(ADDRESS, LibavAbi.FormatContext.CHAPTERS)
        .reinterpret(count.toLong() * ADDRESS.byteSize())
    val chapters = mutableListOf<Chapter>()
    for (i in 0 until count) {
        val chapter = array.getAtIndex(ADDRESS, i.toLong()).reinterpret(LibavAbi.Chapter.SIZEOF)
        val num = chapter.get(JAVA_INT, LibavAbi.Chapter.TIME_BASE)
        val den = chapter.get(JAVA_INT, LibavAbi.Chapter.TIME_BASE + 4)
        chapters += Chapter(
            startNanos = (ptsToNanos(chapter.get(JAVA_LONG, LibavAbi.Chapter.START), num, den) - startTimeNanos)
                .coerceAtLeast(0L),
            endNanos = (ptsToNanos(chapter.get(JAVA_LONG, LibavAbi.Chapter.END), num, den) - startTimeNanos)
                .coerceAtLeast(0L),
            title = dictValue(chapter.get(ADDRESS, LibavAbi.Chapter.METADATA), titleKey),
        )
    }
    return chapters
}

/** Codec ids whose subtitle decoders emit ASS event lines (text path). */
/**
 * Whether a subtitle codec produces text or a picture.
 *
 * Asked of the library, because a list of ours is a list of the codecs
 * somebody remembered. Everything outside it fell to the bitmap branch,
 * whose decoders emit ASS rects that branch skips -- so microdvd, sami,
 * plain text, TTML and the rest selected cleanly, reported themselves
 * active, ran a demux thread and drew nothing at all, with no error
 * anywhere. The descriptor answers for every codec, including the ones
 * added after this was written.
 *
 * The old list survives as the fallback for an id the library does not
 * describe, which is not a case that should arise.
 */
internal fun isTextSubtitleCodec(codecId: Int): Boolean {
    val descriptor = Libav.avcodecDescriptorGet(codecId)
    if (descriptor == MemorySegment.NULL) return codecId in FALLBACK_TEXT_SUBTITLE_CODECS
    val props = descriptor.reinterpret(LibavAbi.CodecDescriptor.SIZEOF)
        .get(JAVA_INT, LibavAbi.CodecDescriptor.PROPS)
    if (props and LibavAbi.AV_CODEC_PROP_BITMAP_SUB != 0) return false
    return props and LibavAbi.AV_CODEC_PROP_TEXT_SUB != 0
}

private val FALLBACK_TEXT_SUBTITLE_CODECS = setOf(
    LibavAbi.AV_CODEC_ID_ASS,
    LibavAbi.AV_CODEC_ID_SSA,
    LibavAbi.AV_CODEC_ID_SUBRIP,
    LibavAbi.AV_CODEC_ID_MOV_TEXT,
    LibavAbi.AV_CODEC_ID_WEBVTT,
)

/**
 * Probes a standalone subtitle file (.srt, .ass -- anything libav
 * demuxes); empty on any failure, fail closed. [ids] assigns the
 * player's selection handles (negative for externals).
 */
internal fun probeSubtitleFile(file: Path, ids: (Int) -> Int): List<SubtitleTrack> {
    val arena = Arena.ofConfined()
    try {
        val ctxOut = arena.allocate(ADDRESS)
        if (Libav.avformatOpenInput(ctxOut, arena.allocateFrom(file.toString())) < 0) return emptyList()
        val fmtCtx = ctxOut.get(ADDRESS, 0).reinterpret(LibavAbi.FormatContext.SIZEOF)
        try {
            if (Libav.avformatFindStreamInfo(fmtCtx) < 0) return emptyList()
            return enumerateSubtitleTracks(fmtCtx, arena, externalPath = file, ids = ids)
        } finally {
            val ptrPtr = arena.allocate(ADDRESS)
            ptrPtr.set(ADDRESS, 0, fmtCtx)
            Libav.avformatCloseInput(ptrPtr)
        }
    } catch (_: Throwable) {
        return emptyList()
    } finally {
        arena.close()
    }
}

/**
 * The container's subtitle streams. Embedded tracks use their stream
 * index as the id; external files get player-assigned negatives via
 * [ids]. Attachment streams (fonts) are a different codec type and
 * never appear here.
 */
internal fun enumerateSubtitleTracks(
    fmtCtx: MemorySegment,
    arena: Arena,
    externalPath: Path? = null,
    ids: (Int) -> Int = { it },
): List<SubtitleTrack> {
    val languageKey = arena.allocateFrom("language")
    val titleKey = arena.allocateFrom("title")
    val tracks = mutableListOf<SubtitleTrack>()
    for (i in 0 until fmtCtx.get(JAVA_INT, LibavAbi.FormatContext.NB_STREAMS)) {
        val stream = streamAt(fmtCtx, i)
        val codecpar = stream.get(ADDRESS, LibavAbi.Stream.CODECPAR)
            .reinterpret(LibavAbi.CodecParameters.SIZEOF)
        if (codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_TYPE) != LibavAbi.AVMEDIA_TYPE_SUBTITLE) continue
        val codecId = codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_ID)
        val metadata = stream.get(ADDRESS, LibavAbi.Stream.METADATA)
        val disposition = stream.get(JAVA_INT, LibavAbi.Stream.DISPOSITION)
        tracks += SubtitleTrack(
            id = ids(i),
            streamIndex = i,
            language = dictValue(metadata, languageKey),
            title = dictValue(metadata, titleKey),
            codecName = Libav.avcodecGetName(codecId).reinterpret(Long.MAX_VALUE).getString(0),
            isText = isTextSubtitleCodec(codecId),
            isDefault = disposition and LibavAbi.AV_DISPOSITION_DEFAULT != 0,
            isForced = disposition and LibavAbi.AV_DISPOSITION_FORCED != 0,
            externalPath = externalPath,
        )
    }
    return tracks
}

/**
 * The first attached picture's encoded bytes (png/jpeg as stored) --
 * the cover art of mp3/flac/m4a. The consumer decodes them; shipping
 * raw bytes keeps the image-decoder choice theirs. Null when none.
 */
internal fun attachedCoverArt(fmtCtx: MemorySegment): ByteArray? {
    for (i in 0 until fmtCtx.get(JAVA_INT, LibavAbi.FormatContext.NB_STREAMS)) {
        val stream = streamAt(fmtCtx, i)
        if (stream.get(JAVA_INT, LibavAbi.Stream.DISPOSITION) and LibavAbi.AV_DISPOSITION_ATTACHED_PIC == 0) continue
        // attached_pic is an AVPacket embedded by value in the stream.
        val size = stream.get(JAVA_INT, LibavAbi.Stream.ATTACHED_PIC + LibavAbi.Packet.SIZE)
        if (size <= 0) continue
        val data = stream.get(ADDRESS, LibavAbi.Stream.ATTACHED_PIC + LibavAbi.Packet.DATA)
        if (data == MemorySegment.NULL) continue
        val bytes = ByteArray(size)
        MemorySegment.copy(data.reinterpret(size.toLong()), JAVA_BYTE, 0, bytes, 0, size)
        return bytes
    }
    return null
}

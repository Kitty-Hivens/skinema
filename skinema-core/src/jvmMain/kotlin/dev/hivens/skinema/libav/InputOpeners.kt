package dev.hivens.skinema.libav

/** The picture of this input, as a frame source. */
internal actual fun ResolvedInput.openFrames(hardware: HwAccel, movable: Boolean): FrameSource = when (this) {
    is ResolvedInput.File -> if (movable) VideoDecoder.openMovable(path, hardware) else VideoDecoder.open(path, hardware)
    is ResolvedInput.Seekable ->
        if (movable) VideoDecoder.openMovable(shared.cursor(), hardware) else VideoDecoder.open(shared.cursor(), hardware)
    is ResolvedInput.Live -> VideoDecoder.openLane(demux(), hardware, movable)
    is ResolvedInput.Apart -> picture.openFrames(hardware, movable)
}

/** The sound of this input, or null when it has none. Same contract as [AudioDecoder.openOrNull]. */
internal actual fun ResolvedInput.openSound(streamIndex: Int?, movable: Boolean): AudioDecoder? = when (this) {
    is ResolvedInput.File ->
        if (movable) AudioDecoder.openMovable(path, streamIndex) else AudioDecoder.openOrNull(path, streamIndex)
    is ResolvedInput.Seekable ->
        if (movable) AudioDecoder.openMovable(shared.cursor(), streamIndex) else AudioDecoder.openOrNull(shared.cursor(), streamIndex)
    is ResolvedInput.Live -> AudioDecoder.openLane(demux(), streamIndex, movable)
    is ResolvedInput.Apart -> sound.openSound(streamIndex, movable)
}

/** The shared demuxer over a forward-only stream, opened by whichever side asks first. */
internal fun ResolvedInput.Live.demux(): SharedDemux = attach { SharedDemux.open(it) }

/**
 * Tells a forward-only stream's demuxer that every side that is going to read
 * it has taken its lane, so the lanes it made ready for nobody can go.
 */
internal actual fun ResolvedInput.settle() {
    ((this as? ResolvedInput.Live)?.attachedOrNull() as? SharedDemux)?.settle()
}

package dev.hivens.skinema.libav

/** The picture of this input, as a frame source. */
internal actual fun ResolvedInput.openFrames(hardware: HwAccel, movable: Boolean): FrameSource = when (this) {
    is ResolvedInput.File ->
        if (movable) VideoDecoder.openMovable(path, hardware, stretches()) else VideoDecoder.open(path, hardware, stretches())
    is ResolvedInput.Seekable ->
        if (movable) {
            VideoDecoder.openMovable(shared.cursor(), hardware, stretches())
        } else {
            VideoDecoder.open(shared.cursor(), hardware, stretches())
        }
    is ResolvedInput.Live -> VideoDecoder.openLane(demux(), hardware, movable)
    is ResolvedInput.Apart -> picture.openFrames(hardware, movable)
}

/** The sound of this input, or null when it has none. Same contract as [AudioDecoder.openOrNull]. */
internal actual fun ResolvedInput.openSound(streamIndex: Int?, movable: Boolean): AudioDecoder? = when (this) {
    is ResolvedInput.File ->
        if (movable) {
            AudioDecoder.openMovable(path, streamIndex, stretches())
        } else {
            AudioDecoder.openOrNull(path, streamIndex, stretches())
        }
    is ResolvedInput.Seekable ->
        if (movable) {
            AudioDecoder.openMovable(shared.cursor(), streamIndex, stretches())
        } else {
            AudioDecoder.openOrNull(shared.cursor(), streamIndex, stretches())
        }
    is ResolvedInput.Live -> AudioDecoder.openLane(demux(), streamIndex, movable)
    is ResolvedInput.Apart -> sound.openSound(streamIndex, movable)
}

/** Where the times of this file start over, for every reader of it. */
internal fun ResolvedInput.File.stretches(): Stretches = findings.once(::Stretches)

/** The same for a stream every side reads through a cursor. */
internal fun ResolvedInput.Seekable.stretches(): Stretches = findings.once(::Stretches)

/** The shared demuxer over a forward-only stream, opened by whichever side asks first. */
internal fun ResolvedInput.Live.demux(): SharedDemux = attach { SharedDemux.open(it) }

/**
 * Tells a forward-only stream's demuxer that every side that is going to read
 * it has taken its lane, so the lanes it made ready for nobody can go.
 */
internal actual fun ResolvedInput.settle() {
    ((this as? ResolvedInput.Live)?.attachedOrNull() as? SharedDemux)?.settle()
}

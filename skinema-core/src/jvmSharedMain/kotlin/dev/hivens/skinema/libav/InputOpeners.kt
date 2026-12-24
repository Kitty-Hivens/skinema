package dev.hivens.skinema.libav

/**
 * The picture of this input, as a frame source, on whichever reader the platform has for its kind.
 *
 * The thread that opens it owns it, and on the desktop anything else is an
 * exception. [movable] gives that check up for a session the player opens on
 * one thread and hands, once, to another.
 */
internal expect fun ResolvedInput.openFrames(hardware: HwAccel, movable: Boolean = false): FrameSource

/** The sound of this input, or null when it has none. Same contract as [AudioDecoder.openOrNull], and [movable] as [openFrames]. */
internal expect fun ResolvedInput.openSound(streamIndex: Int?, movable: Boolean = false): AudioDecoder?

/**
 * Says every side that is going to read a forward-only stream has opened, so
 * the platform's shared reader can let go of what it kept ready for nobody.
 */
internal expect fun ResolvedInput.settle()

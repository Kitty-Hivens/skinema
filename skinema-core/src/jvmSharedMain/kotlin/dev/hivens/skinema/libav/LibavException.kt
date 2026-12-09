package dev.hivens.skinema.libav

/** The byte stream did not decode, or a libav call refused it. */
open class LibavException(message: String) : RuntimeException(message)

/**
 * The file carries nothing to show: no video stream at all, or only an
 * attached picture. Not a failure -- a player answers it by playing the
 * sound frameless -- which is exactly why it is its own type. Read off the
 * base type instead, every OTHER way an open can fail reads as "no video"
 * too: an undecodable codec, a truncated file with no dimensions, a refused
 * hardware-decode request. Those are failures, and turning them into silent
 * audio-only playback is the opposite of failing closed.
 */
class NoVideoStreamException(message: String) : LibavException(message)

/**
 * One picture could not be brought back from the device, and nothing else is
 * wrong. A decoded frame lives in GPU memory until it is downloaded, and the
 * download can fail for a frame whose decode the device did not finish: the
 * driver answers the synchronisation rather than the copy, so the picture is
 * already lost by the time anything here asks for it.
 *
 * Its own type because it is the one decode error that costs a frame instead
 * of a session, and it used to cost the session. A download failure was fatal
 * by design, on the reasoning that decoding on the device has nothing to fall
 * back to mid-stream. On a run of exact seeks a single refused surface then
 * ended playback outright, where every other player on the machine drops the
 * picture and carries on. Measured on an Intel Iris Xe over VAAPI:
 * `vaSyncSurface` answered `VA_STATUS_ERROR_OPERATION_FAILED` once, for one
 * surface, after about fifty landings.
 *
 * A caller that was decoding forward skips this picture and asks for the next.
 * A caller that had already committed to this one (a seek landing) publishes
 * nothing for it and lets the next frame take the screen. Enough of these in
 * a row is a device that has stopped answering rather than one bad surface,
 * and the decoder moves itself to software at that point.
 */
class LostPictureException(message: String) : LibavException(message)

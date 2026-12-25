package dev.hivens.skinema.player

import dev.hivens.skinema.Debug
import dev.hivens.skinema.audio.PreparedSound
import dev.hivens.skinema.audio.prepareSound
import dev.hivens.skinema.libav.FrameSource
import dev.hivens.skinema.libav.LibavException
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.ResolvedInput
import dev.hivens.skinema.libav.VideoDecoder
import dev.hivens.skinema.libav.resolve
import dev.hivens.skinema.libav.settle
import java.util.concurrent.CompletableFuture

/** A file opened and decoded as far as its first picture and its first samples. */
internal class OpenedSource(
    val input: ResolvedInput,
    val frames: FrameSource?,
    /** The first frame, still unconverted; null for a file with none, or with no picture asked for. */
    val first: VideoDecoder.RgbaFrame?,
    val sound: PreparedSound?,
)

/** Why a file that opened is no file to play: it names a picture and holds none, and there is no sound to play without it. */
internal fun givesNothing(input: ResolvedInput) =
    LibavException("${input.label} opens, and gives not one picture and nothing to hear")

/**
 * The file a player goes on to when the one playing ends.
 *
 * Opened on a thread of its own, because both threads that could do it are busy
 * with the file playing: an open that takes longer than the sound line holds
 * would be heard as a gap in the song before.
 *
 * It belongs to whoever calls [take], and until then [discard] closes it,
 * whether the open has finished or not.
 */
internal class NextSource(
    val wanted: MediaInput,
    /** Which of the files asked for this is, counted from one. Asked for again as something else it is a later one. */
    var order: Int,
    private val picture: Boolean,
    private val sound: Boolean,
    private val openFrames: (ResolvedInput) -> FrameSource,
    private val onReady: () -> Unit,
) {
    /** Completes with the file, or with why it will not play in a player of this shape. */
    val ready = CompletableFuture<OpenedSource>()

    private val lock = Any()

    // Guarded by [lock].
    private var input: ResolvedInput? = null
    private var opened: OpenedSource? = null
    private var discarded = false

    init {
        Thread(::open, "skinema-next").apply {
            isDaemon = true
            start()
        }
    }

    private fun open() {
        var resolved: ResolvedInput? = null
        var frames: FrameSource? = null
        var prepared: PreparedSound? = null
        try {
            val r = wanted.resolve().also { resolved = it }
            synchronized(lock) {
                if (discarded) throw LibavException("dropped before it was opened")
                input = r
            }
            val first = if (picture) openFrames(r).also { frames = it }.nextFrame(convert = false) else null
            if (sound) {
                // Under a picture a file whose sound will not play is a silent
                // file. Without one there is nothing else to it.
                prepared = if (picture) {
                    runCatching { prepareSound(r) }.onFailure { Debug.trace("the next file's sound will not open", it) }.getOrNull()
                } else {
                    prepareSound(r) ?: throw LibavException("${r.label} carries no sound this build can play")
                }
            }
            if (picture && first == null && prepared == null) throw givesNothing(r)
            r.settle()
            val result = OpenedSource(r, frames, first, prepared)
            synchronized(lock) {
                if (discarded) throw LibavException("dropped while it was opening")
                opened = result
            }
            ready.complete(result)
        } catch (t: Throwable) {
            close(frames, prepared, resolved)
            ready.completeExceptionally(t)
        }
        onReady()
    }

    /** The opened file, now the caller's to close. Only once [ready] has completed with it. */
    fun take(): OpenedSource = synchronized(lock) {
        checkNotNull(opened).also { opened = null }
    }

    /** Breaks a read the open is stuck in. Waits for nothing. */
    fun interrupt() {
        synchronized(lock) { input }?.interrupt()
    }

    /**
     * Closes the file, or has the open close it when it gets there. [soundTaken]
     * when the audio side holds the sound, which is then its own to close.
     */
    fun discard(soundTaken: Boolean = false) {
        val (left, stuckIn) = synchronized(lock) {
            discarded = true
            (opened to input).also { opened = null }
        }
        if (left == null) {
            stuckIn?.interrupt()
        } else {
            close(left.frames, left.sound.takeIf { !soundTaken }, left.input)
        }
    }

    private fun close(frames: FrameSource?, sound: PreparedSound?, input: ResolvedInput?) {
        runCatching { frames?.close() }.onFailure { Debug.trace("closing the picture of a next file", it) }
        runCatching { sound?.close() }.onFailure { Debug.trace("closing the sound of a next file", it) }
        input?.release()
    }
}

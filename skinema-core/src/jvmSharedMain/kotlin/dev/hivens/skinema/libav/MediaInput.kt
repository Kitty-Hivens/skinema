package dev.hivens.skinema.libav

import java.nio.file.Path

/**
 * What a player plays or a transcoder reads: a file, bytes a consumer hands
 * over, or a picture and a sound that come apart.
 */
sealed interface MediaInput {

    /** A file on disk. */
    data class File(val path: Path) : MediaInput

    /**
     * Bytes from a [MediaSource]: a download, memory, segments a streaming
     * companion fetches. The reader that takes it owns it from then on and
     * closes it when it is done with it.
     */
    data class Stream(val source: MediaSource) : MediaInput

    /**
     * The picture of one input with the sound of another, on one timeline that
     * both start at zero of. Video services keep the two apart above their
     * smallest sizes. What else either holds is left alone: a sound track
     * beside [picture] is not offered, and neither is a picture beside [sound].
     * Tags, chapters and subtitles are [picture]'s.
     *
     * Each is a file or a stream that can seek. One that reads forward only
     * cannot be moved to where the other is, so it fails the open.
     */
    data class Apart(val picture: MediaInput, val sound: MediaInput) : MediaInput {
        init {
            require(picture !is Apart && sound !is Apart) { "each part of an input that comes apart is one input" }
            require(picture !is Stream || picture != sound) { "one stream cannot be both parts, since each is read on its own" }
        }
    }
}

/** Whether whoever is handed this input reads it once: it closes a stream when it moves off it. */
internal val MediaInput.playsOnce: Boolean
    get() = when (this) {
        is MediaInput.File -> false
        is MediaInput.Stream -> true
        is MediaInput.Apart -> picture.playsOnce || sound.playsOnce
    }

# Encoding

`dev.hivens.skinema.encode.MediaWriter` is the inverse of the player:
you push RGBA8888 frames (and optionally S16LE stereo PCM) and it
encodes and muxes them into a file. Same bindings, same fail-closed
discipline -- any libav refusal throws `LibavException`, and `close()`
still releases everything.

Which encoders you get is a property of the native tier. `core` carries
none. `decode` carries every encoder that adds no GPL surface -- AV1
(`libsvtav1`), Opus (`libopus`), AAC and FLAC, plus `h264_vaapi` and
`hevc_vaapi` on Linux, where the codec runs in the GPU driver. `full` adds
`libx264` and `libx265`, the software H.264 and HEVC encoders, and is GPL
because they are. Pick the tier for what you need to write; a missing
encoder is refused by name when you open the writer.

On Android the writer is the device's MediaCodec encoders and the platform
muxer: no tiers, no mkv, encoder options and the VAAPI device ignored. Name
codecs by family (`h264`, `hevc`, `av1`, `vp9`, `vp8`, `aac`, `opus`, `flac`)
in shared code and each platform picks its own encoder. See
[android.md](android.md) for the containers it writes.

```kotlin
MediaWriter.open(
    Path.of("out.mp4"),
    VideoEncodeConfig("libx264", width = 1280, height = 720, fps = 30),
).use { writer ->
    repeat(90) { i ->
        writer.writeFrame(rgba, ptsNanos = i * 33_333_333L)
    }
    writer.finish()
}
```

The muxer is inferred from the extension: mp4/mov, mkv and webm for
pictures, and `.opus`, `.flac` and `.wav` for sound on its own.

Sound on its own is a second `open`:

```kotlin
MediaWriter.open(Path.of("out.opus"), AudioEncodeConfig("libopus", 48_000)).use { writer ->
    writer.writeAudio(pcm)      // interleaved S16LE stereo
    writer.finish()
}
```

Two entries rather than a nullable video parameter, so a writer with no
streams at all cannot be asked for. `writeFrame` on an audio-only writer
is refused by name, the way `writeAudio` already refuses on one opened
without sound. An audio-only mp4 or mkv is equally legal -- the
extension picks the container, not the number of streams.

## Configuration

```kotlin
VideoEncodeConfig(
    codecName: String,                        // an FFmpeg encoder name, or a family name (h264, av1, ...)
    width: Int,
    height: Int,
    fps: Int,                                 // rate-control hint, not a hard cadence
    bitRate: Long = 0,                        // 0 leaves the encoder on its quality default
    options: Map<String, String> = emptyMap(),// the encoder's private options
    device: String? = null,                   // a GPU render node, for a hardware encoder
)

AudioEncodeConfig(
    codecName: String,
    sampleRate: Int,                          // input and output rate; nothing resamples
    bitRate: Long = 0,
    options: Map<String, String> = emptyMap(),
)
```

`width` and `height` must be positive and **even**, and `fps` positive. The
even constraint belongs to the encoders: every one any tier ships takes a
chroma-subsampled format (yuv420p in software, NV12 on the GPU), and a
subsampler cannot halve an odd side. `Transcoder` takes its geometry from the
source, so an odd-sided file -- a cropped clip, an unusual capture -- is
refused rather than quietly padded.

Those are argument checks and they throw `IllegalArgumentException`, not
`LibavException`. So do a frame whose byte count does not match the configured
size and a PCM buffer that is not a whole number of stereo samples.
`LibavException` is what a *libav* refusal becomes; a
`catch (e: LibavException)` around the encode does not see these, the same way
it does not see the `WrongThreadException` above.

Nothing is assumed about what an encoder takes. The pixel format and the
sample format are both negotiated: the writer asks the encoder what it
accepts and converts into that, so `libsvtav1`, `flac` and `libopus` work
without being special-cased, and so do encoders no bundle carries. A sample
rate the encoder does not support is refused by name rather than as a bare
errno.

The RGB encoders are worth naming separately, because they are the ones the
negotiation was written for and none of them ships here: `libx264rgb`,
`prores` and `qtrle` take RGB pixel formats and no yuv420p at all, and they
reach the writer only through a fuller FFmpeg pointed at with
`SKINEMA_LIBAV_DIR`. What the bundles carry is the table in the README, and
that table is what a shipped tier can be held to.

## One thread owns the writer

`MediaWriter` keeps a confined `Arena`, so `open`, every `writeFrame` and
`writeAudio`, `finish` and `close` must all happen on the thread that called
`open`. Anything else throws `WrongThreadException` out of FFM rather than a
`LibavException`, so a `catch (e: LibavException)` around the encode will not
see it.

`Transcoder` inherits that: it opens its decoder and its writer inside `open`
and `run`, so `Transcoder.open(...)` on one thread and `run()` on another
throws. `cancel()` is the exception -- it sets a volatile and is safe from
anywhere, which is what makes it the way to stop a run from a UI thread.

This bites hardest in a coroutine. `Transcoder.open(...).use { it.run() }`
split across a dispatcher boundary -- open on the caller, `run()` inside
`withContext`, `close()` back on the caller through `use` -- throws. Code that
works today because its only suspension point is `ensureActive()` (which never
actually suspends) breaks the moment a `yield()` or a `delay()` is added for
cancellation responsiveness.

## Timing, which is the part that bites

Video timestamps are yours: `writeFrame(rgba, ptsNanos)` takes the
position on whatever timeline you are building, and frames must arrive
in non-decreasing order.

Audio timestamps are not. `writeAudio(pcm)` has no time argument -- the
audio track's time is the running sample count from the first sample you
pushed, so it always starts at zero.

**The two must therefore share an origin.** If you re-encode a segment
that begins five seconds into a source and pass the source's absolute
`ptsNanos`, the video track starts at five seconds and the audio at
zero, and the result plays with a permanent five-second offset that
nothing reports. Rebase your video timestamps to zero.

Equal timestamps are not safe either, whatever "non-decreasing"
suggests: mp4/mov reject a packet whose dts does not advance, and
timestamps are carried at microsecond resolution, so two frames less
than a microsecond apart collapse into one tick. Matroska tolerates it
and writes a zero-duration frame instead. Give every frame its own time.

## Pushing both streams

`writeFrame` and `writeAudio` are independent, and the muxer interleaves
by dts -- which means it holds packets from one stream until the other
catches up. Push them roughly in step.

Pushing ten minutes of video and only then the audio is not a slow path,
it is an unbounded one: libavformat queues the entire video elementary
stream in native memory, outside the JVM heap, waiting for the first
audio packet. The mirror case is the same. A writer opened with an
`AudioEncodeConfig` whose caller never calls `writeAudio` at all has the
same shape.

## Finishing

```kotlin
fun finish()    // drain both encoders, write the container index
fun close()     // release everything; writes the index if finish() did not
```

`finish()` is what completes the file. `close()` alone leaves a
best-effort attempt at the index -- better than nothing for a `use`
block that threw, but not the intended path.

`finish()` is retryable in its encoder drains and not in its last step:
`av_write_trailer` tears the muxer down whether it succeeded or failed,
so it is attempted exactly once, ever. If that attempt fails -- a full
disk is the realistic case -- the failure is what every later `finish()`
reports, because the container has no index and no second attempt can
give it one. Freeing the disk and retrying will not save that file.

## Transcoding a file

`Transcoder` is the join between the two halves: it reads a file with the
decoders and writes another with `MediaWriter`.

```kotlin
Transcoder.open(
    MediaInput.File(Path.of("in.mkv")),
    Path.of("out.mp4"),
    TranscodeConfig(videoCodec = "libx264", audioCodec = "aac"),
).use { it.run() }
```

Geometry is not in the config on purpose -- it comes from the source,
because this converts a file rather than resizing one. `fps = 0` (the
default) measures the source's own cadence from its first two frames;
either way it is a rate-control hint, since the timing that reaches the
file is each frame's own timestamp. `audioCodec = null` drops the sound.

The input is a `MediaInput`, so a stream transcodes as a file does: a
`MediaInput.Stream` over a `MediaSource` you fetch yourself. The transcoder
owns it from `open` on and closes it with itself. On Android a stream that
reads forward only gives its picture alone, and asking for its sound as well
is refused by name (see [android.md](android.md#streams)).

`run()` blocks until the source ends, and is one-shot. `cancel()` stops
it at the next frame and still writes the trailer, so a cancelled
transcode leaves a shorter file that plays rather than a broken one --
finished, not paused. Calling `run()` again is refused: it would open a
second writer on the same path, and that truncates the file the first
run completed. Transcode the rest with a new `Transcoder` and a new
output. `framesWritten` and `positionNanos` are volatile and readable
from another thread; against `durationNanos` the second one is your
progress bar.

**It re-renders; it does not copy streams.** Frames leave the decoder as
RGBA and enter the encoder as RGBA, so each one is converted twice --
out of the source's chroma layout and back into the encoder's. That
costs a chroma generation and two swscale passes per frame. If what you
want is the same codec you already have, the fastest correct answer is
not to decode it at all, and that is a thing this cannot do.

What it does carry is the timing, which is the part you cannot get right
from outside: the audio origin and the interleave cadence, both described
above. It also applies the source's rotation rather than passing it on --
the writer has no orientation tag, and a silently sideways file is the
worse answer -- so a quarter-turned source comes out upright with its
sides swapped.

## Hardware encode

Naming a GPU encoder (`h264_vaapi`, `hevc_vaapi`) switches the path: the
frame is converted to NV12, uploaded to a surface from a GPU pool, and
encoded there. `device` picks the render node; null takes the first one
that opens.

It is fail-closed. If the device cannot be opened or an upload is
refused, the writer throws -- it does not quietly fall back to software,
because a caller who asked for the GPU asked for a reason and a silent
fallback is a performance cliff nobody is told about.

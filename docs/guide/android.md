# Android

The same API runs on Android, on a different engine. On the desktop the
player decodes through FFmpeg on threads of its own. On Android it plays
through Media3 (ExoPlayer) on the platform's MediaCodec decoders, which
decode on the phone's video hardware at a fraction of the power a software
decode costs. Your shared code calls the same `VideoPlayer`, `VideoDecoder`,
`AudioDecoder`, `MediaWriter`, `Transcoder` and `VideoSurface` on both, and
this page lists where the answers differ.

## Dependencies

```kotlin
implementation("dev.hivens:skinema-compose:0.10.1")   // brings -core
```

```kotlin
// The decoders are the phone's hardware only when asked: the default is the
// desktop's, HwAccel.OFF, which on Android means the software decoders.
val player = VideoPlayer(MediaInput.File(path), loop = true, hardware = HwAccel.AUTO)
```

The same coordinate as on the desktop: Gradle picks the Android variant from
the module metadata, in an Android module or in a multiplatform module's
Android source set. There is no natives jar to add, since nothing native is
shipped for Android. `skinema-skiko` is desktop only and is not pulled in.

| Floor   | Value                                                                           |
|---------|---------------------------------------------------------------------------------|
| minSdk  | 29 (Android 10)                                                                 |
| Engine  | Media3 1.11.1 (Apache-2.0), with the Guava and androidx libraries it depends on |
| Compose | Compose Multiplatform 1.12, or the androidx Compose it resolves to              |

A Maven, sbt or Bazel build of the desktop library names `skinema-core-jvm`
and `skinema-compose-jvm`: those tools read the root POM of a multiplatform
module, which carries no classes. Gradle needs nothing of that.

## No context to pass

The shared API takes no Android `Context`, so a player opens the same way in
shared code on both platforms. The library's manifest declares a provider
that records the application context when the app starts and does nothing
else: it answers no queries and stores nothing. An app that removes it from
its merged manifest calls `AppContext.install(context)` once, before the first
player.

## What leaves the phone

Nothing the library sends. The player reads files through Media3's file data
source and a consumer's `MediaSource` through an adapter of the library's own,
and nothing else, so no network data source is wired and the library needs no
INTERNET permission. Two Media3 defaults are turned off
where the player is built, because both are on unless asked: platform
diagnostics, which report every playback session to the system's media
metrics service from Android 12 on, and the default bandwidth meter, which
reads the network's country and watches its type. The platform's own codec
framework keeps the metrics it records for every app, which no app can turn
off.

Media3's manifests ask for ACCESS_NETWORK_STATE and WAKE_LOCK, for features
this library never turns on. Both are normal permissions, granted at install
without a prompt. They are left in the merged manifest, because a library
cannot remove them from Media3 alone: a removal there takes them from every
other library in the app as well, one that checks the network included. An
app that wants them gone adds `tools:node="remove"` for each to its own
manifest, knowing it applies to everything in the app.

## Frames

`acquireFrame` works as on the desktop: RGBA8888, straight alpha, tightly
packed. The frames are drawn on the GPU into images the player owns, and
`acquireFrame` copies one out.

Android adds `acquireFrameBitmap`, which wraps the same image as a hardware
`Bitmap` with no copy. The frame is borrowed until you close it: a consumer
that keeps one past the next frame holds a buffer the player cannot reuse,
and one that never closes them stops the picture once the player's five
images are out. After `offerAgain` the same image can be out twice, and stays
readable until both are closed. `VideoFrameHolder` in `skinema-compose` is the shared way to
hold frames for drawing, and on Android it holds these. Its `planes` parameter is
the desktop's and changes nothing here, and `drawnFrom` reads `HardwareImage`.

`rotationDegrees` is always zero, because the platform applies the file's
orientation as it renders. The frames arrive already turned.

## Constructor parameters

| Parameter         | On Android                                                                                                                                                                                     |
|-------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `explicitClock`   | Refused: the player fails by name, since ExoPlayer takes no external clock                                                                                                                     |
| `readAheadFrames` | No effect: ExoPlayer buffers by its own policy                                                                                                                                                 |
| `hardware`        | Pass `AUTO`. The default is `OFF`, the desktop's, which decodes in software, the expensive answer on a phone. `REQUIRE` fails when no hardware decoder takes the video, and for any image file |
| `sink`            | Supported, through an adapter that drives your `PcmSink` from a thread of its own                                                                                                              |
| everything else   | As on the desktop                                                                                                                                                                              |

## The next file

`setNextSource` puts the file in Media3's playlist, which carries the sound over
the seam and the picture with it. It is checked first the way a `setSource` is:
the container is parsed and a decoder has to take its track, and no picture is
decoded. Two kinds of file are not in the playlist and start when the one before
them ends. An image is one, since ExoPlayer plays none. A stream that reads
forward only is the other, on either side of the seam: Media3 reads the next item
ahead, and drops what it read or reloads the one playing when the playlist
changes, and such a stream can be read only once. A next file that passes the
check and then does not decode fails the player, where the desktop, which decodes
the start of the file as it is handed over, refuses it.

## Images

A still (JPEG, PNG, WebP, GIF, BMP, HEIF, and AVIF from Android 12) or an
animated GIF, APNG or WebP plays through the same player. A picture larger
than 2^27 pixels (a 108 MP photo fits) is refused by name, and so is one the
device has no memory for. ExoPlayer plays none of them as video, so
the player paces their frames itself and draws each into the same images, and
`setSource` moves between images and video either way. A still reads `Ended`
unless it loops, and its clock stands at zero, where the desktop turns a
40 ms lap over and over. Turning `loop` off on a looping still ends it at
once, since a still is always at its end.

## Subtitles

Embedded tracks and side-loaded files work, through Media3's parsers, and the
overlay reaches `VideoSurface` or `acquireSubtitles` the same way. Three
differences:

- Text is laid out by the platform's text engine at the size and place the
  cue asks for. ASS styling goes as far as Media3's parser keeps (position,
  alignment, size), without libass's per-run fonts, karaoke or drawing.
- A side-loaded file is told by its extension (.srt, .ass, .ssa, .vtt,
  .ttml), and attaching it prepares the item again at the current position,
  so the sound pauses for as long as that takes. An image playing takes none.
- Closed captions (CEA-608/708) are not offered.

## Chapters

The platform reads none, so the library reads them itself: Matroska and
WebM, and MP4 and QuickTime chapter tracks or Nero lists. Other containers
report none on Android.

## Decoding without the player

`VideoDecoder` and `AudioDecoder` are the platform extractor and a MediaCodec
decoder, converting to RGBA on the CPU with the same colour rules the
desktop follows. HDR in PQ or HLG is tone-mapped to SDR from Android 13,
where the platform hands out ten-bit frames. A `MediaSource` that can seek is
read by offset like a file; one that reads forward only goes through Media3's
extractor (`MediaExtractorCompat`, from `media3-inspector`), since the platform
extractor reads by offset. Closed-caption bytes
are not available. A 24-bit FLAC arrives as 16-bit: the platform's FLAC
extractor narrows it before any decoder sees it, which the player does not
share, since Media3 reads FLAC itself.

## Writing

`MediaWriter` uses the device's MediaCodec encoders and the platform muxer.

| Extension          | Holds                                                  |
|--------------------|--------------------------------------------------------|
| mp4, m4a, m4v, mov | what the platform muxer takes, which varies by release |
| webm               | VP8 or VP9 video, Opus sound                           |
| ogg, opus          | Opus sound                                             |
| 3gp                | what the platform muxer takes                          |
| flac               | FLAC sound, written by the library                     |
| wav                | `pcm_s16le`, written by the library                    |
| mkv, mka           | refused by name: the platform does not write Matroska  |

Name a codec by its family (`h264`, `hevc`, `av1`, `vp9`, `vp8`, `aac`,
`opus`, `flac`) in shared code: each platform then picks its own encoder.
A desktop encoder name (`libx264`, `libsvtav1`, ...) is mapped onto its
codec. A codec the device has no encoder for is refused by name, and so is a
container that cannot hold the codec, before the output file is touched. A
codec the mp4 muxer turns down on that release is refused when the first
packet reaches it, and leaves no file. Encoder options and the VAAPI device
are ignored.

## Switching files

`setSource` checks the new file before the switch, as on the desktop, but not
by decoding a first picture. An image is decoded to its first frame. Anything
else is opened by Media3, the engine that will play it: the container is
parsed, and the file is refused when it has no track of the player's shape
(a picture for a picture player, sound for a sound one) or no decoder on the
device takes that track under the `hardware` policy.

## Streams

A `MediaSource` plays as it does on the desktop (see
[Streams](video-player.md#streams)): one that can seek is read like a file,
through a cursor per reader, and one that reads forward only reports
`seekable` false and refuses what it cannot do by doing nothing. Media3 is
already a single demuxer, so a forward-only stream reaches it through a tape
that keeps the stream's first 8 MiB: format sniffing, the check a `setSource`
makes and a reopen near the start read those bytes again, and anything asked
for behind that is refused, which fails the player. Such a stream says what it
is through Media3's metadata (title, artist, album, genre, artwork), since
nothing here reads it by offset, and has no chapters. A `setSource` asked of a
player opened on one waits for the stream's track report, which is where its
shape comes from, and waits ten seconds at most. A forward-only stream is
played as a stream, never as an image.

Media3 answers a seek on such a stream by reloading it from its start, which
the stream cannot give, so on Android more of the player stands still on
one than on the desktop: `stepForward` does nothing either, a `resume()`
after the end leaves it ended, `addExternalSubtitles` adds nothing, and a
hidden picture keeps decoding rather than giving up its track, since
bringing a track back reloads the item. A Matroska or WebM stream is read
without the Cues an ordinary muxer leaves at the end, which Media3 would
otherwise seek to. A decoder over such a stream refuses `seekTo` by name.

Android has no shared demuxer, so such a stream feeds one decoder: the player,
or the picture of a transcode. A transcode that also asks for its sound is
refused by name.

## Threads and timing

Each player has a thread of its own for its commands, ExoPlayer's internal
playback thread, one for the GPU frame path, and one for background work
such as finding the frame before the one shown. A switch opens a short-lived
thread for the check above, a next file is checked on a thread kept for that,
and a `sink` adds a writer thread and a watchdog
that closes the sink under a write that has not returned for three seconds,
which fails the player by name. Every call is safe from any thread, as on the
desktop.

`close()` waits up to three seconds rather than one. Outside Compose, a
mailbox that was being read is taken for an unwatched player once a frame has
waited in it unread for two seconds, where the desktop counts sixty unread
frames over two seconds.

## Not there yet

HDR through the player is not tone-mapped: ExoPlayer's frames reach the
images as they are drawn. The first frame after a switch between files of
different sizes is drawn at the old size for one frame, because ExoPlayer
releases it before it reports the new size.

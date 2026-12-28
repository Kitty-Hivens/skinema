# Changelog

The notes each release goes out with. `.github/scripts/changelog_section.py`
renders a version's section into the GitHub release page, so a tag whose
version has no section here stops the publish before it uploads anything.

Releases before 0.10.1 have their notes on the
[releases page](https://github.com/Kitty-Hivens/skinema/releases) and were
written there rather than here, so this file starts where the rendering does.
The reasoning behind each change, which is a different thing from what a
release contains, lives in ROADMAP.md.

## [Unreleased]

**Two graphics cards on Linux: the second one is asked where the first does not
open.** The first is whichever driver the kernel loaded first, and on a laptop with
NVIDIA's own that can be a card with no VAAPI. Every file was then decoded on the
CPU, and `h264_vaapi` without a `device` failed, beside a card that does both.

## [0.10.3] - 2026-12-28

**A recording whose times start over plays to its end.** Transport streams joined
end to end, a broadcast recorded across a restart of its clock and the cells of a
DVD are such files. The first part played, and the rest was raced through with a
picture now and then, or the picture stood still under the sound. Now it is one
timeline for the picture, the sound and the subtitles: the sound goes on without a
gap, seeks and laps find their place, and `durationNanos` is the length of all of
it. For a stream of yours that is found out as it is read, so its duration grows
while it plays. On the desktop. Android plays such a file as Media3 does.

**A damaged sound frame costs itself.** AC-3 and AAC have error codes of their own
for a header they cannot read, and one of those ended the sound for the rest of the
file. A recording cut in the middle of a frame and joined to another lost it there.

**The tags of an Ogg file are there.** Opus, Vorbis and FLAC in Ogg keep the title,
the artist and the rest with the sound and not with the file, and `tags` was empty
for them. A film in Ogg answers with the tags of its picture.

No API changes. `skinema-natives` stays at `9.1-1`, so pair this release with the
bundles you already have.

## [0.10.2] - 2026-12-27

**`MediaInput.Apart`: a picture from one place with the sound from another.**
Video services offer nothing but the two apart above their smallest sizes, and
joining them took ffmpeg and a file on disk. Each part is a file or a stream
that can seek. The player and the transcoder take it like any other input, on
the desktop and on Android. A `when` over `MediaInput` that names every kind has
one more to name.

**`setNextSource`: the file that plays when this one ends.** Hand it over ahead
of time and a player with sound alone goes on into it with nothing in between:
its first sample reaches the device right behind the last of the one before, on
the same line, encoder padding left out. `source`, the metadata and the position
turn over when the new file is heard, and `state` stays `Playing`. A file in
another shape (rate, channels, sample format) or one with a picture starts as
soon as the one before it is over, open already. It is opened when you hand it
over, so one that will not play is refused then, through `sourceFailure`.
`nextSource` names what is waiting. On Android, Media3 carries both the sound and
the picture over. A stream that reads forward only starts there when the file
before it ends.

**`planes = true`: 4K60 on the desktop at about its own rate, where you ask for
it.** Most of what a large frame costs is turning it into RGBA on the CPU and
moving the result: 33 MB a picture at 4K. With this parameter `VideoSurface` and
`VideoFrameHolder` take an eight-bit 4:2:0 picture, which is nearly every video
file, to the screen in the three planes it was decoded into, 12 MB, and a shader
makes the colour as it draws. In a window on an Intel Iris Xe, with other work
running beside it, a 4K60 file decoded on the CPU drew 53 to 54 frames a second
against 26 to 30, and one decoded on the GPU 56 to 59 against 36 to 43.

It is off unless asked for, and without it everything is drawn as it was. It has
been seen in a window on one GPU, on Linux. A holder goes back to RGBA by itself
when drawing from planes fails with an error, and says so in `planesFailure`. A
graphics driver that cannot build the shader raises none and draws nothing, so
give your users a way to turn it off. `drawnFrom` says what is on screen.

The picture is not the same to the pixel. Chroma is interpolated where RGBA
repeats it, a little over one level of 255 on average at 1080p, and more on the
pixel beside a hard edge of colour. Everything that is not eight-bit 4:2:0 is
drawn from RGBA either way: ten bits, 4:2:2 and 4:4:4, alpha, HDR, GIF, and
pictures more than 8192 on a side. Android draws hardware images and ignores the
parameter. `-Dskinema.planes=true` or `false` outranks it.

**`acquireFramePlanes`: frames in planes for a renderer of your own.**
`FrameSlot.planes` says what a slot holds and carries what a shader needs: the
weights of the matrix, the range and where the chroma sits. `acquireFrame` hands
out RGBA as it always did. In `skinema-skiko`, `VideoPlanesImage` draws such a
frame through Skia. That module makes foreign calls of its own now, so a launch
that grants native access by module name has to name it as well, which
`--enable-native-access=ALL-UNNAMED` already covers. Desktop only.

**A full range picture keeps its levels when only its format says so.** Raw 4:2:0
in an AVI can be marked full range by its pixel format with the range field left
empty. It was converted as studio range, which crushed its dark and light ends.

**The volume works on every file on the desktop.** `setVolume` and the `volume`
parameter did nothing for sound the device took at 32 bits or in more than two
channels: JavaSound has no gain control for such a line, and that is where mp3,
aac, opus and vorbis usually end up. `JavaSoundSink` now scales the samples
itself there.

**A machine that cannot make every picture shows the ones it can, on time.** A
file whose frames decode in time but cost more to convert than they last (4K60
on a modest GPU, or any file sped up far enough) fell a quarter of a second
behind and then showed about six frames a second, most of the work thrown away.
Frames that would reach the screen after their successor is due are now left
out before they are converted. The same file shows about thirty-five a second,
within a frame of the sound.

**A VAAPI picture comes down the faster of two ways.** FFmpeg's transfer has
the driver copy a picture out before it is read, which on some devices is the
slow half: 24 ms for a 4K picture on an Intel Iris Xe, against 10 ms when the
surface is mapped and read where it lies. The decoder times both on the first
pictures of a file and keeps the faster.

**Hardware-decoded pictures cost a quarter of the CPU time on x86.** A device
hands a picture down as NV12, and swscale on x86 converts that to RGBA the slow
way: 36 ms for a 4K picture and 9 for a 1080p one, more than the decode it
saved. It is now repacked into planar 4:2:0 first, which brings that to 9.5 ms
and 2. Ten-bit pictures and ARM are unchanged.

**A file that changes size on the way no longer ends the process on an Intel
GPU.** With hardware decode on, FFmpeg's frame threads ran ahead of the pictures
handed out, and at a change of size or profile they destroyed the driver's
decoding context while pictures made in it were still to be read. The driver then
read freed memory. A broadcast recording across a programme boundary is such a
file, in H.264, HEVC or VP9. A decoder opened for a GPU no longer uses frame
threads, which costs it no speed, and each size gets a decoding context of its
own once the pictures of the one before are out. A file the GPU declines still
decodes in software on every thread.

**An AV1 file that grows on the way no longer resets the GPU.** FFmpeg 9.1 has the
GPU decode a larger AV1 picture into the surfaces of the smaller one. An Intel
GPU answered with resets of its video engine, and the file with lost and wrong
pictures. Joined clips and streams that change their quality are such files.

**`HwAccel.AUTO` plays a file the GPU takes and then cannot decode.** A device
can accept a stream, set its decoder up and refuse every picture after that,
which is what an Intel GPU does over VAAPI with a JPEG in 4:4:4. FFmpeg falls
back to software by itself only when the setup fails, so the player ended in
`Failed` with an I/O error where `HwAccel.OFF` played the file. Decoding now
moves to software before the first frame, as it already did for AV1. Nothing is
read twice, so a forward-only stream loses nothing, and `REQUIRE` still fails.

**A GPU that gives up in the middle of a file no longer ends it.** Decoding moved to
software there, but between two keyframes, where the decoders for AV1, VP9 and
VP8 answer with an error, and the player ended in `Failed`. The others lost every
picture up to the next keyframe. The software decoder now goes back to the
keyframe before and carries on from the picture where the GPU stopped. A stream
that reads forward only carries on from the next keyframe. The same holds for a
file that turns part way into something the GPU refuses. `hardwareActive` follows
the pictures both ways, where it used to stay false for good.

**A VP9 file coded in RGB has its colours with hardware decode on.** They were off
by up to half the range on an Intel GPU, which decodes such a picture into a
surface that says YUV. It decodes on the CPU now.

**A JPEG with an odd width or height is no longer stretched on an Intel GPU.**
Cropped pictures and screenshots often are of such a size. The driver fitted one
into a surface of its own size by stretching it a pixel, which blurred its edges,
and gave back nothing for a picture one pixel wide or tall. It decodes into a
slightly larger surface now and matches the CPU's picture.

**A file starts with its first picture.** Time and sound used to start as soon
as the file was open, ahead of the first picture by as long as the decoder took
to give it: a fifth of a second on the CPU and a second and more on a GPU. The
picture began that far behind, and on a file the machine can only just keep up
with it stayed there. `state` now reads `Opening` until the picture is up.

**The sound after a seek is right from its first sample.** Most codecs build a
sample from more than one packet, and a seek started on the very packet it was
asked for. AAC was near silent for ten milliseconds each time, on every lap of a
loop and at the start of every m4a that followed another without a gap, which is
what a gapless album is. mp3, AC-3, DTS and MP2 had the same. Checked in
twenty-nine files of different formats against a decode that never seeked.

**A seek in a transport stream lands before its target.** It used to land on the
next keyframe: exact seeks were wrong almost everywhere in a `.ts`, a looping one
lost its first pictures on every lap after the first, one with a single keyframe
did not loop at all, and a seek past the last keyframe ended the player. An mp4
with pictures shown before their keyframe missed the same way just ahead of each.

**A FLAC takes a seek close to its end.** FFmpeg refuses a stretch of some tens of
milliseconds there, and the refusal ended the player.

**The last pictures of an MPEG program stream and of some AVI files are shown.**
They carry no time of their own and were taken for the first of the file.

**A `VideoSurface` that comes back to a paused player shows its picture.** One
that left the layout and returned, as a tab does, drew nothing until the player
played or was seeked, subtitles included, and the same at the end of a file. It
starts with what is on screen now, on the desktop and on Android. A renderer of
your own that takes over from another asks for it with `offerAgain`.

**A short exact seek no longer jumps back first.** The keyframe shown while the
seek decodes was shown even when the picture on screen was nearer to the target,
so pressing one spot of a paused timeline again and again blinked between two
pictures.

**`setSource` opens the file beside the one playing.** The player used to stop
listening while it did, so a stream that had stalled held it until a close. Now
the old file plays on and every call is answered meanwhile. A player at its end
reads `Opening` until the new file starts, and `Ended` again if it is refused: a
queue that counts on `Ended` standing still until then has to look at `source`,
as the guide's does. A stream asked for just before a close is closed.

**A file that opens and holds nothing fails, and a queue skips it.** One that
names a picture and gives none, with no sound to play instead, read `Ended` as if
it had been watched, and a `setSource` to it lost the file that was playing. An
mp4 with its index at the end is such a file over a connection without ranges.

**A close of a player whose stream has stalled reads `Closed`.** The close breaks
the read, and the read's failure was reported as the player's.

**A stream that throws while it is being opened is named by the failure.** The
cause was FFmpeg's word for the data it did not get, and your exception was
nowhere in it.

**A source that breaks fails a sound-only player with the cause**, once what was
read of it has been heard, as the guide always said. It used to end. A damaged
packet costs itself and not the rest of the sound.

**A first file with nothing to show and nothing to hear fails the player.** A
container of subtitles alone, or a song in a codec the build does not carry, read
`Ended` as if it had been heard, and every file after it played without sound. A
file like that later in a queue is refused, as before.

**`seekBy` counts from the position.** On a player with no picture it counted
from the last seek, and with one it was wrong behind a hidden window and where
the sound outlasts the picture. A seek on a sound-only player with no audio
device now moves its position too.

**A WAV or an AIFF keeps its sound when the rate changes.** So does a rate set
while a file with no sound plays, for the file after it. A forward-only WAV
stream is heard from its first sample, and a refused track switch no longer costs
a moment of the track that plays on.

**A paused player seeked past its end ends**, every time, and starts again on the
next seek. It could stay paused past its end, or start with everything standing.

**A `sink` of your own on Android no longer gets encoder padding.** The silence
an mp3 or aac encoder adds at either end of a file was handed to the sink as
sound. It is left out, as the platform's own output leaves it out.

**`setSource` without an audio device checks the file.** A sound-only player on
a machine with no device took any file at all and kept the duration of the one
before it. It now refuses a file it could not play and publishes the new file's
metadata.

**A seek brings a player back from its end wherever there is sound to play.**
A sound-only player, and one seeked from its end into a stretch with sound and
no picture, went back to `Ended` at once. A looping sound-only file could also
turn the same lap twice.

**A sound-only player refuses a file it cannot play.** `setSource` with a
missing file, one that does not decode or one with no sound in it leaves the
file that is playing alone and puts the cause in `sourceFailure`, as the guide
says and as a player with a picture already did. It used to take the file, play
nothing and end. A queue that skipped such a file by its `Ended` now has to look
at `sourceFailure`: no `Ended` comes until the file before it is over.

**A switch no longer reopens the audio device when it does not have to.** A file
or an audio track of the shape the line is already open in goes on through that
line, and the new one is opened while the old one still sounds. A file whose
sound differs in rate, channels or sample format still reopens it. If you hand
the player a `sink` of your own, expect one `open` to carry several files.

**A sound-only player says `Ended` when the sound ends.** It used to look ten
times a second, so a queue could start its next song up to a tenth of a second
late, and a looping file could turn its lap as late.

Code that calls `VideoSurface` has to be compiled again, since the function took
a parameter. No call has to change.

`skinema-natives` stays at `9.1-1`, so pair this release with the bundles you
already have.

## [0.10.1] - 2026-12-18

**GraalVM native image support.** `skinema-core`'s jar now carries its own
reachability metadata, which `native-image` picks up with no configuration from
you: every foreign call shape the bindings use, the four callbacks FFmpeg and
libass make back into the library, and the JDK entries the built-in audio sink
needs. It also unlocks `SharedArenaSupport`, which a forward-only stream's
shared demuxer needs in order to release its native state at the close.

Two things stay yours to arrange. The natives bundle is deliberately not
registered as an image resource, because a binary carrying its own FFmpeg
duplicates tens of megabytes on a machine that has the libraries anyway: point
`skinema.libav.dir` or `SKINEMA_LIBAV_DIR` at the av* set you ship beside the
binary, or let it fall through to a system FFmpeg of the pinned major. And the
built-in `JavaSoundSink` needs `-Djava.home=<the directory holding libjsound>`,
because `native-image` writes that library next to the executable while the
platform's audio code looks for it under `java.home`. On macOS no audio library
is written into the image at all, so there the built-in sink cannot open and a
consumer hands `VideoPlayer` a `sink` of their own.

The metadata is generated from the bindings and held against the committed file
by a test, and a check program is built as a native image in CI on Linux, macOS
and Windows and run over every path that reaches the linker: a file, a seekable
stream, a forward-only stream, a rendered subtitle frame and an audio line.

No API changes. `skinema-natives` stays at `9.1-1`, so pair this release with
the bundles you already have.

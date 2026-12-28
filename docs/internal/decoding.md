# Decoding

How packets become frames, as RGBA or in their planes, and stereo PCM. This sits on top of the
bindings ([ffm-bindings.md](ffm-bindings.md)) and feeds the runtime
([threading-and-clocks.md](threading-and-clocks.md)).

Files in `skinema-core/.../libav/`: `VideoDecoder.kt`,
`AudioDecoder.kt`, `TempoFilter.kt`, `ToneMap.kt`, and the
`FrameSource` interface that fronts them.

## FrameSource

`FrameSource` is the decode-side abstraction the player talks to. It is
an interface so the runtime can be tested with a `ScriptedFrameSource`
that needs no natives (see [testing.md](testing.md)); there is one real
implementation, `VideoDecoder`, and `FrameSources.open(path, hardware)`
opens it. It used to pick between two -- animated WebP had its own
libwebp-backed source -- and FFmpeg 9's own `webp_anim` decoder replaced
that, libwebp with it.

Its load-bearing methods:

```kotlin
fun nextFrame(target: ByteArray? = null, convert: Boolean = true): VideoDecoder.RgbaFrame?
fun convertLast(target: ByteArray? = null): VideoDecoder.RgbaFrame
fun seekTo(ptsNanos: Long)
```

`nextFrame(convert = false)` decodes a frame but does not run swscale --
it yields pts and dimensions over an empty buffer. `convertLast`
materializes the pixels of the most recent decode. This split lets the
pacer's catch-up runs decode forward at bare-decode cost and convert
only the frame they actually land on (see the late policy in the
runtime page). The defaulted methods (`durationNanos`, `tags`,
`chapters`, `coverArt`, `rotationDegrees`, `subtitleTracks`,
`videoSize`) carry container metadata.

## VideoDecoder: the pull session

Decoding is a pull loop over `receive_frame`, feeding it packets only
when it asks:

```kotlin
override fun nextFrame(target: ByteArray?, convert: Boolean): RgbaFrame? {
    while (true) {
        when (val ret = Libav.avcodecReceiveFrame(codecCtx, frame)) {
            0 -> return if (convert) convertCurrentFrame(target) else metadataOnlyFrame()
            LibavAbi.AVERROR_EAGAIN -> feedOnePacket()
            LibavAbi.AVERROR_EOF -> return null
            else -> if (!decodesOnAfter(ret)) Libav.checkAv(ret, "avcodec_receive_frame")
        }
    }
}
```

`feedOnePacket` reads packets through `PacketTimes` (`av_read_frame`, and the
section on times that start over below), skips those not on
the video stream, sends ours to the decoder, and on input EOF sends a
NULL flush packet so the decoder drains. Packets a software fallback still
owes (see below) go out first, ahead of anything new from the demuxer. The whole format zoo collapses
at one swscale chokepoint: decoded YUV becomes RGBA8888 in
`RgbaConverter`, which `convertCurrentFrame` hands every picture that is
not tone-mapped. The swscale and destination buffers are reused
across frames (allocating per frame would churn the GC), and the
destination array can be the caller's `target` when it is the right
size -- that is how the pacer hands a frame straight into the mailbox
slot with no copy.

### Decoder selection

Two questions, answered separately: which decoder software decode uses,
and which decoders a device is offered.

**Software.** `pickDecoder` swaps in libvpx for 8-bit VP8/VP9, because the
native vp8/vp9 decoders silently drop the webm alpha side-channel, and the
pixel format cannot tell an alpha stream from a plain one (both report
`yuv420p`):

```kotlin
val libvpxName = when (codecpar.get(JAVA_INT, LibavAbi.CodecParameters.CODEC_ID)) {
    LibavAbi.AV_CODEC_ID_VP8 -> "libvpx"
    LibavAbi.AV_CODEC_ID_VP9 -> "libvpx-vp9"
    else -> return defaultDecoder
}
```

AV1 decodes through libdav1d, which FFmpeg itself prefers for AV1. The
native `av1` decoder is not an alternative here: it has no software path
at all and decodes only through a hwaccel (sent a packet without one, it
answers `Function not implemented`).

**Hardware.** A hwaccel is a hook inside FFmpeg's own decoders and never
inside a wrapper around an external library, so libdav1d and libvpx carry
no hardware config. `hardwareCandidates` therefore offers the device the
software decoder first and FFmpeg's own decoder for the codec second,
found by the codec's name (`av1`, `vp9`, `vp8`). Before this, the device
was offered the software decoder alone, and under `AUTO` every AV1 and
every 8-bit VP8/VP9 file decoded on the CPU.

Two exceptions follow from the same facts:

- A stream tagged `alpha_mode=1` (matroska's AlphaMode) is offered libvpx
  alone. The native decoder would drop the alpha on the GPU exactly as on
  the CPU, and an opaque picture is worse than a software decode. Under
  `REQUIRE` such a stream has nothing for a device and fails.
- A decoder opened for the device can refuse the stream after the device
  opened, in one of two places.

  Its hwaccel cannot initialise: a GPU with no AV1 decode at all (Intel
  before Gen12, AMD before RDNA2, a Windows machine on the WARP adapter), or
  a profile or size the driver refuses. avcodec then asks for a format again
  without the hardware entry, and H.264 or VP9 carries on in software inside
  the same decoder, which is then opened again with its threads (below). The
  native AV1 decoder cannot, and its first packet
  fails with ENOSYS. Measured for 4:4:4, for a width past the driver's limit
  and after a seek: exactly one packet consumed.

  Or the hwaccel does initialise and the device refuses the pictures. No
  decoder carries on from that, since avcodec asks for a format again only
  when the initialisation fails, and every packet comes back as an error.
  Measured on an Intel Iris Xe over VAAPI with a 4:4:4 JPEG: the driver
  takes the stream, answers each picture with `invalid parameter`, and the
  first packet fails with EIO. The JPEG decoder is the one software decode
  uses as well, so the way out is the same decoder with no device behind it.

  `decodesOnAfter` catches both the same way (a context opened for a
  device, no frame produced yet). It builds and opens a context on the
  software decoder before letting the old one go, and
  replays the packets the refused decoder was sent, which it has kept as
  references since the demuxer was last positioned (at most
  `HELD_PACKET_LIMIT`). Nothing is read twice, so a source that cannot seek
  loses nothing. `REQUIRE` fails instead. A refusal that comes later is the
  takeover described under Hardware decode.

The fallback is covered on every CI row by `SoftwareFallbackTest`, with no
device behind either case. The native AV1 decoder is opened as a device
would pick it: that decoder refuses every packet without a hwaccel, which
is the same refusal in the same place. A decoder with a software path is
opened with a `get_format` that takes none of the formats it is offered,
which fails every packet the way a device that refuses the pictures does.
`VideoDecoderHwTest` decodes the JPEG itself under `AUTO` on every row as
well, from a file and from a forward-only lane, and meets the real refusal
on a machine whose device makes it.

The codec context is opened with `threads = auto` via one `av_opt_set`
downcall -- the default is single-threaded, which put a 5.5s AV1 keyframe
gap at ~1.5s of seek landing; threading cuts that roughly threefold.

A context opened for a device is the exception: `thread_type = slice`, so no
frame threads. Those run ahead of the frames handed out, and when a stream
changes size or profile the thread that meets the change destroys the
device's decoding context while frames decoded in it are still to be brought
down. Bringing one down then asks the driver about a context that is gone.
Over VAAPI on an Intel GPU that is a segfault inside `vaSyncSurface`: with a
reader that holds each frame 4 ms, 18 of 36 runs of an H.264 file that changes
size ended that way, HEVC and VP9 files did too, and none of 120 runs without
frame threads did.
A device loses nothing by it, because the threads of a hwaccel take turns at
it (a 4K file decodes in the same time).

Software decode loses two to three and a half times its speed by it, and a
decoder opened for a device can turn out to decode in software. So when its
first frame shows that, `leftTheDevice` opens the same decoder again with no
device and all its threads, and replays the packets it had taken.

**Each shape of picture gets a context of its own.** Slice threads alone do not
settle a change of size. FFmpeg 9.1's AV1 decoder keeps the surfaces it has when
only the size changes (`get_pixel_format` in `av1dec.c` compares the pixel format
and nothing else), and the device writes a larger picture past the end of a
smaller surface: on an Intel Iris Xe that was five resets of the video engine in
one file, lost pictures and wrong ones. The H.264, HEVC and MPEG-2 decoders do
make new surfaces, but end the device's context while pictures reordered in it
are still to be handed out, 14 of 160 in one file.

So `PictureShapeReader` has libavcodec's own parser read each keyframe packet
before the decoder gets it. Where the size or the pixel format differs from what
the context was made for, or the packet brings new headers beside it (an mp4's
next sample description), the packet waits, the context is flushed and gives out
what it holds, and a new one is opened for the device. From there it is the
start of a file: a stretch the device declines goes to software with every
thread, a stretch it refuses is replayed, and the next shape is offered to the
device again. VP8 and VP9 are not read, since they renegotiate between two
pictures by themselves, nor is JPEG, which has nothing before it to lose.

### Hardware decode

`FrameSources.open(path, hardware)` carries an `HwAccel` policy, and when a
device negotiates, decoded frames land in GPU memory instead of system
memory. The platform order is fixed and best-first: VAAPI then CUDA on
Linux, DXVA2 then D3D11VA on Windows, VideoToolbox on macOS. The next one is
asked where a device does not open, and not where it opens and declines the
file. The natives up to 9.1-1 offer no D3D11VA.

On a Windows laptop with two cards the system chooses the one that decodes,
usually the integrated one, and a codec that one lacks is decoded on the CPU
however much the other could do. Settings, Display, Graphics gives a program
the other card.

On Linux FFmpeg takes the first render node, `/dev/dri/renderD128` as a rule, and
the nodes are numbered in the order the kernel loaded the drivers. Where that one
does not open, `HwDevices` asks the others by name. The usual case is a laptop
whose NVIDIA driver, which has no VAAPI of its own, came up before the integrated
card's. A card that opens and declines the codec ends the search there as well:
waking a second card for one codec costs a battery more than the CPU's work.

Two things about it are easy to get wrong, and both are about what
"hardware decode" means once a frame exists.

**The frame still comes back through system memory.** `mapHwFrame`
brings it down into a software frame, and
everything downstream -- swscale, the tone-map, the RGBA contract -- is
identical to the software path. What the GPU buys is the decode, not a
zero-copy path to the screen.

**It comes down one of two ways, and which is measured.** FFmpeg's
`av_hwframe_transfer_data` is the default. On VAAPI it has the driver copy
the picture out first (`vaGetImage`), on the reasoning that some devices map
their surfaces into memory that is slow to read. On others that copy is the
slow half: an Intel Iris Xe brought a 4K NV12 picture down in 24 ms by
transfer and in 10 ms through `av_hwframe_map` with `AV_HWFRAME_MAP_DIRECT`,
which hands over the surface itself, read once as it is converted. The bytes
are the same. So `HwDownload` transfers the first picture, alternates the two
ways over the next six, timing each to its RGBA, and keeps mapping where it
won by a tenth on the best picture of each. A mapping refused for a picture
the transfer then took is not asked for again. Only VAAPI is offered the
choice: it is where this was measured and its pictures compared, D3D11
cannot map, and VideoToolbox's transfer is a mapping and a copy already. A
mapped frame holds its surface until it is unreferenced, which
`convertCurrentFrame` does as soon as the picture is converted.

**An odd-sized JPEG gets a surface a pixel larger.** avcodec makes surfaces the
size of the picture, and an Intel driver over VAAPI fits a 4:2:0 JPEG into one
with an odd side by stretching it: up to 200 levels of 255 off along every edge,
and no picture at all where a side is a single sample. Two such files were
enough for `HwDecodeHealth` to give the device up for the process. So for a JPEG
over VAAPI the get_format callback makes the surface pool itself, with both
sides rounded up to even. The frame keeps the picture's own size, and the result
is the software picture to a level. VP8, VP9 and AV1 at odd sizes come back
right from surfaces of their own size and are left alone.

**NV12 goes to RGBA through planar 4:2:0 on x86.** A device hands an
eight-bit picture down as NV12, and swscale on x86 has no converter written
for NV12 to RGBA: it takes its general path, which is five times the cost
of the planar one. `rgbaSourceFormat` therefore has such a picture repacked
first, by a second context that only moves the chroma apart. Measured on
swscale 10.5, one thread, a 4K picture:

| Conversion            | Cost   |
|-----------------------|--------|
| NV12 to RGBA          | 36 ms  |
| NV12 to planar 4:2:0  | 2 ms   |
| planar 4:2:0 to RGBA  | 7.5 ms |
| P010 to RGBA          | 27 ms  |
| P010 by way of planar | 38 ms  |

At 1080p the first three are 9.1, 0.2 and 1.9 ms. Ten bits gain nothing,
so they keep the direct route. ARM is left on the direct route too:
swscale carries NEON converters for NV12 there, which has not been measured
here. Measure again when the FFmpeg pin moves. `RgbaConverterTest` holds the
two routes to the same picture on frames built in memory, since no runner
has a device to download one from.

**A picture coded in RGB is not offered to the device.** The hardware decodes
the planes of a VP9 file in `gbrp` exactly, into a surface laid out as YUV 4:4:4
that says nothing about it, and what came down was converted from YUV once more:
off by up to 135 levels. The software entry closing the list `get_format` is
handed says what the pictures are, so the callback takes that entry for them.

**A download failure costs a picture, not the session.** It was fatal by
design, on the reasoning that decoding on the device has nothing to fall
back to mid-stream. The first half is true and the conclusion was not. What
the driver refuses is the synchronisation of one surface, which means the
device never finished decoding that picture: measured on an Intel Iris Xe
over VAAPI as `vaSyncSurface -> VA_STATUS_ERROR_OPERATION_FAILED`, arriving
once, for one surface, part way through a run of exact seeks (issue 116).
The picture is gone either way, and ending playback as well was a second
loss that was ours rather than the driver's.

So `lostPicture` raises `LostPictureException`, and the two callers answer it
differently. `nextFrame(convert = true)` skips that frame and decodes the
next, so a consumer converting inline never learns a device hiccuped. The
player converts through `convertLast` instead, having already committed to a
particular frame, so it commits no cell: the screen keeps what it has and the
next decode takes it, exactly as a dropped late frame already behaves. A seek
landing that loses its own picture publishes nothing and keeps the position it
announced.

Retrying the download is not an option, and that is measured rather than
assumed: the surface's decode job has already failed, so asking the driver to
synchronise it again cannot produce the picture.

Three refusals in a row is a different thing from one bad surface, and
`takeOverInSoftware` moves the session to the CPU at that point and gives the
device up. `HwDecodeHealth` then carries the verdict past
the file: three devices lost in one process and no further decoder is offered
one, so `AUTO` opens as plain software and `REQUIRE` fails naming that history.
A count rather than a latch on the first loss, because under this defect single
refusals arrive on ordinary scrubbing, and one of them must not take the GPU
away from a machine whose GPU works.

`HwAccel.REQUIRE` fails on the first refusal instead of any of this, as it
does everywhere else: a caller who demanded the device asked to be told.

**A takeover part way loses nothing it can go back for.** `takeOverInSoftware`
answers both a device given up like that and one that refuses a picture with
others already shown. The software decoder can only start from a keyframe, and
libvpx and dav1d answer everything before one with an error, which used to end
the player. A source that can seek goes back to the keyframe the last picture
came from and decodes up to it again without handing anything out twice. The way
back is that keyframe's own time, because MPEG-TS answers the time of a picture
between two keyframes with the packet there. A source that reads forward only
starts from the packet the device refused, where that was a keyframe, or else
from the next keyframe, and the errors up to it are not raised.

**A device that opened is not a stream that engaged.** The hwaccel can fail
to initialise for a profile the device advertises, and libavcodec answers
that by decoding in software without saying so. `noteHwEngagement` compares
each frame's format against the negotiated surface format, which is why
`hardwareActive` is read off
the FRAMES rather than off the request, why it can go true at the open
and false once decoding starts, and why it comes back with a stream that does.
Under `HwAccel.AUTO` that fallback is legal
and silent; under `HwAccel.REQUIRE` it throws, because a caller who demanded
the GPU asked to be told.

**A stream that engaged is not a stream the device decodes.** The hwaccel can
initialise and the device still refuse every picture, and libavcodec has no
answer of its own to that: it hands the error on. Under `HwAccel.AUTO` the
session moves to software before its first frame and replays what it had
read (the second exception under Decoder selection above), and
`hardwareActive` goes false with the move. Under `HwAccel.REQUIRE` it fails.

The device reference the decoder owns is unref'd at close, after the codec
has released its own.

### Where a seek lands

`AVSEEK_FLAG_BACKWARD` asks for a keyframe at or before the target and does not
always get one. MPEG-TS lands on whatever packet is there, so decoding starts at
the keyframe after the target, or nowhere past the last one. An mp4 is searched
by decode time, which for a keyframe with pictures shown before it is ahead of
its own, so a target between the two gets that keyframe too. `VideoDecoder.land`
therefore reads what it landed on. A keyframe at or before the target is kept and
is the next packet out. Anything else is followed by an earlier seek, right
before the keyframe the demuxer went straight to, or half a second back and
doubling, down to the start of the file.

A picture without a time (the last ones of an MPEG program stream, and of an AVI
with reordered pictures) comes right behind the one before it (`placePicture`).

### Times that start over

Transport streams joined end to end, a recording across a restart of the
broadcaster's clock and the cells of a DVD have times that fall on the way.
FFmpeg hands them on, and where the fall is a deep one it takes it for a clock
that ran out of bits and adds what the bits hold, twenty six hours in a
transport stream. Held against a clock that ran on, everything past the seam was
late and left out, or the picture stood still waiting for tomorrow.

`PacketTimes` stands between a demuxer and everything that reads one: both
decoders, the subtitles and `SharedDemux`. It changes the times of a packet as it
is read, so nothing behind it knows of more than one timeline. It watches only
the `mpegts` and `mpeg` demuxers. Any other gets plain `av_read_frame` and
`av_seek_frame`.

- **A seam not found is better than one that is not there.** Good files are full of
  times that look odd: a sound that is over long before the picture, a picture
  every fifteen seconds, two programs with clocks of their own, one packet with a
  damaged time, a header that states half the rate. The first rule here held the
  streams against each other and took each of those for a seam, which put the rest
  of the file somewhere else. So a stream is held against itself alone. Where its
  decode time falls by a tenth of a second (`STIR_NANOS`) or leaps a minute ahead
  (`LEAP_NANOS`), the packets behind it are asked (`StretchWalk.settle`).
- **What bears a seam out.** The streams share the clock, so all of them go to the
  new one. Each is asked where it is: near the first on its new clock, or where the
  old one would have it. One that is still on the old when the first has run on for
  two seconds proves there is no seam, and one that says nothing by then has ended.
  The first has to stay where it went, or it was one bad time. With no other stream
  to ask, a fall has to be half a second and a leap an hour, and a fall smaller than
  that counts only when every other stream falls as far. Subtitles come seconds
  apart and are not asked.
- **Coming back is a jump too.** A time stamp that is wrong takes a stream away for
  as long as it goes by that one. Its `homeNanos` runs on meanwhile, and a stream
  that lands there has come home and not to a new clock.
- **After a survey no smaller leap counts than an hour.** One it missed was part of
  the timeline the consumer was shown, and closed later, every place behind it would
  mean another picture. Such a hole stands still for its length, as it always did.
- **A stretch is known by its byte** (`AVPacket.pos`), and the list of them
  (`Stretches`) is shared by the readers of one input. Each has a demuxer of its
  own and comes to a seam at another moment, and a lap or a seek comes back to
  it. Bytes also settle what times cannot: a packet is found when it ends, so the
  last picture before a seam can come after the first sound past it, and parts made
  alike all start at one time. Each stream has a start of its own in a stretch
  (`Stretch.starts`). A clock is started over at a moment, and the picture is sent
  ahead of its sound, so old and new lie over each other for up to a second. A sound
  frame that ends where the next one starts comes without a byte, and gets the last
  one of its own stream.
- **The sound places a stretch.** It is played one chunk after another without a
  look at its times, and the clock runs on it. Placed by the picture, a stretch
  would leave the two apart by what one outlasts the other, at every seam again.
  Without a sound, or with one that ended more than a second before the picture,
  whatever ended last decides. A stretch that was found before the one ahead of it
  is `loose`: it stands by the end of another one, and is placed again when somebody
  reads into it from there.
- **A seek goes by the byte** once there is more than one stretch: the one that
  shows the target, halved until 256 KiB are left. FFmpeg looks for a time by
  halving the whole file and takes the times for rising. `land` then does the rest
  as for any transport stream, but for one thing. A byte lies inside a picture as a
  rule, and what is left of that one has no time, so there a packet without a time
  is passed over and not taken for a keyframe.
- **A survey at the open** finds the seams of a file given by its path. Up to
  8 MiB are read through. A larger file is asked for its time at 25 places, and
  where those do not rise as they should the gap is halved until it can be read.
  With a seam found, a file of up to 256 MiB is read through after all, since many
  short parts hide between those places. In a larger one some may stay hidden until
  they are played. Without a survey the length is that of one
  stretch, and a seek ahead of the first seam goes wrong. It runs after the streams
  and the tags were listed, because a demuxer learns of streams that start late as
  it reads. A `MediaSource` is not surveyed, since each place is a request to
  wherever its bytes are.
- **Not done:** a gap in the sound is not heard as one, here or in any other file. So
  behind a part without sound the sound runs ahead of its picture, and a part whose
  sound starts late loses as much of its first pictures. The decoder is the one of
  the first part: a part in another codec ends the player, as before. A file with
  several damaged time stamps close together can still be given a seam it has not.
  And a subtitle that lies between the last packet of one part and the first of the
  next is taken for one of the former.

### Closed captions come off the frame

CEA-608/708 is the one subtitle kind with no stream behind it. It rides as
ATSC A53 payload in the H.264/HEVC SEI, and the decoders extract it
unconditionally -- core behaviour, not a build option -- hanging it off each
decoded frame as `AV_FRAME_DATA_A53_CC` side data.

`captionBytes()` reads it through `av_frame_get_side_data` and copies, because
the bytes belong to the frame and the next receive frees them. It is asked on
every frame while anything is looking for captions, which is one downcall
answering NULL on the files that have none; against a decode that is not a
cost worth a flag, and the copy only happens when a file actually carries
them.

Two consequences reach the rest of the library. There is nothing to enumerate
at open, so the player advertises a caption track only once a frame has
carried one. And the payloads have to cross from the decode thread to the
subtitle thread, which is the mode the subtitle pipeline grew for it -- see
[threading-and-clocks.md](threading-and-clocks.md).

### Attached-picture refusal

A file whose only "video" stream is the embedded cover (an mp3 or flac
with art) would otherwise play the cover as a one-frame video and
report Ended while the sound ran on. `VideoDecoder.open` refuses an
attached-picture-only stream so such files go frameless, with the art
exposed as `coverArt` bytes.

### Rotation

`displayRotationDegrees` reads the display-matrix side data.
`av_display_rotation_get` reports the matrix's counterclockwise angle;
display applies the inverse, so the result is negated and snapped to
the quarter grid (0/90/180/270). The pixels are never touched -- the
rotation is a draw-time transform in `VideoSurface`.

## Colorspace and range

swscale's silent default is BT.601 / limited range for everything, so
every BT.709 (HD) file decoded through the wrong matrix (a small but
measurable shift, strongest in saturated greens) and full-range streams
came out with crushed levels. `RgbaConverter.ensureColorspaceDetails` reads each
frame's declared `colorspace` (YUV matrix) and `color_range` and calls
`sws_setColorspaceDetails` when they change. The range is full when the
field says so, and also when the pixel format is one of the five that mean
it by themselves (`usesFullRange`): swscale reads such a format as full
range on its own and then obeys whatever range it is told, so a frame that
carries the format with the field left empty, as raw video in an AVI does,
has to be told full or its levels are crushed. Untagged streams take the
convention players agree on: HD geometry means BT.709, smaller means
BT.601. Non-YUV sources (paletted gif, rgba apng) refuse the details
call and keep swscale's defaults, which is correct there.

## A picture in its planes

A reader that draws on a GPU has no use for the conversion to RGBA, since a
shader does it as it draws. For such a reader (`VideoPlayer.acquireFramePlanes`)
the decoder hands an eight-bit 4:2:0 picture out as it was decoded: luma, Cb
and Cr, each plane tightly packed, back to back in the heap array the RGBA
would have gone into (`PlaneCopier`), with a `YuvPlanes` beside it saying what
the samples mean. A 4K picture is 12 MB that way against 33, and the 7.5 ms
of the table above are not spent.

The player asks before it sizes a queue cell (`planeBytesOfLast`). The answer
comes from the frame's format with no pixel read: for a picture still on a
device that is the layout its pool holds it in.

- **What stays in planes:** YUV420P, YUVJ420P, and NV12, which is what a
  device hands down. NV12 is repacked to planar by swscale on the way, the
  same 2 ms the RGBA route pays on x86. It is not handed out as two planes
  because Skia could not be given them: Skiko 0.156.1 refuses its two-channel
  colour type, the names of its colour types past `RGBA_F16` being one off
  against the native side's (`PlaneTypesMain` in the demo prints what each
  turns into).
- **What does not:** ten bits and deeper, 4:2:2 and 4:4:4, anything with an
  alpha plane, and HDR by its transfer, which has to go through the tone
  mapper below. Those answer zero bytes and arrive as RGBA whatever the
  reader asked for.
- **What is refused late:** a frame that lacks a plane or whose rows are
  shorter than the picture, and a picture a device brought down in another
  layout than its pool named. It becomes RGBA after all, and the shape is
  remembered (`RefusedPlanes`) so the promise is not made again frame after
  frame. A picture stored bottom up, with a negative stride, is not refused:
  it is copied top row first.

`YuvPlanes` is what a consumer's shader needs. The luma weights of the matrix
come from the same `swsCoefficientsFor` the RGBA conversion asks, the range
from `usesFullRange`, and the place of the chroma from the frame's
`chroma_location`. A stream that does not say where its chroma sits is read
the way players agree on: beside the left luma sample for studio range,
between the samples for full range. One instance serves a run of frames
described alike (`PlaneDescriptions`), since the player hands it on with
every frame. Its `toRgba` is the conversion for a reader of planes that needs
RGBA after all, and `VideoPlayer.acquireFrame` uses it on the frames still in
flight when a reader goes back to RGBA.

How a device's picture comes down (above) is timed to the picture's final
bytes, so a change of reader opens that choice again
(`HwDownload.restartSampling`).

## HDR tone-mapping

swscale converts the matrix and range but never the transfer function,
so PQ and HLG content needs an explicit tone-map or it plays washed
out. The path, gated in `VideoDecoder` and implemented in `ToneMap.kt`:

1. Gate on the frame's transfer characteristics (`COLOR_TRC`, offset
   288), **not** the colorspace -- gating on BT.2020 would wrongly
   catch wide-gamut SDR. PQ is `AVCOL_TRC_SMPTE2084`, HLG is
   `AVCOL_TRC_ARIB_STD_B67`.
2. A second swscale context converts to 16-bit `AV_PIX_FMT_RGBA64LE`
   (with its own `setColorspaceDetails`), into a dedicated `hdrOutHeap`
   kept separate from the SDR path's 8-bit buffer (sharing it caused a
   native over-read on an SDR/HDR geometry switch).
3. `ToneMapper` inverts the transfer to linear light (ST.2084 EOTF for
   PQ, the BT.2100 inverse-OETF plus the luma-dependent OOTF for HLG),
   applies an extended-Reinhard highlight knee at BT.2408 diffuse white
   (203 nits), converts BT.2020 to BT.709, and sRGB-encodes to 8-bit.
4. If the 16-bit context fails to build, the path falls back to the
   plain 8-bit conversion.

The hot loop is LUT-driven -- a 65536-entry input table, a small output
table, the Reinhard knee, one 3x3 matrix multiply -- so there is no
`pow()` per pixel and no native filter (zimg, libplacebo) and no GPU.
The consumer still receives plain SDR RGBA8888. The colour math is pure
top-level functions (like `swsCoefficientsFor`) so the tests hit it
directly against published ST.2084 / BT.2100 / sRGB reference points.

The aesthetic -- how bright HDR grades read -- lives in two knobs in
`ToneMap.kt`, `DIFFUSE_WHITE_NITS` and `MASTER_PEAK_NITS`. The maths
are correctness; those two are taste.

## AudioDecoder

Audio decodes through the same pull loop and resamples to stereo S16LE
at the source sample rate (`swr` rebuilds only when the format, rate or
channel count changes). Multichannel downmixes to stereo. `openOrNull`
returns `null` rather than throwing when a file has no audio stream -- a
silent file is not a failure. `enumerateTracks` walks every audio
stream for the `AudioTrack` list (language and title from the metadata
dict, channels, rate, default disposition), and `openOrNull(path,
streamIndex)` opens a specific track for live switching.

A seek lands 400 ms ahead of what it was asked for, and `cropAt` drops the
difference. AAC, mp3, vorbis and the like build a sample from more than one
packet, so a decoder that starts on the packet asked for gets its first samples
wrong: AAC was near silent for ten milliseconds. Where the demuxer refuses the
place, earlier ones are tried, down to the start, since FLAC's refuses a stretch
close to the end. The context is told the unit of its packets (`pkt_timebase`),
without which a decoder that leaves out an encoder's lead-in leaves the time of
the rest where it was. A file that follows another is not seeked at all but read
from where its open left it.

One thing is left: FFmpeg's Ogg demuxer gives the last page wrong times when it is
seeked to after the file has been read to its end, so the sound there can be off
by up to the length of a page. FLAC in Ogg was 38 ms off at one place of eight
even in a file just opened.

## TempoFilter: playback rate

Pitch-preserving rate change is FFmpeg's atempo, behind hand-written
avfilter bindings (the pin's sixth library; the trim carries exactly
`atempo` plus its `abuffer`/`abuffersink` endpoints). `TempoFilter`
wraps the graph: `process` pushes PCM in and reads stretched PCM out,
`flush` drains at EOF, `reset` rebuilds the graph. At tempo 1.0 the
filter does not exist and PCM flows untouched. The graph's transient
strings are allocated from a per-build confined arena, reclaimed on
every rebuild (a rate change, a seek, a loop) so scrubbing does not
leak. It lives on the audio thread's single write path -- see the
runtime page for why that placement matters to A/V sync.

# VideoPlayer

`dev.hivens.skinema.player.VideoPlayer` is the whole player for one
file. It owns a decode thread and a pacer thread (and, with sound, an
audio thread and its watchdog; a selected subtitle track adds a fifth),
opens the file asynchronously, and exposes its progress through volatile
fields you read on any thread. It is `AutoCloseable`.

This page describes the desktop engine. On Android the same class plays
through Media3, with its own threads, and the members whose answers differ
there (`explicitClock`, `readAheadFrames`, `hardware`, `rotationDegrees`,
image files, subtitles, chapters) are listed in [android.md](android.md).

## Constructing

```kotlin
VideoPlayer(
    input: MediaInput,
    loop: Boolean = true,
    audio: Boolean = false,
    explicitClock: MediaClock? = null,
    sink: PcmSink? = null,
    readAheadFrames: Int = 1,
    audioTrack: Int? = null,
    hardware: HwAccel = HwAccel.OFF,
    unwatched: WhenUnwatched = WhenUnwatched.FollowSound,
    startPaused: Boolean = false,
    volume: Float = 1f,
    audioChannels: ChannelPreference = ChannelPreference.Source,
)
```

- `input` -- what to play: `MediaInput.File(path)`, or
  `MediaInput.Stream(source)` for bytes you hand over through a
  `MediaSource`. See [Streams](#streams) below.
- `loop` -- restart at EOF instead of ending. Default `true` (skinema's
  first job is looping backgrounds). The starting value of a property you
  can set later; see [Looping](#looping) below.

  Turn it off for a still image. A single PNG or JPEG is a legal input and
  decodes like anything else, but it declares no duration, so the player
  observes one from the first lap -- one frame at the container's default
  rate, 40 ms -- and then honours it. Measured: about thirty laps a second,
  each reopening the demuxer, for one percent of a core and a picture that
  never changes. With `loop = false` the same frame stands on screen, the
  state reads `Ended`, and the cost is nothing at all. If you hand the player
  whatever a user dropped on it, pick `loop` from what arrived rather than
  taking the default.
- `audio` -- decode and play sound. Default `false`. See
  [audio.md](audio.md).
- `explicitClock` -- forces a `MediaClock`; leave it at the default for
  normal use, where the player picks the audio clock when sound is present
  and the wall clock otherwise.
- `sink` -- where the sound goes. The default opens a platform line; an
  implementation of `PcmSink` takes the PCM instead, which is how a consumer
  plays through its own audio stack. Ignored entirely with `audio = false`.
  See [audio.md](audio.md).
- `readAheadFrames` -- decoded-frame inventory depth, clamped to 1..8.
  Default 1. See the read-ahead note in
  [formats-and-behavior.md](formats-and-behavior.md).
- `audioTrack` -- start on a specific audio stream index instead of the
  container default.
- `hardware` -- GPU decode policy. `HwAccel.OFF` (default) is pure
  software decode, the historical behaviour. `HwAccel.AUTO` uses the
  platform's GPU decoder when one is present and falls back to software
  per file otherwise; `HwAccel.REQUIRE` fails the player (`Failed`) when
  hardware decode cannot be set up, at the open or at the first frame,
  where a device that accepted the stream can still refuse it. Through
  `setSource` that same refusal skips the file instead (see below). The frame contract is identical
  on every path -- frames still come back through system memory, as RGBA or
  in planes, so this buys decode cost, not a zero-copy path. One exception to "GPU when
  present": a VP8/VP9 webm carrying alpha always decodes in software,
  because no GPU decoder keeps the alpha channel, and `REQUIRE` fails it.
- `unwatched` -- what the timeline does while nobody is taking the
  picture. See the `WhenUnwatched` discussion below.
- `startPaused` -- open onto the first frame and stay on it. `state`
  settles `Paused` rather than `Playing`, and `resume()` is what starts
  the file; the picture is up before that, because the first frame
  publishes the way a seek landing does. With sound, nothing reaches the
  line at all: the audio side is told at construction rather than paused
  by a command, which would arrive after the device had already started
  -- the sink opens on the audio thread's own schedule, while the decode
  thread is still inside the video open. It is a caller's pause, so
  `WhenUnwatched` never lifts it. Default `false`.
- `audioChannels` -- how many channels to ask the output device for.
  `ChannelPreference.Source` (the default) hands over what the file
  carries and lets the device refuse; `Stereo` folds first. What the
  device actually took is `activeAudioFormat`, not this. See
  [audio.md](audio.md).
- `volume` -- linear 0..1 from the first sample onward, rather than from
  whenever a `setVolume` call gets through: the sink opens and takes its
  first chunk on the audio thread's own schedule, so there is no moment
  after the constructor that beats it. Applied to every line the player
  opens, so a track switch or a device-loss recovery comes back at the
  volume you asked for. Clamped; `NaN` leaves the default standing.
  Nothing at all without `audio = true`. Default `1f`.

Whether the GPU actually took the stream is only knowable once a frame
has come back from it, so read it rather than assume it:

```kotlin
val hardwareActive: Boolean   // @Volatile
```

It answers false for a file the GPU opened and then fell back on -- a
4:4:4 H.264 stream, say, which a device advertises and refuses in
practice.

The constructor returns immediately; the file opens on the decode
thread. It never throws for a bad file -- watch `state`.

## Lifecycle and state

```kotlin
val state: VideoPlayer.State   // @Volatile, read anywhere
```

`State` is a sealed interface:

| State     | Meaning                                                                                                                           |
|-----------|-----------------------------------------------------------------------------------------------------------------------------------|
| `Opening` | Initial, on the way from one file to another, and at the end of a file while the one to follow still opens.                       |
| `Playing` | Frames are advancing.                                                                                                             |
| `Paused`  | Frozen; the last frame stays on screen. Also how a player reads while it has paused itself for a picture nobody takes, see below. |
| `Seeking` | A landing is in flight (a loading affordance can show).                                                                           |
| `Ended`   | EOF with nothing left to play -- see below.                                                                                       |
| `Failed`  | `Failed(cause: Throwable)` -- open or mid-decode error, or a first file with nothing in it to show or to hear.                    |
| `Closed`  | `close()` has run.                                                                                                                |

`Ended` is not only for non-looping files: a looping player ends too
when a lap produces no frames at all, because the next lap has nothing
to produce either. `Failed` is terminal -- the decode thread is gone, so
a later `close()` finds nothing to join and the state stays `Failed`.

On Compose, wrap this in observable state with `rememberPlayerState`
(see [compose.md](compose.md)) instead of polling the volatile
yourself.

Control playback:

```kotlin
fun pause()
fun resume()
fun positionNanos(): Long   // current media position; 0 until playback starts
```

```kotlin
fun setPresenting(presenting: Boolean)
fun reportVisible(visible: Boolean?)
```

`pause` freezes on the current frame; `resume` continues without a
jump. A player that has `Ended` has nothing to pause and stays `Ended`, so a
seek from there plays, whatever was pressed before it. The other two say whether anyone is taking the picture: a window
minimised, a tab switched away from, a wallpaper behind a maximised app.
A player nobody reads is not free. It decodes, converts and paces
pictures into a mailbox nothing empties.

What stopping costs the timeline is the `unwatched` constructor
parameter's to say.

| `WhenUnwatched`         | While nobody watches                                                                                                       | When the picture is wanted again                           |
|-------------------------|----------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------------|
| `FollowSound` (default) | A player you can hear plays on without its picture. A silent one, one at volume zero, or one whose track has ended pauses. | The picture catches up with the sound, or the pause lifts. |
| `Freeze`                | Time stops with the picture.                                                                                               | Carries on from where it stopped.                          |
| `KeepTime`              | Time runs on.                                                                                                              | The picture catches up with the clock.                     |

**Upgrading:** the default used to be `Freeze`. A player with sound on
that paused when its window was hidden now plays its sound on. Pass
`unwatched = WhenUnwatched.Freeze` to keep the old behaviour. A Compose
consumer also no longer depends on the next `acquireFrame` to bring a
player back: the surface's report does it (see below).

`FollowSound` is what a browser does with a tab put behind another, and it
decides once, when the picture stops being taken: unmuting a hidden
player that paused leaves it paused until it is looked at again. Heard
means the player's own volume is above zero. A stream muted in the system
mixer still counts as heard (see [audio.md](audio.md)).

Catching up moves the picture alone, and the sound is not touched, so
someone who went on listening does not hear a stretch twice. A picture
less than about two seconds behind decodes forward to the clock. One
further behind jumps to the keyframe at or before the clock and decodes
forward from there, showing a frame now and then until it reaches the
playhead and never one older than the frame already on screen. A player
you paused while its window was hidden shows the frame at the playhead
when it comes back.

A lap still turns while nobody watches: a looping file whose time runs out
starts over, sound included, and one that does not loop ends. An ended one
still shows the frame it had when it was hidden, since nothing decoded
the end. A source that declares no duration cannot tell when its lap is
over and turns it only once the picture is back.

A pause the player imposed on itself reads `Paused`, a pause you never
asked for, lifted when the picture is wanted again. One you *did* ask for
is never lifted that way: it outlives the picture being wanted again.
Calling `resume()` on a player that paused itself is the same thing in
reverse. It takes the automatic lift out of play and reports `Playing`,
while nothing is decoded until frames are actually being taken again.

Whether anyone is watching is learnt three ways, strongest first.

- `setPresenting` is the application's word, for a consumer that knows:
  a tray icon, a hidden panel. Saying it once takes both others out of
  play for good, so say both directions from then on.
- `reportVisible` is for whatever draws the picture, which can see its
  window. `VideoSurface` calls it, so a Compose consumer does not. While a
  report stands the mailbox moves nothing, since a hidden surface still
  reads now and then. Null withdraws it, which is what a surface leaving
  the composition does, and the mailbox takes the question back. A player
  with no picture (audio only) ignores reports: it has nothing to stop.
- With neither, a mailbox that was being read and stops being read is
  noticed on its own after a couple of seconds, and the next
  `acquireFrame` undoes it. That covers a render loop of your own that
  stops when its window does. It cannot see a window the platform keeps
  drawing slowly while nobody can see it, which is why the surface
  reports.

`close()` tears the player down -- it stops the threads and frees native
memory -- and it is bounded: one second for the whole teardown, not one
second per side.

Every side is told to go before any of them is joined, so their exits
overlap instead of queueing, and a write sitting in the sink is broken
out of rather than waited out. That is what makes so short a bound safe:
by the time `close()` returns, nothing is writing into a sink you lent
the player, whether or not the last of the native teardown has finished.
What the budget buys on top of that is the certainty that the native
memory has gone too; past it the threads are daemons and finish on their
own. The state settles `Closed` when they do -- and stays `Failed` if the
player had already failed, since a failure is the more useful thing to
have been told.

```kotlin
fun closeAsync()
```

The same teardown without the wait, for a caller that cannot block at
all -- a dispose on a UI thread. It tells every side to go and returns.
The sink comes back on the same terms as `close()`; what is given up is
only the certainty that the native memory went with it. One call it does make
on your thread is the `close()` of a stream you handed over, since that is what
breaks a read that is stuck, so a `MediaSource` should let go there and leave
anything slow to a thread of its own.

## Frames

```kotlin
fun acquireFrame(): FrameSlot?
```

Returns the newest frame, or `null` meaning "nothing newer than what
you already have" -- keep showing the last one. You own the returned
`FrameSlot` until your next `acquireFrame` call; do not hold it across
calls. The slot:

```kotlin
class FrameSlot {
    val width: Int
    val height: Int
    val ptsNanos: Long
    val rgba: ByteArray   // RGBA8888, straight alpha, stride = width*4
}
```

`VideoSurface` takes the frames for you: once as it starts, then whenever
the player has a new picture and the window has drawn the last one, and once
more after each draw even with nothing new. Drive it yourself only when you
render outside Compose (see [compose.md](compose.md)).

```kotlin
fun offerAgain()
```

Has the next `acquireFrame` answer with the frame on screen though it was taken
before, and the next `acquireSubtitles` with the overlay on it, unless something
newer is there by then. It is for a reader that takes over from another: a frame
is handed out once, so on a paused or an ended player the second reader would
get nothing until something is published, which can be never. Call it once,
before the first take, when the reader before it has let go of its slot, which
is the one handed out again. It does not move `changeCount`.

### Frames in planes

```kotlin
fun acquireFramePlanes(): FrameSlot?   // desktop only
```

`acquireFrame` for a consumer that draws on a GPU. It answers the same way,
the newest frame or `null`, and leaves the picture in the three planes it was
decoded into wherever that can be done. The slot says which it holds:

```kotlin
class FrameSlot {
    val planes: YuvPlanes?   // null: rgba is RGBA. Set: rgba holds the planes
}

class YuvPlanes {
    val kr: Float            // the weight of red in luma, 0.2126 for BT.709
    val kb: Float            // the weight of blue, 0.0722 for BT.709
    val fullRange: Boolean   // samples use 0..255, or the studio range
    val chromaShiftX: Float  // where a chroma sample sits, see below
    val chromaShiftY: Float
    fun toRgba(width: Int, height: Int, planes: ByteArray, rgba: ByteArray)
}
```

With `planes` set, the slot's `rgba` array is not RGBA. It holds luma, then
Cb, then Cr, eight bits a sample, every plane tightly packed, and each chroma
plane half the picture each way, rounded up (`YuvPlanes.chromaWidth`,
`chromaHeight`, and `byteCount` for all three). Turning that into colour is
yours, and a fragment shader does it for next to nothing, which is the point:
a 4K picture is 12 MB this way against 33 MB of RGBA, and the conversion
swscale would have made on the CPU does not happen at all.

The rest of `YuvPlanes` is what that shader needs. With samples scaled to
0..1:

```
y  = (luma - black) * lumaScale        black = 16/255, lumaScale = 255/219
cb = (Cb - 128/255) * chromaScale      chromaScale = 255/224
cr = (Cr - 128/255) * chromaScale      in full range: black 0, both scales 1

R = y + 2 (1 - kr) cr
B = y + 2 (1 - kb) cb
G = y - (2 kb (1 - kb) cb + 2 kr (1 - kr) cr) / (1 - kr - kb)
```

The two shifts place the chroma. The chroma coordinate of the luma position
`p` is `p / 2 + shift`, in texels of the chroma plane and both measured to
texel centres. A quarter texel across is chroma sited beside the left luma
sample, which is what MPEG-2 and everything after it encodes, and zero is
chroma between the two, which is JPEG's. Sample the chroma planes with linear
filtering at that coordinate and the colour lands where the encoder put it.

Pictures that are not eight-bit 4:2:0 still arrive as RGBA, with `planes`
null: ten bits and deeper, 4:2:2 and 4:4:4, anything with an alpha plane, HDR
(which is tone-mapped on its way to RGBA), a GIF and the other images. So a
consumer of this call handles both kinds, and each slot says which it is.

Take your frames through one of the two calls and stay with it. Whichever was
called last is what the decoder makes next, so the first frames after a change
of mind can still be of the other kind. This call says so through `planes`.
`acquireFrame` promises RGBA and keeps the promise by converting such a frame
itself, on your thread, before it hands the slot out.

`toRgba` is that conversion, for a consumer of planes that needs a frame's
pixels on the CPU now and then, a screenshot say. It repeats each chroma
sample over the pixels it serves rather than interpolating between two, the
way the decoder's own RGBA is made for a picture of even height, so it is not
what a shader that filters the chroma draws. (For an odd height the decoder
interpolates too, and the two differ along edges of colour.) On a 1080p test pattern the two differ by a little over
one level of 255 on average, and on the pixel beside a hard edge of colour
by as much as the whole step.

`VideoSurface` takes planes where you ask for it with `planes = true`, and draws
them through `VideoPlanesImage` from `skinema-skiko` (see
[compose.md](compose.md)).

```kotlin
val changeCount: Long
fun awaitChange(since: Long, timeoutNanos: Long): Long
```

What a consumer waits on instead of polling on every refresh of its
display. The count moves when a frame or a subtitle overlay is published,
when a subtitle track is selected or dropped, when `state` changes, when a
file starts, when a `setSource` is refused, and when a next file is handed
over, taken back or refused. The position, the track lists and the other
metadata move without it. `awaitChange` blocks until the count differs from
`since` or the timeout runs out (zero or less never blocks), and returns
what it found. It returns at once when the reading is already stale, so
read, look, then wait with the reading. It stays a poll rather than a
notification callback: the player calls into your code only through what
you hand it to call, a sink or a clock. An interrupt ends the wait with
`InterruptedException`, which is how a coroutine wrapping it in
`runInterruptible` is cancelled.

## Seeking

```kotlin
fun seek(ptsNanos: Long, exact: Boolean = true)
fun seekBy(deltaNanos: Long, exact: Boolean = true)
```

- `exact = true` (default) is frame-precise: the player shows the
  target keyframe as a preview immediately, then lands on the exact
  frame as it decodes forward. A keyframe farther from the target than the
  picture already on screen is not shown, so a short step does not jump back
  first. A target between two frames lands on the later one, and the position
  goes there with it. One past the last frame has nothing to land on: the sound
  plays out if there is any left, and then the file is at its end. Use this for
  timeline scrubbing.
- `exact = false` lands directly on the keyframe at or before the
  target -- picture and sound together, position as coarse as the
  file's keyframe spacing. Use this for skip buttons.

`seekBy` accumulates: rapid presses coalesce into one landing at the
final destination rather than one landing per press. Both resolve on
the decode thread.

## Frame stepping

```kotlin
fun stepForward()
fun stepBackward()
```

Both leave the player paused on the stepped frame with time (and sound,
if any) re-anchored there. `stepForward` is cheap. `stepBackward` is
honest about variable frame rate: on sparse-keyframe content it costs a
decode run from the previous keyframe to learn the predecessor frame;
the run is memoized, so a repeated backstep does not pay twice.

## Playback rate

```kotlin
fun setRate(rate: Float)        // clamped to [0.5, 4.0]
val rate: Float                 // @Volatile, current rate
```

Plays at 0.5x to 4x with the pitch preserved (FFmpeg's atempo). The
rate survives seeks, pauses and track switches. See [audio.md](audio.md)
for how it interacts with the audio clock.

## Looping

```kotlin
var loop: Boolean               // @Volatile, settable from any thread
```

Whether the end of the file turns the lap or ends playback. The
constructor argument sets the starting value; this is that same flag,
live.

It is read on the decode thread when a lap runs out, so a write lands at
the next end of stream and never inside a lap. Turning it off while the
last frames play out still ends the file, turning it on part way through
a lap still wraps at the end of that lap, and a lap already turned stays
turned. The wait for a lap's own time to run out can be seconds long on
an ordinary file, and a press landing inside that window is answered
rather than paid for with one more turn.

It does not revive a player that has already ended: `Ended` is a stopped
clock parked on the duration, and a property write is not a playback
command. `seek(0)` is what starts such a player again, as it always was.

What this replaces is building a second player to change your mind, and
the cost of that was the position -- a new player starts the file from
zero, and the playhead the old one stood at goes with it. Emulating the
wrap from outside (`loop = false` plus a `seek(0)` out of `Ended`) is not
the same wrap either: that path stops the clock on the duration and
rejoins through a landing, where the lap boundary inside the player turns
the decoder, the sound and the subtitles together with the clock never
stopping.

## Changing the file

```kotlin
fun setSource(input: MediaInput)
val source: MediaInput          // @Volatile, what is playing now
val sourceFailure: Throwable?   // @Volatile, why the last switch did not take
```

Plays another file on the same player, keeping everything built around it:
the decode and pacer threads, the mailbox, the audio line, and the volume,
rate, looping and subtitle canvas already set. This is the seam a playlist
is built on -- the queue, the order and what "next" means stay yours, and
this is the part you cannot write from outside.

The alternative is not equivalent, which is the reason it exists. A second
player opens a second device and a second set of threads, knows nothing of
what was set on the first, and leaves a gap where one has gone and the next
has not opened yet.

A switch keeps the **shape** of the player. One that opened a file with a
picture takes files with a picture; one playing sound alone takes what the
audio side can open. A file of the wrong shape is refused, as is one that
will not open at all and one that opens and cannot give its first picture
(a stream the decoder cannot read, or a `REQUIRE` player whose GPU refuses
it): the file playing carries on untouched and the cause lands in
`sourceFailure`. The new file's first frame is decoded before anything is
switched, so the sound and the picture of the old one play on until it has. That is what a queue needs from one unreadable
item -- lose the item, not the player and everything queued behind it.

A file with **no sound** is not a refusal. Its picture plays, the timeline
runs on the wall clock, and the sound comes back with the next file that has
some: the audio side keeps its thread and your sink through the silent one.

The audio device stays open too when the next file sounds in the same shape
(rate, channels, sample format), which is the ordinary queue of songs. A file
in another shape reopens it. Either way the player starts the next file when
you hand it over, so a queue that waits for `Ended` leaves a short pause
between two songs, and an album mixed to run together will show it. That is
what the next section is for.

What does not carry over is everything that belonged to the old file. The
position starts at zero, subtitles go off, and duration, tags, chapters,
cover art and both track lists are republished once the switch lands.
`state` passes through `Opening` and settles on `Playing`, or on `Paused`
for a player you had paused -- with the first frame of the new file already
on screen, the way a paused start shows its poster. A player that had
`Ended` plays again.

```kotlin
// A queue, in full. The player is built once.
var index = 0
var failureBefore: Throwable? = null

fun play(at: Int) {
    index = at
    failureBefore = player.sourceFailure
    player.setSource(MediaInput.File(queue[at]))
}

// ... and "next", from wherever changeCount is watched. The end is the end of
// the file that is playing, and asking which one that is answers it once. A
// file that will not play never gets there, so its refusal counts as well.
fun onChange() {
    val failure = player.sourceFailure
    val refused = failure != null && failure !== failureBefore
    val over = player.state is VideoPlayer.State.Ended && player.source == MediaInput.File(queue[index])
    if (over || refused) play((index + 1) % queue.size)
}
```

The file is opened beside the one playing, which plays on meanwhile, and the
player goes on doing what it is told: a pause lands, and another `setSource`
replaces the first. A refused item leaves `source` on the file before it and
the cause in `sourceFailure`, which is where to skip it.

## The next file, ahead of time

```kotlin
fun setNextSource(input: MediaInput?)   // null takes it back
val nextSource: MediaInput?             // @Volatile, what is waiting
```

Hands over the file to go on to when the current one ends. It is opened at
once, on a thread of its own, so nothing is left to open when its turn comes.

With sound alone, the next file's first sample goes to the device right behind
this one's last, where both have the same rate, channels and sample format. An
album mixed to run together plays as it was mixed: there is no pause, and the
padding an encoder adds at either end is left out where the file says how much
there is, as mp3 and m4a files do. A raw `.aac` says nothing, and keeps its own.
A file in another
shape needs the device opened again, which takes a few milliseconds. With a
picture, the next file's first frame follows the last frame of this one once
that has had its time on screen.

`source`, the metadata and the position turn over when the new file is heard,
not when it was written, and `state` stays `Playing` through it. `changeCount`
moves and `nextSource` goes back to null, which is when to hand over the one
after:

```kotlin
// A queue with no pauses. The player was built on queue[0], and onChange is
// called whenever changeCount moves.
var asked = 0                       // the last item handed over
var failureBefore: Throwable? = null

fun handOver(at: Int) {
    if (at >= queue.size) return
    asked = at
    failureBefore = player.sourceFailure
    player.setNextSource(MediaInput.File(queue[at]))
}

fun onChange() {
    val failure = player.sourceFailure
    if (player.source == MediaInput.File(queue[asked])) {
        handOver(asked + 1)         // it plays, so the one after it is next
    } else if (failure != null && failure !== failureBefore) {
        handOver(asked + 1)         // it never will, so it is skipped
    }
}
```

A queue that can hold the same file twice in a row has to tell the two apart by
something other than `source`: `nextSource` going back to null is the moment the
second one starts.

What it does with everything else:

- A file that will not play in a player of this shape is refused when you hand
  it over, not when its turn comes. The cause is in `sourceFailure`,
  `nextSource` is null again, and the file playing is untouched. The failure
  stays until a file asked for after it turns out fine.
- `loop` outranks it. A looping file goes on turning and the next one waits.
  Turn `loop` off and it follows at the end of the lap.
- A `setSource` that takes drops the file handed over before it, and one that
  is refused leaves it. A `setSource` of the very file handed over switches to
  it at once, since it is open already.
- A player that has already `Ended` plays it at once, so handing it over too
  late costs a pause and not the file. A file still opening when its turn comes
  is waited for, and `state` reads `Opening` meanwhile. The player still does
  what it is told: a seek goes back into the file that ended, a `setSource`
  switches, and null ends the wait and the file with it.
- A seek, a pause, a rate change or a track switch in the last moments of a file
  acts on the file being heard, and the next one still follows.

## Streams

```kotlin
VideoPlayer(MediaInput.Stream(source), audio = true)
val seekable: Boolean   // false only for a stream that reads forward only
```

A `MediaSource` is bytes you fetch and hand over: a download, memory, the
segments a streaming companion assembles. The player pulls them and does no
I/O of its own, so the bundle's `--disable-network` holds. A stream goes
everywhere a file does, `setSource` and the transcoder included, and a switch
between a file and a stream is an ordinary switch.

How it is read depends on one answer, asked once: does `seek(0)` return 0?
The constructor asks on the thread that calls it, so a source should answer
that at once rather than go to the network first.

- **Yes, it can seek.** It is read the way a file is. The picture, the sound
  and the subtitles each run their own demuxer, through a cursor of their own
  over the one source, and the cursors take turns, so calls into it never
  overlap. Everything works as on a file: seeks, steps, the loop, track
  switches, subtitles turned on mid-play. Each side reads at its own
  position, so the source is asked for different offsets in turn. Keep
  `seek` cheap, with a cache in front of anything slow.
- **No, it reads forward only.** It is the shape of a live stream and can be
  read once, so one demuxer reads it and hands each side the packets of its
  stream. `seekable` reports false, and what such a stream cannot do is
  refused by doing nothing: `seek`, `seekBy` and `stepBackward` leave the
  player where it is, and a loop ends at the end of the stream instead of
  turning. `stepForward` works. The position starts at zero where the stream
  was joined. An audio track switch or a subtitle selection takes effect from
  the next packets, and the clock steps to where those are. While the picture
  is hidden and time runs on, only the newest pictures are kept, and the
  picture rejoins from a keyframe. Read-ahead stops at about a second of each
  stream, so a pause holds the stream where it was: a live source that cannot
  wait has to buffer or drop on its own side. A rate change leaves what the
  sound line already holds to play out at the old rate, since it cannot be
  read again. Subtitles render with the system's fonts: fonts attached to
  the container are not read from a stream that cannot be walked.

The player owns the stream from the moment it is handed over, so a
`MediaInput.Stream` plays once: a switch away from it closes it once nothing
reads it any more, and a close closes it at once. A `setSource` made after
the close, or replaced by a later one before it was made, still closes the
stream it carried, and so does a `setNextSource` that is taken back or refused.
A forward-only stream handed over as the next one is read about a second ahead
and then held until its turn, so a live source has to buffer or drop
meanwhile. To play the same bytes again, hand over a new source. `close()` may arrive while a read is blocked inside your source, and it
must make that read return: that is how a stalled stream is torn down within
the close budget. A read that throws fails the player, with your exception as
the cause.

## A picture and a sound apart

```kotlin
VideoPlayer(MediaInput.Apart(picture, sound), audio = true)
```

Video services keep the two apart above their smallest sizes. `picture` and
`sound` are each a file or a stream that can seek, mixed as you like, and the
player shows the one to the other on a single timeline: seeks, laps, steps and
rate changes take both along. A part gives only what it is there for. A sound
track beside the picture is not offered, and neither is a picture beside the
sound. Tags, chapters and subtitles are the picture's.

It goes everywhere an input does, `setSource`, `setNextSource` and the
transcoder included, so it also joins two files into one. With a stream in
either part it plays once, as a stream does, and both parts are closed with it.
A stream that reads forward only is refused as either part: it cannot be moved
to where the other one is.

## Volume

```kotlin
fun setVolume(volume: Float)    // linear 0..1
```

A no-op for a silent player. See [audio.md](audio.md).

## Metadata

Read these volatile fields after the file opens (they are populated as
the decode thread learns them; empty/`null`/`0` while `Opening`):

```kotlin
val durationNanos: Long?            // one lap; null for animated webp (declares none)
val tags: Map<String, String>      // format-level tags (title, artist, ...)
val chapters: List<Chapter>        // start/end/title markers
val coverArt: ByteArray?           // encoded png/jpeg bytes, as stored
val rotationDegrees: Int           // 0/90/180/270, clockwise, from phone orientation
```

`positionNanos()` and `durationNanos` are the timeline together, and the
position is deliberately **not** clamped to the duration. A container's
declared duration is not a number libav guarantees in either direction, and
clamping made a file that understates itself pin its position while the
picture went on playing -- measured at 500 ms reported against 2900 ms of
frames actually shown. The overshoot is the smaller lie: at the end of a lap
the position can read tens of milliseconds past `durationNanos`. Clamp it in
your own progress bar if that matters there.

`durationNanos` can grow while a stream plays: a transport stream whose times
start over states the length of one part, and is found to be longer as the next
one is reached. A file has all of it from the start, but for a large one joined of
many short parts.

`tags` are the file's. What a stream says of itself, such as the title of a sound
track, is in `audioTracks` and `subtitleTracks`. An Ogg file has tags on its
streams alone, and there `tags` are those of the picture, or of the sound where it
has none.

`Chapter` carries `startNanos`, `endNanos`, `title`. `coverArt` is the
container's embedded art as the stored bytes -- decode it with your own
image stack. A file whose only video stream is the cover plays
frameless (no `acquireFrame` frames), with `coverArt` exposed and sound
intact.

`rotationDegrees` is the clockwise rotation a renderer must apply.
`VideoSurface` applies it for you; if you draw frames yourself, you
must rotate by it (see [compose.md](compose.md)).

## Audio tracks and subtitles

Those surfaces have their own pages:

- audio track enumeration and live switching, the shape the sound leaves
  in (`activeAudioFormat`), and playing through your own stack:
  [audio.md](audio.md)
- subtitle enumeration, selection and external files:
  [subtitles.md](subtitles.md)

## Threading note

Every field above is `@Volatile` and safe to read from any thread, and
every method is safe to call from any thread. `loop` is the one field you
write as well as read, and writing it is safe from anywhere too. You do
not synchronize around the player.

Most methods work by queueing a command for the decode thread, which is
why order is preserved among them and nothing races. Five do not. All are
safe; the distinction only matters when you reason about when an effect
lands, or about what an effect is ordered against.

- `setVolume` runs on your own thread, straight through to the sink.
- `setSubtitleCanvasSize` hands the subtitle thread a command from your
  thread, without going past the decode thread at all -- and only when the
  size differs from the last one announced, so a draw loop may post it
  every frame.
- `addExternalSubtitles` probes the file on your thread and has published
  the tracks by the time it returns, which is why the list it hands back
  is usable at once.
- `selectAudioTrack` queues -- onto the audio thread's own queue, not the
  decode thread's. It is therefore ordered against other audio work and
  not against a `seek` you issued a moment earlier, which reaches the
  audio side only when the decode thread gets to it.
- `loop` queues nothing at all. The decode thread reads the field when a
  lap runs out, so the write is ordered against the next end of stream
  rather than against your other calls.

`setSource` queues like the rest, and it is the one command that takes a
while to land: the decode thread performs it at a point where nothing is in
flight, and it waits for the audio side to change files with it. Read
`source` (and `sourceFailure`) once `state` has settled, not before.

`setNextSource` queues as well, and the file it names is opened beside the
decode thread rather than on it, so nothing else waits for the open.

The one rule is the ownership window: the `FrameSlot` from
`acquireFrame` or `acquireFramePlanes` is yours only until the next call of
either, and the same holds for the overlay from `acquireSubtitles`.

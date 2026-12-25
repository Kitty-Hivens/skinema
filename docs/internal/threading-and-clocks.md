# Threading and clocks

This is the runtime: the threads of a `VideoPlayer`, how frames move
between them, and the clock that decides when a frame is due. It is the
part most worth understanding before changing anything, because the
bugs here are subtle and were expensive to find.

## The threads

A player has up to five threads, and a sixth while the next file opens. Each
owns the native memory it touches:

| Thread         | Created when                                | Owns                                               |
|----------------|---------------------------------------------|----------------------------------------------------|
| decode         | always                                      | the `FrameSource` (decoder arena)                  |
| pacer          | always (spawned by decode)                  | nothing native -- heap arrays, clock, mailbox      |
| audio          | `audio = true`                              | `AudioDecoder`, the sink, the `TempoFilter`        |
| audio watchdog | with the audio thread                       | read-only: sink position and clock                 |
| subtitle       | on first `selectSubtitleTrack`              | its own format context, libass renderer            |
| next           | per `setNextSource`, until the file is open | the next file's decoders, until it hands them over |

The decode thread and the pacer thread are the spine.

### Decode never presents

The decode thread only fills the `FrameQueue`; the pacer thread is the
sole publisher. This was a deliberate correction. A single-threaded
design (fill and release interleaved on one thread) was built first and
rejected on review: a stalled decode *is* the publisher, so inventory
could never present during a stall -- which is the entire point of
read-ahead. Moving presentation to its own thread means a slow frame,
disk hiccup or GC pause stops costing the screen while queued inventory
lasts. The pacer touches only heap arrays, the clock and the mailbox;
the decoder stays the decode thread's.

## FrameQueue: decode -> pacer

`FrameQueue` is a lock-based ring of `depth = readAheadFrames` cells.
The producer (decode) grabs a free cell, fills it, and commits; the
consumer (pacer) peeks the head and polls it. The poll is a zero-copy
handoff -- it swaps the cell's pixel array with the array the pacer
hands in:

```kotlin
fun poll(replacement: ByteArray): Frame? = synchronized(lock) {
    if (count == 0) return null
    val cell = cells[head]
    val out = Frame(cell.rgba, cell.planes, cell.width, cell.height, cell.ptsNanos, forcedFlags[head])
    cell.rgba = replacement          // array swap: no memcpy
    head = (head + 1) % cells.size
    count--; changes++
    lock.notifyAll()
    out
}
```

Mechanisms layered on the ring:

- **Forced frames.** A committed cell can be `forced`. Forced frames
  (seek previews, seek landings, chase guards) publish immediately,
  past the pacer's state gate and late policy. The decode side already
  decided they should show.
- **Change tick + awaitChange.** Every mutation bumps a `changes`
  counter and notifies. `awaitChange(sinceTick, timeoutNanos)` sleeps
  until the counter moves or the timeout elapses, so both sides park
  cheaply and wake on real events.
- **RoomFreed token.** When the queue is full, the decode side would
  otherwise discover a freed cell only when its command poll times out
  -- which capped production below 60fps and turned high-rate content
  into a guard-frame slideshow. The pacer now drops a `RoomFreed` no-op
  into the command queue after each publish, so the fill side wakes the
  moment a cell frees. The lesson, written into the design: a third
  actor's hand-offs need wake signals in both directions, and any
  timeout-discovered transition puts its whole timeout on the
  steady-state path.

## The pacer loop

The pacer waits until the head cell's pts is due against the clock,
then publishes by swapping the cell's array into the mailbox writing
slot. Two constants shape it:

- `PACE_RECHECK_NANOS = 50ms` caps every pace sleep. The audio thread
  re-anchors the clock asynchronously (it reads commands only between
  blocking writes), so a sleep computed against a stale reading could
  freeze the picture for the whole seek distance; the cap bounds that
  window to one period.
- The late policy, `shouldPublishLateFrame`: a frame more than
  `CHASE_DROP_NANOS = 250ms` late is dropped **unless** at least
  `CHASE_PUBLISH_INTERVAL_NANOS = 150ms` has passed since the last
  publish. So a catch-up run after a clock jump costs bare decode
  (frames drop unconverted) but still surfaces ~1 frame per 150ms, and
  an overloaded machine degrades to a slideshow instead of a freeze.
- Before that, on the fill side, `landsInTime`: a frame is turned into a
  picture only if it would reach the screen before its successor is due,
  counting what the picture costs (a smoothed measure of the conversion,
  and on a GPU of the download before it). One that would not is left out
  unconverted, under the same 150 ms guard. This is what a machine that
  decodes in time and cannot make every picture runs on: it shows the
  frames it can, each within a frame of its time, where showing all of
  them late ended in the catch-up above with most conversions thrown
  away. Measured on a 4K60 file whose pictures cost 28 ms each on a GPU:
  six a second and a third of a second behind before, about thirty-five a
  second and 25 ms behind after. The first frame after the decoder moved
  has no period to be judged by and is always let in, so a lap or a
  landing always shows.

EOF, loop wrap and Ended all wait for the pacer to drain the queue tail
first (`eofPending`). A backward clock jump without a seek is read as a
loop wrap (by direction and a small `CLOCK_NOISE_NANOS` epsilon, not by
magnitude, so sub-second loops do not strand their tail): a pre-wrap
tail still in the queue is slammed out at the wrap rather than a lap
later.

## TripleBuffer: pacer -> consumer

The mailbox between the pacer and the consumer is a `TripleBuffer`:
three slots rotate roles so the producer always mutates a private slot,
`publish` swaps it with the pending slot, and `acquire` hands the
consumer the freshest published slot untouched until its next acquire.
Neither side mutates a slot the other holds, so big pixel buffers move
with zero copies and no torn reads, and a slow consumer simply skips
intermediate frames -- the drop-late policy made structural. It is
upstream-distinct from `FrameQueue`: the queue is the decode/pacer
handoff (depth = inventory), the TripleBuffer is the pacer/consumer
handoff (always three slots). The mailbox is rebuilt when frame
geometry changes.

A slot is handed out once, and a consumer can be replaced: a surface leaves
the composition and a new one comes, on a player that stands still.
`offerAgain` lets the next `acquire` answer with the consumer's own slot once
more. The producer has stayed out of it all along, so nothing is copied or
kept for the purpose. `VideoFrameHolder` asks as it makes its first take, and
`VideoPlayer.offerAgain` asks the subtitle mailbox with it: a surface coming
back at the size it had announces the canvas the overlay is already in, so
nothing else would render the words again. Android's mailbox keeps its newest
image and lends it a second time, which is why its loans are counted.

## The clock hierarchy

Pacing depends only on `MediaClock`:

```kotlin
interface MediaClock {
    val isPaused: Boolean
    fun start(atMediaNanos: Long = 0L)
    fun pause(); fun resume()
    fun seek(mediaNanos: Long)
    fun mediaNanos(): Long
    fun nanosUntilDue(ptsNanos: Long): Long = ptsNanos - mediaNanos()
}
```

Two implementations:

- **PlaybackClock** -- wall time. Media position is the anchor plus
  `(now - anchorWall) * rate`. Used for silent playback. The video owns
  this clock and re-anchors it on seeks and loops.
- **AudioClock** -- the device. Media position is the anchor plus
  `(framesConsumed - baseFrames) * tempo` converted by the sample rate.
  A DAC plays samples at a fixed rate, so this is the honest position.
  When sound is present, the audio clock masters.

### What the device actually reports

Worth knowing exactly, because several of this clock's mechanisms exist
only because of it, and because "we ask the device" sounds more precise
than it is.

A JavaSound line does not read a hardware register. The ALSA backend
computes `handed over - still queued`
(`estimatePositionFromAvail` in openjdk's
`PLATFORM_API_LinuxOS_ALSA_PCM.c`, whose own comment calls it "not an
elegant solution"). That is the same quantity ffplay estimates; the
difference is that ffplay guesses the queued term as two driver periods
while a line measures it. It is `snd_pcm_avail`, so it covers the ring
buffer and not the latency downstream of it. Measured against wall time
over 30 s the reading drifts by -24 ppm, which is to say not at all --
whatever the device clock buys, it is not drift correction.

Two properties of it shape the code:

- **It refreshes once per device period and is a constant in between.**
  Measured on a USB DAC through PipeWire: 21.3 ms still, then a 21.3 ms
  jump. Read raw, media time is a staircase, and a staircase step longer
  than a frame period paces video in bursts -- 60 fps content delivered
  48.4 distinct frames a second to a consumer, the rest overwritten in
  the mailbox before anything could take them. `AudioClock` therefore
  fills the gaps with wall time, bounded by the device's own last step
  and by a 60 ms ceiling; the same measurement then delivers 60.0.
  `MasteredClockPacingTest` holds it, over a real device.
- **A flush destroys the "still queued" term**, so afterwards the
  backend reports the whole of what was handed over as played -- a
  forward step of the discarded tail, measured at 130 and 177 ms on a
  200 ms line. `JavaSoundSink` subtracts it off, because
  `PcmSink.framePosition` promises frames PLAYED and the mastered clock
  anchors on it. `PcmSinkContract` holds every sink to that rule.

The player picks the clock once at startup:

```kotlin
clock = explicitClock ?: audioClock ?: PlaybackClock()
audioMastered = explicitClock == null && audioClock != null
```

`ownsClock` is derived from that, and asked every time rather than
settled once:

```kotlin
private val ownsClock: Boolean
    get() = !audioMastered || audioPipeline?.alive != true
```

The re-evaluation is load-bearing: the audio side can leave mid-file --
a device that dies, a track switch onto a rate the machine refuses --
and a player that went on deferring to a thread no longer there stopped
re-anchoring on its own seeks.

`ownsClock` says which side supplies media time -- the audio device or
the wall -- and no longer says who may move it. The rule that kept the
two clocks from fighting is now about WHEN rather than WHO: the clock is
re-anchored only at points where nothing is in flight on either side,
and the decode thread is the one that picks those points because it is
the one that knows when a lap or a landing is complete. The one exception
is a join of two files on one line, where nothing stops and there is no such
point: see "Two files on one line".

Outside of that, media time is PLACED only by the decode thread, and only
where it knows nothing is in flight:

- the end of playback -- stopped first, then placed on the duration;
- a lap -- after the queue has drained and the file's own time is up,
  restarting the sound with the same call;
- a seek landing, including the one that lands past the end of the
  footage: neither side sets the clock there, so the target is placed
  against the duration explicitly, or the EOF path waits the lap out at
  wall speed against the reading the press came FROM;
- a frame step, which anchors on the frame it stopped at so a resume
  continues from it;
- the start of the first file, once its first picture is decoded and
  published forced. The sound holds until then the way it holds through a
  seek, and is released by the same `videoLanded()`. A file with no picture
  releases it at once;
- a paused start, where the first frame is decoded, published forced and
  the clock stopped on it;
- a lap or the end while nobody watches the picture. The decoder is not
  reading then, so no drain and no EOF are coming, and the decode thread
  turns the lap off the clock and the file's declared duration once the
  sound has nothing left to play, the way a frameless lap ends. A source
  that declares no duration waits for the picture to come back.

Bringing the picture back after it was not watched places nothing while
the player is playing: the decoder moves alone (or not at all when it is
less than `REJOIN_DECODE_NANOS` behind) and the catch-up run takes it to
the clock, so a sound that played on is not moved. Where the audio side
still owes a seek, the intended position stands in for the clock, which
reads pre-seek until that seek is performed. A player paused while
nobody watched is the exception: it lands at the playhead like a seek,
sound included, since a paused line plays nothing twice.

The audio thread re-anchors at its own landing, and the watchdog hands the
clock to the wall when the device dies. Nothing parks waiting for another side to
move time -- the earlier arrangement, where the sound wrapped the clock
at its own end and the picture waited for that, could not describe a
file whose track is shorter than its picture: the timeline sawed back
to zero while the picture still had seconds to run.

AudioClock's disciplined operations:

- **rebase(mediaNanos, sampleRate)** -- the one synchronized point a
  rate or track change can re-anchor *and* re-scale, atomically under
  the lock, so a new sample rate applies only forward and never
  rescales history.
- **detachToWallTime(readDevice = true)** -- the failure hatch. If the
  device dies, the clock switches to extrapolating from wall time so the
  picture keeps moving. The watchdog passes `readDevice = false`: it is
  detaching precisely because the device will not answer, and asking it
  one last time would park the rescue on the lock it came to break.
- **monotonic clamp** -- `mediaNanos` never returns a value below the
  last one it returned (some backends reconcile `framePosition`
  non-monotonically around a flush/restart); the floor is cleared on a
  deliberate re-anchor.
- **handOver(atFrame, mediaNanos)** -- the next file starts at a frame of the
  device's own count, which may be behind it by now. Places time there, so the
  thread that noticed late moves nothing.
- **pauseWithDevice()** -- the pause of the side that stopped the line. The
  player stops the clock when it is asked to, the line plays on until the audio
  thread gets there, and what it played is counted when it is resumed. The
  reading itself stands still, as a pause promises.
- **setDeviceRunning(running)** -- whether the line is consuming, which
  only the pipeline knows: `isPaused` covers the player's pause and none
  of the seeks, switches and rate changes that also stop the line. It
  gates the gap fill, because a stopped line plays nothing and every
  nanosecond added past the stop is time the following re-anchor would
  have to take back. `AudioPipeline` funnels every `stop`/`start`
  through `freezeSink`/`runSink` so the two cannot drift apart.

## Seeks: the freeze-first handshake

A seek with sound is a coordination, not a jump:

1. The video side marks the seek in flight and tells the audio and
   subtitle pipelines (incrementing their `pendingSeeks`).
2. The audio thread **freezes first** -- `sink.stop()` -- and only then
   reads the playhead, crops to the sample-precise anchor and
   re-anchors the clock there. Freezing after reading would let the line
   play its buffered tail and step the mastered clock backward, which
   the pacer's invariants forbid. The read goes BETWEEN the stop and the
   flush: the freeze is what makes it safe to take, and the flush is
   what destroys the evidence (see "What the device actually reports").
3. The video lands by decoding forward to the target, publishing the
   keyframe as a forced preview while it works, where that is nearer to
   the target than the picture on screen.
4. The video side calls `videoLanded()`; the audio thread restarts the
   sink against the now-standing clock.

Bursts coalesce: a run of seeks supersedes the in-flight landing to one
landing at the final target, and `pendingSeeks` counts how many are
still owed.

### The phantom chase

`pendingSeeks` also guards the late policy. The audio thread processes
seek commands only between blocking writes, so after a burst it can owe
several flush+anchor passes; during that backlog the clock still reads
pre-seek (higher) positions while the video has landed low. The fill
side would see frames "seconds late" and chase the decoder forward past
the real position, leaving the queue head stranded ahead of sound.
`clockSettling()` (true while `!ownsClock` and `pendingSeeks > 0`)
makes the fill skip the chase branch and the pacer hold deep-late heads
until the audio acknowledges its backlog. The lesson: pts alone cannot
tell a phantom chase from a real one; the only honest signal is the
audio side admitting what it still owes.

### An end the sound has not taken back yet

The same backlog has a second reading. `isEnded` is the audio thread's to
clear, and a seek clears it when that thread performs it, so between the
press and that moment the flag still describes the lap that finished. A
player asking then whether the sound is over is told yes about a track it has
just restarted: a frameless player went back to `Ended` on the spot, and a
framed one did on a seek into a tail with sound and no picture. `hasEnded`
and `hasSoundLeft` are what the video side asks, and both read `pendingSeeks`
before the flag. The order matters: read after it, a seek performed between
the two reads pairs the old flag with the new count.

## AudioPipeline

The audio thread's blocking write to the sink **is** the pacing -- the
write returns when the device has consumed the samples, so there is no
separate frame-rate loop. PCM flows through `TempoFilter` on that one
write path (bypassed at rate 1.0). Looping is drain-then-wrap: flush
the stretcher, let the buffered tail play out, then seek to zero and
re-anchor. Seeks crop the decoder output to the sample at the target.

A source switch comes with its file open and decoded to its first samples:
`setSource` opens it on a thread of its own (`NextSource`), and the decode thread
hands it over once it is ready. The open is the slow half and asks nothing of
the line or of either thread, so the old file is what sounds through it and the
player goes on hearing commands. What a file with nothing
to play then means depends on the picture: under one the sound goes silent,
since the picture is still something to play, and with sound alone the file
is refused with the old one still playing. The decode thread waits for that
answer without a limit, and breaks the new stream itself when a close
arrives, since nothing else knows of it yet. An audio thread stuck in a read of the file
being left cannot answer, and after half a second that read is broken for it
(`breakStuckRead`). A line that refuses the new file
after the old one has left it is handed to device-loss recovery, which opens
it again in the old file's shape.

A track switch opens the new decoder first for the same reason. What still
has to come after the freeze is reading the playhead.

**The line outlives the file.** A switch reopens the device only when it has
to. `keepsLine` keeps the open line for a file in the shape the line is in,
and for one in the shape the line was negotiated from (`lineSource`): the
ladder would walk the same rungs to the same answer. The kept line is
frozen, flushed and started again. A line the watchdog closed is never kept,
since `activeFormat` still names what the last open agreed and only a reopen
finds out whether there is a device at all.

### Two files on one line

`setNextSource` on a player with sound alone writes the next file's samples
right behind this one's last. Nothing is flushed, stopped or reopened, and that
is all a join is: `joinNext` swaps the decoder at the end of the stream and the
pump goes on. It asks `keepsLine`, since the line has to carry both, and the
player's `loop`, which outranks it.

What takes care is that writing runs ahead of hearing by whatever the line
holds. Between the two the player speaks for the file being HEARD, so for that
window there are two decoders:

- `Join.atFrame` is the line's own frame the new file starts at, counted from
  the same balance the tail wait runs on. When `framePosition` passes it,
  `advance` closes the old decoder and publishes the new file.
- `AudioClock.handOver` places the new file's time AT that frame rather than at
  the moment the crossing was noticed, so noticing late moves nothing. Writes go
  out in ten-millisecond pieces during the window to keep the notice short.
- A press in the window (a seek, a rate change, a track switch, the file taken
  back, looping turned on) is about the old file. `undoJoin` puts its decoder
  back and gives the new one the samples it had already handed over
  (`Join.taken`), and the press then flushes and re-crops as it always does.
  Nothing is read twice, so this holds for a next file that reads forward only.
  An OLD file that reads forward only cannot be read back from, so there the
  join stands.
- A device lost in the window took the end of one file and the start of the next
  with it, so recovery undoes the join before it asks the clock where to resume.

A press can also come too late: the device passes the seam, and the player hears
of it a moment after. Seeks and track switches carry how many joins their caller
knew of (`advancesSeen`), and one that knew of fewer than have passed was meant
for a file that is over. It is answered and not performed.

Whose the next file's decoder is has one rule: once offered, it is the audio
thread's until that thread says otherwise. A close that comes before the answer
is not an answer, and freeing it then would pull the memory from under a read.

The next file is opened on a thread of its own (`NextSource`). The audio thread
cannot do it: an open that outlasts the line's 200 ms is a hole in the song
before. The decoders are confined by contract (one thread at a time, handed over
through a future) and not by their arena, which is a shared one. The scaler's
buffers are the exception: they are confined and taken at the first conversion,
which only ever happens on the decode thread.

With a picture the files meet at the end of the last frame, which only the decode
thread knows, so the sound waits there instead of being offered to the audio
side: the lap wait that a loop uses decides when, and the switch from there is a
`setSource` with nothing left to open.

A next file still opening when its turn comes is waited for on the command
queue (`holding`), never by blocking on it: a stream can take for ever to open,
and taking it back is one of the commands. `nextIsDue` is asked on every turn of
both loops, which is what keeps `Ended` from standing with a file waiting,
whichever way it got there.

**A read that throws ends the file and not this side.** `reading` keeps what
broke, the pump plays out what it had, and the thread then stands at an end like
any other with the cause in `failure`. It used to unwind the thread and close the
sink, which took the sound of every later file with it, and over a join the end
of the song before. A sound-only player fails with that cause. One with a picture
plays on in silence, and gets sound again with the next file.

The end of the sound reaches a frameless player as a `SoundEnded` wake, for
the reason `RoomFreed` exists. It is sent from the pump's idle branch rather
than where `isEnded` is set, because a seek past the last sample sets the
flag while the seek is still counted as owed, and `hasEnded` would deny it.

The **device-death watchdog** is a separate thread that judges a stall
by how long one write has been outstanding; past a wall deadline it
calls `detachToWallTime` and closes the line, so a silently dead device
cannot freeze the whole pipeline (a blocking JavaSound write on a
vanished device raises nothing) and the stuck write returns into
recovery.

**The volume belongs to this side, not to the line.** A fresh line starts
at whatever gain the device gives it, so `AudioPipeline` holds the last
value asked for and applies it inside `openLine`, before the first write.
Without that a muted player came back at full on the other side of a
track switch or a recovery -- and the reopen is the case that matters,
because nobody asked for it. Keeping it here rather than in the sink is
deliberate: the sink is a seam a consumer implements, and remembering a
value across a reopen it does not control is not a rule worth handing
them. It is also what makes an initial volume possible at all, since the
first chunk is written by this thread the moment the device opens.

The watchdog deliberately asks the device nothing, because the answer
would be worthless. It used to poll the frame position and call the device stuck
when that stopped advancing, which cannot work: a frozen position is
also what a paused line reports, and the answer comes from the device
being judged. How long its own write has been outstanding is a fact this
side owns, and it is enough.

The stronger reason once written here -- that the poll would park on the
lock it came to break -- is not true, and the correction is worth
keeping because the shape recurs. `nGetBytePosition` and `nWrite` do
share `lockNative` in openjdk's `DirectAudioDevice.java`, but `write` is
a Java polling loop: `while (!flushing) { synchronized (lockNative) {
nWrite(...) } ... synchronized (lock) { lock.wait(waitTime) } }`. The
monitor is held for one non-blocking native write at a time and the
waiting happens on a different monitor, so a position query is delayed
by one iteration -- measured at 3 to 31 ms against writes blocking for
154 ms and for two seconds alike. Had the claim been true the rescue
could not work either: `close()` starts with `stop()`, which takes
`lockNative` as well. `AudioClock` still samples the line outside its
own lock, and not at all once detached.

## Teardown

`close()` publishes one deadline -- `CLOSE_BUDGET_NANOS`, a second --
and every join inside the teardown spends that one budget rather than
taking it each. The old shape took it each: the caller waited five
seconds for the decode thread, whose own shutdown then joined the pacer
for one and the audio and subtitle pipelines for five apiece, so eleven
seconds of patience sat behind a five-second promise. Thirty players
closed in a row is the case that makes it obvious.

Two rules make one second enough.

**Announce, then join.** Every side is told to go before any of them is
joined. The three are independent -- the audio thread does not need the
pacer, the subtitle thread does not need the audio -- so told together
their exits overlap, and the teardown costs the slowest side instead of
the sum of all of them. Each pipeline splits its close to allow it:
`announceClose()` queues the Close and returns, `awaitExit(deadline)`
waits inside whatever is left of the budget.

**The shutter.** Waiting is no longer what keeps a caller's own
resources safe. Once a close is announced `AudioPipeline` starts no new
write, and one already inside the sink is broken out of by the
watchdog -- the same rescue it performs for a dead device, from the same
thread `PcmSink` already names for it, so a consumer's own sink never
sees a new caller. Device-loss recovery keeps the same shutter one step
earlier: it reads `closing` once per attempt and a seek sits between that
read and the reopen, so the reopen asks again rather than opening a sink
the caller has already been told it has back. Opening is not a write, but
it reaches into the same object and `open()` starts it by contract. A sink that is not draining is the ordinary worst
case rather than an exotic one (every paused device, every line whose
consumer went away), and it used to put the watchdog's whole stall bound
on an ordinary close.

What is left to wait for is native memory, which the daemon threads free
whether or not anyone watches. `closeAsync()` is the same teardown
without the wait, for a caller that cannot block at all.

## Pts math

`Pts.kt` converts between nanoseconds and stream pts. `ptsToNanos`
splits into whole seconds plus remainder so the remainder term cannot
overflow `Long`. `nanosToPts` goes through `BigInteger` 128-bit math,
because `nanos * den` overflows for large positions and splitting the
computation reintroduces sub-unit truncation -- a 1001/30000 (NTSC)
base puts whole seconds off the unit grid. It runs per seek, not per
frame, so the cost is irrelevant.

## Subtitle pipeline

`SubtitlePipeline` is the audio pipeline's shape over the third stream
type: its own thread, confined arena, format context, command queue and
`pendingSeeks` handshake. Two rules, both found by adversarial review
before code:

- **The demux refill gates on ANY stream's pts**, not the subtitle
  stream's. Subtitle packets are sparse; gating on them alone reads
  unbounded interleaved data and goes deaf to commands.
- **The libass flush policy is per codec.** Native ASS packets carry
  stable ReadOrders that libass dedups across replays, so the track
  never flushes. Converted codecs (subrip, mov_text) re-number from a
  decoder counter that resets on flush, so their track flushes on every
  reposition and the preroll replays the visible state. The trap: a
  forward seek past the fed window re-numbers the landing cue into a
  ReadOrder collision and dedup eats the new event -- which is why
  converted codecs flush.
- **The canvas announcement is deduplicated on the CALLER's thread.**
  The handler compares too, and by then the command is on the queue and
  this thread has been woken to read it -- and a pump that reads a
  non-empty queue as work pending refills a packet at a time and never
  reaches its own render cadence. The displayed rect is known in a draw
  scope, so a consumer posts it per frame; `setCanvasSize` therefore
  returns early on an unchanged size before it queues anything. A fresh
  pipeline is not deduplicated against the old one's value, which is what
  lets the player re-state the size it was told while none existed.

### The caption mode, where the packets come from the video

A closed-caption pipeline demuxes nothing. There is no stream: the decode
thread lifts A53 payload off each frame and hands it over through
`submitCaptions`, so the pipeline opens no format context, seeks no demuxer
and has no read-ahead horizon -- the video paces it by construction. It is
recognised by its track's reserved id, and everything after the decoder is the
text path unchanged, because cc_dec emits ASS like the converted codecs do.

Three details carry it.

The queue between the two threads is **bounded and dropping**. The producer is
the thread that paces the picture, so a subtitle side that fell behind must
never become back-pressure on it: a dropped payload costs a caption, a blocked
decode thread costs the video.

A reposition **flushes rather than seeks**. The video side has already moved;
what has to go is the state from before the jump -- payloads still queued, the
decoder's half-assembled row, and the ass track's cues, which a preroll will
not replay because captions are not re-read from a container.

The packets are **synthesised**: a scratch buffer this side owns, padded by
`AV_INPUT_BUFFER_PADDING_SIZE` because a decoder may read past the end of a
packet, with a microsecond time base chosen here rather than read off a
stream, since the payloads arrive already stamped on the player's timeline.

Bitmap tracks convert to premultiplied patches once at decode time and
live in a window schedule (a window closes at its own end, the packet
duration, or the next event; `num_rects == 0` is the PGS clear). The
overlay reaches the consumer through a generation-gated latest-wins
mailbox, same drop-late discipline as video.

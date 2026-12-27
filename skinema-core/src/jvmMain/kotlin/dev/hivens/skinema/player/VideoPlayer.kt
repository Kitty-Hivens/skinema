package dev.hivens.skinema.player

import dev.hivens.skinema.Debug
import dev.hivens.skinema.ass.Ass
import dev.hivens.skinema.audio.AudioPipeline
import dev.hivens.skinema.audio.ChannelPreference
import dev.hivens.skinema.audio.JavaSoundSink
import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.audio.PcmSink
import dev.hivens.skinema.audio.PreparedSound
import dev.hivens.skinema.audio.prepareSound
import dev.hivens.skinema.core.AudioClock
import dev.hivens.skinema.core.MediaClock
import dev.hivens.skinema.core.PlaybackClock
import dev.hivens.skinema.core.TripleBuffer
import dev.hivens.skinema.libav.AudioTrack
import dev.hivens.skinema.libav.Chapter
import dev.hivens.skinema.libav.FrameSource
import dev.hivens.skinema.libav.FrameSources
import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.LibavException
import dev.hivens.skinema.libav.LostPictureException
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.MediaSource
import dev.hivens.skinema.libav.NoVideoStreamException
import dev.hivens.skinema.libav.ResolvedInput
import dev.hivens.skinema.libav.SubtitleTrack
import dev.hivens.skinema.libav.discard
import dev.hivens.skinema.libav.VideoDecoder
import dev.hivens.skinema.libav.YuvPlanes
import dev.hivens.skinema.libav.openFrames
import dev.hivens.skinema.libav.playsOnce
import dev.hivens.skinema.libav.probeSubtitleFile
import dev.hivens.skinema.libav.resolve
import dev.hivens.skinema.libav.settle
import dev.hivens.skinema.subtitles.SubtitleOverlay
import dev.hivens.skinema.subtitles.SubtitlePipeline
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * Plays one video file: a dedicated decode thread keeps a small queue
 * stocked with converted frames, and a pacer thread publishes each one
 * into a tear-free [TripleBuffer] at its pts. Presentation living on
 * its own thread is what makes the queue worth having -- a decode stall
 * cannot stall the screen while inventory lasts.
 *
 * Core stays dependency-free by design (ROADMAP.md section 3): no
 * coroutines, no UI types. The consumer polls [acquireFrame] on its own
 * cadence (a render loop, or [awaitChange] to wake only when something
 * moved), where null means "nothing newer than what you already hold", and
 * reads [state] for lifecycle.
 *
 * Everything libav happens on the decode thread, open and close
 * included, but for a file that is not playing yet, which is opened beside
 * it (see [NextSource]) and handed over (the pacer touches
 * only heap arrays, the clock, and the mailbox). Open failures
 * therefore surface as [State.Failed] rather than a constructor throw --
 * the fail-closed path (ROADMAP.md section 2) a consumer answers with a
 * static fallback.
 */
actual class VideoPlayer internal constructor(
    input: MediaInput,
    loop: Boolean,
    audio: Boolean,
    private val explicitClock: MediaClock?,
    sink: PcmSink?,
    readAheadFrames: Int,
    audioTrack: Int?,
    private val unwatched: WhenUnwatched,
    private val startPaused: Boolean,
    volume: Float,
    audioChannels: ChannelPreference,
    // The test seam: a MediaInput is the only public way in, so deterministic
    // sources (scripted hiccups) enter here. No defaults on this
    // constructor -- the test source set sees internal members, and a
    // second defaulted overload would make every call ambiguous.
    private val frameSourceFactory: (ResolvedInput) -> FrameSource,
) : AutoCloseable {

    actual constructor(
        input: MediaInput,
        loop: Boolean,
        /**
         * Decode and play the file's audio stream. The audio sink then
         * masters the player's clock (ROADMAP.md section 3); files without
         * an audio stream -- and machines without an audio device -- degrade
         * to silent wall-clock playback. Audio-only files play frameless:
         * [acquireFrame] stays null while [state] runs the usual lifecycle.
         */
        audio: Boolean,
        /** Overrides the clock entirely; with audio on, prefer not to. */
        explicitClock: MediaClock?,
        /**
         * Where the sound goes. An implementation of [PcmSink] takes the
         * player's S16LE stereo PCM instead of the platform line, which is how
         * a consumer plays through its own audio stack -- no change in this
         * library is needed for that, the seam is here. Null (the default)
         * takes [JavaSoundSink].
         *
         * Read [PcmSink] before writing one: it is called from several threads,
         * its [PcmSink.close] must be idempotent, and [PcmSink.framePosition]
         * is the clock the whole player runs on.
         *
         * Ignored entirely when [audio] is false -- nothing decodes sound, so
         * nothing ever opens it. That is not an error, and the sink is left
         * untouched rather than opened and closed.
         */
        sink: PcmSink?,
        /**
         * How many decoded frames the player holds ahead of the clock,
         * 1..8. At 1 (the default) decode runs a single frame ahead --
         * the right footprint for backgrounds; 3-5 lets a player scenario
         * ride out decode stalls up to that many frame periods. Each step
         * of depth costs one full RGBA frame of memory (8.3 MB at 1080p)
         * on top of the mailbox's three slots.
         */
        readAheadFrames: Int,
        /**
         * Stream index of the audio track to open (one of [audioTracks]);
         * null takes the demuxer's best pick. Switch later with
         * [selectAudioTrack].
         */
        audioTrack: Int?,
        /**
         * Hardware-decode policy. [HwAccel.OFF] (default) is pure software
         * decode -- the historical behaviour and the only CI-tested path.
         * [HwAccel.AUTO] uses the platform's GPU decoder when present and
         * falls back to software per file otherwise; [HwAccel.REQUIRE]
         * fails the player ([State.Failed]) when hardware decode cannot be
         * set up, at the open or at the first frame, and refuses a
         * [setSource] for the same reason. The RGBA frame contract is
         * identical on every path.
         */
        hardware: HwAccel,
        /**
         * What the timeline does while nobody is taking frames -- see
         * [WhenUnwatched]. A player nobody reads is not free: it decodes,
         * converts and paces pictures into a mailbox nothing empties, which
         * for a launcher minimised to the tray is a core spent on a window
         * that is not on screen.
         *
         * [WhenUnwatched.FollowSound] (the default) keeps a player that can be
         * heard playing and stops one that cannot, which is what a browser does
         * with a tab put behind another.
         *
         * Whether the picture is being taken is learnt three ways, strongest
         * first. A consumer that knows says so with [setPresenting]. Whatever
         * draws the picture reports what it can see with [reportVisible], as
         * the Compose surface does. A player told neither notices on its own,
         * once the mailbox it HAD been reading goes unread.
         */
        unwatched: WhenUnwatched,
        /**
         * Open onto the first frame and stay on it: [state] settles
         * [State.Paused] rather than [State.Playing], and [resume] is what
         * starts the file.
         *
         * The picture is up before that -- the first frame publishes the way a
         * seek landing does, so the surface shows it while the player waits.
         * A poster frame with no picture would be a black rectangle, which is
         * not what asking for one means.
         *
         * The pause belongs to the caller from the start, so it is the kind
         * [WhenUnwatched] never lifts: only [resume] ends it.
         */
        startPaused: Boolean,
        /**
         * Linear 0..1 volume from the first sample onward, rather than from
         * whenever a [setVolume] call gets through -- a player that has to
         * start quiet cannot afford the gap, since the sink opens and takes
         * its first chunk on the audio thread's own schedule.
         *
         * Applied to every line this player opens, so a track switch or a
         * device-loss recovery comes back at the volume asked for instead of
         * the device's default. Out-of-range values are clamped; NaN is not a
         * volume and leaves the default standing, as [setVolume] does with
         * one. Nothing at all without `audio = true`.
         */
        volume: Float,
        /**
         * How many channels to ask the output device for.
         *
         * [ChannelPreference.Source] (the default) hands over what the file
         * carries and lets the device refuse, on the same argument the sample
         * rate is left alone under: the audio server knows the speaker layout
         * and this library does not, so folding here would be a second guess on
         * top of the one it makes anyway.
         *
         * [ChannelPreference.Stereo] folds to two before the device is asked.
         * A device accepting six channels is not evidence that six speakers
         * exist, and a consumer that knows the fold is wanted says so here.
         *
         * Either way the fold is swresample's, and either way what the device
         * actually took is [activeAudioFormat] rather than this.
         */
        audioChannels: ChannelPreference,
    ) : this(
        input, loop, audio, explicitClock, sink, readAheadFrames, audioTrack, unwatched,
        startPaused, volume, audioChannels,
        { it.openFrames(hardware, movable = true) },
    )

    actual sealed interface State {
        actual data object Opening : State
        actual data object Playing : State
        actual data object Paused : State

        /** Non-looping playback ran out of frames; a seek revives it. */
        actual data object Ended : State

        /**
         * A seek is landing: the demuxer jumped to a keyframe and is
         * decoding forward to the target. The last frame stays on screen;
         * a consumer may show a loading affordance. Resolves back to
         * Playing / Paused / Ended when the target frame lands.
         */
        actual data object Seeking : State

        /** Open or decode failed; playback stopped for good. Fall back. */
        actual data class Failed actual constructor(actual val cause: Throwable) : State
        actual data object Closed : State
    }

    /**
     * One presented frame. The consumer owns the returned slot until its
     * next [acquireFrame] call; the player never writes into it during
     * that window.
     */
    actual class FrameSlot internal constructor(size: Int) {
        actual var width = 0
            internal set
        actual var height = 0
            internal set
        actual var ptsNanos = 0L
            internal set
        actual var rgba = ByteArray(size)
            internal set

        /**
         * What [rgba] holds when it is not RGBA: the picture in the three
         * planes it was decoded into, which [YuvPlanes] lays out and
         * describes. Null for RGBA, which is all [acquireFrame] hands out.
         * Only [acquireFramePlanes] returns a slot with this set.
         */
        var planes: YuvPlanes? = null
            internal set
    }

    private sealed interface Command {
        data object Pause : Command
        data object Resume : Command
        data class Seek(val ptsNanos: Long, val exact: Boolean) : Command
        data class SeekBy(val deltaNanos: Long, val exact: Boolean) : Command
        data class SetRate(val rate: Float) : Command
        data class SelectSubtitles(val id: Int?) : Command
        data object StepForward : Command
        data object StepBackward : Command
        data class SetPresenting(val presenting: Boolean) : Command
        data class ReportVisible(val visible: Boolean?) : Command

        /**
         * The mailbox was read while the player stood down for it.
         *
         * Not a [SetPresenting], because that one is the application's word
         * and is obeyed as it arrives. This one is only a guess from a read,
         * and a report or an application's word can land between the read
         * and its turn in the queue, so it is weighed again when handled.
         */
        data object Revive : Command
        data class SetSource(val input: MediaInput) : Command
        data class SetNext(val input: MediaInput?) : Command

        /** The next file finished opening, or was refused. Which one is asked of [upcoming] itself. */
        data object NextReady : Command

        /** The sound side has gone on into the next file, whose sound [sound] is. */
        data class SourceAdvanced(val sound: PreparedSound) : Command

        /** What the sound side made of a file it was asked for back. */
        data class NextTakenBack(val going: NextSource, val fate: AudioPipeline.NextFate) : Command
        data object Close : Command

        /**
         * The pacer freed a queue cell. Without this token the fill side
         * discovers room only when its command poll times out, putting
         * dead time on every frame of full-queue (steady-state) playback
         * -- which caps production below the frame rate of 60 fps
         * content. Handled as a no-op; its arrival is the point.
         *
         * One token per publish into an unbounded queue reads like a leak and
         * is not. A publish is only possible for a frame the fill side put
         * there, and the fill side drains every command at the top of each
         * pass, so what can be outstanding is bounded by the inventory depth
         * rather than by how long the player runs. The two paths that do not
         * come back to that top drain them where they stand: the seek landing
         * peeks past them explicitly, so a token cannot hide a queued seek
         * behind it, and the lap wait handles them as it polls.
         */
        data object RoomFreed : Command

        /**
         * The sound of a frameless player ran out. A wake like [RoomFreed],
         * and for the same reason: found by a poll, the end of a song is late
         * by the poll, and that lateness is silence before the next one.
         */
        data object SoundEnded : Command
    }

    @Volatile
    private var stateField: State = State.Opening

    /**
     * What the player is doing. Written from the decode thread and from the
     * pacer, read from anywhere.
     */
    actual val state: State get() = stateField

    /**
     * The one way state is written, and the reason it is a function.
     *
     * [State.Failed] is terminal by contract -- it is the fail-closed promise
     * the whole library rests on -- but it was not terminal in fact. The pacer
     * publishes it from its own thread, and the decode thread then wrote over
     * it unconditionally: a pacer dying while a seek was landing had its
     * failure replaced by Seeking, then by Playing when the landing finished,
     * and finally by Closed when the pacer's own Close command arrived. The
     * consumer watched Playing -> Seeking -> Playing -> Closed and saw a
     * player that had shut itself down tidily, with the cause gone -- so the
     * fallback the failure exists to trigger never ran.
     *
     * Guarding the three unconditional sites would have been whack-a-mole; a
     * fourth would reintroduce it. The write itself refuses instead.
     *
     * No test, and the reason is worth keeping so it is not rediscovered. The
     * interleaving above could not be built. Two attempts, both traced: aiming
     * a seek at a keyframe leaves no decode-forward run to catch the pacer in,
     * and parking the run at a non-keyframe target stops the pacer dying at all
     * -- a landing clears the queue, and with nothing to pace the pacer never
     * reaches the clock read that would throw. At readAheadFrames = 1 the two
     * requirements exclude each other. So this is a contract made true by
     * construction rather than a defect reproduced and fixed; if a consumer
     * ever reports the Playing -> Seeking -> Playing -> Closed sequence, the
     * inventory depth is where to look first.
     */
    private fun publishState(next: State) {
        // Under the change monitor, so the check and the write are one step.
        // The pacer publishes Failed from its own thread, and between the
        // decode thread's check and its write it could land and be written
        // over, which is the loss this function exists to refuse.
        synchronized(changeMonitor) {
            if (stateField is State.Failed && next !is State.Failed) return
            if (stateField == next) return
            stateField = next
            changes++
            changeMonitor.notifyAll()
        }
    }

    /**
     * Total duration of one lap, as the container reports it; null while
     * [State.Opening] and for sources that cannot know (animated webp).
     * With [positionNanos] this is the timeline.
     */
    @Volatile
    actual var durationNanos: Long? = null
        private set

    /**
     * The file's audio tracks. Empty while [State.Opening], without
     * `audio = true`, and when the audio device failed to open -- a dead
     * pipeline must not advertise a working selector.
     *
     * Read off the audio side rather than copied from it, so a [setSource]
     * publishes the new file's tracks by the same act that opens them. Copied,
     * the list stayed the first file's until something else republished it,
     * and nothing did.
     */
    actual val audioTracks: List<AudioTrack>
        get() = if (audioDeviceOpened) audioPipeline?.tracks.orEmpty() else emptyList()

    // Whether the audio side ever came up with a device. Settled once, when the
    // clock resolves; which tracks it then advertises follows the file it is
    // on, which is why the list above is a question rather than a copy.
    @Volatile
    private var audioDeviceOpened = false

    /** Stream index of the track playing; null when no live audio. */
    actual val activeAudioTrack: Int?
        get() = if (audioTracks.isEmpty()) null else audioPipeline?.activeAudioTrack

    /**
     * The shape the sound is actually leaving in, or null when nothing is
     * playing through a device.
     *
     * This is what the device agreed to, not what was asked for. The player
     * offers the file's own shape and walks down until the sink takes one, so a
     * 5.1 float file on a stereo device reports stereo, and reporting the
     * request instead would make that fold invisible.
     */
    actual val activeAudioFormat: PcmFormat?
        get() = if (audioDeviceOpened) audioPipeline?.activeFormat else null

    /** Format-level tags (title, artist, ...); empty when none or Opening. */
    @Volatile
    actual var tags: Map<String, String> = emptyMap()
        private set

    /** Container chapters -- timeline markers; empty when none or Opening. */
    @Volatile
    actual var chapters: List<Chapter> = emptyList()
        private set

    /**
     * Encoded cover-art bytes (png/jpeg as stored in the file), null when
     * none. The consumer decodes them with its own image stack; frameless
     * playback typically shows this where frames would be.
     */
    @Volatile
    actual var coverArt: ByteArray? = null
        private set

    /**
     * Clockwise degrees (0/90/180/270) the frames must be rotated for
     * correct display -- phone footage carries its orientation as
     * metadata. VideoSurface applies it; a consumer drawing frames
     * itself must do the same.
     */
    @Volatile
    actual var rotationDegrees: Int = 0
        private set

    /**
     * True when video is decoding on the GPU. False for software decode,
     * frameless playback, and while [State.Opening]. Hardware decode is
     * opt-in (the `hardware` constructor parameter) and silently falls back
     * to software when no device or codec support is present, so this is
     * the only signal that it actually engaged.
     *
     * Read off the frames, not off the request: a device can open and the
     * hwaccel still fail to initialise for the stream, and until a frame has
     * come back there is nothing to read. So this can go true at the open and
     * false again once decoding starts, and a file that changes on the way can
     * leave the GPU for a stretch and return to it.
     */
    @Volatile
    actual var hardwareActive: Boolean = false
        private set

    /**
     * The container's subtitle streams (external files appended by
     * [addExternalSubtitles] later). Empty while [State.Opening], for
     * frameless playback, and when the file carries none. Selection is
     * off by default; nothing subtitle-related runs until
     * [selectSubtitleTrack].
     */
    @Volatile
    actual var subtitleTracks: List<SubtitleTrack> = emptyList()
        private set

    // Guards subtitleTracks writes: the decode thread publishes the
    // embedded set once, consumer threads append externals afterward.
    private val subtitleTracksLock = Any()
    private val externalSubtitleIds = AtomicInteger(0)

    @Volatile
    private var frameless = false

    // Whether any frame has carried closed captions, which is the only way to
    // find out that a file has them. Owned by the decode thread; the track it
    // publishes is read from everywhere, under the tracks lock.
    private var captionsSeen = false

    /**
     * The synthetic track closed captions are selected through.
     *
     * Synthetic because there is no stream behind it: the id is reserved
     * rather than allocated, so it cannot collide with a container's stream
     * index or with the negative ids external files take. Text, because
     * cc_dec emits ASS and renders through libass like every other text
     * track.
     */
    private val captionTrack = SubtitleTrack(
        id = SubtitleTrack.CLOSED_CAPTION_ID,
        streamIndex = -1,
        language = null,
        title = "Closed captions",
        codecName = "eia_608",
        isText = true,
        isDefault = false,
        isForced = false,
    )

    @Volatile
    private var buffer: TripleBuffer<FrameSlot>? = null
    private val queue = FrameQueue(readAheadFrames.coerceIn(1, 8))
    private val commands = LinkedBlockingQueue<Command>()

    // The intended playhead while a seek burst accumulates. SeekBy adds to
    // this rather than to the live clock, so presses faster than a landing
    // takes still sum to the final destination -- the clock stands at the
    // old anchor mid-landing, and reading it (or worse, resetting to -1 on
    // each landing) made bursts resolve to the wrong place. Outside a
    // burst relative seeks base on [lastPublishedPts] (the frame on
    // screen); frameless players, which never publish, keep their last
    // target here. Owned by the decode thread.
    private var intendedPositionNanos = 0L

    // True between issuing a seek and its landing; a SeekBy mid-burst
    // accumulates on [intendedPositionNanos] instead of the on-screen pts.
    private var seekInFlight = false
    private val stateBeforeSeek = java.util.concurrent.atomic.AtomicReference<State?>(null)
    // Why the constructor's input could not be resolved (a stream that threw
    // when asked whether it can seek). The decode thread fails with it.
    private var openFailure: Throwable? = null

    /**
     * [source] as the sides open it. Owned by this player: a switch releases
     * the one it leaves, which closes a stream once the last side reading it
     * has let go, and the teardown closes the last one outright.
     */
    @Volatile
    private var resolved: ResolvedInput = try {
        input.resolve()
    } catch (t: Throwable) {
        openFailure = t
        ResolvedInput.Live(DeadSource)
    }

    private val audioPipeline: AudioPipeline? =
        if (audio && openFailure == null) {
            AudioPipeline(
                resolved,
                sink ?: JavaSoundSink(),
                audioTrack,
                // Clamped here because this is the public edge; the pipeline
                // stores what it is handed. NaN leaves the default rather than
                // reaching a gain control, for the reason [setVolume] gives --
                // and there it means "keep what you had", which at the open is
                // the full volume below.
                initialVolume = if (volume.isNaN()) 1f else volume.coerceIn(0f, 1f),
                // Told at construction rather than paused by command. This
                // side starts before the decode thread and would otherwise
                // have played the start of the file before the pause could be
                // queued -- the decode thread is inside the video open at that
                // moment, released by the very clock this pipeline published.
                startPaused = startPaused,
                awaitPicture = !startPaused,
                channelPreference = audioChannels,
                // Frameless alone: a landing reads the head of the queue for
                // the seek that supersedes it, and a wake there would hide one.
                onEnded = { if (frameless) commands.put(Command.SoundEnded) },
                repeats = { this.loop && seekable },
                onAdvanced = { commands.put(Command.SourceAdvanced(it)) },
            )
        } else {
            null
        }

    // Owned by the decode thread (selection runs there, where the clock
    // exists by construction); volatile because consumers poll
    // acquireSubtitles/activeSubtitleTrack from their render loops.
    @Volatile
    private var subtitlePipeline: SubtitlePipeline? = null
    // Written once on the decode thread, read from arbitrary consumer
    // threads through positionNanos(). Volatile for the publication: a
    // caller-supplied MediaClock gets no safe-publication guarantee
    // otherwise, and positionNanos() could go on reporting zero after
    // playback had started.
    @Volatile
    private lateinit var clock: MediaClock

    // Whether an audio clock ever took over: settled once, when the audio
    // side reports what the file and the machine can actually do.
    private var audioMastered = false

    // What killed the pacer, if anything did. See [runPacer].
    @Volatile
    private var pacerFailure: Throwable? = null

    // Which side supplies media time -- the device or the wall -- not who
    // may move it. Both sides re-anchor, each at a point where nothing is in
    // flight: the audio thread at its own landing, the decode thread at a
    // seek landing, a lap and the end of playback.
    //
    // Asked every time rather than settled once, because the audio side can
    // leave mid-file -- a device that dies, a track switch onto a rate the
    // machine refuses. A player that went on deferring to a thread that was
    // no longer there stopped re-anchoring on its own seeks: the landing
    // published against the old anchor, the picture stood on it, and the
    // position ran away on the wall clock while state reported Playing.
    private val ownsClock: Boolean
        get() = !audioMastered || audioPipeline?.alive != true

    // The pts on screen. Written by the pacer's publish; the decode
    // thread reads it for the resume re-anchor, the loop-wrap park, and
    // relative-seek bases.
    @Volatile
    private var lastPublishedPts = 0L

    /**
     * Whether the lap now running has produced a single frame.
     *
     * A looping player whose source yields nothing wraps, reads EOF at once,
     * wraps again -- and the wrap is not cheap: a source whose demuxer cannot
     * seek is reopened from disk on every turn. Measured on a source with no
     * frames at all: a full core, indefinitely, with the state reporting
     * Playing. A lap that produced nothing cannot be looped, so it ends
     * instead, which is what a file with no pictures deserves either way.
     */
    private var lapProducedFrames = false

    /**
     * Set while the pacer is between taking a frame off the queue and
     * writing the playhead it just published.
     *
     * Volatile: raised and lowered on the pacer, read by the decode thread's
     * step waits. Those wait for the screen to catch up and give up early
     * when there is nothing left to publish -- and an empty queue alone does
     * not mean that, because the frame in flight has already left it. A step
     * that gave up there read the previous playhead and computed the target
     * its predecessor had just used, so one press of a burst moved nothing.
     */
    @Volatile
    private var publishing = false

    // Wall time of the last publish; feeds the late-frame starvation
    // guard on both threads.
    @Volatile
    private var lastPublishWallNanos = 0L

    // The gap between the last two published pts -- a measured frame period,
    // not a guess, and the only thing that says how long the LAST frame of a
    // lap is meant to stay up. Zero until two frames have been published.
    @Volatile
    private var lastPublishGapNanos = 0L

    // The pts of the frame decoded before this one, which with this one's says
    // how long a frame stays up. Owned by the decode thread.
    private var decodedBeforePts = Long.MIN_VALUE

    // What turning a frame into a picture has been costing: the conversion, and
    // on a GPU the wait for the device and the download before it. Smoothed.
    // Owned by the decode thread.
    private var pictureCostNanos = 0L

    // Decode ran out of stream but the pacer may still hold the tail;
    // the EOF actions (loop wrap, park, Ended) wait for that drain.
    private var eofPending = false

    // The pts run a backstep's discovery pass decoded (keyframe toward
    // the shown frame, ascending). Which pts precedes which is a static
    // property of the file, so the memo never invalidates -- a repeated
    // backstep finds its target here and skips straight to the landing
    // run, halving the gesture. Owned by the decode thread.
    private var stepBackRun: LongArray? = null

    /**
     * The freshest published frame, or null when nothing new arrived since
     * the previous call (keep showing what you have).
     */
    actual fun acquireFrame(): FrameSlot? {
        planesWanted = false
        val slot = takeFreshest() ?: return null
        val planes = slot.planes
        if (planes != null) {
            // Decoded while this player's frames were being taken as planes.
            // RGBA is what this call promises, so the frame becomes that here,
            // once: the frames decoded from now on arrive converted.
            val rgba = ByteArray(slot.width * slot.height * 4)
            planes.toRgba(slot.width, slot.height, slot.rgba, rgba)
            slot.rgba = rgba
            slot.planes = null
            lateConversions++
        }
        return slot
    }

    /**
     * [acquireFrame] for a consumer that draws on a GPU: the freshest frame,
     * with its picture left in the planes it was decoded into wherever that
     * can be done, or null when nothing newer arrived.
     *
     * [FrameSlot.planes] says which it is. Set, the slot's bytes are the
     * planes it describes, and turning them into colour is the consumer's,
     * which a shader does for nothing. That is the point: converting a picture
     * to RGBA on the CPU and moving the result is most of what a large frame
     * costs, and at 4K the planes are 12 MB where the RGBA is 33. Null, the
     * slot holds RGBA exactly as [acquireFrame] hands it out, which is what
     * every picture that is not eight-bit 4:2:0 still arrives as: ten bits,
     * 4:2:2 and 4:4:4, anything with an alpha plane, HDR, a GIF.
     *
     * Which of the two calls was made last is what the decoder makes next, so
     * a consumer takes its frames through one of them. The first frames after
     * a change of mind can still be of the other kind: this call says so
     * through [FrameSlot.planes], and [acquireFrame] converts them.
     *
     * Shares the mailbox with [acquireFrame]: one reader per player, either
     * way. Desktop only.
     */
    fun acquireFramePlanes(): FrameSlot? {
        planesWanted = true
        return takeFreshest()
    }

    private fun takeFreshest(): FrameSlot? {
        // The read IS the signal, so it is taken before the frame: a consumer
        // that polls and gets null is still watching, and one that stopped
        // polling is what this notices.
        lastAcquireNanos = System.nanoTime()
        unreadPublishes = 0
        if (!presenting && !presentingSaid && !visibilityReported) submit(Command.Revive)
        return buffer?.acquire()
    }

    /**
     * Has the next [acquireFrame] or [acquireFramePlanes] answer with the
     * frame on screen, though it was taken before, and the next
     * [acquireSubtitles] with the overlay on it. Anything newer comes instead.
     *
     * For a reader that takes over from another: a window opened anew, a
     * surface back in the layout. Each frame is handed out once, so without
     * this a reader new to a paused or an ended player gets nothing until
     * something is published, which can be never. Called once, before the
     * first take. The reader before it has to be done with its slot, which is
     * the one handed out here.
     *
     * A frameless player, or one that has published nothing yet, has nothing
     * to offer again. [changeCount] does not move: nothing has changed.
     */
    actual fun offerAgain() {
        buffer?.offerAgain()
        subtitlePipeline?.offerAgain()
    }

    // Whether the reader takes planes: what the last acquire call was. Read
    // by the decode thread as it turns a frame into a picture.
    @Volatile
    private var planesWanted = false

    // How many frames [acquireFrame] has had to convert itself. A few for
    // each change of reader and none in between, which is how a test tells
    // that a reader of RGBA is not being served the slow way.
    @Volatile
    internal var lateConversions = 0
        private set

    // Guards [changes] for the waiters in [awaitChange]. Held only for a bump
    // or a wait, never around anything that calls out.
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val changeMonitor = Object()

    @Volatile
    private var changes = 0L

    /**
     * How many times something a picture depends on has changed: a frame
     * published into the mailbox, a subtitle overlay published, a subtitle
     * track selected or dropped, [state] moving, a [setSource] refused, a file
     * starting, a next one handed over, taken back or refused. Only ever grows.
     *
     * The read half of [awaitChange], and the way to know that anything above
     * is worth looking at without looking at it on every frame of a display
     * that refreshes far faster than any file plays. The position, the track
     * lists and the other metadata move without it: poll those on whatever
     * cadence the consumer shows them at.
     */
    actual val changeCount: Long get() = changes

    /**
     * Blocks until [changeCount] differs from [since], or for about
     * [timeoutNanos], and returns the count it found. Returns at once when the
     * count already differs, so a caller that reads the count, looks at the
     * player and then waits with that reading misses nothing that happened in
     * between. A timeout of zero or less never blocks.
     *
     * This is how a consumer draws when there is something new and not on
     * every refresh of its display. A 24 fps file on a 240 Hz screen changes
     * twenty-four times a second, and a consumer that polls [acquireFrame] per
     * refresh redraws ten times for each of them. It stays a poll, blocking
     * rather than a notification callback, so the M1 shape of this API holds:
     * the player calls into a consumer's code only through what the consumer
     * handed it to be called (a sink, a clock), never to announce anything.
     *
     * May return early without a change (a spurious wake), which reads as a
     * timeout: compare the result with [since]. The wait is on Object.wait,
     * which rounds a sub-millisecond remainder up by a millisecond. Throws
     * [InterruptedException] when the waiting thread is interrupted, which is
     * how a coroutine that wraps this in `runInterruptible` is cancelled.
     */
    @Throws(InterruptedException::class)
    actual fun awaitChange(since: Long, timeoutNanos: Long): Long {
        synchronized(changeMonitor) {
            if (changes != since || timeoutNanos <= 0L) return changes
            changeMonitor.wait(timeoutNanos / 1_000_000L, (timeoutNanos % 1_000_000L).toInt())
            return changes
        }
    }

    /** Moves [changeCount] and wakes whoever waits on it. */
    private fun noteChange() {
        synchronized(changeMonitor) {
            changes++
            changeMonitor.notifyAll()
        }
    }

    /**
     * Says whether the picture is being taken -- a window minimised, a tab
     * switched away from, a wallpaper behind a maximised app.
     *
     * A player nobody reads is not free: it decodes, converts and paces
     * pictures into a mailbox nothing empties. What stopping costs the
     * timeline is [WhenUnwatched]'s to say.
     *
     * Saying nothing is allowed. Whatever draws the picture may say it through
     * [reportVisible], and the Compose surface does. With neither, a mailbox
     * that WAS being read and stops being read is noticed on its own, and the
     * next [acquireFrame] undoes it. So a consumer that never thinks about this
     * still stops burning a core behind a hidden window, and one that wants
     * the transition exact says so here.
     *
     * Saying it once takes the automatic notice out of play for good, and
     * [reportVisible] with it. The two would otherwise argue: a player told to
     * stop presenting, whose consumer goes on polling the mailbox for a
     * position readout, would be revived by the polling against what it was
     * told, and a surface reporting its window visible would undo an
     * application that had just gone to the tray.
     */
    actual fun setPresenting(presenting: Boolean) {
        presentingSaid = true
        submit(Command.SetPresenting(presenting))
    }

    /**
     * What whatever draws the picture can see: whether the window it draws
     * into is in front of anyone. Null withdraws the report.
     *
     * This is the seam for a surface, which knows more than the mailbox shows
     * and less than the application does. The mailbox notice cannot see a
     * window the platform keeps drawing while nobody can see it: an XWayland
     * window on a workspace that is not on screen still draws about once a
     * second, and a surface reading once a second is indistinguishable from a
     * slow consumer. The surface itself can tell, by how long its window takes
     * to answer for a frame. The Compose surface reports here, so a consumer
     * using it does not.
     *
     * A report replaces the mailbox notice rather than adding to it: from the
     * first one on, neither an unread mailbox nor a read one moves the player,
     * or a surface that stops asking for pictures while hidden would be
     * argued with by the reads it makes to find out whether it still is.
     * Withdrawing it hands the question back to the mailbox, which is what a
     * surface leaving the screen does, so a player it drew and nothing else
     * reads is noticed the old way.
     *
     * [setPresenting] outranks it. Once an application has said, reports are
     * ignored for good. A frameless player ignores them too: it has no
     * pictures to stop, and a window put behind another is no reason to stop
     * its sound.
     */
    actual fun reportVisible(visible: Boolean?) {
        if (presentingSaid) return
        // Here as well as on the decode thread, for the reason [setPresenting]
        // sets its flag here: a read landing between this call and the handler
        // would otherwise queue a revive behind the report and undo it.
        visibilityReported = visible != null
        submit(Command.ReportVisible(visible))
    }

    /** Freezes playback; the surface keeps showing the last frame. */
    actual fun pause() = submit(Command.Pause)

    /**
     * Continues from where [pause] froze, without a frame jump.
     *
     * Not the way back from a pause the player imposed on itself because
     * nobody was taking the picture ([WhenUnwatched.Freeze], or
     * [WhenUnwatched.FollowSound] on a player nobody could hear). The picture
     * being wanted again lifts that one. Calling this instead takes the automatic
     * lift out of play and publishes [State.Playing], while nothing is decoded
     * until frames are being taken again: what stopped is the pictures, and
     * nothing here starts them for a mailbox no one is emptying.
     */
    actual fun resume() = submit(Command.Resume)

    /**
     * Jumps to [ptsNanos]; revives an [State.Ended] player.
     *
     * Exact seeks are frame-precise: the decoder runs forward from the
     * keyframe at-or-before the target, which on sparse-keyframe content
     * costs up to a keyframe interval of bare decode -- the keyframe
     * itself publishes immediately as a preview while the landing runs.
     * With [exact] false the seek LANDS on that keyframe instead: picture
     * and sound arrive at once, the position is only as precise as the
     * file's keyframe spacing. The right trade for skip buttons; keep
     * exact for timeline scrubbing.
     */
    actual fun seek(ptsNanos: Long, exact: Boolean) =
        submit(Command.Seek(ptsNanos.coerceAtLeast(0), exact))

    /**
     * Seeks [deltaNanos] relative to the intended playhead -- the right
     * primitive for +N/-N buttons. Rapid presses accumulate to one
     * destination regardless of how far behind the clock's anchor lags
     * during a landing. The delta resolves on the decode thread, against
     * its own playhead state -- resolving here would race the publish
     * loop's bookkeeping. [exact] as in [seek]; inexact presses
     * accumulate against the position actually landed.
     */
    actual fun seekBy(deltaNanos: Long, exact: Boolean) =
        submit(Command.SeekBy(deltaNanos, exact))

    /**
     * Advances exactly one frame and leaves the player paused on it --
     * the frame-inspection gesture. A playing player pauses first; at
     * the end of the stream the last frame stays. Time (sound included)
     * re-anchors to the stepped frame, so [resume] continues from it.
     */
    actual fun stepForward() = submit(Command.StepForward)

    /**
     * Steps back to the previous frame, paused on it. The previous
     * frame's timestamp is only knowable by decoding from the keyframe
     * toward the shown one (frame rates vary mid-stream), so this costs
     * a keyframe run like an exact seek -- instant on dense keyframes,
     * advertised through [State.Seeking] on sparse ones. Repeated
     * backsteps reuse the discovered run and pay one run, not two.
     */
    actual fun stepBackward() = submit(Command.StepBackward)

    /**
     * Linear 0..1 volume; no-op for silent playback.
     *
     * Clamped here rather than trusted, and NaN refused outright, because the
     * value does not stop at this library: [dev.hivens.skinema.audio.PcmSink]
     * is a documented seam and a consumer's implementation multiplies samples
     * by whatever arrives. The bundled sink clamps for itself, which is why
     * this went unseen -- the defect only appears through the seam.
     *
     * NaN is refused rather than clamped for the reason [setRate] gives:
     * coerceIn does not stop it, since every comparison with NaN is false. It
     * reaches a gain control that accepts it without complaint, and the line
     * then scales every sample by NaN -- silence, until some later call
     * happens to set a real number.
     */
    actual fun setVolume(volume: Float) {
        if (volume.isNaN()) return
        audioPipeline?.setVolume(volume.coerceIn(0f, 1f))
    }

    /** Playback speed; 1.0 until [setRate] changes it. */
    @Volatile
    actual var rate: Float = 1f
        private set

    /**
     * Playback speed, pitch preserved (atempo), clamped to [0.5, 4.0] --
     * the stretcher's quality envelope. With sound the change re-anchors
     * in place and costs the same ~line-buffer hold as a seek; silent
     * players scale their wall clock. Survives seeks, pauses and track
     * switches. A player on an explicit consumer clock owns its own time
     * and ignores this.
     */
    actual fun setRate(rate: Float) {
        // NaN is not a rate, and coerceIn does not stop it: every comparison
        // with NaN is false, so both bounds fall through and the clamp this
        // method documents returns NaN unchanged. It then reaches the tempo
        // and the clock, where it poisons the arithmetic -- measured as a
        // picture frozen on one frame with the position pinned and state
        // still reporting Playing, recoverable only by setting a real rate.
        if (rate.isNaN()) return
        submit(Command.SetRate(rate.coerceIn(0.5f, 4f)))
    }

    /**
     * Whether the end of the file turns the lap or ends playback.
     *
     * Settable while the player runs, because the only other way to change it
     * was to build a second player: the file then starts over from zero, and
     * the playhead the first one stood at goes with it. Nothing asked for that
     * jump and nothing can undo it, so a consumer offering a repeat button had
     * to choose between the button and the position.
     *
     * Doing the wrap from outside instead is not the same wrap. A consumer
     * holding `loop = false` and seeking to zero out of [State.Ended] goes
     * through a full stop: [enterEnded] parks the clock on the duration, the
     * seek revives it, and picture and sound rejoin through a landing. The
     * lap boundary here turns the decoder, the sound and the subtitles
     * together, with the clock never stopping.
     *
     * Read on the decode thread when a lap runs out, so a write lands at the
     * next end of stream and never inside a lap. Turning it off while the last
     * frames play out still ends the file, turning it on part way through a lap
     * still wraps at the end of that lap, and a lap already turned stays
     * turned.
     *
     * It does not revive a player that has already ended. [State.Ended] is a
     * stopped clock parked on the duration, and a property write is not a
     * playback command: `seek(0)` is what starts such a player again, as it
     * always was.
     */
    @Volatile
    actual var loop: Boolean = loop

    /**
     * The file playing now: the one the constructor was given, until a
     * [setSource] takes.
     *
     * It is how a refused switch is read. [setSource] is queued like every
     * other press, so nothing can be returned from the call itself; when the
     * player settles back into [State.Playing] or [State.Paused] this names
     * which file it settled on, and [sourceFailure] says why if it is not the
     * one that was asked for.
     */
    @Volatile
    actual var source: MediaInput = input
        private set

    actual val seekable: Boolean get() = resolved !is ResolvedInput.Live

    /**
     * Why the last [setSource] did not take, or null when the last one did.
     *
     * A file that cannot be opened, or opens and cannot produce its first
     * picture, leaves the player where it was rather than failing it: a queue
     * that hits one unreadable item should skip that item,
     * not lose the player and the position of everything after it. The cause
     * is kept here so a consumer can say which item was dropped and why.
     */
    @Volatile
    actual var sourceFailure: Throwable? = null
        private set

    /**
     * Plays [input] on this player instead, keeping everything the player is
     * made of: its threads, its mailbox, the audio line, and the volume, rate,
     * looping and subtitle canvas already set on it.
     *
     * This is the seam a queue is built on, and the reason it exists is that
     * the alternative is not equivalent. Building a second player opens a
     * second device and a second set of threads, drops whatever was set on the
     * first, and shows the consumer a gap where the old player has gone and
     * the new one has not opened yet.
     *
     * The switch keeps the shape of the player. One that opened a file with a
     * picture takes files with a picture, and one playing sound alone (see
     * [State] and the frameless note in the guide) takes what the audio side
     * can open. A file of the wrong shape is refused through [sourceFailure],
     * as is one that will not open at all and one that opens and then refuses
     * its first frame, and the file playing carries on untouched in each case.
     *
     * What does NOT carry over is everything that belonged to the old file:
     * the position starts at zero, subtitles go off, and duration, tags,
     * chapters, cover art and the track lists are republished as the new file's
     * once the switch has landed. [state] passes through [State.Opening] while
     * that happens and settles on [State.Playing] or, for a player that was
     * paused, [State.Paused] on the first frame of the new file. A player that
     * had ended plays again.
     *
     * A file with no sound is not a refusal: the picture plays and the timeline
     * runs on the wall clock, which is what a silent file means anywhere else
     * in this player.
     */
    actual fun setSource(input: MediaInput) {
        // A player that is gone takes no more files, and a stream handed to it
        // is still its to close: nothing else will.
        if (closing || !thread.isAlive) {
            input.discard()
            return
        }
        if (!accepted(Command.SetSource(input))) input.discard()
    }

    /**
     * The file that plays when this one ends, or null when nothing was handed
     * over. Null again once it plays, which is when [source] names it.
     */
    @Volatile
    actual var nextSource: MediaInput? = null
        private set

    /**
     * Hands over the file to go on to when this one ends, or takes it back with
     * null. The seam a queue is built on when a pause between two files would
     * be heard: an album mixed to run together, a set of clips.
     *
     * It is opened now, on a thread of its own, and refused now: one that will
     * not play in a player of this shape puts the cause in [sourceFailure] and
     * [nextSource] goes back to null, with this file still to run.
     *
     * With sound alone, the next file's first sample goes to the device right
     * behind this one's last, wherever the line can carry both (the same rate,
     * channels and sample format). [source], the metadata and the position turn
     * over when the device gets there rather than when the samples were
     * written, and [state] stays [State.Playing]. A file of another shape needs
     * the line opened again, and with a picture the files meet at the end of
     * the last frame: neither opens anything then, since it is open already.
     *
     * [loop] outranks it: a lap turns for as long as looping is on, and the
     * next file waits for the end that comes after. A [setSource] that takes
     * drops the one handed over before it, and a refused one leaves it. A
     * player standing at [State.Ended] plays it at once, so handing it over a
     * moment too late costs the pause and not the file.
     *
     * When it starts, [changeCount] moves and [nextSource] is null again, which
     * is the moment to hand over the one after it.
     */
    actual fun setNextSource(input: MediaInput?) {
        if (closing || !thread.isAlive) {
            input?.discard()
            return
        }
        if (!accepted(Command.SetNext(input))) input?.discard()
    }

    /**
     * Switches the sound to another of [audioTracks], in place: the
     * picture keeps playing, the sound re-anchors at the playhead. A
     * track that cannot open or that ends before the playhead is
     * refused and the current one plays on.
     */
    actual fun selectAudioTrack(streamIndex: Int) {
        audioPipeline?.selectTrack(streamIndex, advancesSeen)
    }

    /**
     * Probes [file] (.srt, .ass -- anything libav reads as subtitles)
     * and appends its tracks to [subtitleTracks] under negative ids, on
     * the video's own timeline. Returns the new tracks; an unreadable
     * file returns an empty list and playback never notices. Frameless
     * players take none -- text rendering wants video geometry that
     * does not exist there.
     */
    actual fun addExternalSubtitles(file: Path): List<SubtitleTrack> {
        if (frameless) return emptyList()
        val probed = probeSubtitleFile(file) { externalSubtitleIds.decrementAndGet() }
        if (probed.isEmpty()) return emptyList()
        synchronized(subtitleTracksLock) { subtitleTracks = subtitleTracks + probed }
        return probed
    }

    /**
     * Turns subtitles on at one of [subtitleTracks] (null turns them
     * off). The track runs on its own thread against the master clock;
     * nothing subtitle-related exists until the first selection. A text
     * track is refused as a no-op when libass is not loadable; a track
     * that fails to open degrades to no subtitles -- playback never
     * notices either way.
     */
    actual fun selectSubtitleTrack(id: Int?) = submit(Command.SelectSubtitles(id))

    /** Id of the subtitle track on screen; null when off or failed. */
    actual val activeSubtitleTrack: Int?
        get() = subtitlePipeline?.takeIf { !it.isDead }?.track?.id

    /**
     * The freshest subtitle overlay, or null when nothing newer arrived
     * since the previous call -- [acquireFrame]'s contract for text.
     * Gate drawing on [activeSubtitleTrack]: after a deselect the last
     * acquired overlay is stale, not cleared.
     */
    actual fun acquireSubtitles(): SubtitleOverlay? = subtitlePipeline?.acquire()

    /**
     * Announces the size subtitles should rasterize at -- the video's
     * displayed rect, in pixels. VideoSurface posts it on every resize;
     * a consumer drawing frames itself should do the same, or accept
     * storage-resolution text scaled along with the pixels.
     *
     * Idempotent, so posting it on every frame is allowed: the same size twice
     * costs one comparison and queues nothing. It was not, and the difference
     * mattered -- the size used to be compared on the subtitle thread, after
     * that thread had been woken to read the command, so a caller posting from
     * its draw loop handed an unbounded queue sixty announcements a second and
     * the pump, which reads a non-empty queue as work pending, refilled a
     * packet at a time and never reached its own render cadence.
     */
    actual fun setSubtitleCanvasSize(width: Int, height: Int) {
        // Refused here rather than trusted, because this is the public edge and
        // the value does not stop at this library: it reaches libass as a frame
        // size, and it is published to the consumer as the space the overlay's
        // own coordinates are in -- which a caller maps by dividing by it.
        //
        // A rect with no area is what a surface reports while it is being laid
        // out, collapsed, or drawn by a consumer computing its own geometry --
        // the case the documentation tells them to handle. Zero is already this
        // class's sentinel for "nothing announced", so keeping the last real
        // size is both the safe answer and the consistent one; the next real
        // rect replaces it.
        if (width <= 0 || height <= 0) return
        announcedWidth = width
        announcedHeight = height
        subtitlePipeline?.setCanvasSize(width, height)
    }

    /**
     * The last size a consumer announced, kept because the pipeline it is
     * meant for may not exist yet.
     *
     * A selection is marshalled onto the decode thread and builds the
     * pipeline there, so announcing a size right after asking for a track --
     * the natural order, and the one a consumer writes -- reached a null
     * field and was dropped without a word. The text then rasterized at the
     * video's storage size: 64x48 on the fixture that caught this, against
     * the 800x600 asked for. A surface that resizes later papers over it,
     * which is why it survived; a consumer drawing frames itself, or a
     * window that never resizes, does not get that second chance.
     *
     * Two fields rather than a pair, because [setSubtitleCanvasSize] may be
     * called on every frame and the allocation would be the next thing to
     * notice. Zero is "never announced", which is also the only size not
     * worth re-stating.
     */
    @Volatile
    private var announcedWidth = 0

    @Volatile
    private var announcedHeight = 0

    /**
     * Current media position in nanoseconds; zero until playback starts.
     *
     * Deliberately NOT clamped to [durationNanos]. It was, to stop a progress
     * bar ticking a few milliseconds past its own end between the last sample
     * and the decision to end -- but a container's declared duration is not a
     * number libav guarantees in either direction, and a file that understates
     * itself then pinned the position while the picture went on playing:
     * measured 500 ms reported against 2900 ms of frames actually shown. A
     * transient overshoot of tens of milliseconds is the smaller lie, and
     * tying a second reported value to an untrustworthy first one is how one
     * format's fix becomes another format's defect.
     */
    actual fun positionNanos(): Long = if (::clock.isInitialized) clock.mediaNanos() else 0L

    /**
     * Set the moment close is asked for, and read wherever the decode thread
     * would otherwise only notice a Close at the head of its queue. A seek's
     * decode-forward run peeks that head, and any command it does not act on
     * -- a pause, a rate change, a subtitle selection -- hid the Close behind
     * it: close() then waited out its join timeout and returned while the
     * thread carried on decoding, native session and all.
     */
    @Volatile
    private var closing = false

    /**
     * Queues a command, unless there is nobody left to take it.
     *
     * The queue is unbounded and the decode thread is its only consumer, so a
     * consumer holding a Failed or Closed player behind a live timeline added
     * one node per press, for as long as it kept pressing. Both pipelines
     * were given this guard when the same leak was found in them; the player
     * itself never got it. A thread dying immediately after the check costs
     * one node, which is the difference between a leak and a straggler.
     */
    private fun submit(command: Command) {
        accepted(command)
    }

    /** [submit], answering whether there was anybody to take it. */
    private fun accepted(command: Command): Boolean {
        if (closing || !thread.isAlive) return false
        commands.put(command)
        // The thread drains the queue as its last act, which this can cross.
        if (!thread.isAlive) discardQueued()
        return true
    }

    /** Closes the streams of files asked for that nothing is going to open. */
    private fun discardQueued() {
        var left = commands.poll()
        while (left != null) {
            when (val asked = left) {
                is Command.SetSource -> asked.input.discard()
                is Command.SetNext -> asked.input?.discard()
                is Command.NextTakenBack -> {
                    takenBack -= asked.going
                    asked.going.discard(soundTaken = asked.fate != AudioPipeline.NextFate.RETURNED)
                }
                else -> {}
            }
            left = commands.poll()
        }
    }

    /**
     * The moment the whole teardown must be done by, published by [closeAsync]
     * so every join inside it spends the one budget the caller is counting.
     * Zero until a close is asked for.
     */
    @Volatile
    private var closeDeadlineNanos = 0L

    /**
     * Tears the player down without waiting for it: every side is told at
     * once and this returns.
     *
     * The door for a consumer that cannot block at all -- a dispose on a UI
     * thread. What it gives up against [close] is only the certainty that the
     * native memory has gone by the time it returns; the daemon threads free
     * it either way. What it keeps is the half a caller taking its own
     * resources back actually needs: no PCM enters the sink after this
     * returns, and a write already inside the sink is broken out of rather
     * than waited on. [state] settles [State.Closed] when the teardown
     * finishes.
     */
    actual fun closeAsync() {
        closing = true
        if (closeDeadlineNanos == 0L) closeDeadlineNanos = System.nanoTime() + CLOSE_BUDGET_NANOS
        commands.put(Command.Close)
        // From the caller's thread, and first: a side blocked inside a stalled
        // stream (the decode thread on its lane, a cursor inside the source's
        // read) never reaches its own teardown otherwise, and the Close above
        // would sit unread behind it. Breaking the reads waits for nothing.
        resolved.interrupt()
        released.forEach { it.interrupt() }
        upcoming?.interrupt()
        switching?.interrupt()
        takenBack.forEach { it.interrupt() }
        // Told from here rather than left to the decode thread, so their exits
        // overlap with its own -- and so a decode thread still inside an open
        // does not hold the announcement for the length of one.
        audioPipeline?.announceClose()
        subtitlePipeline?.announceClose()
    }

    actual override fun close() {
        closeAsync()
        joinWithin(thread, closeDeadlineNanos)
    }

    /**
     * The teardown's deadline: the one [closeAsync] published, or a fresh
     * budget when the teardown began somewhere else -- a pacer failure puts
     * its own Close in the queue, and nobody promised anything for that.
     */
    private fun teardownDeadline(): Long =
        closeDeadlineNanos.takeIf { it != 0L } ?: (System.nanoTime() + CLOSE_BUDGET_NANOS)

    /** Tells both sides to go, then waits for them inside [deadlineNanos]. */
    private fun tearDownSides(deadlineNanos: Long = teardownDeadline()) {
        audioPipeline?.announceClose()
        subtitlePipeline?.announceClose()
        // Closed outright rather than released: a side blocked inside the
        // stream's read is broken out of it, not waited for.
        closeInputs()
        runCatching { audioPipeline?.awaitExit(deadlineNanos) }
            .onFailure { Debug.trace("waiting for the audio side to exit", it) }
        runCatching { subtitlePipeline?.awaitExit(deadlineNanos) }
            .onFailure { Debug.trace("waiting for the subtitle side to exit", it) }
    }

    /**
     * Every input this player still answers for: the one playing, the ones it
     * moved off whose last reader may still be winding down (a release waits
     * for that, a teardown does not), and a switch still waiting to be made.
     */
    private fun closeInputs() {
        resolved.close()
        released.forEach { it.close() }
        released.clear()
        // Files asked for behind the close: nothing is going to read the
        // command, and the stream it carries is still this player's to close.
        // First, since an answer about a file taken back says whose it is.
        discardQueued()
        switching?.discard()
        switching = null
        upcoming?.discard(soundTaken = nextOffered)
        upcoming = null
        takenBack.forEach { it.discard(soundTaken = true) }
        takenBack.clear()
    }

    private fun joinWithin(thread: Thread?, deadlineNanos: Long) {
        val ms = (deadlineNanos - System.nanoTime()) / 1_000_000
        // join(0) waits forever, which is the opposite of what an exhausted
        // budget means.
        if (thread == null || ms <= 0) return
        thread.join(ms)
    }

    // -- Decode thread --------------------------------------------------------

    private fun run() {
        try {
            play()
        } finally {
            // Commands go on arriving until the thread is seen to have gone, a
            // failed player's for as long as its teardown takes.
            discardQueued()
        }
    }

    private fun play() {
        // The audio thread reports whether this file has sound; that
        // decides whose clock rules before any pacing starts.
        val audioClock = audioPipeline?.let { pipe ->
            try {
                pipe.clockFuture.get(5, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                // The device is taking too long to open. Abandon audio and
                // close the pipeline: letting it resolve its own clock later,
                // behind the wall clock adopted here, is the two-clock
                // split-brain the MediaClock seam exists to prevent, and it
                // would orphan the device. (#17)
                pipe.close()
                null
            } catch (_: Throwable) {
                null
            }
        }
        clock = explicitClock ?: audioClock ?: PlaybackClock()
        audioMastered = explicitClock == null && audioClock != null
        // Tracks publish only over a LIVE pipeline (the no-device path
        // enumerated them too, but nothing would serve a switch), and
        // before the video open so the frameless branch sees them.
        if (audioClock != null) {
            audioDeviceOpened = true
        }

        val decoder = try {
            openFailure?.let { throw it }
            frameSourceFactory(resolved).also { resolved.settle() }
        } catch (t: Throwable) {
            // Frameless is the answer to a file with nothing to show, and to
            // nothing else. Every throw used to take this door when the file
            // had sound: an undecodable video codec, a truncated stream with
            // no dimensions, a hardware-decode request the machine could not
            // honour -- all played on as audio-only with the cause dropped on
            // the floor, while the constructor's own documentation promises
            // Failed for the last of those. A consumer's fallback never ran
            // because nothing ever told it to.
            // Frameless is for a file with nothing to SHOW, and whether the
            // sound then plays is a separate question. It used to be asked
            // here as one: with no output line the pipeline resolves a null
            // clock, and an audio-only file on a machine without a device
            // failed outright -- where the constructor's own documentation
            // promises it degrades to silent playback on the wall clock and
            // runs the usual lifecycle. Asking only for audio to have been
            // REQUESTED separates the two.
            //
            // A file that gives neither is no file to play. Ended is what it used
            // to read, as if it had been heard to its end, and the sound side had
            // gone with it: every file after it played on in silence, with
            // nothing anywhere to say so.
            val unheard = if (t is NoVideoStreamException) audioPipeline?.nothingToHear else null
            if (closing) {
                // What broke is the read a close broke out of.
                Debug.trace("opening a file the player was closed during", t)
                tearDownSides()
                publishState(State.Closed)
            } else if (unheard != null) {
                val why = LibavException("${resolved.label} gives nothing to show and nothing to hear: ${unheard.message}")
                publishState(State.Failed(why.apply { initCause(unheard) }))
                tearDownSides()
            } else if (audioPipeline != null && t is NoVideoStreamException) {
                // No video stream: frameless mode, with or without sound.
                frameless = true
                durationNanos = audioPipeline.durationNanos
                tags = audioPipeline.tags
                chapters = audioPipeline.chapters
                coverArt = audioPipeline.coverArt
                // Guarded like the framed path below is. A throw out of the
                // frameless loop left the pipeline open and playing behind a
                // decode thread that had died: close() then joined a thread
                // that was already gone and returned, with the sound still
                // running and the device still held.
                var framelessReturned = false
                try {
                    // Nobody else starts it on this path. With sound the
                    // pipeline's own clock is already running; without, this
                    // wall clock is the only thing that moves and it would
                    // otherwise sit at zero forever.
                    resolved.settle()
                    if (ownsClock) clock.start(0)
                    enterFramelessStart()
                    while (true) {
                        framelessLoop()
                        if (closing || state is State.Failed) break
                        if (switchIsReady()) {
                            performSwitchFrameless()
                        } else if (goToNext) {
                            goToNext = false
                            playNextFrameless()
                        } else {
                            break
                        }
                    }
                    framelessReturned = true
                } catch (framelessFailure: Throwable) {
                    if (closing) framelessReturned = true else publishState(State.Failed(framelessFailure))
                }
                tearDownSides()
                // After the device, for the reason the framed path gives.
                if (framelessReturned && state !is State.Failed) publishState(State.Closed)
            } else {
                publishState(State.Failed(t))
                tearDownSides()
            }
            return
        }
        // close() can have come and gone while this was opening -- the wait
        // for the audio clock alone holds it for up to five seconds -- and
        // nothing here looked. So a player closed during the open announced
        // itself Playing and started a pacer AFTER close() had returned, and
        // the caller was told none of it.
        if (closing) {
            runCatching { decoder.close() }
                .onFailure { Debug.trace("closing a decoder the player was closed during", it) }
            tearDownSides()
            publishState(State.Closed)
            return
        }
        // Everything below is inside the guard, including reading the file's
        // own metadata and starting the pacer. Outside it, a throw there --
        // or a thread that will not start -- leaked the decode session and
        // the audio pipeline for good and pinned the state at Opening, with
        // close() joining a thread that had already unwound.
        var pacer: Thread? = null
        var loopReturned = false
        // The file being played, which a switch replaces. The pacer, the
        // mailbox and every side around them outlive it: that is what a switch
        // is for.
        var current = decoder
        try {
            publishFileMetadata(current)
            pacer = Thread(::runPacer, "skinema-pace").apply {
                isDaemon = true
                start()
            }
            if (startPaused) {
                if (ownsClock) clock.start(0)
                enterStartPaused(current)
            } else {
                enterStart(current)
            }
            while (true) {
                decodeLoop(current)
                if (closing || state is State.Failed) break
                current = if (switchIsReady()) {
                    performSwitch(current)
                } else if (goToNext) {
                    goToNext = false
                    playNext(current)
                } else {
                    break
                }
            }
            loopReturned = true
        } catch (t: Throwable) {
            // A close breaks a read that is stuck, and the read then throws.
            if (closing) loopReturned = true else publishState(State.Failed(t))
        } finally {
            val deadline = teardownDeadline()
            queue.close()
            // Announced before anything is joined, and that ordering is the
            // whole of it: the three sides do not depend on one another, so
            // told one at a time and joined in turn their waits summed, where
            // told together they overlap and the cost is the slowest side.
            audioPipeline?.announceClose()
            subtitlePipeline?.announceClose()
            closeInputs()
            joinWithin(pacer, deadline)
            runCatching { current.close() }.onFailure { Debug.trace("decoder close on teardown", it) }
            runCatching { audioPipeline?.awaitExit(deadline) }
                .onFailure { Debug.trace("waiting for the audio side to exit on teardown", it) }
            runCatching { subtitlePipeline?.awaitExit(deadline) }
                .onFailure { Debug.trace("waiting for the subtitle side to exit on teardown", it) }
            // Published after the teardown rather than before it. A consumer
            // polls this and reads Closed as leave to release what it lent
            // the player -- its own sink above all -- while the audio thread
            // is still writing into that sink until the close above returns.
            // A failure has already published its own state and keeps it.
            if (loopReturned && state !is State.Failed) publishState(State.Closed)
        }
    }

    /**
     * Publishes what a file says about itself.
     *
     * The subtitle tracks are appended rather than assigned, because an
     * external file a consumer added before the open belongs in that list too.
     * A switch empties the list first, so the same call publishes the new
     * file's tracks alone.
     */
    private fun publishFileMetadata(decoder: FrameSource) {
        durationNanos = decoder.durationNanos()
        tags = decoder.tags()
        chapters = decoder.chapters()
        coverArt = decoder.coverArt()
        rotationDegrees = decoder.rotationDegrees()
        hardwareActive = decoder.hardwareActive()
        synchronized(subtitleTracksLock) { subtitleTracks = subtitleTracks + decoder.subtitleTracks() }
    }

    /**
     * Asks for another file, on the decode thread. It is opened beside the one
     * playing, which plays on until the new one has given its first picture and
     * its first samples.
     *
     * Open-new-before-close-old, the rule the audio side's track switch keeps:
     * a file that will not open leaves the one playing alone, and the consumer
     * reads the refusal off [sourceFailure]. In hand means that something came
     * out of it, not that it opened. A file can open and then refuse its first
     * frame: a stream the decoder cannot read, a hardware policy of REQUIRE on a
     * device that hands decoding back to the CPU, a GPU that takes AV1 at the
     * open and refuses it at the first packet.
     *
     * Beside, because an open takes as long as the stream behind it. Done on
     * this thread it left the player deaf for all of that: to a pause, to a
     * better idea, and to a consumer that had given up on the file.
     */
    private fun applySwitch(wanted: MediaInput) {
        if (switching?.wanted == wanted) return
        if (alreadyPlaying(wanted)) return
        switching?.discard()
        // What was to follow the file being left goes with it, once this takes.
        val going = upcoming
        if (going != null && going.wanted == wanted) {
            // It is this request that [sourceFailure] speaks for from here on.
            going.order = ++filesAsked
            when (takeNextBack(going, STALLED_NEXT_BUDGET_MS)) {
                // It was asked for as it began, and it is playing from its start.
                AudioPipeline.NextFate.PLAYING -> {
                    switching = null
                    return
                }
                // Open already, so this is the switch without the wait.
                AudioPipeline.NextFate.RETURNED -> {
                    switching = going
                    leaveNext()
                    nextSource = null
                }
                AudioPipeline.NextFate.GONE -> {
                    forgetNext()
                    going.discard(soundTaken = true)
                    switching = openAhead(wanted)
                }
                null -> {
                    switching = null
                    if (closing) return
                    // The sound side is stuck reading it, a stream that gave its
                    // start and nothing since. Waiting for that is for the
                    // stream to end, not for this player.
                    dropNext()
                    reportRefusal(LibavException("the stream handed over has stalled"), going.order)
                    return
                }
            }
        } else {
            switching = openAhead(wanted)
        }
        staleNext = upcoming
        // Standing at an end this is what comes next, and it reads as an opening
        // rather than as an end nobody has answered.
        if (state is State.Ended) hold()
    }

    /**
     * Refuses the stream that is playing as the one to play next. It is read as
     * it plays and can be read once, and a second reader would take the bytes
     * from the first and close them under it.
     */
    private fun alreadyPlaying(wanted: MediaInput): Boolean {
        if (!wanted.playsOnce || wanted != source) return false
        reportRefusal(LibavException("this stream is the one playing, and a stream plays once"), ++filesAsked)
        return true
    }

    /** The same for a stream a switch is on its way to. */
    private fun alreadySwitchingTo(wanted: MediaInput): Boolean {
        if (!wanted.playsOnce || switching?.wanted != wanted) return false
        reportRefusal(LibavException("this stream is being switched to, and a stream plays once"), ++filesAsked)
        return true
    }

    private fun openAhead(wanted: MediaInput) =
        NextSource(wanted, ++filesAsked, picture = !frameless, sound = audioPipeline != null, frameSourceFactory) {
            commands.put(Command.NextReady)
        }

    /** Whether the file a [setSource] asked for has finished opening, or refused to. */
    private fun switchIsReady(): Boolean = switching?.ready?.isDone == true

    /** Makes the switch asked for. Answers what plays from here: the new file, or [old] where it was refused. */
    private fun performSwitch(old: FrameSource): FrameSource {
        val going = switching ?: return old
        openFailureOf(going)?.let {
            refuseSwitch(it, going.order)
            return old
        }
        switching = null
        val taken = going.take()
        // Where the player was is where it goes back to. One standing at the
        // end of a file is one a queue is handing the next item to, so it
        // plays; only a pause the consumer asked for survives the switch.
        val resumePlaying = state !is State.Paused
        publishState(State.Opening)
        takeSource(old, going, taken, resumePlaying)
        return checkNotNull(taken.frames)
    }

    /** The frameless half of [performSwitch]: the sound side is the one that takes the file or refuses it. */
    private fun performSwitchFrameless() {
        val going = switching ?: return
        openFailureOf(going)?.let {
            refuseSwitch(it, going.order)
            return
        }
        switching = null
        playFrameless(going, going.take(), resumePlaying = state !is State.Paused, opening = true)
            ?.let { refuseSwitch(it, going.order) }
    }

    /** The file asked for will not play, and the one before it stands where it was: playing, paused, or at its end. */
    private fun refuseSwitch(failure: Throwable, order: Int) {
        switching = null
        if (closing) return
        // Held since this file ran out, for the one that has just been refused.
        // At an end with another file waiting the hold goes on, for that one.
        if (holding && (upcoming == null || !heldFromEnd)) endHold()
        reportRefusal(failure, order)
        offerNext()
    }

    /**
     * Says why the file asked for as the [order]th is not going to play.
     *
     * Files open beside each other, so the answers come back in any order, and
     * [sourceFailure] speaks for the latest that was asked for: a file that
     * turns out fine takes back the refusals before it and none after.
     */
    private fun reportRefusal(failure: Throwable, order: Int) {
        if (order > failureOrder) {
            failureOrder = order
            sourceFailure = failure
        }
        noteChange()
    }

    /** See [reportRefusal]. */
    private fun clearRefusal(order: Int) {
        if (order > failureOrder) sourceFailure = null
    }

    /**
     * Puts the opened file in [old]'s place: the sound, the metadata, and the
     * first frame on screen.
     *
     * The sound is waited for, because the new file's tracks and duration are
     * read off the audio side: published without the wait, they would be the
     * last file's.
     */
    private fun takeSource(old: FrameSource, going: NextSource, taken: OpenedSource, resumePlaying: Boolean) {
        val next = checkNotNull(taken.frames)
        try {
            audioPipeline?.let { pipe ->
                val answer = pipe.setSource(taken.input, ahead = taken.sound, silent = taken.sound == null)
                awaitUnlessClosing(answer, pipe, SOURCE_SWITCH_BUDGET_MS) { taken.input.interrupt() }
                    .onFailure { Debug.trace("waiting for the sound to change files", it) }
            }
            picturesParked = false
            runCatching { old.close() }.onFailure { Debug.trace("closing the file being switched away from", it) }
            resetForNewSource(going, taken.input)
            publishFileMetadata(next)
            landFirstFrame(next, taken.first, resumePlaying)
        } catch (t: Throwable) {
            // Whoever is unwinding still holds [old], which is closed.
            runCatching { next.close() }.onFailure { Debug.trace("closing a file the switch to it failed on", it) }
            throw t
        }
        // A file with no pictures in it publishes none, and going on into it
        // from another leaves the state where it was.
        noteChange()
    }

    /**
     * Has the sound side play [taken] in place of what it is on. Null once it
     * does, or why it will not, and then nothing has changed and [taken] is
     * closed. [opening] publishes [State.Opening] on the way, which going on
     * from an end is not.
     */
    private fun playFrameless(going: NextSource, taken: OpenedSource, resumePlaying: Boolean, opening: Boolean): Throwable? {
        val opened = taken.input
        val sound = checkNotNull(taken.sound)
        val pipe = audioPipeline?.takeIf { it.alive }
        val refused = if (pipe != null) {
            val answer = awaitUnlessClosing(pipe.setSource(opened, alone = true, ahead = sound), pipe) { opened.interrupt() }
            answer.exceptionOrNull() ?: answer.getOrNull()
        } else {
            // Nothing will be heard, and the file is one that plays, or it would
            // not have come this far. What it says about itself is what is left.
            sound.close()
            null
        }
        if (refused != null) {
            opened.release()
            return refused
        }
        if (opening) publishState(State.Opening)
        if (pipe != null) {
            // The sound side may have gone on into the next file while this one
            // was on its way, and that is over too now. Presses count from here.
            advancesSeen = pipe.advances
            publishFramelessMetadata()
        } else {
            // Whatever took the sound side with it was another file's.
            failureLeft = audioPipeline?.failure
            durationNanos = sound.decoder.durationNanos
            tags = sound.decoder.tags
            chapters = sound.decoder.chapters
            coverArt = sound.decoder.coverArt
        }
        resetForNewSource(going, opened)
        reclaimNext()
        settleAfterSwitch(atNanos = 0L, resumePlaying = resumePlaying)
        offerNext()
        noteChange()
        return null
    }

    /**
     * Waits for another side's answer for as long as it takes, or for
     * [budgetMillis], since going on without it would publish a file that is
     * then refused.
     *
     * Two things end the wait early. A close does, and has to [breakOut] of
     * whatever read is holding the answer up: the teardown does not know of an
     * input that has not been taken yet. And with a [pipe] to be freed for
     * another file, a read it has been stuck in is broken: what it reads is what
     * is being left, unless it is [sparing].
     */
    private fun <T> awaitUnlessClosing(
        answer: CompletableFuture<T>,
        pipe: AudioPipeline? = null,
        budgetMillis: Long = Long.MAX_VALUE,
        sparing: ResolvedInput? = null,
        breakOut: () -> Unit,
    ): Result<T> {
        var left = budgetMillis
        while (true) {
            try {
                return Result.success(answer.get(minOf(left, 100L), TimeUnit.MILLISECONDS))
            } catch (e: ExecutionException) {
                return Result.failure(e.cause ?: e)
            } catch (e: TimeoutException) {
                left -= 100L
                if (closing) {
                    breakOut()
                    return Result.failure(LibavException("the player was closed before it changed files"))
                }
                if (left <= 0) return Result.failure(e)
                pipe?.breakStuckRead(STUCK_READ_NANOS, sparing)
            }
        }
    }

    /**
     * Goes on to the file handed over, at the end of [old]. Answers what plays
     * from here: the new file, or [old] standing at its end where the new one
     * turned out not to be playable.
     */
    private fun playNext(old: FrameSource): FrameSource {
        val going = upcoming ?: return old
        val taken = takeOpened(going) ?: return old
        leaveNext()
        takeSource(old, going, taken, resumePlaying = true)
        return checkNotNull(taken.frames)
    }

    /**
     * The same with no picture, for an end the sound side could not carry the
     * next file over: another shape, a file still opening as this one ended,
     * or no device at all.
     */
    private fun playNextFrameless() {
        val going = upcoming ?: return
        val taken = takeOpened(going) ?: return
        when (takeNextBack(going)) {
            AudioPipeline.NextFate.PLAYING -> return
            null -> {
                // Closing, and the sound is the audio side's to close.
                forgetNext()
                taken.input.release()
                return
            }
            else -> {}
        }
        leaveNext()
        val refused = playFrameless(going, taken, resumePlaying = true, opening = false) ?: return
        nextSource = null
        if (closing) return
        enterEnded()
        reportRefusal(refused, going.order)
    }

    /**
     * The end of the file with no lap to turn: on to the next one, or [State.Ended]
     * with none. True when the loop is to be left for it.
     *
     * One still opening is waited for on the command queue like everything else.
     * It can take as long as a stream takes, and until it is there a seek, a
     * switch or taking it back has to be heard. A switch asked for comes before
     * either.
     */
    private fun goOnOrEnd(): Boolean {
        if (switching != null) {
            hold()
            return false
        }
        val going = upcoming
        if (going == null) {
            enterEnded()
            return false
        }
        if (going.ready.isDone) {
            goToNext = true
            return true
        }
        hold()
        return false
    }

    /** Stands at the end of the file for one that is still opening. */
    private fun hold() {
        if (holding) return
        holding = true
        heldFromEnd = state is State.Ended
        clock.pause()
        publishState(State.Opening)
    }

    /**
     * Lets go of a hold with nothing to show for it. Back to the end where that
     * is where it began, and otherwise to the point the file ran out at, which
     * is asked again what follows: a lap, another file, or the end.
     */
    private fun endHold() {
        if (heldFromEnd) {
            enterEnded()
            return
        }
        holding = false
        eofPending = !frameless
        clock.resume()
        publishState(State.Playing)
        applyHeldPause()
        decideUnwatched()
    }

    /** Whether the loop is to be left: for a switch that can be made, or for the next file, whose turn it is. */
    private fun fileIsDue(): Boolean = switchIsReady() || nextIsDue()

    /** Whether the next file is due: its turn came while it was opening, or after an end. */
    private fun nextIsDue(): Boolean =
        goToNext || (upcoming != null && switching == null && (holding || state is State.Ended) && goOnOrEnd())

    /** Takes the opened file over, or reports why there is none and ends. */
    private fun takeOpened(going: NextSource): OpenedSource? {
        val failure = openFailureOf(going) ?: return going.take()
        refuseNext(failure, going.order)
        return null
    }

    private fun openFailureOf(going: NextSource): Throwable? =
        runCatching { going.ready.join() }.exceptionOrNull()?.let { (it as? CompletionException)?.cause ?: it }

    private fun refuseNext(failure: Throwable, order: Int) {
        val waited = switching == null && (holding || goToNext || state is State.Ended)
        forgetNext()
        goToNext = false
        if (waited) enterEnded()
        reportRefusal(failure, order)
    }

    /** The next file is on its way to being the one playing, and [nextSource] names it until it is. */
    private fun leaveNext() {
        upcoming = null
        nextOffered = false
    }

    private fun forgetNext() {
        leaveNext()
        nextSource = null
    }

    /**
     * Lets go of the file handed over, wherever its open has got to. Waits for
     * nothing: the sound side can be inside a read of the file playing, which
     * this is no reason to break and no reason to stop listening for.
     */
    private fun dropNext() {
        val going = upcoming ?: return
        val pipe = audioPipeline
        val offered = nextOffered
        forgetNext()
        if (!offered || pipe == null) {
            going.discard()
            return
        }
        takenBack += going
        pipe.takeNext(checkNotNull(going.ready.join().sound)).whenComplete { fate, _ ->
            commands.put(Command.NextTakenBack(going, fate ?: AudioPipeline.NextFate.GONE))
        }
    }

    /** The sound side's answer about a file [dropNext] let go of. */
    private fun noteTakenBack(going: NextSource, fate: AudioPipeline.NextFate) {
        takenBack -= going
        // It had begun before it was asked for. That is what plays, unless the
        // file has been changed since the answer was given.
        if (fate == AudioPipeline.NextFate.PLAYING && advanceIsNews()) {
            advanceTo(going)
        } else {
            going.discard(soundTaken = fate != AudioPipeline.NextFate.RETURNED)
        }
    }

    /**
     * Whether the sound side has gone on into a file this side has not published.
     * What it says about that waits in the queue, and a switch made in the
     * meantime has counted it in.
     */
    private fun advanceIsNews(): Boolean = (audioPipeline?.advances ?: 0) > advancesSeen

    /**
     * After a switch, a file handed over that is to follow the new one: the
     * sound side had it for the old one, and may have begun it there.
     */
    private fun reclaimNext() {
        val going = upcoming ?: return
        if (!nextOffered) return
        if (takeNextBack(going) == AudioPipeline.NextFate.RETURNED || closing) return
        val wanted = going.wanted
        leaveNext()
        going.discard(soundTaken = true)
        if (wanted.playsOnce) {
            nextSource = null
            reportRefusal(LibavException("the stream was heard in part before the switch, and a stream plays once"), going.order)
        } else {
            upcoming = openAhead(wanted)
        }
    }

    /**
     * Asks the sound side for [going] back and waits for the answer, publishing
     * it where it is what plays by now. Null when a close came first, or the
     * answer took longer than [budgetMillis]: the audio thread may be inside the
     * file then, and it is still that side's.
     */
    private fun takeNextBack(going: NextSource, budgetMillis: Long = Long.MAX_VALUE): AudioPipeline.NextFate? {
        val pipe = audioPipeline
        if (!nextOffered || pipe == null) return AudioPipeline.NextFate.RETURNED
        val opened = going.ready.join()
        val sound = checkNotNull(opened.sound)
        val answer = pipe.takeNext(sound)
        val fate = awaitUnlessClosing(answer, pipe, budgetMillis, sparing = opened.input) { going.interrupt() }.getOrNull()
        if (fate == null) {
            // Given back to nobody in the end, it is closed by whoever gave it.
            if (closing) answer.whenComplete { late, _ -> if (late == AudioPipeline.NextFate.RETURNED) sound.close() }
            return null
        }
        nextOffered = false
        if (fate == AudioPipeline.NextFate.PLAYING) advanceTo(going)
        return fate
    }

    /** Publishes [going] as the file playing: the sound side is in it already. */
    private fun advanceTo(going: NextSource) {
        val input = going.ready.join().input
        if (upcoming === going) leaveNext()
        advancesSeen++
        // Before [source] names the file, since nothing else says it changed:
        // the state stays what it was.
        publishFramelessMetadata()
        resetForNewSource(going, input)
        // The sound side placed its own clock. A consumer's is placed here, as
        // every other switch does it.
        if (ownsClock) clock.seek(0)
        noteChange()
    }

    private fun publishFramelessMetadata() {
        durationNanos = audioPipeline?.durationNanos
        tags = audioPipeline?.tags ?: emptyMap()
        chapters = audioPipeline?.chapters ?: emptyList()
        coverArt = audioPipeline?.coverArt
    }

    /** [SetNext][Command.SetNext], on the decode thread. */
    private fun applyNext(wanted: MediaInput?) {
        if (wanted != null && upcoming?.wanted == wanted) {
            // The same file again, with its open under way or done. Asked for
            // after a switch that has not been made, it outlives that switch.
            staleNext = null
            return
        }
        dropNext()
        if (wanted != null && (alreadyPlaying(wanted) || alreadySwitchingTo(wanted))) {
            if (holding && switching == null) enterEnded()
            return
        }
        if (wanted == null) {
            noteChange()
            if (holding && switching == null) enterEnded()
            return
        }
        nextSource = wanted
        upcoming = openAhead(wanted)
        noteChange()
    }

    /** The next file is open or refused: the refusal is told now, and the sound side gets what it can go on into. */
    private fun noteNextReady() {
        val going = upcoming ?: return
        if (!going.ready.isDone || nextOffered) return
        openFailureOf(going)?.let {
            refuseNext(it, going.order)
            return
        }
        // Taken, as far as anyone who hands files over is concerned.
        clearRefusal(going.order)
        offerNext()
    }

    /**
     * Gives the sound side the next file to go on into, as soon as there is an
     * end of its own to join it to.
     *
     * Not before a switch that was asked for has been made: the file is to
     * follow that one, and joined to what plays now it would come first. Not
     * with a picture either, where the two files meet at the last frame's end,
     * which only this side knows.
     */
    private fun offerNext() {
        val going = upcoming ?: return
        if (!frameless || nextOffered || switching != null || holding || state is State.Ended) return
        if (!going.ready.isDone || going.ready.isCompletedExceptionally) return
        going.ready.join().sound?.let { nextOffered = audioPipeline?.setNext(it) == true }
    }

    /**
     * Drops everything that belonged to the file that is leaving.
     *
     * The two playhead fields are the pacer's to write, and they are written
     * here anyway: the queue has just been emptied, so there is nothing left
     * for it to publish, and a publish already in flight can only put the old
     * file's last frame back for the moment it takes the new file's first frame
     * to replace it. What that would cost if it were left alone is a lap end
     * measured against a pts from another file.
     */
    private fun resetForNewSource(going: NextSource, opened: ResolvedInput) {
        // The file that was to follow the one being left, and not one handed
        // over since the switch was asked for.
        if (upcoming != null && upcoming === staleNext) dropNext()
        staleNext = null
        holding = false
        pausedPastEnd = false
        queue.clear()
        eofPending = false
        rejoinFloorPts = Long.MIN_VALUE
        seekInFlight = false
        stateBeforeSeek.set(null)
        lapProducedFrames = false
        decodedBeforePts = Long.MIN_VALUE
        pictureCostNanos = 0L
        stepBackRun = null
        landedPts = -1L
        intendedPositionNanos = 0L
        lastPublishedPts = 0L
        lastPublishGapNanos = 0L
        captionsSeen = false
        subtitlePipeline?.announceClose()
        subtitlePipeline = null
        externalSubtitleIds.set(0)
        synchronized(subtitleTracksLock) { subtitleTracks = emptyList() }
        // Released, not closed: a side may still be winding down on it, and
        // the stream closes once the last one has let go. Kept until then, so
        // a teardown can close one whose last reader is stuck.
        val leaving = resolved
        resolved = opened
        // After the input it names, so a caller that sees the new source also
        // sees what goes with it ([seekable] above all).
        source = going.wanted
        // After it, and never before: between the two a queue would read a file
        // with nothing to follow it, and hand over again the one that follows.
        nextSource = upcoming?.wanted
        released += leaving
        leaving.release()
        clearRefusal(going.order)
    }

    /**
     * Lands the first frame of a file the way a paused start lands its poster:
     * forced, so the pacer publishes it whatever the state says and the picture
     * is up before anything decides whether to run. [first] is the frame
     * [NextSource] already decoded from [decoder], still unconverted.
     */
    private fun landFirstFrame(decoder: FrameSource, first: VideoDecoder.RgbaFrame?, resumePlaying: Boolean) {
        if (first == null) {
            // A file with no pictures in it. The EOF path is what decides what
            // that means, and it runs as soon as this player is playing.
            eofPending = true
        } else {
            noteCaptions(decoder, first.ptsNanos)
            enqueue(decoder, first, forced = true)
            landedPts = first.ptsNanos
            intendedPositionNanos = first.ptsNanos
        }
        settleAfterSwitch(landedPts.coerceAtLeast(0), resumePlaying)
    }

    /**
     * Puts the timeline at the start of the new file and the player back into
     * the state the switch interrupted.
     *
     * Whose clock it is decides who places it: this side when it owns the
     * clock, the audio side otherwise, which anchored the new file as it opened
     * it. What is left to do in that case is the pause, since a player coming
     * from [State.Ended] has a stopped clock and nothing else would start it.
     */
    private fun settleAfterSwitch(atNanos: Long, resumePlaying: Boolean) {
        if (ownsClock) {
            clock.seek(atNanos)
            if (resumePlaying) clock.resume() else clock.pause()
        } else if (resumePlaying && clock.isPaused) {
            clock.resume()
        }
        // The sound has been holding since the switch, the way it holds through
        // a seek. This is the landing it waits for. A pause it still stands under
        // is from before an end, which a seek reached while paused.
        if (resumePlaying) audioPipeline?.resume()
        audioPipeline?.videoLanded(atNanos)
        publishState(if (resumePlaying) State.Playing else State.Paused)
        applyHeldPause()
        decideUnwatched()
    }

    /** What [WhenUnwatched] makes of a picture that stopped being taken while there was no file running to ask about. */
    private fun decideUnwatched() {
        if (!unwatchedUndecided || state !is State.Playing) return
        unwatchedUndecided = false
        freezeUnwatched()
    }

    /** A pause pressed while the player held for its next file, now that there is something to pause. */
    private fun applyHeldPause() {
        if (!pausedInHold) return
        pausedInHold = false
        pauseNow()
    }

    /**
     * Starts the file with its first picture: time, sound and [State.Playing] all
     * wait for it.
     *
     * A decoder can take a second and more to give one, a GPU's above all. Time
     * that ran meanwhile put the picture that far behind before it had begun,
     * and a machine with little to spare never made it up.
     */
    private fun enterStart(decoder: FrameSource) {
        val first = decoder.nextFrame(convert = false)
        if (first == null) {
            refuseEmpty()
            eofPending = true
        } else {
            noteCaptions(decoder, first.ptsNanos)
            enqueue(decoder, first, forced = true)
        }
        if (ownsClock) clock.start(0)
        audioPipeline?.videoLanded()
        publishState(State.Playing)
    }

    /**
     * Opens onto the first frame and stays on it.
     *
     * Straight to [State.Paused], never through [State.Playing]: the pacer is
     * already running by the time this is reached, so the transient would be
     * observable, and a player asked to start paused reporting itself playing
     * is the kind of lie the state contract is built to refuse.
     *
     * The frame is committed FORCED, which is what a seek landing does -- the
     * pacer publishes forced frames whatever the state says, so the picture is
     * on screen while the player waits. Without it a paused start is a black
     * rectangle, and showing a poster frame is the reason to ask for one.
     *
     * A file that yields nothing here is at its end already; the EOF flag says
     * so, and the decode loop acts on it when something resumes.
     */
    private fun enterStartPaused(decoder: FrameSource) {
        // The pair pauseNow uses, in the same order and for the same reason:
        // the sound stops, then the clock it may be mastering stops with it.
        audioPipeline?.pause()
        clock.pause()
        publishState(State.Paused)
        val first = decoder.nextFrame(convert = false)
        if (first != null) noteCaptions(decoder, first.ptsNanos)
        if (first == null) {
            refuseEmpty()
            eofPending = true
            return
        }
        enqueue(decoder, first, forced = true)
        anchorPausedAt(first.ptsNanos)
    }

    /**
     * Fails the player over a first file that opened and holds nothing. Read as
     * a file at its end it said [State.Ended], as one that had been watched. An
     * mp4 with its index at the end is such a file to a source that cannot go
     * back for the pictures the index names. One with sound plays that.
     */
    private fun refuseEmpty() {
        if (audioPipeline == null || audioPipeline.nothingToHear != null) throw givesNothing(resolved)
    }

    /**
     * Enters the finished state and stops the timeline with it.
     *
     * Position kept climbing past the end of the file otherwise -- past its
     * duration, without limit -- because nothing told the clock the playback
     * was over: a device that is no longer fed reports a frozen frame count,
     * and one detached onto the wall clock reports the wall. A progress bar
     * ran past its own end and never stopped.
     */
    private fun enterEnded() {
        holding = false
        pausedInHold = false
        // Land on the duration rather than wherever the timeline happened to
        // stop. The last frame's own display time is part of the file, so the
        // clock stops a frame period short of the end and a progress bar never
        // reaches it; a track that outlasts the picture overshoots instead,
        // because the wall clock kept the last stretch. Both are the same
        // wrongness -- the end of the file is the duration.
        // Stopped first, then placed: the other order lets the timeline tick
        // between the two calls and lands a microsecond past the end.
        clock.pause()
        durationNanos?.let { clock.seek(it) }
        publishState(State.Ended)
    }

    /**
     * Whether this frameless lap is over.
     *
     * A live audio side says so itself, and that is the only mark worth
     * having while it can still play. A side that has gone -- died, or never
     * opened a device at all -- sets its ended flag together with the flag
     * that says it is gone, and nothing ever clears either: read as the mark,
     * that fired ten times a second forever, pinning the position near zero
     * under a state that still said Playing. With no sound coming, the wall
     * clock is the only thing moving and the file's own duration is where it
     * stops.
     */
    private fun framelessLapDone(): Boolean {
        val pipe = audioPipeline
        if (pipe != null && pipe.alive) return pipe.hasEnded
        val end = durationNanos ?: return true
        return clock.mediaNanos() >= end
    }

    /**
     * Whether a frameless lap has anything to turn into.
     *
     * [framelessLapDone] answers true the moment it cannot tell: a side that
     * never opened a device sets its ended flag on the way out, and a
     * container that declares no duration leaves nothing to measure against.
     * Looping on that answer is a wrap ten times a second for as long as the
     * file stays open, with the position pinned at zero and the state still
     * reporting Playing -- reachable from something as ordinary as asking for
     * sound on a file that has neither pictures nor a decodable track.
     *
     * The framed path already refuses to turn a lap that produced nothing
     * ([lapProducedFrames]); this is that rule for a lap made of sound.
     */
    private fun framelessLapCanTurn(): Boolean =
        audioPipeline?.alive == true || durationNanos != null

    /**
     * The state a frameless player opens in. Separate from the loop because a
     * source switch re-enters the loop and must not be told again how the file
     * was opened: what a switch settles on is where it was, playing or paused.
     */
    private fun enterFramelessStart() {
        if (startPaused) {
            // No picture to land on, so this is the whole of it: the sound
            // holds and the lap-done check below never runs, since it asks
            // for Playing.
            audioPipeline?.pause()
            clock.pause()
            publishState(State.Paused)
        } else {
            // The sound has been holding for a picture this file does not have.
            audioPipeline?.videoLanded()
            publishState(State.Playing)
        }
    }

    /**
     * Audio-only playback: commands and lifecycle, no frames.
     *
     * A live audio side wakes this loop at its end, so the poll beside it is
     * only the fallback. Without one the end is read off the clock, and the
     * poll is what reads it.
     */
    private fun framelessLoop() {
        // Not a wait the first time: a sound shorter than the open of this
        // player ended before there was a loop to wake.
        var pollMs = 0L
        while (true) {
            val cmd = commands.poll(pollMs, TimeUnit.MILLISECONDS)
            pollMs = when {
                audioPipeline?.alive != true -> FRAMELESS_CLOCK_POLL_MS
                else -> FRAMELESS_FALLBACK_POLL_MS
            }
            if (cmd != null && !handle(cmd, decoder = null)) return
            if (fileIsDue()) return
            settlePausedPastEnd(decoder = null)
            if (pausedPastEnd && soundOwesSeek()) pollMs = 5L
            if (state is State.Playing && framelessLapDone()) {
                val pipe = audioPipeline
                // With another file on its way the one that broke is being left.
                if (switching == null) pipe?.failure?.takeIf { it !== failureLeft }?.let { throw it }
                foundLonger(pipe?.durationNanos)
                if (switching == null && loop && seekable && framelessLapCanTurn()) {
                    // Audio-only, so there is no picture to end the lap: this
                    // side owns it. The landing handshake goes with the seek,
                    // without which the sink stays muted from here on -- and
                    // only for a side still able to answer one.
                    intendedPositionNanos = 0L
                    if (pipe != null && pipe.alive) {
                        pipe.seek(0)
                        pipe.videoLanded()
                    }
                    clock.seek(0)
                    clock.resume()
                } else if (goOnOrEnd()) {
                    return
                }
            }
        }
    }

    /**
     * The fill side: keeps the queue stocked with converted frames while
     * the pacer presents them. One decode per pass, commands drained at
     * the top, so a command never waits behind more than a single frame.
     */
    private fun decodeLoop(decoder: FrameSource) {
        while (true) {
            var cmd = commands.poll()
            while (cmd != null) {
                if (!handle(cmd, decoder)) return
                cmd = commands.poll()
            }
            // Every path through this loop comes back here, so a file that is
            // ready is noticed within one pass. The caller performs the switch:
            // this function is entered with the decoder it runs on, so the way
            // to change that decoder is to leave.
            if (switchIsReady()) return

            noteUnwatched()
            parkPictures(decoder)
            if (state is State.Playing && !presenting) turnLapUnwatched(decoder)
            if (fileIsDue()) return
            settlePausedPastEnd(decoder)
            if (state !is State.Playing || !presenting) {
                // Paused, ended, or drawing for nobody: idle until the next
                // command. Where the policy keeps time (KeepTime, or
                // FollowSound on a player that can be heard) the clock runs on
                // through this, so what is skipped is the decoding, not the
                // timeline.
                //
                // The pacer holding its inventory would stop this side anyway
                // -- a queue nothing drains fills and the fill side parks on
                // it -- so what this gate is worth is the queue's depth in
                // frames, decoded once per transition and thrown away. It
                // stays because the fill side asking the question itself is
                // what keeps the two from drifting apart: a pacer that one day
                // drains for a reason of its own would otherwise start this
                // side decoding again for nobody.
                val idle = commands.poll(if (pausedPastEnd && soundOwesSeek()) 5L else 100L, TimeUnit.MILLISECONDS) ?: continue
                if (!handle(idle, decoder)) return
                continue
            }

            if (eofPending) {
                if (!queue.isEmpty) {
                    // The pacer is still presenting the tail; stay on the
                    // command queue while it drains.
                    val c = commands.poll(20, TimeUnit.MILLISECONDS) ?: continue
                    if (!handle(c, decoder)) return
                    continue
                }
                // The file is over when BOTH streams are, whether the next
                // thing is a lap or the end: a short clip over a long track
                // still has sound to play, and a track that ran out first --
                // or a device in the middle of an outage -- has nothing left
                // to say about when the lap ends.
                if (audioPipeline?.hasSoundLeft == true) {
                    val c = commands.poll(20, TimeUnit.MILLISECONDS) ?: continue
                    if (!handle(c, decoder)) return
                    continue
                }
                eofPending = false
                if (!lapTurns() && upcoming == null && switching == null) {
                    enterEnded()
                    continue
                }
                when (awaitLapPlayedOut(decoder)) {
                    LapWait.CLOSE -> return
                    LapWait.LEFT_PLAYING -> {
                        // A pause stopped the lap where it stood; the
                        // decoder is still at the end of the stream, so
                        // the EOF stands and whatever resumes play finds
                        // it here.
                        eofPending = true
                        continue
                    }
                    LapWait.SUPERSEDED -> {
                        // A seek landed while we waited: it repositioned
                        // the decoder and voided the EOF on its way past.
                        // Restoring the EOF here put it back on a decoder
                        // that now sat wherever the user had asked, so the
                        // picture stood on the landing frame until the
                        // clock walked the rest of the lap out and wrapped
                        // -- the seek honoured by the clock and by the
                        // sound, and thrown away by the picture.
                        continue
                    }
                    LapWait.PLAYED_OUT -> {}
                }
                // The wait above spans the whole tail of the lap, seconds of it
                // on an ordinary file, and [loop] is written from the consumer's
                // thread. Asked again rather than once at the top, so a repeat
                // button pressed off during those seconds gets the end it asked
                // for instead of one more turn.
                // And not one more turn either for a file that is being left.
                if (switching == null && lapTurns()) {
                    restartLap(decoder, resume = true)
                    continue
                }
                if (goOnOrEnd()) return
                continue
            }

            if (!queue.hasRoom) {
                // Inventory full; room appears as the pacer publishes.
                val c = commands.poll(20, TimeUnit.MILLISECONDS) ?: continue
                if (!handle(c, decoder)) return
                continue
            }

            val frame = decoder.nextFrame(convert = false)
            if (frame != null) noteCaptions(decoder, frame.ptsNanos)
            foundLonger(decoder.durationNanos())
            if (frame == null) {
                // Some sources (animated webp) cannot report a duration
                // until a full lap has been decoded; surface it once known.
                if (durationNanos == null) durationNanos = decoder.durationNanos()
                eofPending = true
                continue
            }
            val periodNanos = if (decodedBeforePts == Long.MIN_VALUE) 0L else frame.ptsNanos - decodedBeforePts
            decodedBeforePts = frame.ptsNanos
            if (rejoinFloorPts != Long.MIN_VALUE) {
                // Behind the picture already on screen: see [rejoinClock].
                if (frame.ptsNanos <= rejoinFloorPts) continue
                rejoinFloorPts = Long.MIN_VALUE
            }

            val lateNanos = -clock.nanosUntilDue(frame.ptsNanos)
            if (lateNanos > CHASE_DROP_NANOS && !clockSettling()) {
                // Catch-up run (the clock jumped past this frame -- a loop
                // wrap, an audio re-anchor). Converting frames the policy
                // would drop costs several times their bare decode; one
                // converted guard per interval keeps the run reading as
                // motion. The guard ships forced so the pacer does not
                // re-judge -- deciding twice double-drops.
                if (!shouldPublishLateFrame(lateNanos, System.nanoTime() - lastPublishWallNanos)) continue
                enqueue(decoder, frame, forced = true)
                continue
            }
            // A machine that cannot make every picture makes the ones that
            // still land in their own time, and leaves out the rest before
            // paying for them. Shown late instead, each one puts the next
            // further behind, up to the catch-up above, where most of what is
            // converted is thrown away for being late: a 4K60 file on a GPU
            // that needs 28 ms a picture showed six a second, a third of a
            // second behind. The same wall-time guard keeps a picture coming
            // where even this is too much.
            if (!landsInTime(lateNanos, pictureCostNanos, rate, periodNanos) && !clockSettling() &&
                System.nanoTime() - lastPublishWallNanos < CHASE_PUBLISH_INTERVAL_NANOS
            ) {
                continue
            }
            enqueue(decoder, frame, forced = false)
        }
    }

    /**
     * Takes [length] where the file turned out longer than was said at its open:
     * one whose times start over states the length of a single stretch, and in a
     * stream that is only known once it was read.
     */
    private fun foundLonger(length: Long?) {
        if (length != null && length > (durationNanos ?: length)) durationNanos = length
    }

    /**
     * Whether the end of this file is the start of another lap of it. A
     * forward-only stream cannot be turned, and neither can a lap nothing came
     * of: the next one has nothing to come of either, and turning it costs a
     * demuxer restart for a source that cannot seek, over and over.
     */
    private fun lapTurns(): Boolean = loop && seekable && lapProducedFrames

    // What the last [parkPictures] told the decoder. Owned by the decode thread.
    private var picturesParked = false

    /**
     * On a forward-only stream, keeps only the newest pictures while time runs
     * on with nobody taking them: the lane holds from its latest keyframe on,
     * and the rejoin starts there. Not while paused, where the sound stops too
     * and both have to pick up where they stood.
     */
    private fun parkPictures(decoder: FrameSource) {
        val parked = !presenting && state is State.Playing
        if (parked == picturesParked) return
        picturesParked = parked
        (decoder as? VideoDecoder)?.parkLane(parked)
    }

    private fun noteHardware(decoder: FrameSource) {
        val now = decoder.hardwareActive()
        if (hardwareActive != now) hardwareActive = now
    }

    /** Converts the decoder's current frame into a queue cell. */
    private fun enqueue(decoder: FrameSource, raw: VideoDecoder.RgbaFrame, forced: Boolean) {
        // Whether the GPU took this stream is only knowable once a frame has
        // come back from it, and the open-time reading is the request. A
        // stream can leave the GPU and come back, so it is asked per frame.
        noteHardware(decoder)
        // The seek path commits a preview and a landing back to back; at
        // depth 1 the landing must wait out the pacer's pop of the
        // preview (forced frames pop within microseconds). Normal fill
        // checks hasRoom before decoding and never waits here.
        while (true) {
            val tick = queue.changeTick()
            if (queue.hasRoom) break
            if (queue.isClosed) return
            queue.awaitChange(tick, PACE_RECHECK_NANOS)
        }
        val cell = queue.writeCell()
        // A reader that takes planes gets the picture as it was decoded where
        // the picture allows it. Only the library's own decoder knows how.
        val keeper = if (planesWanted) decoder as? VideoDecoder else null
        val planeBytes = keeper?.planeBytesOfLast() ?: 0
        val bytes = if (planeBytes > 0) planeBytes else raw.width * raw.height * 4
        if (cell.rgba.size != bytes) cell.rgba = ByteArray(bytes)
        val started = System.nanoTime()
        val converted = try {
            if (keeper != null && planeBytes > 0) keeper.convertLastToPlanes(cell.rgba) else decoder.convertLast(cell.rgba)
        } catch (_: LostPictureException) {
            // The device never finished decoding this picture, so there is no
            // picture to commit. Nothing is: the screen keeps the frame it has
            // and the next decode takes it, which is what a dropped late frame
            // already does here. A seek landing that loses its own frame
            // therefore publishes nothing instead of failing the player, and
            // the position it announced still stands.
            //
            // The decoder has already decided whether to carry on with the
            // device or move the session to the CPU. Asked again here rather
            // than left to the next frame, because this one may be the last:
            // a file ending on a lost picture would otherwise go on reporting
            // hardware decode that is no longer running.
            noteHardware(decoder)
            return
        }
        pictureCostNanos += (System.nanoTime() - started - pictureCostNanos) / 4
        // On a size mismatch convertLast falls back to its internal reused
        // buffer, which must never be enqueued, since the next decode would
        // overwrite it. The pre-sizing above keeps RGBA out of this branch.
        // What reaches it is a picture promised in planes that had to become
        // RGBA after all, once for each shape the decoder was wrong about.
        if (converted.rgba !== cell.rgba) cell.rgba = converted.rgba.copyOf()
        cell.planes = if (planeBytes > 0) keeper?.planesOfLastConversion() else null
        cell.width = converted.width
        cell.height = converted.height
        cell.ptsNanos = converted.ptsNanos
        // Set here rather than on the way in, because what the flag answers is
        // whether this lap has a picture to show: a lap whose frames were all
        // lost on the way back from the device has produced nothing, and
        // turning it costs a demuxer restart for a lap that will produce
        // nothing again.
        lapProducedFrames = true
        queue.commit(forced)
    }

    /**
     * The audio thread anchors the clock from its own seek handling, and
     * it reads commands only between blocking writes -- after a seek
     * burst it can owe dozens of anchors while the clock still reads a
     * pre-seek position. Lateness computed against that reading is
     * fiction: a backward burst looks like a multi-second forward chase
     * and burns the decoder past the real position (the picture then
     * stands until the clock walks there). While seeks are owed, the
     * fill must not chase and the pacer must not drop.
     *
     * A dead pipeline owes nothing, whatever its counter says: it zeroes
     * that counter on its way out and can be handed a seek afterwards that
     * nobody will ever perform. [ownsClock] carries that case.
     */
    private fun clockSettling(): Boolean =
        !ownsClock && (audioPipeline?.pendingSeeks?.get() ?: 0) > 0

    private fun handle(cmd: Command, decoder: FrameSource?): Boolean = when (cmd) {
        Command.Close -> false
        Command.RoomFreed, Command.SoundEnded -> true
        Command.Pause -> {
            // A pause the consumer asked for is theirs from here: it must
            // outlive the picture being wanted again.
            pausedByUnwatch = false
            if (holding) pausedInHold = true else pauseNow()
            true
        }
        Command.StepForward -> {
            performStepForward(decoder)
            true
        }
        // A stream that reads forward only cannot go back: nothing to do.
        Command.StepBackward -> if (!seekable) true else performStepBackward(decoder)
        Command.Resume -> {
            pausedInHold = false
            resumeNow(decoder)
            true
        }
        is Command.SetPresenting -> applyPresenting(cmd.presenting, decoder)
        Command.Revive -> if (presentingSaid || visibilityReported) true else applyPresenting(true, decoder)
        is Command.ReportVisible -> when {
            // Asked again here, because the application's word can have
            // arrived between the report's own check and its turn in the queue.
            presentingSaid || frameless -> true
            cmd.visible == null -> {
                // Handed back to the mailbox with a clean slate, so what the
                // notice counts starts now rather than at whatever the reads
                // left behind while the report stood. A mailbox never read
                // stays never read: the notice leaves such a player alone,
                // and a surface that left before its first take is no reason
                // to change that.
                if (lastAcquireNanos != 0L) lastAcquireNanos = System.nanoTime()
                unreadPublishes = 0
                true
            }
            else -> applyPresenting(cmd.visible, decoder)
        }
        is Command.SetSource -> {
            // Opened from here and made at the top of the loop. This handler
            // is also reached from inside a seek landing and from the wait at
            // the end of a lap, and both hold a decoder mid-flight: the top of
            // the loop is the one place where nothing is in the air.
            applySwitch(cmd.input)
            true
        }
        is Command.SetNext -> {
            applyNext(cmd.input)
            true
        }
        Command.NextReady -> {
            noteNextReady()
            true
        }
        is Command.NextTakenBack -> {
            noteTakenBack(cmd.going, cmd.fate)
            true
        }
        is Command.SourceAdvanced -> {
            // Not when a press that came first has asked and published it.
            if (advanceIsNews()) upcoming?.takeIf { nextOffered && it.ready.join().sound === cmd.sound }?.let(::advanceTo)
            true
        }
        is Command.SetRate -> {
            rate = cmd.rate
            if (ownsClock) {
                // By what the clock IS, not by what put it there. Owning it
                // does not mean it is a wall clock: an audio side that died
                // mid-file hands its own AudioClock over, detached onto wall
                // time, and [ownsClock] flips to true above it. Cast to
                // PlaybackClock alone, that was a silent no-op -- the other
                // arm would have refused too, since a dead pipeline drops
                // every command -- while [rate] went on reporting the new
                // value. The speed shown was one the file was not playing at,
                // for good, and no later call could mend it.
                when (val running = clock) {
                    is PlaybackClock -> running.setRate(cmd.rate.toDouble())
                    is AudioClock -> running.setTempo(cmd.rate.toDouble())
                    // A consumer's own clock owns its time, as setRate says.
                    else -> {}
                }
            } else {
                audioPipeline?.setTempo(cmd.rate.toDouble())
            }
            true
        }
        is Command.SelectSubtitles -> {
            applySubtitleSelection(cmd.id, decoder)
            true
        }
        is Command.Seek -> if (!seekable) true else handleSeek(cmd.ptsNanos, cmd.exact, decoder)
        is Command.SeekBy -> if (!seekable) true else {
            // The clock is the playhead, except where it still stands at an
            // anchor from before a seek: while a landing runs, and until the
            // sound side has performed what it was sent. The intent is the
            // truth then, and it is what a burst of presses adds up on.
            //
            // Neither the last target nor the last picture will do for it. The
            // first is where the playhead WAS, minutes ago for someone who then
            // listened, and the second stands still in a stretch with sound
            // alone, behind a hidden window, and for a player with no picture.
            val base = if (seekInFlight || clockSettling()) intendedPositionNanos else clock.mediaNanos()
            handleSeek((base + cmd.deltaNanos).coerceAtLeast(0), cmd.exact, decoder)
        }
    }

    // Whether anyone is taking the picture. Written on the decode thread,
    // read by the pacer, so both sides stop together.
    @Volatile
    private var presenting = true

    // Whether the consumer has ever said, in so many words, whether it is
    // watching. Once it has, the automatic notice steps aside for good: a
    // player told to stop presenting must not be revived by the very polling
    // its consumer does for some other reason, and one told to present must
    // not be stood down behind that instruction's back.
    @Volatile
    private var presentingSaid = false

    // Whether a report from whatever draws the picture stands. While it does,
    // the mailbox says nothing either way. See [reportVisible].
    @Volatile
    private var visibilityReported = false

    // When the mailbox was last read, and zero while it never has been. A
    // player nobody has EVER read frames from is not one that stopped being
    // watched -- it may be feeding something that is not a screen -- so the
    // automatic notice only ever applies after the first read.
    @Volatile
    private var lastAcquireNanos = 0L

    // Frames published into the mailbox since it was last read.
    //
    // Silence on its own is not the signal, and reading it as one was wrong in
    // the ordinary direction: a player legitimately producing nothing --
    // waiting a lap out, standing at the end -- would be called unwatched for
    // a consumer that merely had nothing to collect. What says nobody is
    // looking is pictures made and not taken. Written by the pacer, cleared by
    // whoever reads; a lost increment only delays the notice by a frame.
    @Volatile
    private var unreadPublishes = 0

    // Whether the pause standing now was this player's own doing. Only one it
    // imposed may be lifted when the picture is wanted again; a pause the
    // consumer asked for outlives being looked at.
    private var pausedByUnwatch = false

    // Where the last landing put the picture, -1 when it landed on nothing
    // (a seek past the end of the footage). Owned by the decode thread.
    private var landedPts = -1L

    // The picture on screen when [rejoinClock] jumped the decoder, and
    // Long.MIN_VALUE otherwise. Frames at or before it are behind what the
    // viewer already sees, so the fill loop drops them unshown. Anything that
    // repositions the decoder on purpose clears it. Owned by the decode thread.
    private var rejoinFloorPts = Long.MIN_VALUE

    // The file a [setSource] asked for, while it opens. Owned by the decode
    // thread; a close reads it.
    @Volatile
    private var switching: NextSource? = null

    // What had broken a sound side that is gone, once another file plays on
    // without it. Owned by the decode thread.
    private var failureLeft: Throwable? = null

    // Files asked for so far, and which of them [sourceFailure] is about. Owned
    // by the decode thread.
    private var filesAsked = 0
    private var failureOrder = 0

    // Files let go of that the sound side has not answered for yet.
    private val takenBack = CopyOnWriteArrayList<NextSource>()

    // The file to go on to and whether the sound side has it, the one a switch
    // asked for since makes stale, and the end that has been reached with one
    // waiting. Owned by the decode thread; a close reads the first.
    @Volatile
    private var upcoming: NextSource? = null
    private var nextOffered = false
    private var staleNext: NextSource? = null
    private var goToNext = false

    // The file is over and the next one still opens, and whether a pause was
    // pressed meanwhile. Owned by the decode thread.
    private var holding = false
    private var heldFromEnd = false
    private var pausedInHold = false

    // The picture stopped being taken with no file running to decide about, so
    // what [WhenUnwatched] makes of it is asked when one does.
    private var unwatchedUndecided = false

    // See [settlePausedPastEnd]. Owned by the decode thread.
    private var pausedPastEnd = false

    // How many files the sound side has gone on into, as far as this side has
    // published. A press goes out with it, so one meant for the file that has
    // just ended is not performed on the one after.
    @Volatile
    private var advancesSeen = 0

    // Inputs a switch moved off. Read from the caller of closeAsync too.
    private val released = CopyOnWriteArrayList<ResolvedInput>()

    // Started last, after every field the thread it starts can reach. Kotlin
    // runs initializers in declaration order, so a thread started higher up
    // reads the JVM default of everything below it: [presenting] defaults to
    // false where it means true, which stands the decode loop and the pacer
    // down until the constructor's own write lands. Both pipelines were bitten
    // by this and moved their threads last; the player kept its at the top.
    private val thread = Thread(::run, "skinema-decode").apply {
        isDaemon = true
        start()
    }

    private fun handleSeek(targetNanos: Long, exact: Boolean, decoder: FrameSource?, preview: Boolean = true): Boolean {
        // Reaching the end stops the clock; a seek is what revives the player
        // from there, so it starts the clock again. Without this the landing
        // publishes its frame, the state says Playing, and nothing moves ever
        // again -- a stopped clock makes no frame due. A step backward pauses
        // again on its own after landing, so this does not fight it.
        // Holding at the end for the next file is the same stop.
        val stopped = state is State.Ended || holding
        holding = false
        pausedPastEnd = false
        if (stopped) {
            clock.resume()
            // Paused when a seek past the end took it there, and not since.
            audioPipeline?.resume()
        }
        seekInFlight = true
        intendedPositionNanos = targetNanos
        audioPipeline?.seek(targetNanos, advancesSeen)
        subtitlePipeline?.seek(targetNanos)
        landedPts = -1L
        val keepRunning = if (decoder != null) {
            performSeek(decoder, targetNanos, exact, preview)
        } else {
            // Frameless (audio-only): no landing to wait for, and nobody else
            // to move a clock the sound does not master.
            seekInFlight = false
            pausedPastEnd = state is State.Paused
            if (ownsClock) clock.seek(durationNanos?.let { minOf(targetNanos, it) } ?: targetNanos)
            if (stopped) {
                publishState(State.Playing)
                offerNext()
            }
            true
        }
        // Sound stays frozen at the anchor until the landing is done;
        // released here even when the landing ended the stream.
        audioPipeline?.videoLanded(landedPts)
        applyHeldPause()
        decideUnwatched()
        return keepRunning
    }

    private enum class LapWait { PLAYED_OUT, SUPERSEDED, LEFT_PLAYING, CLOSE }

    /**
     * When this lap's own time is up: the moment the last frame published
     * stops being shown, never later than the file's declared duration.
     *
     * The duration alone was the answer, and it is the wrong one whenever the
     * file's sound outlives its picture. By the time this runs the sound is
     * finished either way -- the EOF path holds the lap open for it first --
     * so what is left to wait out is the picture's own tail. Measured on two
     * seconds of picture under six of sound, played silently: the lap took
     * 6002 ms and the last frame stood on screen for 4110 of them, every lap.
     *
     * The bound stays because the lap must not close on a file that decodes
     * faster than it plays: a single frame, a truncated stream, a still. A
     * gap is only known once two frames have been published, and until then
     * the duration is all there is.
     *
     * Null is a lap with no end to wait for: a source that declares no duration
     * turns as soon as its frames are out. Going on to another file it still
     * owes the last of them its time, and the gap is what says how long.
     */
    private fun lapEndNanos(): Long? {
        val declared = durationNanos ?: if (lapTurns()) return null else Long.MAX_VALUE
        val gap = lastPublishGapNanos
        if (gap <= 0) return declared.takeIf { it != Long.MAX_VALUE }
        return minOf(declared, lastPublishedPts + gap)
    }

    /**
     * Holds the wrap until the lap has actually been watched.
     *
     * An empty queue means the last frame was PUBLISHED, not that its display
     * time has passed. A file short enough to decode faster than it plays --
     * a single frame, a truncated stream, a still handed to the player -- ran
     * its whole lap between two clock readings, so the decode thread looped on
     * itself at full speed and burned a core on content nothing was watching.
     * The lap is over when the file's own time is up.
     */
    private fun awaitLapPlayedOut(decoder: FrameSource): LapWait {
        val end = lapEndNanos() ?: return LapWait.PLAYED_OUT
        while (state is State.Playing && clock.mediaNanos() < end) {
            val cmd = commands.poll(20, TimeUnit.MILLISECONDS) ?: continue
            val seeked = cmd is Command.Seek || cmd is Command.SeekBy
            if (!handle(cmd, decoder)) return LapWait.CLOSE
            // Another file was asked for, so this one's tail is nobody's
            // interest any more. Reported as a supersede for the same reason a
            // seek is: the wrap must not go through, and the caller's own check
            // takes it from there.
            //
            // Asked here rather than in the loop's own condition, which is
            // where it went first and where it is unreachable: the flag is set
            // by a command, commands are read by the poll above, and this line
            // stands between that poll and the next turn of the loop.
            if (switchIsReady()) return LapWait.SUPERSEDED
            // A seek that landed while we waited has already put the decoder
            // and the clock where the user asked. Wrapping on top of it would
            // throw that away and restart the lap from zero, so the wrap is
            // off: the wrap has not repositioned anything yet, so there is
            // nothing to preserve by going through with it.
            if (seeked) return LapWait.SUPERSEDED
            // A pause (or a step, which pauses) stops the lap where it is.
            // Wrapping on top of that rewound the decoder to zero, restarted
            // the sound and took the clock off pause -- a paused player whose
            // position walked on and whose picture no longer matched it.
            if (state !is State.Playing) return LapWait.LEFT_PLAYING
        }
        return if (state is State.Playing) LapWait.PLAYED_OUT else LapWait.LEFT_PLAYING
    }

    /**
     * Seek landing. The demuxer lands on the keyframe at-or-before the
     * target; an exact seek then decodes (and drops) forward until the
     * target is reached, an inexact one takes the keyframe as the
     * destination. Either way the first frame out publishes immediately:
     * for inexact it IS the landing, for exact it is a preview the run
     * then refines -- the screen answers the press in milliseconds while
     * a sparse-keyframe run costs its seconds in the background. A preview
     * farther from the target than the picture on screen is left out: see
     * [nearerThanShown].
     *
     * The decode-forward run can span seconds of footage, so newer seeks
     * queued meanwhile supersede the landing in progress -- rapid presses
     * cost one landing at the final target, not a landing each. Returns
     * false when a Close arrived mid-landing.
     */
    private fun performSeek(decoder: FrameSource, targetNanos: Long, exact: Boolean, preview: Boolean = true): Boolean {
        // Whatever inventory was decoded toward the old position is stale;
        // the landing must be the next thing on screen. Repositioning the
        // decoder also voids a pending EOF.
        queue.clear()
        eofPending = false
        rejoinFloorPts = Long.MIN_VALUE
        // Remember what to return to (Playing/Paused/Ended) and advertise
        // the landing so a consumer can show a loading affordance.
        stateBeforeSeek.compareAndSet(null, state.takeIf { it != State.Seeking } ?: State.Playing)
        publishState(State.Seeking)
        var target = targetNanos
        var exactMode = exact
        var previewing = preview
        decoder.seekTo(target)
        val debugStart = if (DEBUG_SEEK) System.nanoTime() else 0L
        var dropped = 0
        var atKeyframe = true
        var previewedPts = Long.MIN_VALUE
        var landedFromKeyframe = Long.MIN_VALUE
        while (true) {
            // Room tokens carry no payload and must not hide a queued
            // seek behind them.
            if (closing) return false
            while (true) {
                when (commands.peek()) {
                    Command.RoomFreed -> commands.poll()
                    Command.NextReady -> {
                        commands.poll()
                        noteNextReady()
                    }
                    else -> break
                }
            }
            val next = commands.peek()
            val superseded = when (next) {
                is Command.Seek -> next.ptsNanos
                is Command.SeekBy -> (intendedPositionNanos + next.deltaNanos).coerceAtLeast(0)
                Command.Close -> return false
                else -> null
            }
            if (superseded != null) {
                commands.poll()
                target = superseded
                exactMode = when (next) {
                    is Command.Seek -> next.exact
                    is Command.SeekBy -> next.exact
                    else -> exactMode
                }
                intendedPositionNanos = target
                audioPipeline?.seek(target)
                subtitlePipeline?.seek(target)
                decoder.seekTo(target)
                dropped = 0
                atKeyframe = true
                // The superseding press is a user seek; it gets its preview
                // even when the step landing it replaced suppressed one.
                previewing = true
                landedFromKeyframe = Long.MIN_VALUE
                continue
            }
            // Bare decode while dropping: converting frames that are thrown
            // away costs several times the decode itself.
            val f = decoder.nextFrame(convert = false)
            if (f != null) noteCaptions(decoder, f.ptsNanos)
            if (DEBUG_SEEK && f != null) {
                if (landedFromKeyframe == Long.MIN_VALUE) landedFromKeyframe = f.ptsNanos
                dropped++
            }
            if (f == null) {
                // The end of the VIDEO stream, which is not the end of the
                // file: a clip laid over a longer track still has sound to
                // play. Ending here dropped the rest of that track and
                // snapped the picture back to the first frame, from an
                // ordinary drag of the timeline into the audio-only tail.
                // Hand it to the EOF path -- the one place that knows a file
                // is over when BOTH streams are.
                //
                // A looping player used to take a shortcut here and wrap the
                // picture on the spot, which is the same mistake read the
                // other way round: the sound was never told, so it played on
                // from the target while frames arrived at pts zero and the
                // chase threw every one of them away. Measured on a 2s
                // picture under a 6s track: the screen stood still for two
                // seconds, until the sound reached its own end. mpv, ffplay,
                // VLC and Media3 all agree on the rule this now follows --
                // the last picture stays up, the sound plays out, and the lap
                // turns when the FILE ends.
                // With nothing left anywhere, the timeline still has to move to
                // where the press asked. It used to be left where the press came
                // FROM: neither side sets it in this case -- the video branch
                // does not touch the clock, the audio side's crop returns
                // nothing and it detaches to wall time without one, and
                // finishLanding only lands a pts of zero or more. The EOF path
                // below then waits out awaitLapPlayedOut against that stale
                // reading, at wall speed.
                //
                // Measured on a looping 6 s file seeked past its end from 0.7 s:
                // the picture stood still for 5.3 s with the position crawling
                // up to 5989 ms and the state reporting Playing the whole way.
                // On an hour-long background that is most of an hour.
                //
                // This changes none of the rules above -- the picture stays up,
                // and where there is sound left the audio side still owns the
                // clock and is left alone. It only stops the lap being replayed
                // in real time before it is allowed to turn.
                if (audioPipeline?.hasSoundLeft != true) {
                    durationNanos?.let { clock.seek(minOf(targetNanos, it)) }
                }
                finishSeek(State.Playing)
                eofPending = true
                // Only the Playing arm of the decode loop ever consumes that
                // flag, and finishSeek restores whatever ran before the burst
                // -- so on a PAUSED player the seek went nowhere at all: the
                // queue was cleared, no landing replaced it, and the position
                // still read where the press had left from. With nothing left
                // to play it is settled here instead, or as soon as the sound
                // side has said whether there is.
                pausedPastEnd = state !is State.Playing
                settlePausedPastEnd(decoder)
                return true
            }
            if (!exactMode) {
                // The keyframe is the destination: re-anchor everything to
                // where the stream actually starts, sound included --
                // leaving the audio at the requested target would play it
                // up to a keyframe interval ahead of the picture.
                if (ownsClock) clock.seek(f.ptsNanos)
                landedPts = f.ptsNanos
                intendedPositionNanos = f.ptsNanos
                audioPipeline?.seek(f.ptsNanos)
                subtitlePipeline?.seek(f.ptsNanos)
                enqueue(decoder, f, forced = true)
                if (DEBUG_SEEK) {
                    val ms = (System.nanoTime() - debugStart) / 1_000_000
                    System.err.println(
                        "[seek] target=${target / 1_000_000}ms landed=${f.ptsNanos / 1_000_000}ms (keyframe) in ${ms}ms",
                    )
                }
                finishSeek(State.Playing)
                return true
            }
            if (f.ptsNanos >= target) {
                if (ownsClock) clock.seek(f.ptsNanos)
                landedPts = f.ptsNanos
                // Forced: the pacer publishes the landing immediately, even
                // while the player resolves back to Paused.
                enqueue(decoder, f, forced = true)
                if (DEBUG_SEEK) {
                    val ms = (System.nanoTime() - debugStart) / 1_000_000
                    val kfGapMs = (target - landedFromKeyframe) / 1_000_000
                    System.err.println(
                        "[seek] target=${target / 1_000_000}ms keyframeGap=${kfGapMs}ms decoded=$dropped frames in ${ms}ms",
                    )
                }
                finishSeek(State.Playing)
                return true
            }
            if (atKeyframe) {
                // Preview: show the keyframe while the run decodes toward
                // the exact target. A superseding burst within one keyframe
                // interval re-sees the same frame -- skip the re-convert.
                atKeyframe = false
                if (previewing && f.ptsNanos != previewedPts && nearerThanShown(f.ptsNanos, target)) {
                    previewedPts = f.ptsNanos
                    enqueue(decoder, f, forced = true)
                }
            }
        }
    }

    /**
     * Whether a preview at [ptsNanos] brings the screen closer to [target]. On a
     * press near what is already shown the keyframe is the farther of the two,
     * and showing it is a jump back and forth in answer to a small step.
     */
    private fun nearerThanShown(ptsNanos: Long, target: Long): Boolean =
        buffer == null || abs(target - ptsNanos) < abs(target - lastPublishedPts)

    private fun resumeNow(decoder: FrameSource?) {
        if (state !is State.Paused) return
        pausedPastEnd = false
        // The sink's buffered tail keeps sounding (and advancing the device
        // clock) for a beat after a pause lands; resuming re-anchors sound to
        // the frame actually on screen, sample-precise. Frameless players have
        // no frame to anchor to and just resume.
        // Not on a forward-only stream: its sound cannot go back to the frame,
        // and a re-anchor there drops what the line held and steps the clock on.
        if (audioPipeline != null && decoder != null && seekable) {
            val at = clock.mediaNanos()
            // Until the sound has performed it this is where the player is.
            intendedPositionNanos = at
            audioPipeline.seek(at)
            audioPipeline.videoLanded(at)
        }
        audioPipeline?.resume()
        // With sound alone the line is what a pause stops and a resume starts,
        // and the audio thread moves the clock with it. Moved from here as well,
        // a resume close behind its pause started the count again before the line
        // had stopped, and what it played in between was heard and not counted.
        if (ownsClock || decoder != null) clock.resume()
        publishState(State.Playing)
        pausedByUnwatch = false
    }

    /**
     * Takes the player in or out of being watched. Returns false when a Close
     * arrived inside the landing the return can run -- the same contract every
     * other handler keeps, and dropping it would swallow the Close.
     */
    private fun applyPresenting(now: Boolean, decoder: FrameSource?): Boolean {
        if (now == presenting) return true
        if (!now) {
            presenting = false
            // What stopping costs the timeline is the policy's to say. That the
            // pictures stop is not a policy, it is the point.
            freezeUnwatched()
            unwatchedUndecided = holding || state is State.Ended
            return true
        }
        unwatchedUndecided = false
        unreadPublishes = 0
        if (pausedByUnwatch) {
            presenting = true
            resumeNow(decoder)
            return true
        }
        // Time ran on, coming back: the file went on without the viewer while
        // the decoder stood where it was left, so the gap between them is
        // exactly what nobody watched. Rejoined before the pacer is let go,
        // or it would publish a frame from before the gap in between.
        val keepRunning = if (decoder != null) rejoinClock(decoder) else true
        presenting = true
        return keepRunning
    }

    /** Pauses a player nobody watches, where [WhenUnwatched] says its time stops with the picture. */
    private fun freezeUnwatched() {
        val freeze = when (unwatched) {
            WhenUnwatched.Freeze -> true
            WhenUnwatched.KeepTime -> false
            WhenUnwatched.FollowSound -> !audible
        }
        if (freeze && state is State.Playing) {
            pausedByUnwatch = true
            pauseNow()
        }
    }

    /**
     * Whether anyone can hear this player: sound going out through a device,
     * at a volume above zero, with some of the track still left to play.
     */
    private val audible: Boolean
        get() {
            val pipe = audioPipeline ?: return false
            return audioDeviceOpened && pipe.alive && pipe.hasSoundLeft && pipe.volume > 0f
        }

    /**
     * Brings the picture back to a clock that ran on without it, and leaves
     * the sound where it is.
     *
     * It used to be a seek, an inexact one to skip the gap, and a seek moves
     * everything: the sound was cropped back to the keyframe the picture
     * landed on. On a file with keyframes seconds apart, someone who had gone
     * on listening heard those seconds again the moment the window came back.
     *
     * So only the decoder moves. It jumps to the keyframe at or before the
     * clock and the fill loop decodes forward from there, and the frames
     * behind the clock are the catch-up run that loop already handles: dropped
     * without being converted, one published now and then so the catch-up
     * reads as motion. Decoding the whole gap would spend on pictures that are
     * already too late to show, which is the cost this mechanism exists to
     * stop. The clock is not touched and no landing is announced, so nothing
     * on the sound's side waits for one.
     *
     * Only when the gap is worth a jump. The keyframe can be further back than
     * the picture on screen: after a short absence on a file with keyframes
     * ten seconds apart, the jump went back up to ten seconds and the catch-up
     * then decoded all of it again. Within [REJOIN_DECODE_NANOS] the decoder
     * just carries on from where it stood, and when it does jump, nothing it
     * decodes at or before the picture already on screen is shown, so the
     * picture never steps back.
     *
     * Where the gap is measured to matters as much. A seek made while nobody
     * watched lands its picture at once but leaves the sound's half queued,
     * and until the audio thread performs it the clock still reads where it
     * was before the seek. The intended position is the truth then, and
     * reading the clock split the picture from the sound by the whole seek.
     *
     * A player paused while nobody watched has no clock running to catch up
     * with, so it gets its frame at the playhead the way a seek lands one,
     * the sound included: it is paused, so moving it plays nothing twice. One
     * that ended while nobody watched is left on the picture it had.
     *
     * Closed captions come off the frames, so their half-built row belongs to
     * wherever the decoder was, and it is dropped with the jump. A text or
     * bitmap track reads its own file against the clock and has nothing to
     * rejoin. Returns false when a Close arrived inside a paused landing.
     */
    private fun rejoinClock(decoder: FrameSource): Boolean {
        val at = if (clockSettling()) intendedPositionNanos else clock.mediaNanos()
        val shown = lastPublishedPts
        when (state) {
            State.Playing -> {}
            State.Paused -> {
                if (abs(at - shown) <= lastPublishGapNanos || !seekable) return true
                return handleSeek(at, exact = true, decoder, preview = false)
            }
            // A landing in flight lands on its own, and an ended or opening
            // player has nothing to catch up.
            else -> return true
        }
        // A forward-only stream kept only its newest pictures while nobody
        // watched, so it always starts again from a keyframe: what the decoder
        // had before the gap is gone.
        if (seekable && at - shown in 0..REJOIN_DECODE_NANOS) return true
        queue.clear()
        eofPending = false
        intendedPositionNanos = at
        rejoinFloorPts = shown
        decoder.seekTo(at)
        subtitlePipeline?.takeIf { it.track.id == SubtitleTrack.CLOSED_CAPTION_ID }?.seek(at)
        return true
    }

    /**
     * Settles a player that a seek took past the last picture while it was
     * paused: at the start of a new lap, or at the end.
     *
     * Asked again until the sound side has performed that seek. Until then it
     * cannot say whether the file has sound where the picture has run out, and
     * read before it answers the question went either way: the same press ended
     * the file or left it paused past its end, by which thread was quicker.
     *
     * With a file to go on to the end stands, and whatever resumes play goes on
     * from it.
     */
    private fun settlePausedPastEnd(decoder: FrameSource?) {
        if (!pausedPastEnd || soundOwesSeek()) return
        if (!loop && (upcoming != null || switching != null)) return
        pausedPastEnd = false
        if (if (decoder == null) !framelessLapDone() else audioPipeline?.hasSoundLeft == true) return
        eofPending = false
        if (!loop) {
            enterEnded()
            return
        }
        if (decoder == null) {
            intendedPositionNanos = 0L
            audioPipeline?.takeIf { it.alive }?.let {
                it.seek(0)
                it.videoLanded()
            }
            clock.seek(0)
            return
        }
        restartLap(decoder, resume = false)
        // The lap turned and nothing is going to fill it: only the Playing arm
        // of the decode loop decodes, and this player is paused. So the first
        // frame of the new lap is landed here, the way a paused start lands its
        // poster -- forced, so the pacer publishes it whatever the state says.
        // Without it the wrap moved the timeline to zero and left the picture on
        // whatever the press had jumped from, and the two disagreed until
        // something resumed.
        val first = decoder.nextFrame(convert = false)
        if (first == null) {
            eofPending = true
        } else {
            noteCaptions(decoder, first.ptsNanos)
            enqueue(decoder, first, forced = true)
            landedPts = first.ptsNanos
            anchorPausedAt(first.ptsNanos)
        }
    }

    /** Whether the sound side has still to perform a seek, whoever's the clock is. */
    private fun soundOwesSeek(): Boolean = audioPipeline?.let { it.alive && it.pendingSeeks.get() > 0 } == true

    /**
     * Turns the lap for a player whose time runs on while nobody watches.
     *
     * The fill loop turns a lap when the decoder runs out, and a decoder
     * nobody is reading stands still, so it never does. The sound plays to the
     * end of its track and stops there, the clock goes on at wall speed past
     * the end of the file, and a looping player in a hidden window went silent
     * with its state still reporting Playing.
     *
     * The end is read off the clock and the file's declared duration, the way
     * a frameless lap ends, and only once there is no sound left to play: a
     * track that outlasts the picture is still being listened to. A source
     * that declares no duration (a still, the first lap of an animated webp)
     * has no end to read, and its lap waits for the picture to come back.
     */
    private fun turnLapUnwatched(decoder: FrameSource) {
        val end = durationNanos ?: return
        if (audioPipeline?.hasSoundLeft == true) return
        if (clock.mediaNanos() < end) return
        eofPending = false
        when {
            switching == null && loop && seekable -> restartLap(decoder, resume = true)
            else -> goOnOrEnd()
        }
    }

    /**
     * Notices a mailbox that stopped being read.
     *
     * The consumer that says nothing is the ordinary one outside Compose: a
     * render loop of its own that takes a picture when its window draws and
     * simply stops when the window stops drawing, and nothing in that tells
     * the player. A window the platform keeps drawing while nobody can see it
     * (an unseen workspace under XWayland draws about once a second) keeps
     * reading often enough that this never fires. Whatever draws can tell
     * better and says so through [reportVisible], and a report stands this
     * notice down for as long as it stands.
     *
     * Three things have to hold, and each is a way of being wrong that was
     * tried. The mailbox must have been read at least once, or a player
     * feeding something that is not a screen would be stood down. Enough
     * pictures must have been PUBLISHED into it and not taken -- silence on
     * its own says nothing, because a player waiting a lap out or standing at
     * its end produces nothing to take, and a handful says little more,
     * because a slow file hands over a handful while an ordinary consumer
     * merely polls its position. And the silence has to have lasted, because
     * a burst of sixty frames is a chase, not a consumer leaving.
     */
    private fun noteUnwatched() {
        if (presentingSaid || visibilityReported || !presenting || frameless) return
        val last = lastAcquireNanos
        if (last == 0L) return
        if (unreadPublishes < UNREAD_PUBLISHES_BEFORE_UNWATCHED) return
        if (System.nanoTime() - last < UNWATCHED_AFTER_NANOS) return
        applyPresenting(false, null)
    }

    private fun pauseNow() {
        if (state is State.Playing) {
            audioPipeline?.pause()
            clock.pause()
            publishState(State.Paused)
        }
    }

    /**
     * Selection always spawns a fresh pipeline and lets the old one die
     * asynchronously (a joined close behind a blocking read would hitch
     * a frame). Subtitles own no device, so replacement IS the switch:
     * the newcomer publishes within a tick. Runs on the decode thread,
     * after [clock] resolved -- a selection queued before Playing just
     * waits its turn.
     */
    private fun applySubtitleSelection(id: Int?, decoder: FrameSource?) {
        val current = subtitlePipeline
        if (id == null) {
            if (current == null) return
            current.announceClose()
            subtitlePipeline = null
            // [activeSubtitleTrack] is null from this line. The leaving
            // pipeline's own clear says so too, but from its thread and a tick
            // later, and a consumer drawing its last overlay should hear it now.
            noteChange()
            return
        }
        if (current != null && !current.isDead && current.track.id == id) return
        val track = subtitleTracks.firstOrNull { it.id == id } ?: return
        // No libass, no text rendering: refuse like the audio switch
        // refuses an unopenable track. Bitmap tracks never need it.
        if (track.isText && !Ass.available) return
        current?.announceClose()
        val fresh = SubtitlePipeline(
            input = track.externalPath?.let { ResolvedInput.File(it) } ?: resolved.let { (it as? ResolvedInput.Apart)?.picture ?: it },
            clock = clock,
            track = track,
            storageSize = decoder?.videoSize(),
            onPublish = ::noteChange,
        )
        // Opening a track sets the canvas from the video's storage size, so
        // a size the consumer announced earlier has to be re-stated here --
        // for the first pipeline, which did not exist when it was announced,
        // and for every switch after, which would otherwise drop back to
        // storage resolution mid-playback.
        //
        // Published BEFORE the announcement is read, which is the order that
        // closes the gap rather than moves it. The consumer writes the size
        // and then looks for a pipeline to hand it to; reading first meant
        // both sides could look past each other -- this one takes the old
        // value, that one finds no pipeline yet, and the new size is lost
        // until something resizes the window. Publishing first leaves the
        // consumer somewhere to put it, and re-stating a value that already
        // arrived costs nothing.
        subtitlePipeline = fresh
        // The pipeline's own first publish can land before the line above, and
        // a consumer woken by it would read the track that is leaving.
        noteChange()
        if (announcedWidth > 0 && announcedHeight > 0) fresh.setCanvasSize(announcedWidth, announcedHeight)
    }

    /**
     * Takes the closed captions off the frame just decoded, if it carried any.
     *
     * Called at every site that decodes, playback and seek landings alike,
     * because cc_dec assembles a row out of a byte pair per frame: a landing
     * that dropped its captions would arrive with a half-built line and no way
     * to finish it. A reposition flushes that state on the other side.
     *
     * The FIRST payload is also what makes the track exist. There is no way to
     * know a file has captions without decoding one -- they are SEI, not a
     * stream -- so nothing is advertised until the bytes are in hand, and then
     * the track appears the way an animated webp's duration does.
     */
    private fun noteCaptions(decoder: FrameSource, ptsNanos: Long) {
        val bytes = decoder.captionBytes() ?: return
        if (!captionsSeen) {
            captionsSeen = true
            synchronized(subtitleTracksLock) { subtitleTracks = subtitleTracks + captionTrack }
        }
        subtitlePipeline?.takeIf { it.track.id == SubtitleTrack.CLOSED_CAPTION_ID }?.submitCaptions(bytes, ptsNanos)
    }

    /** Re-anchors time at a stepped frame while the player stays paused. */
    private fun anchorPausedAt(pts: Long) {
        intendedPositionNanos = pts
        if (ownsClock) {
            clock.seek(pts)
        } else if (seekable) {
            // A forward-only stream's sound is left where it stands: it cannot
            // be moved back to the frame, and a re-anchor would only drop what
            // the line held.
            audioPipeline?.seek(pts)
            audioPipeline?.videoLanded(pts)
        }
        subtitlePipeline?.seek(pts)
    }

    private fun performStepForward(decoder: FrameSource?) {
        if (decoder == null) return
        // Waiting for a file there is no frame to step to, and what is left of
        // the press is the pause.
        if (holding) pausedInHold = true
        pauseNow()
        if (state !is State.Paused) return
        val forcedPts = queue.forceHead()
        if (forcedPts == null) {
            // Nothing in inventory: decode exactly one. EOF keeps the
            // last frame on screen.
            val f = decoder.nextFrame(convert = false) ?: return
            noteCaptions(decoder, f.ptsNanos)
            enqueue(decoder, f, forced = true)
            anchorPausedAt(f.ptsNanos)
            return
        }
        // Wait out the pacer's pop: a rapid second step must not re-mark
        // the same head and lose a press.
        while (!queue.isClosed) {
            val tick = queue.changeTick()
            val head = queue.peekHead()
            if (head == null || !head.forced || head.ptsNanos != forcedPts) break
            queue.awaitChange(tick, PACE_RECHECK_NANOS)
        }
        anchorPausedAt(forcedPts)
    }

    private fun performStepBackward(decoder: FrameSource?): Boolean {
        if (decoder == null) return true
        pauseNow()
        val shown = lastPublishedPts
        if (shown <= 0) return true
        val cached = stepBackRun
        val cachedIdx = cached?.indexOf(shown) ?: -1
        val target: Long
        if (cachedIdx > 0) {
            target = cached!![cachedIdx - 1]
        } else {
            // Discovery pass: the predecessor's pts -- only knowable by
            // decoding from the keyframe toward the shown frame. Index 0
            // means the shown frame heads its run; the predecessor lives
            // behind the previous keyframe, rediscovered below.
            val run = mutableListOf<Long>()
            decoder.seekTo(shown)
            var f = decoder.nextFrame(convert = false)
            if (f != null && f.ptsNanos >= shown) {
                // The shown frame IS a keyframe, so the seek landed on it and
                // there is nothing before it in this run. Ask for the keyframe
                // strictly before instead -- in the source's own units. A
                // nanosecond earlier used to be the request, and every
                // container rounds that straight back onto the same frame, so
                // the run came out empty, the memo went unwritten and the step
                // republished the frame already on screen. Not just after a
                // scrub: a backstep could never cross a keyframe at all.
                decoder.seekBefore(shown)
                f = decoder.nextFrame(convert = false)
            }
            while (f != null && f.ptsNanos < shown) {
                run += f.ptsNanos
                f = decoder.nextFrame(convert = false)
            }
            if (run.isNotEmpty()) stepBackRun = run.toLongArray()
            // No predecessor (the shown frame is the first): the pass
            // still moved the demuxer, so land back on the shown frame.
            target = run.lastOrNull() ?: shown
        }
        // From Ended there is no prior state to restore and finishSeek
        // would resolve to Playing; a step always lands paused. The
        // landing skips the keyframe preview: for a one-frame step the
        // preview is a backward picture jump, not feedback.
        val fromEnded = state is State.Ended
        if (fromEnded) stateBeforeSeek.set(State.Paused)
        val keepRunning = handleSeek(target, exact = true, decoder, preview = false)
        when {
            state is State.Playing -> pauseNow()
            fromEnded && state is State.Paused -> {
                // The landing revived the audio thread; freeze it back.
                audioPipeline?.pause()
                clock.pause()
            }
        }
        // Wait out the pacer's publish, the way a forward step does. The
        // playhead a step measures from is [lastPublishedPts] -- the screen,
        // written by the pacer -- while handleSeek returns as soon as the
        // landing is QUEUED. A second press arriving in that window read the
        // pre-step value and computed the same target again, so a burst of
        // presses moved the picture one frame instead of one per press.
        // Bounded: a landing that was superseded or dropped must not park the
        // decode thread.
        val landed = landedPts
        if (landed >= 0) {
            val deadline = System.nanoTime() + STEP_PUBLISH_WAIT_NANOS
            while (!queue.isClosed && System.nanoTime() < deadline) {
                val tick = queue.changeTick()
                if (lastPublishedPts == landed || (queue.peekHead() == null && !publishing)) break
                queue.awaitChange(tick, PACE_RECHECK_NANOS)
            }
        }
        return keepRunning
    }

    /**
     * Puts every side back at the start of the file.
     *
     * The picture owns the lap, so it restarts both others -- including the
     * landing handshake, without which the sound stays muted from the second
     * lap on. Only a pipeline still on its feet: a seek into a dead one
     * raises a landing counter nobody will lower, and the video side then
     * treats every frame as still settling.
     */
    private fun restartLap(decoder: FrameSource, resume: Boolean) {
        lapProducedFrames = false
        rejoinFloorPts = Long.MIN_VALUE
        intendedPositionNanos = 0L
        decoder.seekTo(0)
        audioPipeline?.takeIf { it.alive }?.let {
            it.seek(0)
            it.videoLanded()
        }
        // The subtitle side used to learn about a lap only by noticing the
        // clock jump backward by more than a second, which a lap shorter than
        // that never does. Nothing goes visibly wrong today -- the demux
        // horizon is thirty seconds, so a short file is resident after one
        // lap and renders from what it already holds -- so this is here to
        // stop that being load-bearing, and its effect is deliberately not
        // asserted anywhere: there is nothing to assert while the resident
        // state covers it, and reaching in to count repositions would put a
        // seam on the player for a fact no consumer can see.
        subtitlePipeline?.seek(0)
        clock.seek(0)
        if (resume) clock.resume()
    }

    /**
     * Resolves [State.Seeking] back to the lifecycle.
     *
     * What a burst interrupted is what it returns to, so a paused player stays
     * paused on the frame it landed on. [landed] answers for one that was
     * playing, and outranks the restored pause when the landing ended the
     * stream -- there is nothing left there to be paused on.
     */
    private fun finishSeek(landed: State) {
        seekInFlight = false
        val prior = stateBeforeSeek.getAndSet(null)
        publishState(
            when {
                prior == State.Paused && landed != State.Ended -> State.Paused
                else -> landed
            },
        )
    }

    // -- Pacer thread ---------------------------------------------------------

    /**
     * The pacer's thread body, and the only thing standing between a throw in
     * [paceLoop] and a player that hangs.
     *
     * Every other thread here catches; this one did not, and it is not a
     * thread that cannot throw: it rebuilds the mailbox around every geometry
     * change (three full frames -- an allocation a 4K stream can lose), and
     * it reads the clock, which on a caller-supplied MediaClock or PcmSink is
     * the consumer's own code.
     *
     * What its death cost is the reason this exists. Nothing announced it:
     * the picture stopped, [state] went on reporting Playing, and the
     * position ran on under it -- so a consumer had no failure to fall back
     * from, and a player it then closed took the full join budget before
     * returning. Publishing the failure is what ends that, and it is what
     * keeps the decode thread out of trouble too: a Failed player takes none
     * of the presses that would have it wait for a free cell.
     *
     * Closing the queue is for the one thread that cannot be warned -- a
     * decode thread already inside that wait when the pacer dies. Its only
     * escape is a closed queue, and the queue is normally closed by that very
     * thread, in a teardown it is not going to reach.
     */
    private fun runPacer() {
        try {
            paceLoop()
        } catch (t: Throwable) {
            pacerFailure = t
            publishState(State.Failed(t))
            // The producer's waits ask only whether the queue is closed. It
            // is now, in the sense they are asking about: there is no
            // consumer left.
            queue.close()
            commands.put(Command.Close)
        }
    }

    /**
     * Owns presentation: waits out each queued frame's pts against the
     * clock and publishes it into the mailbox. Living on its own thread
     * is the point of the queue -- a stalled decode is no longer the
     * publisher, so whatever inventory exists keeps presenting through
     * the stall. Exits when the decode thread closes the queue.
     */
    private fun paceLoop() {
        var lastFlushes = queue.flushCount
        var lastClockReading = Long.MIN_VALUE
        var starveWarnedPts = Long.MIN_VALUE
        while (!queue.isClosed) {
            // The tick reads before the peek: a mutation in between makes
            // the next wait return immediately instead of sleeping stale.
            val tick = queue.changeTick()
            val head = queue.peekHead()
            if (head == null) {
                queue.awaitChange(tick, PACE_RECHECK_NANOS)
                continue
            }
            if (head.forced) {
                // Seek landings and chase guards: the decode side already
                // decided these publish, state gate and late policy aside.
                publishFromQueue()
                continue
            }
            if (state !is State.Playing || !presenting) {
                // Paused, a landing resolving, or nobody taking the picture:
                // hold the inventory. Forced frames publish above this, so a
                // seek still lands while unwatched and the picture is right
                // when it is wanted again.
                queue.awaitChange(tick, IDLE_RECHECK_NANOS)
                continue
            }

            val flushes = queue.flushCount
            if (flushes != lastFlushes) {
                lastFlushes = flushes
                lastClockReading = Long.MIN_VALUE
            }
            val clockNow = clock.mediaNanos()
            val regressed = lastClockReading != Long.MIN_VALUE &&
                clockNow < lastClockReading - CLOCK_NOISE_NANOS
            lastClockReading = clockNow
            if (regressed) {
                // The clock only jumps backward like this on a loop wrap (a
                // seek flushes the queue first, resetting the tracking
                // above): the queued tail belongs to the lap that just
                // ended -- show it now, not a lap later. The jump is judged
                // by direction, not magnitude: a sub-second lap wraps by
                // less than a second, so a fixed threshold stranded its
                // tail until the next lap reached those pts.
                while (true) {
                    val h = queue.peekHead() ?: break
                    if (h.forced || h.ptsNanos <= clockNow + CLOCK_NOISE_NANOS) break
                    publishFromQueue()
                }
                continue
            }

            val wait = head.ptsNanos - clockNow
            if (wait > 0) {
                // A frame standing more than a second ahead of the clock is
                // a frozen picture with running sound -- name both sides.
                if (DEBUG_SEEK && wait > 1_000_000_000L && starveWarnedPts != head.ptsNanos) {
                    starveWarnedPts = head.ptsNanos
                    System.err.println(
                        "[pace] frame=${head.ptsNanos / 1_000_000}ms waits ${wait / 1_000_000}ms for the clock (${clockNow / 1_000_000}ms)",
                    )
                }
                // Capped: the audio thread can re-anchor the clock at any
                // moment, and a sleep taken against a stale reading must
                // notice within one period. A queue mutation (a seek's
                // flush-and-landing) cuts the sleep short entirely.
                queue.awaitChange(tick, wait.coerceAtMost(PACE_RECHECK_NANOS))
                continue
            }

            if (-wait > CHASE_DROP_NANOS && clockSettling()) {
                // Deep lateness against a clock that still owes seek
                // anchors is fiction; hold the inventory until the audio
                // thread lands them.
                queue.awaitChange(tick, IDLE_RECHECK_NANOS)
                continue
            }
            if (!shouldPublishLateFrame(-wait, System.nanoTime() - lastPublishWallNanos)) {
                // Against the tick read before the peek: what gets dropped has
                // to be the frame that was judged, not whatever is at the head
                // by now. A seek lands in this window and puts its own frame
                // there.
                if (queue.dropHead(tick)) commands.put(Command.RoomFreed)
                continue
            }
            publishFromQueue()
        }
    }

    /**
     * Pops the queue head into the mailbox by swapping arrays with the
     * writing slot -- no pixel copy; the arrays cycle between the queue
     * and the mailbox. A geometry change rebuilds the mailbox around the
     * new size, as publish always has.
     */
    private fun publishFromQueue(): Boolean {
        val head = queue.peekHead() ?: return false
        val current = buffer
        val target = if (current == null || current.writing.rgba.size != head.byteCount) {
            TripleBuffer(
                FrameSlot(head.byteCount),
                FrameSlot(head.byteCount),
                FrameSlot(head.byteCount),
            )
        } else {
            current
        }
        val slot = target.writing
        // Raised BEFORE the head leaves the queue and lowered after the
        // playhead is written, because between those two the queue is empty
        // and [lastPublishedPts] still holds the previous frame -- a state
        // that reads exactly like "nothing left to publish" to anyone
        // waiting on it.
        publishing = true
        try {
            val frame = queue.poll(slot.rgba) ?: return false
            slot.rgba = frame.rgba
            slot.planes = frame.planes
            slot.width = frame.width
            slot.height = frame.height
            slot.ptsNanos = frame.ptsNanos
            // Forward gaps only: a seek landing or a wrap publishes backwards,
            // and neither is a frame period.
            if (frame.ptsNanos > lastPublishedPts) lastPublishGapNanos = frame.ptsNanos - lastPublishedPts
            lastPublishedPts = frame.ptsNanos
            lastPublishWallNanos = System.nanoTime()
            unreadPublishes++
            target.publish()
        } finally {
            publishing = false
        }
        if (target !== current) buffer = target
        // After the mailbox is in place, so a consumer woken here finds the
        // frame through [acquireFrame] rather than the mailbox it replaced.
        noteChange()
        commands.put(Command.RoomFreed)
        return true
    }

    private companion object {
        /** Stands in for an input that could not be resolved. Nothing ever reads it. */
        object DeadSource : MediaSource {
            override fun read(dst: ByteArray, offset: Int, length: Int): Int = -1
        }

        /**
         * Longest uninterrupted pace sleep. The wait is computed from one
         * clock reading, and the audio thread re-anchors the clock from
         * its own seek handling -- which can run AFTER a fast video
         * landing, since it only reads its command queue between blocking
         * writes. A sleep taken against the stale reading is a frozen
         * picture over running sound for the whole seek distance; capping
         * it bounds that to one re-check period. Frame-rate waits exceed
         * the cap only on low-fps content, where an extra wakeup per
         * period is noise.
         */
        const val PACE_RECHECK_NANOS = 50_000_000L

        /** How often a frameless loop reads the clock for the end of a file nothing is sounding. */
        const val FRAMELESS_CLOCK_POLL_MS = 100L

        /** How often it looks anyway while the audio side is there to say so itself. */
        const val FRAMELESS_FALLBACK_POLL_MS = 1_000L

        /** The pacer's pause-hold re-check cadence. */
        const val IDLE_RECHECK_NANOS = 20_000_000L

        /**
         * How long a step waits for its own landing to reach the screen
         * before carrying on regardless. Only a landing that was superseded
         * or dropped ever spends it; the ordinary case is a forced frame the
         * pacer publishes within microseconds.
         */
        const val STEP_PUBLISH_WAIT_NANOS = 500_000_000L

        /**
         * Slack absorbing a clock's own jitter when judging a backward
         * jump. A reading below the last by more than this -- with no seek
         * flush in between -- is a loop wrap: both clocks clamp position
         * noise to monotonic, and a seek empties the queue before the
         * pacer can act on its re-anchor, so nothing else moves time
         * backward under live inventory. Judging by direction past this
         * slack (rather than a one-second magnitude) is what lets a
         * sub-second lap's stranded tail present at the wrap.
         */
        const val CLOCK_NOISE_NANOS = 5_000_000L

        /**
         * How long [close] waits for the teardown -- every join inside it
         * spends this one budget rather than taking it each.
         *
         * A second, against the eleven the old per-join waits summed to. The
         * wait is no longer what keeps a caller's resources safe: the sink is
         * released the moment a close is announced, so what is left to wait
         * for is native memory the daemon threads free whether or not anyone
         * watches. Waiting longer buys only the certainty that it has already
         * happened, and a close that hangs an application's exit for seconds
         * costs more than that certainty is worth. A consumer that cannot
         * spend even this has [closeAsync].
         */
        const val CLOSE_BUDGET_NANOS = 1_000_000_000L

        /**
         * How long the audio side may sit in one read, with another file waiting
         * for it, before that read is broken. Longer than an honest disk takes
         * and short enough to pass for the switch taking a moment.
         */
        const val STUCK_READ_NANOS = 500_000_000L

        /** How long a switch to the file handed over waits for a sound side that is stuck in that very file. */
        const val STALLED_NEXT_BUDGET_MS = 2_000L

        /**
         * How long a source switch waits for the audio side to change files
         * with it. The same five seconds the open spends waiting for the
         * device, and for the same reason: what is being waited on is a line
         * reopening, which this side can neither hurry nor do itself. Past it
         * the switch goes through anyway and the sound joins when its own
         * thread gets there.
         */
        const val SOURCE_SWITCH_BUDGET_MS = 5_000L

        /**
         * How long a mailbox that was being read may go unread before the
         * player treats itself as unwatched.
         *
         * Two seconds is a hundred and twenty frame periods at 60 fps and
         * still generous at any cadence a consumer plausibly draws at, which
         * is what it has to be: the cost of deciding too early is a picture
         * that stutters for a consumer whose loop is merely slow, and the cost
         * of deciding late is two seconds of decoding nobody sees.
         */
        const val UNWATCHED_AFTER_NANOS = 2_000_000_000L

        /**
         * Pictures published into an unread mailbox before nobody is taken to
         * be looking.
         *
         * Counted rather than timed, because what the waste is worth scales
         * with the frame rate and so should the patience: sixty frames is a
         * second of a 60 fps file and a minute of a one-frame-a-second one,
         * and the second one costs almost nothing to decode anyway. Timing it
         * instead made the answer depend on how fast the machine was -- a
         * consumer polling the position while a slow file played out looked
         * exactly like one that had gone away, and did so only on the slowest
         * runner in the matrix.
         *
         * The wall bound below still has to pass as well. It is the floor
         * under a burst: sixty frames can be published in a blink by a chase
         * or a landing run, and a blink is not a consumer leaving.
         */
        const val UNREAD_PUBLISHES_BEFORE_UNWATCHED = 60

        /**
         * How far behind the clock a returning picture may be and still get
         * there by decoding forward rather than by jumping the decoder.
         *
         * A jump lands on the keyframe at or before the clock, which on
         * ordinary web video is two to ten seconds back, so for a gap shorter
         * than that the jump costs more decoding than it saves. Two seconds is
         * the short end of that range: past it the gap is the larger cost on
         * most files, and under it the forward decode is bounded by it.
         */
        const val REJOIN_DECODE_NANOS = 2_000_000_000L

        val DEBUG_SEEK = System.getenv("SKINEMA_DEBUG_SEEK") != null
    }
}

/**
 * Lateness past frame-rate jitter: a frame this overdue belongs to a
 * catch-up run, not to normal pacing slack.
 */
internal const val CHASE_DROP_NANOS = 250_000_000L

/**
 * The starvation guard's cadence: during a catch-up run one frame per
 * this interval still publishes, so the run reads as motion and an
 * overloaded machine degrades to a slideshow, not a freeze.
 */
internal const val CHASE_PUBLISH_INTERVAL_NANOS = 150_000_000L

/**
 * The longest one frame is taken to stay up. A wider gap between two decoded
 * frames is a seek or another file, and says nothing about the frame rate.
 */
internal const val LONGEST_FRAME_NANOS = 1_000_000_000L

/**
 * Whether a frame [lateNanos] past its time now, with [pictureCostNanos] still
 * to pay for its picture, reaches the screen in its own time: before the frame
 * after it is due, [periodNanos] later. One that does not is better left out
 * than shown, since the next one can still be on time.
 *
 * Measured in frames and not in milliseconds, so that a file of ten frames a
 * second keeps a frame that is 50 ms late, which a file of sixty has no use
 * for. The cost is wall time, and at [rate] the clock covers that much more or
 * less of the file while it is paid. A period that says nothing lets every
 * frame in, which is every first frame after the decoder moved.
 */
internal fun landsInTime(lateNanos: Long, pictureCostNanos: Long, rate: Float, periodNanos: Long): Boolean =
    periodNanos !in 1..LONGEST_FRAME_NANOS || lateNanos + (pictureCostNanos * rate).toLong() <= periodNanos

/**
 * Whether a frame that missed its presentation time still converts and
 * publishes. Pure -- the policy half of the catch-up handling, applied
 * at decode time (convert or drop) and at pace time (publish or drop).
 */
internal fun shouldPublishLateFrame(lateNanos: Long, sincePublishNanos: Long): Boolean =
    lateNanos <= CHASE_DROP_NANOS || sincePublishNanos >= CHASE_PUBLISH_INTERVAL_NANOS

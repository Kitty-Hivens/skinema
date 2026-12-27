package dev.hivens.skinema.audio

import dev.hivens.skinema.Debug
import dev.hivens.skinema.core.AudioClock
import dev.hivens.skinema.libav.AudioDecoder
import dev.hivens.skinema.libav.AudioTrack
import dev.hivens.skinema.libav.Chapter
import dev.hivens.skinema.libav.LibavException
import dev.hivens.skinema.libav.ResolvedInput
import dev.hivens.skinema.libav.TempoFilter
import dev.hivens.skinema.libav.openSound
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The audio half of a player: its own thread owns an [AudioDecoder]
 * and pushes PCM into the [sink]; the sink's blocking
 * writes are the pacing. The sink's frame position drives the
 * [AudioClock] that masters the whole player's time.
 *
 * [clockFuture] resolves once the thread knows the truth: an [AudioClock]
 * when the file has a decodable audio stream and the device opened, null
 * otherwise -- the player then falls back to silent wall-clock playback.
 * A mid-stream failure detaches the clock to wall time so video keeps
 * moving (without sound there is nothing left to sync to).
 */
internal class AudioPipeline(
    // A var because the input itself can change under this pipeline: a source
    // switch reopens it here, and a track switch after that has to reopen the
    // input being played rather than the one this side was built with.
    private var input: ResolvedInput,
    private val sink: PcmSink,
    private val initialTrack: Int? = null,
    initialVolume: Float = 1f,
    /**
     * Open frozen, and stay frozen until a Resume arrives.
     *
     * The player's `startPaused` cannot be delivered as a command: this
     * pipeline is constructed in a field initializer, so its thread opens the
     * line -- which JavaSound STARTS on open -- and writes its first chunk
     * while the decode thread is still inside the video open that the
     * clockFuture it just completed released it to do. The pause always
     * arrived after the sound. A player asked to open paused therefore has to
     * tell this side at construction, the way the volume does and for exactly
     * the same reason.
     */
    private val startPaused: Boolean = false,
    /**
     * Open holding, the way a seek holds, until [videoLanded] says the first
     * picture is there, or that there is none to wait for.
     */
    private val awaitPicture: Boolean = false,
    /**
     * How many channels to ask the device for. [ChannelPreference.Source] hands
     * over what the file has and lets the sink refuse; [ChannelPreference.Stereo]
     * folds first and asks for two. Either way the fold is swresample's, and
     * either way a sink that refuses walks the request down.
     */
    private val channelPreference: ChannelPreference = ChannelPreference.Source,
    private val writeStallNanos: Long = DEFAULT_WRITE_STALL_NANOS,
    private val recoveryIntervalMs: Long = DEFAULT_RECOVERY_INTERVAL_MS,
    /**
     * Called on the audio thread each time this side runs out of sound, with
     * [hasEnded] already answering so, and once more as the thread leaves.
     */
    private val onEnded: () -> Unit = {},
    /**
     * Whether the end of the file turns the lap, asked at the end. While it
     * does, the file handed over by [setNext] keeps waiting.
     */
    private val repeats: () -> Boolean = { false },
    /**
     * Called on the audio thread once the file handed over by [setNext] is the
     * one being heard, with everything this side publishes already its own.
     */
    private val onAdvanced: (PreparedSound) -> Unit = {},
) {

    val clockFuture = CompletableFuture<AudioClock?>()

    /** Non-looping playback ran out of samples (after the sink drained). */
    @Volatile
    var isEnded = false
        private set(value) {
            field = value
            if (!value) endAnnounced = false
        }

    // Whether the end standing now has been told to [onEnded]. Owned by the
    // audio thread.
    private var endAnnounced = false

    /**
     * The container's duration, for frameless (audio-only) playback; set
     * before [clockFuture] resolves, so a reader holding the clock sees it.
     */
    @Volatile
    var durationNanos: Long? = null
        private set

    /** Every audio stream of the container; set before [clockFuture] resolves. */
    @Volatile
    var tracks: List<AudioTrack> = emptyList()
        private set

    /** Format-level tags, chapters and cover art for frameless playback. */
    @Volatile
    var tags: Map<String, String> = emptyMap()
        private set

    @Volatile
    var chapters: List<Chapter> = emptyList()
        private set

    @Volatile
    var coverArt: ByteArray? = null
        private set

    /** The stream actually playing -- always a member of [tracks]. */
    @Volatile
    var activeAudioTrack: Int? = null
        private set

    private sealed interface Command {
        data object Pause : Command
        data object Resume : Command
        data class Seek(val ptsNanos: Long, val advancesSeen: Int) : Command
        data class SwitchTrack(val streamIndex: Int, val advancesSeen: Int) : Command
        data class SetSource(
            val input: ResolvedInput,
            val alone: Boolean,
            val ahead: PreparedSound?,
            val silent: Boolean,
            val done: CompletableFuture<Throwable?>,
        ) : Command
        data class SetNext(val sound: PreparedSound) : Command
        data class TakeNext(val sound: PreparedSound, val done: CompletableFuture<NextFate>) : Command
        data class SetTempo(val tempo: Double) : Command
        data class VideoLanded(val atNanos: Long) : Command
        data object Close : Command
    }

    /** What became of a file handed over by [setNext], as [takeNext] finds it. */
    enum class NextFate {
        /** Not reached yet, and the caller's again. */
        RETURNED,

        /** It is what is being heard. */
        PLAYING,

        /** This side let go of it: another file took its place, or the thread has left. */
        GONE,
    }

    /**
     * The next file's samples on the line behind the last of this one's.
     *
     * Between the write and the moment the device gets there the listener is
     * still in the old file, so everything this side publishes is still the
     * old one's, and [from] is kept for a press that needs it back.
     */
    private class Join(
        val next: PreparedSound,
        val from: AudioDecoder,
        /** The line's own frame the next file starts at. */
        val atFrame: Long,
    ) {
        /** Every sample of the next file taken off its decoder since, which is what going back has to give back. */
        val taken = mutableListOf(next.crop.remainder)
    }

    // All three owned by the audio thread. [upNext] waits for the end of this
    // file, [join] is the end being played over, [advancedTo] is what the last
    // one led to.
    private var upNext: PreparedSound? = null
    private var join: Join? = null
    private var advancedTo: PreparedSound? = null

    /**
     * How many joins the device has passed. A press names how many its caller
     * knew of, and one that knew of fewer was meant for a file that is over.
     */
    @Volatile
    var advances = 0
        private set

    private val commands = LinkedBlockingQueue<Command>()
    private var clock: AudioClock? = null
    private var paused = false

    // The decoder is a field, not a parameter: a track switch swaps it, a
    // source switch replaces it, and a single access path keeps every seek and
    // loop wrap on the CURRENT decoder. Owned by the audio
    // thread.
    //
    // Null is a source with nothing to play, which a queue meets as soon as one
    // of its files carries no audio stream. This side then holds its thread and
    // the line, plays nothing, and hands the timeline to the wall the way the
    // end of a track does. Ending the thread instead would close the sink for
    // good, and the next file that does have sound would find nothing left to
    // play through.
    private var decoder: AudioDecoder? = null

    // Playback rate. At 1.0 the stretcher does not exist and PCM flows
    // through untouched; otherwise every write passes the atempo graph.
    // All three owned by the audio thread.
    private var tempo = 1.0
    private var tempoFilter: TempoFilter? = null
    private var sampleRate = 0

    /**
     * The shape the line is actually open in, which is what the device agreed
     * to rather than what was asked for. Null before the first open and while a
     * source with no sound is playing.
     *
     * Read off the sink's answer for the reason the hardware-decode flag is
     * read off the frames: a value derived from the request tells a consumer
     * what was wanted, and the whole point of a negotiation is that it may not
     * be what happened.
     */
    @Volatile
    var activeFormat: PcmFormat? = null
        private set

    /**
     * The file's own shape the open line was negotiated from, or null when
     * nothing vouches for one. The ladder answers the same shape the same way,
     * so a file of it takes the line as it stands. See [keepsLine].
     */
    private var lineSource: PcmFormat? = null

    // The frame size that follows from [activeFormat]. Written by openLine
    // alone, which is the one place a line is opened, so the accounting below
    // can never be denominated in a frame size the device is not using.
    private var frameBytes = PcmEncoding.S16LE.bytesPerSample * 2

    /**
     * Seeks issued but not yet performed. While nonzero the clock's
     * readings are stale -- it stands at a pre-seek anchor -- and the
     * video side must not judge frame lateness against it: a backward
     * burst otherwise reads as a forward chase and burns the decoder
     * past the real position. Zeroed when the thread dies, so a dead
     * pipeline cannot hold the video side hostage.
     */
    val pendingSeeks = AtomicInteger(0)

    // A seek freezes the sink at the target anchor until the video side
    // lands there: video seeks ride a keyframe jump plus a decode-forward
    // run that can take seconds, and audio running ahead through that gap
    // is exactly the "freeze, then fast-forward chase" artifact.
    private var awaitingLanding = false

    // The seek's cropped remainder, held until the sink runs again. It must
    // not be written while the sink is stopped: a blocking write only
    // returns as the device drains the buffer, a stopped device never
    // drains, and the start() that would revive it lives on this same
    // thread -- a chunk larger than the line's buffer would deadlock the
    // pipeline for good.
    private var pendingPcm: ByteArray? = null

    // How much sound the line still holds, in its own frames: a running
    // balance, credited by what it plays and debited by what it is handed.
    // The EOF tail wait runs on this.
    //
    // It used to run on timestamps -- wait until media time reached the end
    // pts of the last chunk written. Those are two quantities that do not
    // meet: a chunk's pts comes off the container's grid (Matroska's is a
    // millisecond, so the last chunk's nominal end sits tens of microseconds
    // past the last sample that exists), while media time counts frames the
    // device consumed. The wait could never finish on its own condition and
    // ran to its stall deadline instead -- half a second of frozen picture
    // at the end of every lap of any normally muxed file.
    private var queuedFrames = 0L
    private var lastPositionSeen = 0L

    // Write failures since the last write that finished. Owned by the audio
    // thread. See [guardedWrite]: a device that reopens cleanly and then
    // refuses every write is not an outage to wait out.
    private var writeFailures = 0

    // When the blocking write in flight started, or 0 when none is. The
    // watchdog judges a stall by how long ONE write has been outstanding,
    // which is a question it can answer without touching the device.
    //
    // It used to poll the device's frame position instead and call it stuck
    // when that stopped advancing, which is the wrong question twice over. A
    // frozen position is what a PAUSED line reports too, and the watchdog
    // cannot tell those apart from outside; and the answer comes from the
    // device this exists to rescue, so on one that has stopped answering
    // there is no answer to judge. How long one write has been outstanding is
    // a fact this side owns, and it is enough: a live line takes at most its
    // buffer's length to accept a chunk, and the stall bound is an order of
    // magnitude past that.
    @Volatile
    private var writeInFlightSince = 0L

    @Volatile
    private var watchdogStop = false

    // Volatile: started on the audio thread, interrupted from whatever thread
    // announces the close.
    @Volatile
    private var watchdog: Thread? = null

    // The watchdog sets this when the device stalls out: it closes the line
    // to free the stuck write, and the audio thread sees the flag and runs
    // recovery. Cleared once a fresh line is anchored (#19).
    @Volatile
    private var deviceLost = false

    // close() sets this so recovery stops retrying and the thread exits
    // rather than parking forever in the reopen loop on a gone device.
    @Volatile
    private var closing = false

    @Volatile
    private var running = true

    /**
     * Whether the audio thread is still there to answer. Not once a close is
     * announced, although the thread can be inside a device that takes its
     * time to open: nothing it is told from then on is performed.
     */
    val alive: Boolean get() = running && !closing

    /**
     * What broke the file being played: its source threw. What had been read by
     * then is played, and this side then stands at an end with no more to come
     * of the file. The thread and the line stay, for a file after it.
     */
    @Volatile
    var failure: Throwable? = null
        private set

    /**
     * Why the first file gives nothing to hear: no track this build decodes, or
     * one that gave not a sample. Null for a file that could be heard, which one
     * on a machine with no device still is. Set before [clockFuture] resolves.
     */
    @Volatile
    var nothingToHear: Throwable? = null
        private set

    // The same as the reads meet it, which is ahead of what is heard: over a
    // join it is the next file's, and this one still plays to its end. Owned by
    // the audio thread.
    private var brokenRead: Throwable? = null

    // The input a decoder is reading and since when, or null and 0. A read can
    // be as slow as the stream behind it, and a player that wants this side to
    // move on to another file has to know what to break to be heard.
    @Volatile
    private var readingFrom: ResolvedInput? = null

    @Volatile
    private var readingSince = 0L

    /**
     * Ends the read this side has been stuck in for [stuckNanos], if it is in
     * one, and not if it reads [sparing]. The input goes with it, so it is for a
     * caller that has something else to play.
     */
    fun breakStuckRead(stuckNanos: Long, sparing: ResolvedInput? = null) {
        val since = readingSince
        if (since == 0L || System.nanoTime() - since < stuckNanos) return
        readingFrom?.takeIf { it !== sparing }?.interrupt()
    }

    /** Runs [read] on [from] where [breakStuckRead] can find it. */
    private inline fun <T> marking(from: ResolvedInput, read: () -> T): T {
        readingFrom = from
        readingSince = System.nanoTime()
        try {
            return read()
        } finally {
            readingSince = 0L
            readingFrom = null
        }
    }

    /** Runs [read] on [from], remembering what broke it. Null then, as at the end of the file. */
    private inline fun <T> reading(from: ResolvedInput, read: () -> T?): T? {
        if (brokenRead != null) return null
        return try {
            marking(from, read)
        } catch (t: Throwable) {
            Debug.trace("reading the sound", t)
            brokenRead = t
            null
        }
    }

    /** Positions the file being heard, in one read as far as [reading] goes. */
    private fun cropCurrent(targetNanos: Long): SoundCrop? {
        val d = decoder ?: return null
        return reading(input) { cropAt(d, targetNanos) }
    }

    /**
     * Whether the video side should still hold the end of a lap open for
     * this side. A device in the middle of an outage is not going to answer
     * that question: recovery retries for as long as the outage lasts, which
     * is unbounded by design, and a lap held for it froze the picture on its
     * last frame for the duration -- state reporting Playing, media time
     * running on the wall clock the watchdog handed it. Sound that comes
     * back rejoins the lap the picture chose.
     *
     * A seek this side still owes counts as sound: what it finds at the
     * target is not known yet, and [isEnded] says only what was true before.
     */
    val hasSoundLeft: Boolean
        get() = alive && !deviceLost && !hasEnded

    /**
     * [isEnded], with nothing owed that could take it back.
     *
     * A seek is performed on this side's thread and revives an ended track
     * there, so whoever asked for one and then reads the flag reads the end
     * of the time before. The count is read FIRST, and the order is the
     * whole of it: a seek performed between the two reads then costs one
     * more look, where the other way round it pairs the old flag with the
     * new count and reports an end that is already over.
     */
    val hasEnded: Boolean
        get() = pendingSeeks.get() == 0 && isEnded

    /**
     * The last volume asked for, and the reason it is remembered here.
     *
     * A line starts at whatever gain the device gives it, so every reopen --
     * a track switch, a device-loss recovery -- put a muted player back at
     * full volume. Kept on this side rather than left to the sink because the
     * sink is a seam a consumer implements, and remembering a value across a
     * reopen it does not control is not a rule worth handing them.
     *
     * Readable because it is also the answer to whether anyone can hear this
     * side: a player choosing between stopping its sound and keeping it for a
     * listener asks here.
     */
    @Volatile
    var volume: Float = initialVolume
        private set

    /**
     * Guards [volume] and every [PcmSink.setVolume] this pipeline makes.
     *
     * Declared with it, and both ahead of the thread below, for the reason
     * that comment gives: the audio thread reads the gain and takes this
     * monitor inside [openLine], so a declaration after the start is a field
     * the thread can reach before the constructor has written it -- a silent
     * player at best and a null monitor at worst.
     */
    private val volumeLock = Any()

    // Started last, after every field the thread it starts can touch.
    // Initializers run in declaration order, so a thread started ahead of
    // one raced the constructor for it: a file with no audio stream reaches
    // finish() within microseconds, and the `alive = true` that used to run
    // after this line overwrote the `alive = false` it had just set. A dead
    // pipeline then advertised itself as live for good, and every lap fed a
    // seek and a landing into a queue nobody would ever drain.
    private val thread = Thread(::run, "skinema-audio").apply {
        isDaemon = true
        start()
    }

    // Nobody is left to drain the queue once the thread has gone, and the
    // player keeps announcing to it: the video side calls seek() and
    // videoLanded() on every press without asking whether this side is still
    // there, so a scrubbed timeline grew two nodes per press, unbounded, for
    // as long as the file stayed open. The loop-wrap path already asked
    // (VideoPlayer takeIf { it.alive }); these are the entry points that did
    // not. Close is deliberately not guarded -- it is how the thread is told
    // to go, and a second one costs one node.
    fun pause() {
        if (!alive) return
        commands.put(Command.Pause)
    }

    fun resume() {
        if (!alive) return
        commands.put(Command.Resume)
    }

    fun seek(ptsNanos: Long, advancesSeen: Int = advances) {
        if (!alive) return
        pendingSeeks.incrementAndGet()
        commands.put(Command.Seek(ptsNanos, advancesSeen))
    }

    /**
     * This side will say nothing more. Every exit of the audio thread goes
     * through here, not just the one where a track played out: a file with no
     * sound in it, a machine with no device, a device that dies, a throw on
     * the way up. The video side waits on [isEnded] before it ends or wraps,
     * and a thread that left without setting it parked the player forever --
     * picture frozen on its last frame, state still reporting Playing, in
     * exactly the configurations the player documents as degrading to silent
     * playback.
     */
    private fun finish() {
        running = false
        isEnded = true
        clockFuture.complete(null)
        // Every way out comes through here, those before the first file too.
        releaseQueuedSwitches()
        onEnded()
    }

    /** Switches to another audio stream of the same file, in place. */
    fun selectTrack(streamIndex: Int, advancesSeen: Int = advances) {
        if (!alive) return
        commands.put(Command.SwitchTrack(streamIndex, advancesSeen))
    }

    /**
     * Plays [newInput] through the thread, the line and the clock this pipeline
     * already holds.
     *
     * The future completes once the switch has been performed, and the caller
     * waits on it: the new file's tracks, duration and tags are read off this
     * side afterwards, and a player that published them without waiting would
     * publish the previous file's. A pipeline that is no longer there completes
     * it at once, since nothing is going to happen either way.
     *
     * It completes with null, or with why the file was refused. Only a switch
     * asked for [alone], with no picture beside the sound, can be refused: the
     * file playing is then untouched. Under a picture a file this side cannot
     * play goes silent instead, since there is still something to show.
     *
     * [ahead] is the file's sound where it has been opened already. This side
     * owns it from the call on, refused or not. [silent] says the file was
     * looked into and has none. With neither it is opened here.
     */
    fun setSource(
        newInput: ResolvedInput,
        alone: Boolean = false,
        ahead: PreparedSound? = null,
        silent: Boolean = false,
    ): CompletableFuture<Throwable?> {
        val done = CompletableFuture<Throwable?>()
        if (!alive) {
            ahead?.close()
            done.complete(null)
            return done
        }
        commands.put(Command.SetSource(newInput, alone, ahead, silent, done))
        // The thread can have gone between the check and the put, past the
        // point where it answers what is queued.
        if (!alive) releaseQueuedSwitches()
        return done
    }

    /**
     * Goes on to [sound] at the end of this file, its first sample right behind
     * this one's last where the line can carry both. Where it cannot, this side
     * ends as it would have, and the file waits to be taken back and played.
     *
     * False when there is no thread to take it, and it is still the caller's.
     * Otherwise it is this side's until [takeNext] says it is not. One at a
     * time: the caller takes the last one back first.
     */
    fun setNext(sound: PreparedSound): Boolean {
        if (!alive) return false
        commands.put(Command.SetNext(sound))
        if (!alive) releaseQueuedSwitches()
        return true
    }

    /**
     * Asks for [sound] back, even with its first samples on the line already:
     * until the device reaches them the old file is taken up again where it
     * is being heard.
     */
    fun takeNext(sound: PreparedSound): CompletableFuture<NextFate> {
        val done = CompletableFuture<NextFate>()
        if (!alive) {
            done.complete(NextFate.GONE)
            return done
        }
        commands.put(Command.TakeNext(sound, done))
        if (!alive) releaseQueuedSwitches()
        return done
    }

    /** Playback rate, pitch preserved; the caller clamps to atempo's range. */
    fun setTempo(tempo: Double) {
        if (!alive) return
        commands.put(Command.SetTempo(tempo))
    }

    /** The video side finished its seek landing; sound may run again. */
    fun videoLanded(atNanos: Long = -1L) {
        if (!alive) return
        commands.put(Command.VideoLanded(atNanos))
    }

    /**
     * Serialized against [openLine], because the two are the only writers of
     * the gain and they run on different threads. Unsynchronized, an open
     * that had already read the old value could land its [PcmSink.setVolume]
     * after a caller's newer one and leave the line loud while this field
     * says quiet -- the very thing remembering the volume across a reopen
     * exists to prevent, and it would survive until the next call.
     *
     * The lock is taken around the gain alone and never around a write, so
     * it cannot violate the sink's rule that this call may not wait on a lock
     * a write holds. And it carries the same shutter [guardedWrite] keeps:
     * this is the one path to the sink from a foreign thread, so past an
     * announced close it must not reach into an object already handed back.
     */
    fun setVolume(volume: Float) {
        synchronized(volumeLock) {
            if (closing) return
            this.volume = volume
            sink.setVolume(volume)
        }
    }


    /**
     * Tells this side to go, without waiting for it.
     *
     * Announcing and waiting are separate because the player has three sides
     * to shut down and none of them depends on the others: told one at a
     * time and joined in turn, their waits summed instead of overlapping.
     *
     * This is also where the sink stops being the player's. [guardedWrite]
     * starts no write once [closing] stands, and one already inside the sink
     * is broken out of by the watchdog -- the caller [PcmSink.close] already
     * names for exactly that, so a consumer's own sink sees no new one.
     */
    fun announceClose() {
        // Under the volume lock, which is what makes the shutter in
        // [setVolume] a guarantee rather than a hope: a call that holds the
        // lock has already reached the sink and returns before this sets the
        // flag, and one that has not yet taken it reads the flag and stops.
        // The sink is closed later still, on the audio thread's way out.
        synchronized(volumeLock) { closing = true }
        commands.put(Command.Close)
        watchdog?.interrupt()
    }

    /** Waits for the thread to go, and never past [deadlineNanos]. */
    fun awaitExit(deadlineNanos: Long) {
        val ms = (deadlineNanos - System.nanoTime()) / 1_000_000
        if (ms <= 0) return
        thread.join(ms)
    }

    fun close() {
        announceClose()
        awaitExit(System.nanoTime() + DEFAULT_CLOSE_BUDGET_NANOS)
    }

    // -- Audio thread ----------------------------------------------------------

    private fun run() {
        // Both exits are before the try/finally that owns the sink, so they
        // close it themselves. A consumer's own sink -- the seam exists for
        // one holding a device, a socket, a server connection -- was
        // otherwise leaked for the life of the process by the most ordinary
        // case there is: asking for audio on a file that has none.
        val opened = try {
            input.openSound(initialTrack, movable = true)
        } catch (t: Throwable) {
            failure = t
            nothingToHear = t
            runCatching { sink.close() }.onFailure { Debug.trace("audio sink close after the open refused", it) }
            finish()
            return
        }
        if (opened == null) {
            nothingToHear = LibavException("${input.label} carries no sound this build can play")
            runCatching { sink.close() }.onFailure { Debug.trace("audio sink close for a file with no sound", it) }
            finish()
            return
        }
        decoder = opened
        publishFile(input, opened)
        try {
            pump()
        } catch (_: Throwable) {
            clock?.detachToWallTime()
        } finally {
            watchdogStop = true
            watchdog?.interrupt()
            // The hostage guarantee comes first: a throwing close must not
            // leave the video side gated on seeks no one will perform.
            pendingSeeks.set(0)
            runCatching { tempoFilter?.close() }.onFailure { Debug.trace("tempo filter close on teardown", it) }
            runCatching { decoder?.close() }.onFailure { Debug.trace("audio decoder close on teardown", it) }
            runCatching { join?.from?.close() }.onFailure { Debug.trace("closing the file being played out on teardown", it) }
            runCatching { upNext?.close() }.onFailure { Debug.trace("closing the next file on teardown", it) }
            // Off the device before the device goes. The clock samples the
            // sink for every reading, and nothing here used to tell it to
            // stop: a consumer that took its own sink back on Closed -- which
            // the teardown documentation invites -- then had framePosition
            // called on it by the next positionNanos(), from its own render
            // loop. Detached, the clock asks nothing and runs on the wall.
            runCatching { clock?.detachToWallTime() }
                .onFailure { Debug.trace("detaching the clock from the sink on teardown", it) }
            runCatching { sink.close() }.onFailure { Debug.trace("audio sink close on teardown", it) }
            finish()
        }
    }

    /**
     * Answers every queued switch that nobody is going to perform, and closes
     * what it carried. After the flag that stops new ones is down, and again by
     * a caller whose command crossed it.
     */
    private fun releaseQueuedSwitches() {
        var queued = commands.poll()
        while (queued != null) {
            when (val left = queued) {
                is Command.SetSource -> {
                    runCatching { left.ahead?.close() }.onFailure { Debug.trace("closing a file nobody is left to play", it) }
                    left.done.complete(null)
                }
                is Command.SetNext -> runCatching { left.sound.close() }
                    .onFailure { Debug.trace("closing a next file nobody is left to play", it) }
                is Command.TakeNext -> left.done.complete(NextFate.GONE)
                else -> {}
            }
            queued = commands.poll()
        }
    }

    /** Publishes what [from] says about itself, as the file this side is on. */
    private fun publishFile(newInput: ResolvedInput, from: AudioDecoder) {
        input = newInput
        durationNanos = from.durationNanos
        tracks = from.tracks
        activeAudioTrack = from.streamIndex
        tags = from.tags
        chapters = from.chapters
        coverArt = from.coverArt
    }

    private fun pump() {
        // Non-null by construction: run() only reaches here having opened one.
        // From zero, since what an encoder puts in front of the first sample
        // carries times below it, and the picture starts at zero.
        val first = reading(input) { cropFrom(checkNotNull(decoder), 0L) }
        if (first == null) {
            failure = brokenRead
            nothingToHear = brokenRead ?: LibavException("the sound of ${input.label} gives no samples")
            clockFuture.complete(null)
            return
        }
        // The file's own shape is only knowable from a frame, so the first one
        // is decoded before the device is asked anything. What the device then
        // accepts may be narrower, and the chunk in hand is converted again
        // rather than thrown away.
        var opening = first
        val theClock = try {
            val agreed = openNegotiated(first.format)
            if (agreed != first.format) opening = first.narrowedTo(agreed, checkNotNull(decoder))
            AudioClock(agreed.sampleRate) { sink.framePosition() }
        } catch (_: Throwable) {
            // No audio device: silent playback on the player's wall clock.
            clockFuture.complete(null)
            return
        }
        if (closing) {
            // The player gave up waiting for the device (clockFuture timeout,
            // #17) and closed us; do not resolve a second clock or hold the
            // device it has stopped expecting.
            runCatching { sink.close() }
                .onFailure { Debug.trace("audio sink close after the player stopped waiting for the device", it) }
            clockFuture.complete(null)
            return
        }
        clock = theClock
        theClock.start(opening.anchorNanos)
        clockFuture.complete(theClock)
        startWatchdog()
        if (startPaused || awaitPicture) {
            // Frozen before the first sample rather than after it. The chunk
            // is kept rather than dropped, because it is the start of the
            // file: written once the line runs, from the pending slot that
            // exists for exactly this -- a chunk that must not go into a
            // stopped line, since a stopped line never drains and the start()
            // that would revive it is on this same thread.
            paused = startPaused
            awaitingLanding = awaitPicture
            freezeSink()
            pendingPcm = opening.remainder
        } else {
            guardedWrite(opening.remainder, opening.remainder.size)
        }

        while (true) {
            if (deviceLost && !recover()) return
            var cmd = commands.poll()
            while (cmd != null) {
                if (!handle(cmd)) return
                cmd = commands.poll()
            }
            // A command can lose the device. A track switch whose line refuses
            // the new track's rate leaves that line stopped and hands the
            // reopen to recovery -- and the check at the top of the loop ran
            // before the command was read, while the writes below never ask.
            // So the pump handed a chunk to a line it had just stopped itself:
            // a stopped line never drains, and the start() that would revive it
            // is on this very thread. On a real device that write either blocks
            // for good or throws its way out of the pump and ends this side,
            // which is the outcome the refusal path exists to avoid.
            if (deviceLost) continue
            crossJoin()
            if (joinRevoked()) {
                // Looping was turned on with the next file's first samples
                // already behind the end. The end is not reached yet, so it is
                // this lap that turns.
                undoJoin()
                replayFromPlayhead(checkNotNull(clock))
            }
            if (paused || isEnded || awaitingLanding) {
                // Told from here rather than where the flag is set, because a
                // seek past the last sample sets it while still counted as owed
                // and [hasEnded] would deny the end it was woken for.
                if (isEnded && !endAnnounced) {
                    endAnnounced = true
                    onEnded()
                }
                val idle = commands.poll(100, TimeUnit.MILLISECONDS) ?: continue
                if (!handle(idle)) return
                continue
            }

            pendingPcm?.let {
                pendingPcm = null
                writeOut(it, it.size)
                continue
            }

            val playing = decoder
            if (playing == null) {
                // A source with nothing to play. The idle branch above is what
                // holds this thread on its command queue, and the flag is what
                // sends it there; without it this loop would spin on a decoder
                // that is not coming back.
                isEnded = true
                continue
            }
            val chunk = reading(join?.next?.input ?: input) { playing.nextChunk() }
            if (chunk == null) {
                // The stretcher still holds part of the stream's tail;
                // surface it before the time decision, then start the
                // next lap (or nothing) from a clean graph.
                tempoFilter?.let { f ->
                    val n = f.flush()
                    if (n > 0) guardedWrite(f.output, n)
                    f.reset()
                }
                // That write is the only one whose return does not pass the
                // loop top's recovery check on its way to the tail wait, and
                // a device lost inside it leaves a closed line reporting no
                // position at all -- which reads as a tail that never plays.
                // Recovery first; the end of the track keeps until after it.
                if (deviceLost) continue
                if (joinNext()) continue
                // Let the buffered tail play out before deciding the time.
                when (awaitTailPlayedOut()) {
                    // The end of the track is the end of the track, laps or
                    // not. Wrapping here used to make the sound decide where a
                    // lap ends, and a track shorter than the picture then sawed
                    // media time back to zero while the picture still had
                    // seconds to run. The player owns the lap and restarts this
                    // side with the other one.
                    TailWait.PLAYED_OUT -> {
                        if (join != null && pressWaits()) continue
                        // A file shorter than the line ends before the device
                        // has been seen to reach it.
                        join?.let { advance(it, placed = false) }
                        failure = brokenRead
                        // Longer than its container says, where its times start
                        // over and nobody knew before it was read.
                        decoder?.durationNanos?.let { if (it > (durationNanos ?: it)) durationNanos = it }
                        isEnded = true
                        // The sink is never fed again from here, so its frame
                        // position -- and media time with it -- is frozen. A
                        // file whose audio is shorter than its video would
                        // strand the picture there forever, still reporting
                        // Playing, because video waits on a clock that stopped.
                        // Hand the rest of the timeline to the wall clock: the
                        // same hatch a dead device takes, for the same reason,
                        // and there is no sound left to synchronise to.
                        checkNotNull(clock).detachToWallTime()
                    }
                    TailWait.INTERRUPTED -> {}
                    TailWait.CLOSE -> return
                }
                continue
            }
            join?.let { it.taken += chunk.pcm.copyOf(chunk.byteCount) }
            // Blocking write -- this IS the pacing.
            writeOut(chunk.pcm, chunk.byteCount)
        }
    }

    /** Whether the next file's samples can go straight behind this one's last. */
    private fun canJoin(): Boolean {
        val next = upNext ?: return false
        return join == null && brokenRead == null && !repeats() && keepsLine(next.crop.format)
    }

    /** Whether looping was turned on over a join the device has not reached and this file can be read back from. */
    private fun joinRevoked(): Boolean = join != null && input !is ResolvedInput.Live && repeats()

    /**
     * Goes on into the next file on the same line, at the end of this one.
     *
     * Nothing is flushed and nothing waits, which is the whole of it: the line
     * takes the next file's first sample right behind the last of this one. A
     * device that needs another shape for it cannot be given both, so there
     * this side ends as usual and the player starts the file on a line of its
     * own.
     */
    private fun joinNext(): Boolean {
        if (!canJoin()) return false
        val next = checkNotNull(upNext)
        val from = checkNotNull(decoder)
        val agreed = checkNotNull(activeFormat)
        if (next.crop.format != agreed) next.crop = next.crop.narrowedTo(agreed, next.decoder)
        // Settled first, so the two add up to every frame this line was given.
        framesQueued()
        join = Join(next, from, lastPositionSeen + queuedFrames)
        upNext = null
        decoder = next.decoder
        pendingPcm = next.crop.remainder
        return true
    }

    /** Lets the old file go once the device has played the last of it. */
    private fun crossJoin() {
        val j = join ?: return
        if (deviceLost || pressWaits() || sink.framePosition() < j.atFrame) return
        advance(j, placed = true)
    }

    /**
     * Whether a press meant for the file still published is on its way. It was
     * made while that file was what the player said it was playing, and it can
     * wait here for as long as a write takes, with the line crossing into the
     * next file meanwhile. Crossed first, the press would find its file over and
     * be dropped, so it is heard first.
     */
    private fun pressWaits(): Boolean =
        commands.any { (it is Command.Seek && it.advancesSeen == advances) || (it is Command.SwitchTrack && it.advancesSeen == advances) }

    /**
     * The next file is the one being heard. [placed] when the line says where:
     * the clock then counts it from its own first frame, however late this side
     * noticed. Otherwise time starts at the file's start from now.
     */
    private fun advance(j: Join, placed: Boolean) {
        join = null
        val anchor = j.next.crop.anchorNanos
        val theClock = checkNotNull(clock)
        if (placed) theClock.handOver(j.atFrame, anchor) else theClock.seek(anchor)
        failure = null
        runCatching { j.from.close() }.onFailure { Debug.trace("closing the file that was played out", it) }
        publishFile(j.next.input, j.next.decoder)
        advancedTo = j.next
        advances++
        onAdvanced(j.next)
    }

    /**
     * Takes the old file up again with the next one's samples behind it on the
     * line. The line and the playhead are the caller's to put right, and every
     * caller is about to flush the one and crop at the other.
     */
    private fun undoJoin() {
        val j = join ?: return
        join = null
        val taken = ByteArray(j.taken.sumOf { it.size })
        var at = 0
        for (piece in j.taken) {
            piece.copyInto(taken, at)
            at += piece.size
        }
        j.next.crop = SoundCrop(j.next.crop.anchorNanos, taken, j.next.crop.format)
        upNext = j.next
        decoder = j.from
        pendingPcm = null
        // Whatever broke was the next file's, and is met again when it is.
        brokenRead = null
    }

    /** Drops what the line holds and feeds it again from where it is being heard. */
    private fun replayFromPlayhead(theClock: AudioClock) {
        freezeSink()
        val pos = theClock.mediaNanos()
        flushLine()
        pendingPcm = null
        tempoFilter?.reset()
        val crop = cropCurrent(pos)
        theClock.seek(crop?.anchorNanos ?: pos)
        pendingPcm = crop?.remainder
        if (!awaitingLanding && !paused && !isEnded) runSink()
    }

    /** See [takeNext]. */
    private fun giveNextBack(sound: PreparedSound): NextFate {
        crossJoin()
        val j = join
        if (j != null && j.next === sound) {
            if (input is ResolvedInput.Live) {
                // What the line holds of a stream cannot be read again, so it
                // is not dropped: the old file is over but for that.
                advance(j, placed = true)
            } else {
                undoJoin()
                replayFromPlayhead(checkNotNull(clock))
            }
        }
        return when {
            upNext === sound -> {
                upNext = null
                NextFate.RETURNED
            }
            advancedTo === sound -> NextFate.PLAYING
            else -> NextFate.GONE
        }
    }

    /**
     * The one path PCM takes to the device: straight through at 1.0,
     * through the atempo graph otherwise. Output bytes shrink or grow by
     * 1/tempo; the blocking write paces either way.
     */
    private fun writeOut(pcm: ByteArray, byteCount: Int) {
        val filter = tempoFilter
        if (filter == null) {
            guardedWrite(pcm, byteCount)
            return
        }
        val n = filter.process(pcm, byteCount)
        if (n > 0) guardedWrite(filter.output, n)
    }

    /**
     * The blocking write, watched. [writeInFlightSince] tells [runWatchdog]
     * when this write started, so one that never returns detaches the clock;
     * off the write the device may legitimately sit still (pause, seek,
     * landing) and nothing is being waited on.
     */
    private fun guardedWrite(data: ByteArray, length: Int) {
        // While the end of a file is on the line the device reaches it in the
        // middle of some write, and what the player says is playing waits for
        // that write to return. Short ones keep it from lagging the sound.
        val step = if (join == null) length else (sampleRate / 100).coerceAtLeast(1) * frameBytes
        var at = 0
        while (at < length) {
            val n = minOf(step, length - at)
            if (!writeSlice(data, at, n)) return
            at += n
            // Going back to the old file drops what is on the line.
            if (join != null && pressWaits()) return
            crossJoin()
        }
    }

    /** One write of [guardedWrite]'s; false when the line took nothing and nothing more should follow. */
    private fun writeSlice(data: ByteArray, offset: Int, length: Int): Boolean {
        // Intent is published BEFORE the shutter is read, and that order is
        // the whole guarantee. The watchdog breaks a write out of the sink the
        // moment a close is announced, but it can only act on a write it can
        // see -- and read the other way round, a close landing between the
        // check and this store found a zero, took it for "nothing
        // outstanding", and went back to sleep for a poll period while the
        // write it had been woken for was already inside a sink the caller had
        // been told it could take back.
        writeInFlightSince = System.nanoTime()
        // The shutter. Once a close has been announced the sink belongs to
        // whoever lent it, and a write started here would be reaching into it
        // after close() had already returned.
        if (closing) {
            writeInFlightSince = 0L
            return false
        }
        try {
            sink.write(data, offset, length)
            queuedFrames += length / frameBytes
            writeFailures = 0
            return !deviceLost
        } catch (t: Throwable) {
            // A write that did not finish is a device that stopped taking
            // sound, and this pipeline has a path for exactly that. Two ways
            // in: the watchdog's rescue closes the line out from under a
            // write that will not return, and a line whose device vanished
            // reports a short write of its own accord. Neither is the end of
            // the audio side -- left to travel, the throw reached run()'s
            // handler and finished this side for good, so a device that came
            // back found a [recover] that was never going to run.
            //
            // [deviceLost] already standing means the watchdog got there
            // first and has detached the clock; otherwise this is the first
            // notice and the detach belongs here, or the picture would wait
            // on a device that stopped.
            if (deviceLost) {
                Debug.trace("audio write released by the device-loss rescue", t)
            } else {
                writeFailures++
                // Bounded, because recovery answers an OUTAGE and this may not
                // be one. A device that reopens cleanly and then refuses the
                // very next write would be retried forever, and every round
                // rebases the mastered clock onto a line that plays nothing --
                // so the picture stops at the landing while this side keeps
                // reporting itself alive. A few rounds, then the throw travels
                // as it used to and the player runs the rest on wall time,
                // which is what it documents for a device that will not come
                // back.
                if (writeFailures > MAX_WRITE_FAILURES) throw t
                Debug.trace("audio write did not finish; treating the device as lost", t)
                clock?.detachToWallTime(readDevice = false)
                deviceLost = true
            }
            return false
        } finally {
            writeInFlightSince = 0L
        }
    }

    /**
     * Opens the line and starts the tail accounting on it -- a fresh line
     * restarts its frame position, so the count restarts with it. The one
     * way this pipeline opens a line: an open that skipped the anchor would
     * leave the tail wait owed a whole previous line's worth of frames.
     */
    /**
     * Opens the line for the best shape this sink will take, from the file's
     * own down to [PcmFormat.floor], and answers what was agreed.
     *
     * Refusal is the whole protocol: a sink says what it can do by taking it,
     * and every rung but the last is allowed to throw. The last one is not,
     * because a device that will not take the floor is a device that cannot
     * play, which is the case the caller degrades on.
     */
    private fun openNegotiated(source: PcmFormat): PcmFormat {
        lineSource = null
        val ladder = formatLadder(source, channelPreference)
        for (candidate in ladder.dropLast(1)) {
            try {
                openLine(candidate)
                lineSource = source
                return candidate
            } catch (t: Throwable) {
                Debug.trace("the sink refused $candidate", t)
            }
        }
        val last = ladder.last()
        openLine(last)
        lineSource = source
        return last
    }

    /**
     * Whether the line already open is the one [openNegotiated] would open for
     * [source], so that a switch can go on through it.
     *
     * Reopening a device takes as long as the device likes and is silent
     * throughout, which is a pause between two files that differ in nothing the
     * device cares about. A line that is lost is never kept: the reopen is what
     * finds out whether there is a device at all.
     */
    private fun keepsLine(source: PcmFormat): Boolean =
        !deviceLost && activeFormat != null && (source == activeFormat || source == lineSource)

    private fun openLine(format: PcmFormat) {
        sink.open(format)
        activeFormat = format
        sampleRate = format.sampleRate
        frameBytes = format.bytesPerFrame
        // Before a single sample goes in, so a player asked to start quiet is
        // quiet from its first chunk rather than from whenever a setVolume
        // call gets through -- the first write follows this immediately, on
        // this thread. Under the lock, and reading the field inside it, so a
        // concurrent caller either set the gain before this and has it read
        // here, or lands after this and wins outright.
        synchronized(volumeLock) { sink.setVolume(volume) }
        // open() starts the device by contract, so the clock may fill the
        // gaps between its position refreshes again. Null on the very first
        // open, which happens before the clock exists.
        clock?.setDeviceRunning(true)
        anchorTail()
    }

    /**
     * Freezes the line, and says so, because the two are one act. The clock
     * fills the gaps between the device's position refreshes with wall time,
     * and a line that is not consuming has no gaps to fill -- every
     * nanosecond added past this call is sound that was never played. Every
     * freeze here outlives its own statement: a seek's lasts until the
     * picture lands, a switch's until the new decoder is cropped.
     */
    private fun freezeSink() {
        // Declared BEFORE the line stops, which is the opposite order to
        // [runSink] and deliberately so. Between the two statements the line
        // has already stopped while the clock still believes it is
        // consuming, so any reader in that window fills the gap with wall
        // time the device never played -- and the monotonic floor latches it,
        // so the playhead the switch or the rate change then reads is ahead
        // of the sound by as much as the fill's ceiling. Declaring first
        // costs the mirror case: a reader in the window under-fills a line
        // that is still draining, which the next device refresh corrects.
        clock?.setDeviceRunning(false)
        sink.stop()
    }

    /** The other half of [freezeSink]. */
    private fun runSink() {
        sink.start()
        clock?.setDeviceRunning(true)
    }

    /**
     * Flushes the line and restates what it is still owed. The flush throws
     * away sound this side had already counted as handed over, and how much
     * is a question only the device could answer -- by then it has
     * forgotten. Every flush here re-anchors the clock too, so this is the
     * one way the pipeline flushes.
     */
    private fun flushLine() {
        sink.flush()
        anchorTail()
    }

    /**
     * Puts the stretcher on [format], and rebuilds it only when the shape it
     * was built for actually changed.
     *
     * A graph is bound to both halves of that shape: the rate is in its own
     * arguments, and the frame width decides what its output bytes mean. A
     * track at another rate needs a new one, and so does a track the device
     * took at another width, while the same shape needs only its buffered
     * state dropped.
     */
    private fun rebuildTempoFor(format: PcmFormat) {
        val old = tempoFilter
        if (old != null && old.format == format && old.tempo == tempo) {
            old.reset()
            return
        }
        old?.close()
        // None before it is a rate set while a file with no sound played, which
        // had no shape to build one for.
        tempoFilter = if (tempo == 1.0) null else TempoFilter(format, tempo)
    }

    private fun anchorTail() {
        queuedFrames = 0
        lastPositionSeen = sink.framePosition()
    }

    /**
     * Frames handed to the line that it has not played yet, settled against
     * the device as of now.
     *
     * A running balance rather than a difference from one fixed anchor,
     * because the anchor cannot be trusted for the life of a track: around a
     * flush some backends reconcile their frame counter non-monotonically --
     * the same behaviour [AudioClock]'s monotonic floor exists for -- and one
     * that settles BELOW the anchor taken at that flush leaves the balance
     * permanently in credit. The wait could then never finish on its own
     * condition again, which is precisely the failure this accounting
     * replaced, re-entered through the device instead of the container.
     * Crediting only forward motion costs at worst a tail called played
     * early, which stops nothing and cannot compound.
     */
    private fun framesQueued(): Long {
        val position = sink.framePosition()
        val played = position - lastPositionSeen
        lastPositionSeen = position
        if (played > 0) queuedFrames = (queuedFrames - played).coerceAtLeast(0)
        return queuedFrames
    }

    private fun startWatchdog() {
        watchdog = Thread(::runWatchdog, "skinema-audio-watchdog").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Frees video when the device dies silently and drives recovery. A
     * [PcmSink.write] that blocks without throwing -- a vanished ALSA sink,
     * a yanked USB DAC, a popped-out jack -- never reaches the catch in
     * [run], so a frozen frame position would freeze the picture with it.
     * A single write outstanding for [writeStallNanos] is the signal: the
     * clock detaches to wall time (video keeps moving) and the line is
     * closed so the stuck write returns -- which lets the audio thread run
     * [recover]. The watchdog stays alive across the outage to catch a
     * second loss once the device is back.
     *
     * It deliberately asks the device nothing, and the reason is that the
     * answer would be worthless rather than that the question would hang.
     * (It was written up as the latter: a line does answer position queries
     * under the same native monitor its write takes, but the write is a Java
     * polling loop that holds that monitor for one non-blocking native call
     * at a time and waits out the rest elsewhere, so a query is delayed by
     * an iteration and not by the write.) The device this exists to rescue
     * is one that has stopped answering honestly, and a frozen position
     * reads identically to a line that is merely paused. How long its own
     * write has been outstanding is a fact this side owns outright, and it
     * is enough: a live line takes at most its buffer's length to accept a
     * chunk, and the stall bound is an order of magnitude past that.
     */
    private fun runWatchdog() {
        val pollMs = (writeStallNanos / 4_000_000L).coerceIn(20L, 250L)
        while (!watchdogStop) {
            try {
                Thread.sleep(pollMs)
            } catch (_: InterruptedException) {
                // A wake, not the exit. An announced close wants the rescue
                // below while the write is still in the sink; the teardown
                // that does mean exit raises watchdogStop before it
                // interrupts, and the check below reads it.
            }
            if (watchdogStop) return
            val theClock = clock ?: continue
            // While recovery is in flight the audio thread is reopening the
            // line; do not fire a second time.
            if (deviceLost) continue
            // Nothing outstanding: the device may legitimately sit still.
            val since = writeInFlightSince
            if (since == 0L) continue
            // Two reasons to break a write out of the sink, and they are one
            // emergency: a device that stopped consuming, and a close
            // announced while the write sits in a sink the consumer is about
            // to take back. Waiting out the stall bound for the second would
            // put three seconds on an ordinary close.
            if (!closing && System.nanoTime() - since < writeStallNanos) continue
            theClock.detachToWallTime(readDevice = false)
            deviceLost = true
            runCatching { sink.close() }.onFailure { Debug.trace("audio sink close on stall", it) }
        }
    }

    /**
     * Device-loss recovery, on the audio thread. The watchdog has detached
     * the clock to wall time and closed the line, so video keeps moving and
     * the stuck write has returned. Reopen the device on a fixed cadence
     * ([recoveryIntervalMs], env SKINEMA_AUDIO_RECOVERY_MS) until it comes
     * back -- a popped-out jack or a re-routed sink can return seconds
     * later. On return, resync to where video advanced and rebase the clock
     * onto the fresh line so sound rejoins in step. Returns false when
     * close() intervenes, so the thread exits instead of parking in the
     * loop (#19).
     *
     * The wait between attempts is spent on the command queue rather than
     * asleep. An outage is unbounded by design -- a jack can come back in
     * seconds or never -- and a deaf wait made the whole of it dead time for
     * the player: seeks queued up unanswered, so the video side saw landings
     * it was owed and held every frame it had, and the state the reopen
     * restores was stale by exactly the commands nobody read.
     */
    private fun recover(): Boolean {
        while (!closing) {
            if (tryReopen()) return true
            val cmd = try {
                commands.poll(recoveryIntervalMs, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                return false
            } ?: continue
            if (!handle(cmd)) return false
        }
        return false
    }

    private fun tryReopen(): Boolean {
        val theClock = clock ?: return false
        return runCatching {
            // The line that carried two files is gone with what it held.
            join?.let { if (input is ResolvedInput.Live) advance(it, placed = false) else undoJoin() }
            // And whatever the stretcher held was on its way to that line.
            tempoFilter?.reset()
            // Resync to where video advanced on the wall clock: the outage
            // audio is dropped, sound rejoins in step rather than lagging.
            var resumeAt = theClock.mediaNanos()
            // Cropped there, since a seek lands ahead of where it is asked to.
            // A forward-only stream cannot seek, and its lane kept filling
            // through the outage: what it holds up to the clock is decoded and
            // dropped the same way, or the sound would play the outage back
            // behind the picture for good.
            val skipped = decoder?.let { cropAt(it, resumeAt) }
            pendingPcm = skipped?.remainder
            skipped?.let { resumeAt = it.anchorNanos }
            // The same shutter [guardedWrite] keeps, one step earlier. Opening
            // is not a write, but it reaches into the same object: a consumer's
            // sink is a device, a socket or a server connection that [close]
            // has already promised back, and open() starts it by contract.
            //
            // Asked HERE rather than at the top, because [recover] reads
            // [closing] once per attempt and the seek above sits between that
            // read and this call -- on a slow source that is milliseconds, not
            // the instruction or two the loop's own check leaves.
            //
            // Deliberately not tested. What is left is the gap between this
            // read and sink.open() on the next line, and there is no lever from
            // outside that lands a close inside it: the recovery loop answers a
            // Close from its own command poll long before, so a close announced
            // at any reachable moment exits through that instead. The guard is
            // a contract made true by construction, like the terminal Failed
            // state in the player.
            if (closing) return@runCatching false
            // The shape that was agreed when the device was last there, not a
            // fresh negotiation: recovery is answering an outage of the same
            // device, and a device that comes back narrower refuses this open
            // the way it would refuse any other.
            openLine(activeFormat ?: return@runCatching false)
            theClock.rebase(resumeAt, sampleRate)
            // open() starts the device by contract; honour a pause, landing
            // or end-of-stream that began during the outage.
            if (paused || awaitingLanding || isEnded) freezeSink()
            deviceLost = false
            true
        }.getOrElse {
            Debug.trace("audio device reopen", it)
            false
        }
    }

    private fun handle(cmd: Command): Boolean = when (cmd) {
        Command.Close -> false
        Command.Pause -> {
            if (!paused) {
                freezeSink()
                // The player stopped the clock when it was asked to pause, and
                // the line played on until this side got here.
                checkNotNull(clock).pauseWithDevice()
                paused = true
            }
            true
        }
        Command.Resume -> {
            if (paused) {
                // Mid-landing the sink must stay frozen; VideoLanded starts it.
                if (!awaitingLanding) runSink()
                checkNotNull(clock).resume()
                paused = false
            }
            true
        }
        is Command.Seek -> {
            // Coalesce the backlog: a burst of seeks needs one landing at
            // the final target, not a flush-and-anchor per press -- the
            // intermediate anchors are stale clock readings the video
            // side would chase. Landings interleaved in the burst only
            // matter if one follows the LAST seek.
            var target = cmd.ptsNanos
            var seen = cmd.advancesSeen
            var consumed = 1
            var landedAfter = false
            var landedAt = -1L
            while (true) {
                when (val next = commands.peek()) {
                    is Command.Seek -> {
                        commands.poll()
                        target = next.ptsNanos
                        seen = next.advancesSeen
                        consumed++
                        landedAfter = false
                    }
                    is Command.VideoLanded -> {
                        commands.poll()
                        landedAfter = true
                        landedAt = next.atNanos
                    }
                    else -> break
                }
            }
            val current = seen == advances
            if (current) performSeek(target)
            pendingSeeks.addAndGet(-consumed)
            if (current && landedAfter) finishLanding(landedAt)
            true
        }
        is Command.SwitchTrack -> {
            if (cmd.advancesSeen == advances) switchTrack(cmd.streamIndex)
            true
        }
        is Command.SetSource -> {
            try {
                cmd.done.complete(switchSource(cmd.input, cmd.alone, cmd.ahead, cmd.silent))
            } finally {
                // A throw ends this thread, and the caller is waiting. It is
                // no refusal by then, so it is answered like a side that left.
                cmd.done.complete(null)
            }
            true
        }
        is Command.SetNext -> {
            upNext = cmd.sound
            true
        }
        is Command.TakeNext -> {
            try {
                cmd.done.complete(giveNextBack(cmd.sound))
            } finally {
                // A throw ends this thread, which closes what it held.
                cmd.done.complete(NextFate.GONE)
            }
            true
        }
        is Command.SetTempo -> {
            applyTempo(cmd.tempo)
            true
        }
        is Command.VideoLanded -> {
            if (awaitingLanding) finishLanding(cmd.atNanos)
            true
        }
    }

    /**
     * The picture reported its landing. When this side has nothing left to
     * play, the picture's own pts is where the timeline belongs: the seek
     * that got here could not be cropped, so nothing anchored it.
     */
    private fun finishLanding(atNanos: Long) {
        awaitingLanding = false
        if (isEnded && atNanos >= 0) clock?.seek(atNanos)
        if (!paused && !isEnded) runSink()
        if (DEBUG_SEEK) System.err.println("[audio-seek] landed posAtStart=${sink.framePosition()}")
    }

    /**
     * Sample-precise seek: freeze the sink, land on the chunk covering the
     * target, crop the leading samples, re-anchor the clock at the exact
     * crop point, and hold the remainder as [pendingPcm] for the first
     * write after the sink runs again. Sound resumes when the video side
     * reports its own landing ([videoLanded]) -- the frozen sink freezes
     * the clock, so video lands against a standing target instead of
     * chasing a running one. Revives an ended pipeline.
     */
    private fun performSeek(targetNanos: Long) {
        val theClock = checkNotNull(clock)
        undoJoin()
        freezeSink()
        flushLine()
        if (DEBUG_SEEK) System.err.println("[audio-seek] target=${targetNanos / 1_000_000}ms posAtFlush=${sink.framePosition()}")
        pendingPcm = null
        // Whatever the stretcher buffered belongs to the old position.
        tempoFilter?.reset()
        awaitingLanding = true
        // A read that broke is tried again: the source may have recovered, and
        // one that has not says so again.
        brokenRead = null
        failure = null
        // Coming back from the end of the track: the clock was handed to the
        // wall when the sound ran out, and a seek that starts it again has to
        // hand it back to the device. Left detached it would pace the picture
        // off wall time while the DAC plays -- the two drift apart with
        // nothing to pull them together, which is the opposite of what an
        // audio-mastered clock is for.
        val wasEnded = isEnded
        isEnded = false
        // No decoder is a source with no sound in it, and it wants exactly what
        // a seek past the last sample gets: nothing to play, the timeline on
        // the wall, and the picture's own landing to place it.
        val crop = cropCurrent(targetNanos)
        if (crop == null) {
            // Seeked past the last sample, laps or not: this side is done.
            // Wrapping the sound to zero here made the SOUND decide where a
            // lap ends -- the mistake the orderly end of the track was already
            // cured of. A seek into a file's picture-only tail restarted the
            // track from the beginning under a picture that had legitimately
            // jumped forward, sawing media time back to zero with it.
            //
            // It does NOT place the timeline either: the target can be any
            // distance past the end of the file, and anchoring there put the
            // position beyond the duration, three times it for a seek that
            // overshot by that much. Where a finished file rests is the
            // player's to say, and it says so through [finishLanding].
            // Handing the clock to the wall is the same thing the orderly end
            // of the track does, so a picture still running is not stranded
            // on a device that stopped.
            failure = brokenRead
            isEnded = true
            theClock.detachToWallTime()
            return
        }
        if (wasEnded) theClock.rebase(crop.anchorNanos, crop.sampleRate) else theClock.seek(crop.anchorNanos)
        pendingPcm = crop.remainder
        if (DEBUG_SEEK) {
            System.err.println(
                "[audio-seek] anchored=${crop.anchorNanos / 1_000_000}ms posAtAnchor=${sink.framePosition()} pending=${crop.remainder.size}B",
            )
        }
    }

    /**
     * Switches to another audio stream in place. Two ordering rules carry
     * the correctness: FREEZE BEFORE READING THE PLAYHEAD (the line keeps
     * playing its buffered tail through any slower path, and a position read
     * before the freeze would rebase the mastered clock backward, the one move
     * the video side's invariants forbid), and OPEN-NEW-BEFORE-CLOSE-OLD, decoder and
     * line alike: a refused track leaves the old decoder and clock playing,
     * and a device that refuses the new rate degrades to the device-loss
     * path rather than ending this side.
     */
    private fun switchTrack(streamIndex: Int) {
        val theClock = clock ?: return
        // A source with no sound has no streams to choose between either, and
        // [tracks] is empty for it, so the refusal below covers that case too.
        // The file being heard, which behind a join is not the one being read.
        val current = join?.from ?: decoder ?: return
        if (join != null && input is ResolvedInput.Live) return
        if (streamIndex == current.streamIndex) return
        if (tracks.none { it.streamIndex == streamIndex }) return

        // Opened while the old track still sounds. It is the slow half, and it
        // asks nothing of the line, so a track that will not open costs the
        // listener nothing at all.
        val next = try {
            marking(input) { input.openSound(streamIndex, movable = true) }
        } catch (_: Throwable) {
            null
        } ?: return

        val wasAwaiting = awaitingLanding
        val asked = advances
        freezeSink()
        // The open can outlast what the line held of this file, and the track
        // was one of its own.
        crossJoin()
        if (advances != asked) {
            runCatching { next.close() }.onFailure { Debug.trace("closing a track of a file that is over", it) }
            if (!wasAwaiting && !paused && !isEnded) runSink()
            return
        }
        // Read the playhead between the freeze and the flush. The freeze is
        // what makes the reading safe to take; the flush is what destroys
        // the evidence, because a line that has dropped its queue can no
        // longer say how much of it was played and reports the lot. Taken
        // after it, this landed up to a whole line buffer ahead of the sound
        // the listener was on, and the new track was cropped that far in.
        val pos = theClock.mediaNanos()

        // Before the line lets go of anything, or a refusal here would have cost
        // the track that plays on what the line held of it.
        val probe = try {
            marking(input) { cropAt(next, pos) }
        } catch (t: Throwable) {
            Debug.trace("the new track would not be read at the playhead", t)
            null
        }
        if (probe == null) {
            // The new track ends before the playhead; refuse rather than
            // wrap the mastered clock mid-lap or strand a non-looping
            // player at a frozen anchor.
            runCatching { next.close() }.onFailure { Debug.trace("closing a track that ends before the playhead", it) }
            if (!wasAwaiting && !paused && !isEnded) runSink()
            return
        }
        flushLine()
        pendingPcm = null
        undoJoin()

        // Open-new-before-close-old runs all the way down to the device. The
        // line is what fails here in practice -- a device that cannot take
        // the new track's rate -- and the throw used to travel out of the
        // command handler and end the audio thread for good: the file went
        // silent, and the video side read the dead pipeline as a track that
        // had finished. The fresh line also restarts its frame position and
        // may run at another rate, which is why the rebase below reads both
        // at one anchor; between open and rebase the old base makes raw
        // readings negative, and the not-yet-reset monotonic floor clamps
        // that window.
        val kept = keepsLine(probe.format)
        val opened = runCatching { if (kept) checkNotNull(activeFormat) else openNegotiated(probe.format) }
        if (opened.isFailure) {
            Debug.trace("audio line open for track switch", opened.exceptionOrNull() ?: Throwable())
            runCatching { next.close() }.onFailure { Debug.trace("closing the track whose line would not open", it) }
            // The failed open may have dropped the old line on its way out,
            // so the sink is not necessarily playable any more. Hand that to
            // the recovery path, which reopens at the old rate against the
            // decoder still in hand.
            theClock.detachToWallTime()
            deviceLost = true
            return
        }
        // The device may have taken less than the track offers, and the crop in
        // hand is then in the wrong shape.
        val agreed = opened.getOrThrow()
        val crop = if (agreed == probe.format) probe else probe.narrowedTo(agreed, next)
        runCatching { current.close() }.onFailure { Debug.trace("closing the track being switched away from", it) }
        decoder = next
        brokenRead = null
        failure = null
        durationNanos = next.durationNanos
        // The new track has samples at the playhead, so this side is not
        // finished any more -- left set, the pump never feeds the fresh line
        // and the rebase below pins the mastered clock to a stopped device.
        isEnded = false
        val held = wasAwaiting || paused
        if (held && !kept) freezeSink() // open() starts the device by contract
        theClock.rebase(crop.anchorNanos, crop.sampleRate)
        // The stretcher is bound to the shape it was built for, rate and frame
        // alike; the new track may run at either.
        rebuildTempoFor(crop.format)
        pendingPcm = crop.remainder
        activeAudioTrack = next.streamIndex
        // A line that was kept is still in the freeze above.
        if (kept && !held) runSink()
        if (DEBUG_SEEK) {
            System.err.println(
                "[audio-switch] track=${next.streamIndex} anchored=${crop.anchorNanos / 1_000_000}ms rate=${crop.sampleRate}",
            )
        }
    }

    /**
     * Plays another file through the line this pipeline already holds.
     *
     * The new file is opened and its first samples decoded while the old one
     * still stands, and only then does the line let go of it. The line plays
     * out what it holds in the meantime, so the silence between the two is the
     * flush and not the open. Where a file's shape is the one the line is open
     * in, the line is not reopened either: see [keepsLine].
     *
     * What differs from [switchTrack] is where it lands. A track switch
     * continues at the playhead because the listener is in the middle of
     * something; this starts a file, so the crop is taken at zero and the clock
     * is rebased there.
     *
     * The sound then waits for the player the way it waits through a seek. The
     * video side lands the first frame of the new file and reports it, and only
     * then does the line run, so the two start together instead of the sound
     * running out ahead of a picture that is still opening.
     *
     * Sound [alone] is where a file can be refused, and the order above is what
     * leaves the old one untouched by it.
     *
     * @return why the file was refused, or null when the switch went through.
     */
    private fun switchSource(newInput: ResolvedInput, alone: Boolean, ahead: PreparedSound?, silent: Boolean): Throwable? {
        val theClock = clock ?: return null

        var refusal: Throwable? = null
        val sound = ahead ?: try {
            if (silent) null else prepareSound(newInput)
        } catch (t: Throwable) {
            refusal = t
            null
        }
        if (alone && sound == null) return refusal ?: LibavException("${newInput.label} carries no sound this build can play")
        val playedTo = try {
            crossJoin()
            dropLine(theClock)
        } catch (t: Throwable) {
            // The sink is the consumer's code. This ends the thread, and the
            // file it was about to take has no owner yet but this call.
            runCatching { sound?.close() }.onFailure { Debug.trace("closing a source the sink gave no way into", it) }
            throw t
        }
        undoJoin()
        if (!alone) {
            // The picture has changed files already, so there is no way back
            // from here: silent or not, the new one is what is playing.
            awaitingLanding = true
            input = newInput
        }
        if (sound == null) {
            goSilent(theClock)
            return null
        }
        val next = sound.decoder
        val probe = sound.crop
        val shape = activeFormat
        val kept = keepsLine(probe.format)
        // Open-new-before-close-old runs down to the device here as well. A
        // line that refuses everything the new file can be offered leaves this
        // side silent rather than dead: the thread and the sink stay, so a
        // later file this device can take still plays.
        val crop = try {
            val agreed = if (kept) checkNotNull(shape) else openNegotiated(probe.format)
            if (agreed == probe.format) probe else probe.narrowedTo(agreed, next)
        } catch (t: Throwable) {
            Debug.trace("audio line open for source switch", t)
            runCatching { next.close() }.onFailure { Debug.trace("closing the source whose line would not open", it) }
            if (!alone) {
                goSilent(theClock)
                return null
            }
            // The old file is still in hand and its line may not be, which is
            // an outage like any other: recovery opens the line in the old
            // file's shape and rejoins it where the clock carried it.
            activeFormat = shape
            lineSource = null
            theClock.seek(playedTo)
            theClock.detachToWallTime(readDevice = false)
            deviceLost = true
            return t
        }
        awaitingLanding = true
        runCatching { decoder?.close() }.onFailure { Debug.trace("closing the source being switched away from", it) }
        decoder = next
        publishFile(newInput, next)
        advancedTo = null
        brokenRead = null
        failure = null
        // There is sound at the start of this file, so this side is playing
        // again whatever the last one left behind.
        isEnded = false
        // open() starts the device by contract, and this switch is a landing:
        // the line holds until the player reports one. A kept line is still in
        // the freeze it was dropped under.
        if (!kept) freezeSink()
        theClock.rebase(crop.anchorNanos, crop.sampleRate)
        // The stretcher is bound to the shape it was built for, and the new
        // file may differ in either half of it.
        rebuildTempoFor(crop.format)
        pendingPcm = crop.remainder
        if (DEBUG_SEEK) {
            System.err.println("[audio-source] ${newInput.label} rate=${crop.sampleRate} anchored=${crop.anchorNanos / 1_000_000}ms")
        }
        return null
    }

    /**
     * Stops the line and throws away what it holds, for a switch that is about
     * to replace it. Answers how far the sound got, read between the two for
     * the reason [switchTrack] gives.
     */
    private fun dropLine(theClock: AudioClock): Long {
        freezeSink()
        val playedTo = theClock.mediaNanos()
        flushLine()
        pendingPcm = null
        tempoFilter?.reset()
        return playedTo
    }

    /**
     * The current source has nothing this side can play: a file with no audio
     * stream, one whose stream will not decode, or a device that refused its
     * rate.
     *
     * The thread and the sink are kept, which is the whole point. Ending here
     * instead would close a sink the consumer lent us and take the sound away
     * from every later file as well, where what actually happened is that one
     * file in a queue is silent. The timeline goes to the wall, exactly as it
     * does when a track plays out under a longer picture.
     */
    private fun goSilent(theClock: AudioClock) {
        runCatching { decoder?.close() }
            .onFailure { Debug.trace("closing the decoder of a source this side cannot play", it) }
        decoder = null
        brokenRead = null
        failure = null
        // The line is still open in its last shape, but nothing is being played
        // through it, and a consumer reading a format off a silent player would
        // be reading the previous file's.
        activeFormat = null
        durationNanos = null
        tracks = emptyList()
        activeAudioTrack = null
        tags = emptyMap()
        chapters = emptyList()
        coverArt = null
        isEnded = true
        // Detach first, place second: the detach carries over where the clock
        // reads now, and the seek is what moves it to the start of the file.
        theClock.detachToWallTime()
        theClock.seek(0)
    }

    /**
     * Playback-rate change. The sink's buffered tail was stretched at the
     * OLD tempo: re-anchoring the clock over it would leave a permanent
     * A/V offset of that tail's length times the tempo delta. So the
     * change is a mini-seek at the playhead -- freeze first, read the
     * position, rebuild the stretcher, re-scale the clock, re-crop the
     * stream sample-precise. Costs the same ~line-buffer hold as a seek.
     */
    private fun applyTempo(newTempo: Double) {
        if (newTempo == tempo) return
        val theClock = checkNotNull(clock)
        if (input is ResolvedInput.Live) {
            applyTempoOnward(theClock, newTempo)
            return
        }
        // Open-new-before-close-old: a stretcher that cannot build leaves
        // tempo, clock, stream and line untouched. A file with no sound has no
        // shape to build one for, and its time still runs at the new rate: the
        // next file with sound builds its own (see [rebuildTempoFor]).
        val shape = activeFormat
        val next = if (newTempo == 1.0 || shape == null) {
            null
        } else {
            try {
                TempoFilter(shape, newTempo)
            } catch (t: Throwable) {
                Debug.trace("no stretcher for tempo $newTempo", t)
                return
            }
        }
        val wasAwaiting = awaitingLanding
        crossJoin()
        undoJoin()
        freezeSink()
        // Between the freeze and the flush, for the reason [switchTrack]
        // gives -- and here the cost was the very thing this method exists
        // to avoid: a re-anchor over the buffered tail, leaving a permanent
        // A/V offset.
        val pos = theClock.mediaNanos()
        flushLine()
        tempoFilter?.close()
        tempoFilter = next
        tempo = newTempo
        theClock.setTempo(newTempo)

        pendingPcm = null
        val crop = cropCurrent(pos)
        if (crop == null) {
            // The playhead sits past the last sample; nothing to re-feed.
            theClock.seek(pos)
        } else {
            theClock.seek(crop.anchorNanos)
            pendingPcm = crop.remainder
        }
        if (!wasAwaiting && !paused && !isEnded) runSink()
        if (DEBUG_SEEK) {
            System.err.println("[audio-tempo] tempo=$newTempo anchored=${pos / 1_000_000}ms")
        }
    }

    /**
     * A rate change on a forward-only stream. The line is not flushed, since
     * what it holds cannot be read again and the crop after a flush would step
     * the clock past it: the stretcher is swapped for what comes next, and the
     * sound the line already holds plays out at the old rate.
     */
    private fun applyTempoOnward(theClock: AudioClock, newTempo: Double) {
        val next = if (newTempo == 1.0) {
            null
        } else {
            activeFormat?.let { shape ->
                try {
                    TempoFilter(shape, newTempo)
                } catch (t: Throwable) {
                    Debug.trace("no stretcher for tempo $newTempo", t)
                    return
                }
            }
        }
        tempoFilter?.close()
        tempoFilter = next
        tempo = newTempo
        theClock.setTempo(newTempo)
    }

    private enum class TailWait { PLAYED_OUT, INTERRUPTED, CLOSE }

    /**
     * Waits until the line has no sound left in it, while staying on the
     * command queue. The old sink.drain() deafened this thread for the
     * whole buffered tail, so a seek pressed near a loop wrap waited the
     * tail out for nothing (its first act is flushing that tail). A wall
     * deadline bounds the wait against a stalled device; past it the tail
     * is declared played.
     *
     * The question is "is there sound left", not "has the pipeline finished
     * its own shutdown": the player holds the end of a lap open until this
     * says yes, and every microsecond it overstays is a frozen picture.
     */
    private fun awaitTailPlayedOut(): TailWait {
        // The queued frames are the line's own, already stretched, and they
        // leave it at the line's rate -- tempo does not enter the wall
        // estimate the way it did when the wait was denominated in media time.
        val deadline = System.nanoTime() + queuedWallNanos() + TAIL_GRACE_NANOS
        while (framesQueued() > 0) {
            crossJoin()
            // Handed over while the last of this file was already playing out,
            // which is still in time.
            if (canJoin() || joinRevoked()) return TailWait.INTERRUPTED
            if (System.nanoTime() >= deadline) break
            val cmd = commands.poll(20, TimeUnit.MILLISECONDS) ?: continue
            return if (handle(cmd)) TailWait.INTERRUPTED else TailWait.CLOSE
        }
        return TailWait.PLAYED_OUT
    }

    /** How long the queued tail takes to leave the line, at its rate. */
    private fun queuedWallNanos(): Long {
        val frames = framesQueued()
        val rate = sampleRate.coerceAtLeast(1).toLong()
        // Quotient plus remainder, never a 64-bit product: frames * 1e9
        // overflows past a few hours of one uninterrupted anchor.
        return (frames / rate) * 1_000_000_000L + (frames % rate) * 1_000_000_000L / rate
    }

    private companion object {

        /**
         * Slack past the queued tail's own length before a device that
         * stopped consuming is declared finished. Only a stalled line ever
         * spends it: a live one empties on its own and ends the wait there.
         */
        const val TAIL_GRACE_NANOS = 500_000_000L

        /**
         * Rounds of reopen-and-fail before this side gives up on the device
         * and lets the player fall back to wall-clock playback. Three, because
         * one is a hiccup a reopen fixes and a fourth would be the same answer
         * as the third.
         */
        const val MAX_WRITE_FAILURES = 3

        /**
         * What [close] spends when this side is closed on its own. The player
         * passes its own deadline instead, so the whole teardown shares one
         * budget rather than taking this per side.
         */
        const val DEFAULT_CLOSE_BUDGET_NANOS = 5_000_000_000L

        /**
         * One write outstanding this long is a dead device; the watchdog
         * detaches the clock to wall time. A live line accepts a chunk
         * within its own buffer's length -- a fifth of a second here -- so
         * the bound is an order of magnitude clear of honest slowness.
         */
        const val DEFAULT_WRITE_STALL_NANOS = 3_000_000_000L

        /**
         * Cadence for retrying the device reopen after a mid-stream loss. A
         * val, not a const: SKINEMA_AUDIO_RECOVERY_MS overrides it so the
         * retry rate is tunable without a rebuild. Recovery keeps retrying
         * until the device returns or the player closes.
         */
        val DEFAULT_RECOVERY_INTERVAL_MS: Long =
            System.getenv("SKINEMA_AUDIO_RECOVERY_MS")?.toLongOrNull()?.coerceAtLeast(1L) ?: 400L

        // Same switch as VideoPlayer's landing diagnostics: the anchor
        // positions printed here are the forensics for the remaining
        // intermittent-freeze theory (device position reconciling around
        // a flush/restart).
        val DEBUG_SEEK = System.getenv("SKINEMA_DEBUG_SEEK") != null
    }
}

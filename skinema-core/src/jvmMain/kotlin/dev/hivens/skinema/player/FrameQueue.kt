package dev.hivens.skinema.player

import dev.hivens.skinema.libav.YuvPlanes

/**
 * Decoded-ahead inventory between the decode thread and the pacer thread:
 * a fixed ring of cells, each owning a reusable pixel array. The producer
 * converts into [writeCell] and [commit]s; the consumer peeks the head's
 * timing and [poll]s with a replacement array -- the cell's filled array
 * and the replacement swap owners, so frames cross the seam without a
 * copy and the arrays keep cycling between the queue and the mailbox.
 *
 * Single producer, single consumer; the producer's writeCell/commit/clear
 * must all run on one thread. The lock is held only for pointer turns --
 * pixel work happens outside it. A cleared cell can never surface: [poll]
 * hands out only what is committed at that instant, and the consumer
 * never holds a peeked cell across a wait.
 */
internal class FrameQueue(depth: Int) {

    internal class Cell {
        var rgba = ByteArray(0)

        // What [rgba] holds when it is not RGBA. See [VideoPlayer.FrameSlot.planes].
        var planes: YuvPlanes? = null
        var width = 0
        var height = 0
        var ptsNanos = 0L
    }

    /** A polled frame; the array's ownership moved to the caller. */
    internal class Frame(
        val rgba: ByteArray,
        val planes: YuvPlanes?,
        val width: Int,
        val height: Int,
        val ptsNanos: Long,
        val forced: Boolean,
    )

    /** Head snapshot for pace decisions; taken in one lock round. */
    internal class Head(
        val ptsNanos: Long,
        val forced: Boolean,
        val byteCount: Int,
    )

    // java.lang.Object, not Any: the wait/notifyAll monitor calls below
    // are not exposed on kotlin.Any.
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private val cells = Array(depth) { Cell() }
    private val forcedFlags = BooleanArray(depth)
    private var head = 0
    private var count = 0
    private var closed = false
    private var flushes = 0
    private var changes = 0L

    // -- Producer (decode thread) ---------------------------------------------

    val hasRoom: Boolean get() = synchronized(lock) { count < cells.size }

    /**
     * The next free cell. Resize its array and convert into it, then
     * [commit]. Stable across concurrent [poll]s: popping advances head
     * and shrinks count together, so the write index never moves.
     */
    fun writeCell(): Cell = synchronized(lock) {
        check(count < cells.size) { "no free cell; check hasRoom first" }
        cells[(head + count) % cells.size]
    }

    /**
     * Publishes the [writeCell] cell to the consumer. [forced] frames
     * bypass the pacer's state gate and late policy -- seek landings
     * (shown even mid-Paused) and chase guards (the fill side already
     * made the policy call; deciding twice double-drops).
     */
    fun commit(forced: Boolean = false) {
        synchronized(lock) {
            check(count < cells.size) { "commit without a writeCell" }
            forcedFlags[(head + count) % cells.size] = forced
            count++
            changes++
            lock.notifyAll()
        }
    }

    /**
     * Marks the head frame forced (a paused frame-step): the pacer
     * publishes it immediately, state gate and late policy aside.
     * Returns the head's pts, null when the queue is empty.
     */
    fun forceHead(): Long? = synchronized(lock) {
        if (count == 0) return null
        forcedFlags[head] = true
        changes++
        lock.notifyAll()
        cells[head].ptsNanos
    }

    /**
     * Drops every committed frame (seek flush). Producer-side only.
     * Wakes the consumer: a pacer sleeping out a stale head's wait must
     * notice the flush -- the landing that follows publishes immediately.
     */
    fun clear() {
        synchronized(lock) {
            count = 0
            flushes++
            changes++
            lock.notifyAll()
        }
    }

    /**
     * Wakes and permanently releases both sides. The decode thread calls it
     * in its teardown; a pacer that died calls it too, because the producer's
     * wait for a free cell asks only this question and nobody else would ever
     * answer it.
     */
    fun close() {
        synchronized(lock) {
            closed = true
            changes++
            lock.notifyAll()
        }
    }

    // -- Consumer (pacer thread) ----------------------------------------------

    val isEmpty: Boolean get() = synchronized(lock) { count == 0 }
    val isClosed: Boolean get() = synchronized(lock) { closed }

    /** Bumped by [clear]; lets the consumer reset clock-jump tracking. */
    val flushCount: Int get() = synchronized(lock) { flushes }

    fun peekHead(): Head? = synchronized(lock) {
        if (count == 0) return null
        val cell = cells[head]
        Head(cell.ptsNanos, forcedFlags[head], cell.rgba.size)
    }

    /**
     * The mutation counter: read it before a peek, then sleep with
     * [awaitChange] -- any mutation since that reading returns
     * immediately instead of sleeping out a stale timeout. Every
     * operation bumps it: the pacer waits out pace gaps on it, and the
     * seek path waits for a popped cell on it (a preview and a landing
     * commit back to back, so at depth 1 the second needs the first's
     * pop). An uninterruptible sleep on either side puts its full
     * length onto a landing.
     */
    fun changeTick(): Long = synchronized(lock) { changes }

    /** Blocks until the queue mutates past [sinceTick], or the timeout. */
    fun awaitChange(sinceTick: Long, timeoutNanos: Long) {
        synchronized(lock) {
            if (changes != sinceTick || closed) return
            // Object.wait(0, 0) is an indefinite wait, and every caller here
            // means "at most this long": a computed zero would park a thread
            // on a notify that its own next act was supposed to produce.
            if (timeoutNanos <= 0L) return
            lock.wait(timeoutNanos / 1_000_000L, (timeoutNanos % 1_000_000L).toInt())
        }
    }

    /**
     * Pops the head: the caller takes its array, the cell takes
     * [replacement] as future storage. Null when a concurrent [clear]
     * emptied the queue since the peek -- re-loop, never publish stale.
     */
    fun poll(replacement: ByteArray): Frame? = synchronized(lock) {
        // A closed queue hands out nothing, which the loop condition alone
        // does not guarantee: a publish already under way when the decode
        // thread closes runs to completion, and if its join then times out
        // the frame reaches the mailbox after the player has settled Closed.
        if (closed || count == 0) return null
        val cell = cells[head]
        val out = Frame(cell.rgba, cell.planes, cell.width, cell.height, cell.ptsNanos, forcedFlags[head])
        cell.rgba = replacement
        head = (head + 1) % cells.size
        count--
        changes++
        lock.notifyAll()
        out
    }

    /**
     * Drops the head the caller judged, and only that one.
     *
     * [sinceTick] is the reading taken before the peek the decision was made
     * on. Deciding to drop takes real time -- the clock reading in the middle
     * of it reaches the audio device -- and a seek in that window clears this
     * queue and commits its landing, so an unconditional drop discarded the
     * landing instead of the late frame it had judged. The picture then stayed
     * on the pre-seek frame while the position and the sound sat at the
     * target, and on an inexact seek nothing else was ever coming.
     *
     * Every other consumer operation already re-validates -- poll returns null
     * on an emptied queue, publish re-peeks -- so this one was the exception.
     * Returns false when the queue moved on and the caller should look again.
     */
    fun dropHead(sinceTick: Long): Boolean {
        synchronized(lock) {
            if (changes != sinceTick || count == 0) return false
            head = (head + 1) % cells.size
            count--
            changes++
            lock.notifyAll()
            return true
        }
    }
}

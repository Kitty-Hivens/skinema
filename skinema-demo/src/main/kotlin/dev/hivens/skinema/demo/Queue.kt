package dev.hivens.skinema.demo

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.player.VideoPlayer
import java.nio.file.Path

/**
 * A queue over one player: the order, the shuffle and what "next" means, which
 * the library leaves to whoever has a queue. What it asks of the player is two
 * calls, [VideoPlayer.setSource] for a press and [VideoPlayer.setNextSource]
 * for an item that is to follow without one.
 *
 * A player keeps the shape of its first file: one that shows a picture takes no
 * file with sound alone, and one playing sound alone plays a video without its
 * picture. So where a song and a video meet the queue goes on with a new player,
 * which [playing] moving with [player] still on the old one asks for, and that
 * is a pause no hand-over can take away.
 *
 * [onChange] is to be called whenever [VideoPlayer.changeCount] moves.
 */
class Queue(val items: List<Path>, private val hasPicture: (Path) -> Boolean) {

    /** The player in use, and null between two of them. */
    private var player: VideoPlayer? = null

    /** Moves when [playing] is to go on with a new player. */
    var generation by mutableIntStateOf(0)
        private set

    /** The play order, as indices into [items]. */
    var order by mutableStateOf(items.indices.toList())
        private set

    /** Which of [items] is playing. */
    var playing by mutableIntStateOf(0)
        private set

    /** Items the player would not take. They are passed over from then on. */
    var refused by mutableStateOf(emptyMap<Int, String>())
        private set

    /**
     * Whether each item is handed over ahead of time. Off, the next one is asked
     * for once the player reads Ended, which is the pause this is here to be
     * compared with.
     */
    var joined by mutableStateOf(true)
        private set

    // The item asked for and not answered for yet, whether by a press, and the
    // failure that stood before it, which a new one is told from.
    private var asked: Int? = null
    private var bySwitch = false
    private var failureBefore: Throwable? = null

    /** Goes on with [fresh], which was opened on the item [playing] names. */
    fun attach(fresh: VideoPlayer) {
        player = fresh
        asked = null
        handOver()
    }

    /** Goes on with a new player at [item]: another shape, or one after a player that has failed. */
    fun restart(item: Int) {
        player = null
        asked = null
        playing = item
        generation++
    }

    /** The same past an item that failed its player. */
    fun restartAfter(item: Int, why: Throwable) {
        refused = refused + (item to (why.message ?: why.toString()))
        other(item, 1)?.let(::restart)
    }

    private fun sameShape(item: Int) = hasPicture(items[item]) == hasPicture(items[playing])

    private fun input(item: Int) = MediaInput.File(items[item])

    /** The item [steps] on from [from] in the play order, past the ones refused. Null when there is no other. */
    private fun other(from: Int, steps: Int): Int? {
        var at = order.indexOf(from)
        repeat(order.size - 1) {
            at = Math.floorMod(at + steps, order.size)
            if (order[at] !in refused) return order[at]
        }
        return null
    }

    fun onChange() {
        val player = player ?: return
        val item = asked
        val failure = player.sourceFailure
        when {
            item != null && player.source == input(item) -> {
                playing = item
                asked = null
                handOver()
            }
            item != null && failure != null && failure !== failureBefore -> {
                refused = refused + (item to (failure.message ?: failure.toString()))
                asked = null
                if (bySwitch) other(item, 1)?.let(::play) else handOver()
            }
            item == null && player.state is VideoPlayer.State.Ended -> other(playing, 1)?.let(::play)
        }
    }

    fun play(item: Int) {
        val player = player ?: return
        if (item == playing && (asked == null || !bySwitch)) {
            player.seek(0)
            return
        }
        if (!sameShape(item)) {
            restart(item)
            return
        }
        ask(item, switch = true)
        player.setSource(input(item))
    }

    fun step(steps: Int) {
        other(asked?.takeIf { bySwitch } ?: playing, steps)?.let(::play)
    }

    fun shuffle(on: Boolean) {
        order = if (on) items.indices.shuffled() else items.indices.toList()
        if (!bySwitch || asked == null) handOver()
    }

    fun join(on: Boolean) {
        joined = on
        if (bySwitch && asked != null) return
        if (on) {
            handOver()
        } else {
            asked = null
            player?.setNextSource(null)
        }
    }

    private fun handOver() {
        if (!joined) return
        val player = player ?: return
        val item = other(playing, 1)?.takeIf(::sameShape)
        if (item == null) {
            asked = null
            player.setNextSource(null)
            return
        }
        ask(item, switch = false)
        player.setNextSource(input(item))
    }

    private fun ask(item: Int, switch: Boolean) {
        asked = item
        bySwitch = switch
        failureBefore = player?.sourceFailure
    }
}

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
 * [onChange] is to be called whenever [VideoPlayer.changeCount] moves.
 */
class Queue(private val player: VideoPlayer, val items: List<Path>, start: Int) {

    /** The play order, as indices into [items]. */
    var order by mutableStateOf(items.indices.toList())
        private set

    /** Which of [items] is playing. */
    var playing by mutableIntStateOf(start)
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

    init {
        handOver()
    }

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
            item == null && !joined && player.state is VideoPlayer.State.Ended -> other(playing, 1)?.let(::play)
        }
    }

    fun play(item: Int) {
        if (item == playing && asked == null) {
            player.seek(0)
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
            player.setNextSource(null)
        }
    }

    /** What follows, or null while a press is still being answered or nothing is handed over. */
    fun upcoming(): Int? = if (joined && !bySwitch) asked else null

    private fun handOver() {
        if (!joined) return
        val item = other(playing, 1) ?: return
        ask(item, switch = false)
        player.setNextSource(input(item))
    }

    private fun ask(item: Int, switch: Boolean) {
        asked = item
        bySwitch = switch
        failureBefore = player.sourceFailure
    }
}

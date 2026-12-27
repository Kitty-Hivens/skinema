package dev.hivens.skinema.demo

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.DropdownMenu
import androidx.compose.material.DropdownMenuItem
import androidx.compose.material.Slider
import androidx.compose.material.SliderDefaults
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import dev.hivens.skinema.audio.PcmFormat
import dev.hivens.skinema.compose.VideoScale
import dev.hivens.skinema.compose.VideoSurface
import dev.hivens.skinema.compose.rememberPlayerState
import dev.hivens.skinema.libav.AudioTrack
import dev.hivens.skinema.libav.Chapter
import dev.hivens.skinema.libav.HwAccel
import dev.hivens.skinema.libav.MediaInput
import dev.hivens.skinema.libav.SubtitleTrack
import dev.hivens.skinema.player.VideoPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.nameWithoutExtension
import kotlin.io.path.readLines
import org.jetbrains.skia.Image as SkiaImage

private const val SECOND = 1_000_000_000L
private const val SEEK_STEP = 10 * SECOND

/** How far before the end "To the seam" lands: long enough to settle into the sound before it changes. */
private const val BEFORE_SEAM = 4 * SECOND

/** How often the position is read while nothing else changes. */
private const val POSITION_TICK = SECOND / 10

private val RATES = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)

private val SOUND = setOf("mp3", "flac", "ogg", "opus", "m4a", "aac", "wav", "aiff", "mka")
private val PICTURE = setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "ts", "webp", "gif")
private val PLAYLIST = setOf("m3u", "m3u8")

private val Ground = Color(0xFF14161A)
private val Panel = Color(0xFF1C1F25)
private val Raised = Color(0xFF2A2E37)
private val Ink = Color(0xFFE8EAED)
private val Faint = Color(0xFF8B919C)
private val Accent = Color(0xFFE0A458)
private val Wrong = Color(0xFFE5746B)

private const val USAGE = "usage: skinema-demo <file, folder or .m3u playlist>... [sound] [subs=<file>] | seam[=mp3], and sink=libsound with either"

fun main(args: Array<String>) {
    val seam = args.firstOrNull { it == "seam" || it.startsWith("seam=") }
    val sink = args.firstOrNull { it.startsWith("sink=") }?.removePrefix("sink=")
    val files = args.filter { it != "sound" && it != seam && !it.startsWith("subs=") && !it.startsWith("sink=") }.map(Path::of).flatMap(::mediaUnder).distinct()
    val items = if (seam == null) files else seamPieces(seam.substringAfter('=', "flac"))
    require(items.isNotEmpty()) { USAGE }
    val options = Options(
        sound = "sound" in args || seam != null || items.size > 1,
        subtitles = args.firstOrNull { it.startsWith("subs=") }?.removePrefix("subs=")?.let(Path::of),
        readAhead = System.getProperty("skinema.demo.readAhead")?.toInt() ?: 1,
        volume = System.getProperty("skinema.demo.volume")?.toFloat() ?: 1f,
        hardware = System.getProperty("skinema.demo.hardware")?.let(HwAccel::valueOf) ?: HwAccel.OFF,
        output = when (sink) {
            null, "javasound" -> Sound.javaSound()
            "libsound" -> Sound.libsound()
            else -> throw IllegalArgumentException("sink=$sink is neither javasound nor libsound")
        },
    )
    application {
        var onKey: (KeyEvent) -> Boolean by remember { mutableStateOf({ false }) }
        Window(
            onCloseRequest = ::exitApplication,
            title = "skinema demo",
            state = rememberWindowState(size = DpSize(1120.dp, 680.dp)),
            onPreviewKeyEvent = { onKey(it) },
        ) {
            Deck(remember { Queue(items, ::hasPicture) }, options, onKeys = { onKey = it })
        }
    }
}

/** Whether [file] is played for its picture. By its name, which is all a queue knows before it opens one. */
private fun hasPicture(file: Path): Boolean = file.extension.lowercase() !in SOUND

/** [path] itself, the files a playlist names, or the media directly inside a folder in the order of their names. */
private fun mediaUnder(path: Path): List<Path> {
    if (path.extension.lowercase() in PLAYLIST) {
        return path.readLines().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { path.toAbsolutePath().parent.resolve(it) }
    }
    if (!path.isDirectory()) return listOf(path)
    return Files.list(path).use { found ->
        found.filter { it.isRegularFile() && it.extension.lowercase() in SOUND + PICTURE }.sorted().toList()
    }
}

private class Options(
    val sound: Boolean,
    val subtitles: Path?,
    val readAhead: Int,
    val volume: Float,
    val hardware: HwAccel,
    val output: Sound,
)

/** What the player says about itself, read in one go whenever something changed. */
private class Reading(player: VideoPlayer, output: Sound) {
    val position = player.positionNanos()
    val duration = player.durationNanos ?: 0L
    val rate = player.rate
    val loop = player.loop
    val tags = player.tags
    val cover = player.coverArt
    val chapter: Chapter? = player.chapters.lastOrNull { it.startNanos <= position }
    val format: PcmFormat? = player.activeAudioFormat
    val hardware = player.hardwareActive
    val tracks: List<AudioTrack> = player.audioTracks
    val track = player.activeAudioTrack
    val subtitles: List<SubtitleTrack> = player.subtitleTracks
    val subtitle = player.activeSubtitleTrack
    val ranEmpty = output.ranEmpty.get()
    val serverMissed = output.serverMissed?.get()
}

@Composable
private fun Deck(queue: Queue, options: Options, onKeys: ((KeyEvent) -> Boolean) -> Unit) {
    val items = queue.items
    // Kept here rather than in the player, since a queue can go through several.
    var volume by remember { mutableFloatStateOf(options.volume) }
    val player = remember(queue.generation) {
        VideoPlayer(
            MediaInput.File(items[queue.playing]),
            loop = items.size == 1,
            audio = options.sound,
            readAheadFrames = options.readAhead,
            hardware = options.hardware,
            volume = volume,
            sink = if (options.sound) options.output.sink() else null,
        )
    }
    var reading by remember(player) { mutableStateOf(Reading(player, options.output)) }
    DisposableEffect(player) {
        queue.attach(player)
        options.subtitles?.let { file ->
            player.addExternalSubtitles(file).firstOrNull()?.let { player.selectSubtitleTrack(it.id) }
        }
        onDispose { player.closeAsync() }
    }
    LaunchedEffect(player) {
        var seen = player.changeCount
        while (true) {
            reading = Reading(player, options.output)
            queue.onChange()
            seen = runInterruptible(Dispatchers.IO) { player.awaitChange(seen, POSITION_TICK) }
        }
    }
    val state = rememberPlayerState(player)
    val toggle = { if (player.state is VideoPlayer.State.Paused) player.resume() else player.pause() }
    DisposableEffect(player) {
        onKeys { event ->
            if (event.type != KeyEventType.KeyDown) return@onKeys false
            when (event.key) {
                Key.Spacebar -> toggle()
                Key.DirectionLeft -> player.seekBy(-SEEK_STEP, exact = false)
                Key.DirectionRight -> player.seekBy(SEEK_STEP, exact = false)
                Key.DirectionUp -> queue.step(-1)
                Key.DirectionDown -> queue.step(1)
                else -> return@onKeys false
            }
            true
        }
        onDispose { }
    }

    Row(Modifier.fillMaxSize().background(Ground)) {
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Stage(player, state, reading, items[queue.playing], Modifier.weight(1f).fillMaxWidth()) {
                (player.state as? VideoPlayer.State.Failed)?.let { queue.restartAfter(queue.playing, it.cause) }
            }
            Column(Modifier.fillMaxWidth().background(Panel).padding(horizontal = 16.dp, vertical = 10.dp)) {
                Timeline(player, reading)
                Transport(player, state, reading, queue, volume.takeIf { options.sound }, toggle) {
                    volume = it
                    player.setVolume(it)
                }
                Settings(player, reading, options.output, picture = hasPicture(items[queue.playing]))
            }
        }
        if (items.size > 1) QueueList(queue, Modifier.width(300.dp).fillMaxHeight())
    }
}

@Composable
private fun Stage(player: VideoPlayer, state: VideoPlayer.State, reading: Reading, file: Path, modifier: Modifier, onSkip: () -> Unit) {
    Box(modifier) {
        // For a file with sound alone. A video is its own title, and one drawn
        // under it would show past the edges of the picture.
        if (!hasPicture(file)) {
            Column(Modifier.align(Alignment.Center), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally) {
                reading.cover?.let { bytes ->
                    val bitmap = remember(bytes) { runCatching { SkiaImage.makeFromEncoded(bytes).toComposeImageBitmap() }.getOrNull() }
                    bitmap?.let { Image(it, contentDescription = null, modifier = Modifier.weight(1f, fill = false).padding(top = 24.dp)) }
                }
                Text(reading.tag("title") ?: file.nameWithoutExtension, color = Ink, fontSize = 22.sp, fontWeight = FontWeight.Medium)
                val by = listOfNotNull(reading.tag("artist"), reading.tag("album")).joinToString("  ·  ")
                if (by.isNotEmpty()) Text(by, color = Faint, fontSize = 14.sp)
            }
        }
        VideoSurface(player, Modifier.fillMaxSize(), scale = VideoScale.Fit)
        when (state) {
            is VideoPlayer.State.Failed -> Column(
                Modifier.align(Alignment.BottomCenter).padding(16.dp).clip(RoundedCornerShape(6.dp)).background(Raised).padding(14.dp),
                Arrangement.spacedBy(8.dp),
            ) {
                Text(state.cause.message ?: state.cause.toString(), color = Wrong, fontSize = 13.sp)
                Press("Go on with the next file", onClick = onSkip)
            }
            is VideoPlayer.State.Opening, is VideoPlayer.State.Seeking -> Text(
                if (state is VideoPlayer.State.Opening) "opening" else "seeking",
                Modifier.align(Alignment.TopEnd).padding(16.dp), color = Faint, fontSize = 13.sp,
            )
            else -> {}
        }
    }
}

/** A tag by name, whichever case the container writes it in. */
private fun Reading.tag(name: String): String? = tags.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

@Composable
private fun Timeline(player: VideoPlayer, reading: Reading) {
    var drag by remember(player) { mutableStateOf<Long?>(null) }
    var scrubbed by remember(player) { mutableStateOf(false) }
    val duration = reading.duration
    val at = drag ?: reading.position
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(clock(at), Modifier.width(76.dp), color = Ink, fontSize = 13.sp)
        // A press goes to the exact frame. Dragging on from it scrubs on
        // keyframes, which answer at once, and letting go settles on the exact
        // one again.
        Slider(
            value = if (duration > 0) (at.toFloat() / duration).coerceIn(0f, 1f) else 0f,
            onValueChange = {
                val target = (it * duration).toLong()
                scrubbed = drag != null
                drag = target
                player.seek(target, exact = !scrubbed)
            },
            onValueChangeFinished = {
                drag?.takeIf { scrubbed }?.let { player.seek(it, exact = true) }
                drag = null
            },
            modifier = Modifier.weight(1f),
            enabled = duration > 0 && player.seekable,
            colors = sliderColours(),
        )
        Text(if (duration > 0) clock(duration) else "--:--", Modifier.padding(start = 12.dp), color = Faint, fontSize = 13.sp)
    }
}

@Composable
private fun Transport(
    player: VideoPlayer,
    state: VideoPlayer.State,
    reading: Reading,
    queue: Queue,
    volume: Float?,
    toggle: () -> Unit,
    onVolume: (Float) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        val many = queue.items.size > 1
        if (many) Press("Previous") { queue.step(-1) }
        Press("-10 s") { player.seekBy(-SEEK_STEP, exact = false) }
        Press(if (state is VideoPlayer.State.Paused) "Play" else "Pause", main = true, onClick = toggle)
        Press("+10 s") { player.seekBy(SEEK_STEP, exact = false) }
        if (many) {
            Press("Next") { queue.step(1) }
            Press("To the seam") { player.seek((reading.duration - BEFORE_SEAM).coerceAtLeast(0)) }
        }
        Spacer(Modifier.weight(1f))
        reading.chapter?.title?.let { Text(it, color = Faint, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        if (volume != null) {
            Text("Volume", color = Faint, fontSize = 13.sp)
            Slider(
                value = volume,
                onValueChange = onVolume,
                modifier = Modifier.width(120.dp),
                colors = sliderColours(),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Settings(player: VideoPlayer, reading: Reading, output: Sound, picture: Boolean) {
    FlowRow(Modifier.fillMaxWidth().padding(top = 6.dp), Arrangement.spacedBy(6.dp), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        Choice(rateName(reading.rate), RATES.map { rateName(it) to { player.setRate(it) } }, RATES.indexOf(reading.rate))
        Press(if (reading.loop) "Repeating this file" else "Repeat this file", on = reading.loop) { player.loop = !reading.loop }
        if (picture) {
            Press("Frame back") { player.stepBackward() }
            Press("Frame on") { player.stepForward() }
        }
        if (reading.tracks.size > 1) {
            val active = reading.tracks.indexOfFirst { it.streamIndex == reading.track }
            Choice(
                reading.tracks.getOrNull(active)?.let(::trackName) ?: "Sound",
                reading.tracks.map { trackName(it) to { player.selectAudioTrack(it.streamIndex) } },
                active,
            )
        }
        if (reading.subtitles.isNotEmpty()) {
            val active = reading.subtitles.indexOfFirst { it.id == reading.subtitle }
            Choice(
                reading.subtitles.getOrNull(active)?.let(::subtitleName) ?: "No subtitles",
                listOf("No subtitles" to { player.selectSubtitleTrack(null) }) +
                    reading.subtitles.map { subtitleName(it) to { player.selectSubtitleTrack(it.id) } },
                active + 1,
            )
        }
        val facts = listOfNotNull(
            reading.format?.let { "${it.sampleRate} Hz, ${it.layout}, ${it.encoding}" },
            "through ${output.name}".takeIf { reading.format != null },
            "decoded on the GPU".takeIf { reading.hardware },
        )
        Text(facts.joinToString("   "), color = Faint, fontSize = 13.sp)
        if (reading.format != null) {
            val breaks = listOfNotNull(
                "line ran empty: ${reading.ranEmpty}",
                reading.serverMissed?.let { "missed by the server: $it" },
            )
            val broke = reading.ranEmpty > 0 || (reading.serverMissed ?: 0) > 0
            Text(breaks.joinToString("   "), color = if (broke) Wrong else Faint, fontSize = 13.sp)
        }
    }
}

@Composable
private fun QueueList(queue: Queue, modifier: Modifier) {
    var shuffled by remember(queue) { mutableStateOf(false) }
    val names = remember(queue) { listNames(queue.items) }
    Column(modifier.background(Panel).padding(14.dp), Arrangement.spacedBy(10.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Press("Joined", on = queue.joined) { queue.join(true) }
            Press("After the end", on = !queue.joined) { queue.join(false) }
            Press("Shuffle", on = shuffled) {
                shuffled = !shuffled
                queue.shuffle(shuffled)
            }
        }
        Text(
            if (queue.joined) "Each file is handed over ahead of time and follows the one before it."
            else "Each file is asked for once the one before it has ended.",
            color = Faint, fontSize = 12.sp,
        )
        LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            itemsIndexed(queue.order) { _, item ->
                val playing = item == queue.playing
                val refusal = queue.refused[item]
                Column(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp))
                        .background(if (playing) Raised else Color.Transparent)
                        .clickable { queue.play(item) }
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                ) {
                    val colour = if (refusal != null) Faint else if (playing) Accent else Ink
                    Text(names[item], color = colour, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    refusal?.let { Text(it, color = Wrong, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                }
            }
        }
    }
}

/** What each file is listed as: its name, and its folder first where several share one. */
private fun listNames(items: List<Path>): List<String> {
    val taken = items.groupingBy { it.name }.eachCount()
    return items.map { if (taken.getValue(it.name) > 1) "${it.toAbsolutePath().parent.name}/${it.name}" else it.name }
}

@Composable
private fun Press(label: String, main: Boolean = false, on: Boolean = false, onClick: () -> Unit) {
    Text(
        label,
        Modifier.clip(RoundedCornerShape(5.dp))
            .background(if (main) Accent else Raised)
            .clickable(onClick = onClick)
            .padding(horizontal = if (main) 18.dp else 11.dp, vertical = 7.dp),
        color = if (main) Ground else if (on) Accent else Ink,
        fontSize = 13.sp,
        maxLines = 1,
    )
}

@Composable
private fun Choice(label: String, options: List<Pair<String, () -> Unit>>, chosen: Int) {
    var open by remember { mutableStateOf(false) }
    Box {
        Press(label) { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }, modifier = Modifier.background(Raised)) {
            options.forEachIndexed { i, (name, choose) ->
                DropdownMenuItem(onClick = {
                    choose()
                    open = false
                }) {
                    Text(name, color = if (i == chosen) Accent else Ink, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun sliderColours() = SliderDefaults.colors(
    thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Raised, disabledThumbColor = Faint,
)

private fun clock(nanos: Long): String {
    val tenths = nanos.coerceAtLeast(0) / (SECOND / 10)
    return "%d:%02d.%d".format(tenths / 600, tenths / 10 % 60, tenths % 10)
}

private fun rateName(rate: Float): String = if (rate % 1f == 0f) "${rate.toInt()}x" else "${rate}x"

private fun trackName(track: AudioTrack): String =
    listOfNotNull(track.language ?: "und", track.title, "${track.sampleRate / 1000} kHz").joinToString(" ")

private fun subtitleName(track: SubtitleTrack): String =
    listOfNotNull(track.language ?: "und", track.title, "(${track.codecName})", "from a file".takeIf { track.externalPath != null })
        .joinToString(" ")

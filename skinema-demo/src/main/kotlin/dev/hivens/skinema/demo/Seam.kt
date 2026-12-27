package dev.hivens.skinema.demo

import java.nio.file.Files
import java.nio.file.Path

private const val RATE = 48_000
private const val PIECES = 4
private const val PIECE_FRAMES = 4 * RATE

/**
 * One chord that never stops, cut into files at the sample: whatever is heard
 * where one ends and the next begins was put there by the player. A held tone
 * is the hardest case there is. Under music a gap of a few milliseconds passes
 * for the music, and here it is a click.
 *
 * As [format] flac the pieces hold exactly the samples between the cuts. An mp3
 * is coded piece by piece, so its own coding can be heard faintly at the seams
 * whatever plays it. The pause between two of them cannot.
 */
fun seamPieces(format: String): List<Path> {
    val dir = Files.createTempDirectory("skinema-seam")
    Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
    // A whole number of turns in the length of it all, so the last piece runs
    // into the first as well when the queue comes round.
    val chord = listOf(220.0, 277.1875, 329.625, 440.0).joinToString("+") { "sin(2*PI*$it*t)" }
    val codec = if (format == "mp3") listOf("-c:a", "libmp3lame", "-b:a", "256k") else listOf("-c:a", "flac")
    return List(PIECES) { i ->
        val piece = dir.resolve("chord, part ${i + 1}.$format")
        val command = listOf(
            "ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", "aevalsrc=0.05*($chord):s=$RATE:d=${PIECES * PIECE_FRAMES / RATE}",
            "-af", "atrim=start_sample=${i * PIECE_FRAMES}:end_sample=${(i + 1) * PIECE_FRAMES},asetpts=N,aformat=sample_fmts=s16",
            "-ac", "2", "-metadata", "title=Chord, part ${i + 1}",
        ) + codec + piece.toString()
        val process = ProcessBuilder(command).inheritIO().start()
        check(process.waitFor() == 0) { "ffmpeg did not make $piece" }
        piece
    }
}

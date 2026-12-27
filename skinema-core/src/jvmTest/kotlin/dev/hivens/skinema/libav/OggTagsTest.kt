package dev.hivens.skinema.libav

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Ogg keeps what a file is called on its streams, and every other container on itself. */
class OggTagsTest {

    private val dir: Path = Files.createTempDirectory("skinema-ogg-tags")

    @BeforeTest
    fun gate() = Fixtures.assumeDecodeEnvironment()

    @AfterTest
    fun cleanup() {
        dir.toFile().deleteRecursively()
    }

    private fun song(name: String, codec: String): Path = Fixtures.generate(
        dir.resolve(name),
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
        "-metadata", "title=A song", "-metadata", "artist=A band", "-metadata:s:a", "language=eng", "-c:a", codec,
    )

    private fun tagsOf(file: Path): Map<String, String> = assertNotNull(AudioDecoder.openOrNull(file, null)).use { it.tags }

    @Test
    fun `a song in Ogg says what it is`() {
        val songs = listOf(song("flac.oga", "flac")) +
            listOf("libopus" to "opus.opus", "libvorbis" to "vorbis.ogg").filter { Fixtures.hasCliEncoder(it.first) }.map { song(it.second, it.first) }
        for (file in songs) {
            val tags = tagsOf(file)
            assertEquals("A song", tags["title"], "${file.fileName}: $tags")
            assertEquals("A band", tags["artist"], "${file.fileName}: $tags")
        }
    }

    @Test
    fun `it says so as a stream that reads forward only`() {
        val bytes = Files.newInputStream(song("live.oga", "flac"))
        val source = object : MediaSource {
            override fun read(dst: ByteArray, offset: Int, length: Int): Int = bytes.read(dst, offset, length)
            override fun close() = bytes.close()
        }
        SharedDemux.open(source).use { assertEquals("A song", it.tags["title"]) }
    }

    /** Two streams, two titles. The film is called what its picture is. */
    @Test
    fun `a film in Ogg is called what its picture is and not its sound`() {
        Fixtures.assumeFormats()
        Fixtures.assumeEncoder("libtheora")
        val film = Fixtures.generate(
            dir.resolve("film.ogv"),
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1",
            "-f", "lavfi", "-i", "testsrc2=size=64x48:rate=10:duration=1",
            "-map", "0", "-map", "1", "-metadata:s:a", "title=Commentary", "-metadata:s:v", "title=A film",
            "-c:a", "flac", "-c:v", "libtheora",
        )
        assertEquals("A film", VideoDecoder.open(film).use { it.tags()["title"] })
    }

    @Test
    fun `the title of a track in any other container is not the file's`() {
        val file = Fixtures.generate(
            dir.resolve("track.mka"),
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=1", "-metadata:s:a", "title=Commentary", "-c:a", "flac",
        )
        assertNull(tagsOf(file)["title"])
    }
}

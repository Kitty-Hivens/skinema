package dev.hivens.skinema.check

import dev.hivens.skinema.libav.VideoDecoder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The part of [GpuCheck] that decides what somebody else's machine is said to
 * do. No card is needed for it: the pictures are made up here, and a process
 * that ends by itself does so for a reason of its own.
 */
class GpuCheckTest {

    /** Two by two pictures at [times], every byte [level]. */
    private fun pictures(vararg times: Long, level: Int = 100, width: Int = 2): () -> VideoDecoder.RgbaFrame? {
        val left = times.iterator()
        return { if (left.hasNext()) VideoDecoder.RgbaFrame(width, 2, left.next(), ByteArray(width * 8) { level.toByte() }) else null }
    }

    @Test
    fun `two decodes alike are the same to the last bit`() {
        val all = compare(pictures(0, 1, 2), pictures(0, 1, 2)) { true }
        assertTrue(all.same)
        assertEquals(3 to 3, all.pictures to all.onCard)
        assertEquals("the same to the last bit", all.describe())
        assertEquals("OK", verdict(all, all))
    }

    @Test
    fun `a picture that differs is measured, and the worst one is named`() {
        var shown = 0
        val card = pictures(0, 1_000_000_000, 2_000_000_000)
        val all = compare(pictures(0, 1_000_000_000, 2_000_000_000), {
            card()?.also { if (shown++ == 1) it.rgba[5] = 0 }
        }) { true }
        assertFalse(all.same, "one byte of sixteen is a hundred off, which is six on average")
        assertEquals(100, all.worstPoint)
        assertEquals(1_000_000_000, all.worstAtNanos)
        assertContains(all.describe(), "6.250 of 255")
        assertTrue(verdict(all, all).startsWith(BAD))
    }

    @Test
    fun `rounding on the way to RGBA is not a difference`() {
        val all = compare(pictures(0, 1), pictures(0, 1).let { card -> { card()?.also { it.rgba[0] = 101 } } }) { true }
        assertTrue(all.worst > 0 && all.same)
    }

    /** One lost picture costs itself, and those after it are still held against their own. */
    @Test
    fun `lost and invented pictures are counted and do not shift the rest`() {
        val all = compare(pictures(0, 1, 2, 3, 4), pictures(0, 2, 3, 5)) { true }
        assertEquals(listOf(3, 2, 1), listOf(all.pictures, all.missing, all.extra))
        assertEquals(0.0, all.worst, "the three both gave are alike")
        assertFalse(all.same)
        assertContains(all.describe(), "2 missing, 1 too many")
    }

    @Test
    fun `a picture of another size is as wrong as a picture can be`() {
        assertEquals(255.0, compare(pictures(0), pictures(0, width = 3)) { true }.worst)
    }

    @Test
    fun `no pictures at all are not alike`() {
        assertFalse(compare(pictures(), pictures()) { true }.same)
    }

    @Test
    fun `what the card declines is not held against it`() {
        val none = compare(pictures(0, 1), pictures(0, 1)) { false }
        assertEquals("OK, decoded on the CPU: the card does not take this one", verdict(none, none))
        assertEquals("OK, decoded on the CPU: no card opens this way", verdict(none, none, opens = false))
        var asked = 0
        val some = compare(pictures(0, 1), pictures(0, 1)) { asked++ == 0 }
        assertTrue(verdict(some, some).startsWith("OK, and moved to the CPU"))
        val wrongAfterSeek = compare(pictures(0), pictures(0, level = 0)) { true }
        assertTrue(verdict(none, wrongAfterSeek).startsWith(BAD), "a seek that lands wrong counts as much")
    }

    private val java = ProcessHandle.current().info().command().orElseThrow()

    @Test
    fun `a clip whose process ends by itself is bad, and what came before is kept`() {
        val said = mutableListOf<String>()
        val gone = runClip(listOf(java, "-version", "--no-such-option"), 60_000) { said += it }
        assertTrue(gone.result.startsWith("$BAD: the process ended"), gone.result)
        val quiet = runClip(listOf(java, "--version"), 60_000) { said += it }
        assertEquals("$BAD: the process ended with nothing said", quiet.result)
        assertTrue(said.isNotEmpty(), "its lines are handed on as they come")
    }

    /** A line about each picture, told apart by an address alone, would push out the one that says why. */
    @Test
    fun `a line of the log is kept once, whatever address it names`() {
        val program = """
            for (int i = 0; i < 50; i++) System.err.printf("[h264 @ 0000%x] no surface%n", 4096 + i);
            System.err.println("[h264 @ 0x55aa] the reason");
        """.trimIndent()
        val file = Files.createTempFile("log", ".java")
        try {
            Files.writeString(file, "public class Log { public static void main(String[] a) { $program } }")
            assertEquals(listOf("[h264] no surface", "[h264] the reason"), runClip(listOf(java, file.toString()), 60_000) {}.log)
        } finally {
            Files.delete(file)
        }
    }

    @Test
    fun `a clip that hangs is stopped`() {
        assertContains(runClip(listOf(java, "--version"), 0) {}.result, "hung")
    }

    @Test
    fun `no path of the machine reaches the report`() {
        val hide = hiding(Path.of("/home/somebody/Downloads/check"), "/home/somebody")
        assertEquals("cannot open <folder>/clips/a.mp4", hide("cannot open /home/somebody/Downloads/check/clips/a.mp4"))
        assertEquals("<folder>/.cache and <folder>", hide("/home/somebody/.cache and /HOME/SOMEBODY"))
        assertEquals("nothing to hide", hiding(Path.of("/"), null)("nothing to hide"))
    }
}

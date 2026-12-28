package dev.hivens.skinema.libav

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Which card is opened on a machine with several, decided without one. The
 * answers of the cards are made up here, a negative one being FFmpeg's refusal.
 */
class HwDevicesTest {

    private val asked = mutableListOf<String?>()

    /** A machine whose cards answer as [answers] says, null being the one FFmpeg takes by itself. */
    private fun machine(vararg answers: Pair<String?, Int>): (String?) -> Int = { node ->
        asked += node
        answers.toMap().getValue(node)
    }

    @Test
    fun `a default that opens is taken, and no other card is looked for`() {
        assertEquals(0, HwDevices.openFirst({ error("the nodes were listed") }, machine(null to 0)))
        assertEquals(listOf<String?>(null), asked)
    }

    @Test
    fun `a first card without a driver leaves the next one to be asked`() {
        val open = machine(null to -5, "renderD128" to -5, "renderD129" to 0, "renderD130" to 0)
        assertEquals(0, HwDevices.openFirst({ listOf("renderD128", "renderD129", "renderD130") }, open))
        assertEquals(listOf(null, "renderD128", "renderD129"), asked, "in order, and no further than the one that opens")
    }

    @Test
    fun `where no card opens the answer is the default's`() {
        val open = machine(null to -5, "renderD128" to -22, "renderD129" to -13)
        assertEquals(-5, HwDevices.openFirst({ listOf("renderD128", "renderD129") }, open))
        assertEquals(-5, HwDevices.openFirst({ emptyList() }, machine(null to -5)))
    }

    @Test
    fun `render nodes come by their number and nothing else comes with them`() {
        val folder = Files.createTempDirectory("skinema-dri")
        try {
            for (name in listOf("renderD1000", "card0", "renderD129", "by-path", "renderD128", "renderD")) {
                Files.createFile(folder.resolve(name))
            }
            assertEquals(
                listOf("renderD128", "renderD129", "renderD1000").map { folder.resolve(it).toString() },
                HwDevices.renderNodes(folder),
            )
            assertEquals(emptyList(), HwDevices.renderNodes(folder.resolve("missing")))
        } finally {
            folder.toFile().deleteRecursively()
        }
    }
}

package dev.hivens.skinema.libav

import dev.hivens.skinema.libav.HwDownload.Way
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class HwDownloadTest {

    /** Runs [download] over pictures that cost [transfer] and [mapped], and answers the ways they went. */
    private fun run(download: HwDownload, pictures: Int, transfer: Long, mapped: Long): List<Way> =
        List(pictures) {
            val way = download.next()
            download.took(way, if (way == Way.MAPPED) mapped else transfer)
            way
        }

    @Test
    fun `a device that is not to be mapped is only ever transferred from`() {
        val download = HwDownload(mayMap = false)
        assertTrue(run(download, pictures = 12, transfer = 20, mapped = 1).all { it == Way.TRANSFER })
        assertEquals(0, download.mappedPictures)
    }

    @Test
    fun `the first picture is transferred, then the two ways take turns`() {
        val ways = run(HwDownload(mayMap = true), pictures = 7, transfer = 20, mapped = 10)
        assertEquals(
            listOf(Way.TRANSFER, Way.MAPPED, Way.TRANSFER, Way.MAPPED, Way.TRANSFER, Way.MAPPED, Way.TRANSFER),
            ways,
        )
    }

    @Test
    fun `the faster way is kept once both are measured`() {
        val faster = HwDownload(mayMap = true)
        run(faster, pictures = 7, transfer = 24, mapped = 10)
        assertTrue(run(faster, pictures = 20, transfer = 24, mapped = 10).all { it == Way.MAPPED })

        val slower = HwDownload(mayMap = true)
        run(slower, pictures = 7, transfer = 10, mapped = 24)
        assertTrue(run(slower, pictures = 20, transfer = 10, mapped = 24).all { it == Way.TRANSFER })
    }

    /**
     * The first picture pays for what is set up once, and counted it would
     * make the transfer look slow on every device.
     */
    @Test
    fun `the first picture is not a measurement`() {
        val download = HwDownload(mayMap = true)
        download.took(download.next(), 1_000)
        run(download, pictures = 6, transfer = 10, mapped = 10)
        assertEquals(Way.TRANSFER, download.next())
    }

    @Test
    fun `a device that refuses a mapping is not asked again`() {
        val download = HwDownload(mayMap = true)
        run(download, pictures = 2, transfer = 24, mapped = 10)
        download.refuseMapping()
        assertTrue(run(download, pictures = 20, transfer = 24, mapped = 10).all { it == Way.TRANSFER })
    }

    /**
     * What a picture is brought down into has changed, planes where it was
     * RGBA or the other way, so a choice made on the old cost is made again.
     */
    @Test
    fun `a settled choice is reopened when the sampling restarts`() {
        val download = HwDownload(mayMap = true)
        run(download, pictures = 7, transfer = 24, mapped = 10)
        assertEquals(Way.MAPPED, download.next(), "mapping must have won the first time")

        download.restartSampling()

        val sampled = run(download, pictures = 6, transfer = 10, mapped = 24)
        assertEquals(3, sampled.count { it == Way.MAPPED }, "both ways are timed again, went $sampled")
        assertTrue(run(download, pictures = 20, transfer = 10, mapped = 24).all { it == Way.TRANSFER }, "and the new cost decides")
    }

    @Test
    fun `a restart does not bring mapping back to a device that cannot map`() {
        val refused = HwDownload(mayMap = true)
        run(refused, pictures = 2, transfer = 24, mapped = 10)
        refused.refuseMapping()
        refused.restartSampling()
        assertTrue(run(refused, pictures = 20, transfer = 24, mapped = 10).all { it == Way.TRANSFER })

        val never = HwDownload(mayMap = false)
        never.restartSampling()
        assertTrue(run(never, pictures = 20, transfer = 24, mapped = 10).all { it == Way.TRANSFER })
    }

    @Test
    fun `mapping has to win by a tenth, on the best picture of each`() {
        assertTrue(mappingIsFaster(transferNanos = listOf(100, 100, 100), mappedNanos = listOf(90, 90, 90)))
        assertFalse(mappingIsFaster(transferNanos = listOf(100, 100, 100), mappedNanos = listOf(91, 91, 91)))
        // One picture that met a pause decides nothing either way.
        assertTrue(mappingIsFaster(transferNanos = listOf(100, 100, 100), mappedNanos = listOf(900, 50, 60)))
        assertFalse(mappingIsFaster(transferNanos = listOf(900, 50, 60), mappedNanos = listOf(46, 46, 46)))
    }
}

package dev.hivens.skinema.skiko

import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorSpace
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Drawn on a raster surface, where the shader runs on the CPU. The arithmetic
 * is the same one a GPU does, and a raster surface is what every runner has.
 */
class VideoPlanesImageTest {

    private companion object {
        const val KR_709 = 0.2126f
        const val KB_709 = 0.0722f
    }

    /** The pixels a draw left behind, as ARGB. */
    private class Drawn(val width: Int, val height: Int, private val argb: IntArray) {
        fun at(x: Int, y: Int): Int = argb[y * width + x]
        fun red(x: Int, y: Int): Int = (at(x, y) shr 16) and 0xFF
        fun green(x: Int, y: Int): Int = (at(x, y) shr 8) and 0xFF
        fun blue(x: Int, y: Int): Int = at(x, y) and 0xFF
        fun rgb(x: Int, y: Int): Triple<Int, Int, Int> = Triple(red(x, y), green(x, y), blue(x, y))
        val uniform: Boolean get() = argb.all { it == argb[0] }
    }

    /** [frame] drawn into [dst] on a transparent surface of [width] x [height]. */
    private fun drawn(
        frame: VideoPlanesImage.Frame,
        width: Int = frame.width,
        height: Int = frame.height,
        dst: Rect = Rect.makeWH(width.toFloat(), height.toFloat()),
    ): Drawn = Surface.makeRasterN32Premul(width, height).use { surface ->
        frame.draw(surface.canvas, dst)
        surface.makeImageSnapshot().use { image ->
            val pixels = assertNotNull(image.peekPixels(), "a raster surface must be readable")
            Drawn(width, height, IntArray(width * height) { pixels.getColor(it % width, it / width) })
        }
    }

    private fun solid(width: Int, height: Int, y: Int, cb: Int, cr: Int): ByteArray {
        val luma = width * height
        val chroma = ((width + 1) / 2) * ((height + 1) / 2)
        val planes = ByteArray(luma + 2 * chroma)
        planes.fill(y.toByte(), 0, luma)
        planes.fill(cb.toByte(), luma, luma + chroma)
        planes.fill(cr.toByte(), luma + chroma, luma + 2 * chroma)
        return planes
    }

    /** The samples a colour is stored as, from the definition of the matrix rather than from the code under test. */
    private fun samplesOf(r: Int, g: Int, b: Int, kr: Float, kb: Float, fullRange: Boolean): Triple<Int, Int, Int> {
        val red = r / 255.0
        val green = g / 255.0
        val blue = b / 255.0
        val luma = kr * red + (1 - kr - kb) * green + kb * blue
        val cb = (blue - luma) / (2 * (1 - kb))
        val cr = (red - luma) / (2 * (1 - kr))
        return if (fullRange) {
            Triple((luma * 255).roundToInt(), (128 + cb * 255).roundToInt().coerceIn(0, 255), (128 + cr * 255).roundToInt().coerceIn(0, 255))
        } else {
            Triple((16 + luma * 219).roundToInt(), (128 + cb * 224).roundToInt(), (128 + cr * 224).roundToInt())
        }
    }

    private fun VideoPlanesImage.updateSolid(
        r: Int,
        g: Int,
        b: Int,
        width: Int = 2,
        height: Int = 2,
        kr: Float = KR_709,
        kb: Float = KB_709,
        fullRange: Boolean = false,
    ): VideoPlanesImage.Frame? {
        val (y, cb, cr) = samplesOf(r, g, b, kr, kb, fullRange)
        return update(width, height, solid(width, height, y, cb, cr), kr, kb, fullRange, 0.25f, 0f)
    }

    private fun VideoPlanesImage.updateRed() = updateSolid(255, 0, 0)
    private fun VideoPlanesImage.updateGreen() = updateSolid(0, 255, 0)
    private fun VideoPlanesImage.updateBlue() = updateSolid(0, 0, 255)

    private fun assertNear(expected: Triple<Int, Int, Int>, actual: Triple<Int, Int, Int>, what: String) {
        val off = maxOf(abs(expected.first - actual.first), abs(expected.second - actual.second), abs(expected.third - actual.third))
        assertTrue(off <= 3, "$what: expected $expected, drew $actual")
    }

    private fun Drawn.isRed() = red(0, 0) > 250 && green(0, 0) < 5 && blue(0, 0) < 5
    private fun Drawn.isGreen() = red(0, 0) < 5 && green(0, 0) > 250 && blue(0, 0) < 5
    private fun Drawn.isBlue() = red(0, 0) < 5 && green(0, 0) < 5 && blue(0, 0) > 250

    @Test
    fun `update produces a frame that draws the picture`() {
        VideoPlanesImage().use { holder ->
            val frame = holder.updateRed()!!
            assertEquals(2 to 2, frame.width to frame.height)
            assertSame(frame, holder.frame)
            val picture = drawn(frame)
            assertTrue(picture.uniform, "a solid picture must draw as one colour")
            assertTrue(picture.isRed(), "expected red, drew ${picture.rgb(0, 0)}")
            assertEquals(0xFF, picture.at(0, 0) ushr 24, "a picture in planes is opaque")
        }
    }

    /**
     * The numbers of the one matrix everybody knows by heart, so that a slip
     * in how it is derived or laid out shows as a number and not as a tint.
     */
    @Test
    fun `the BT 709 studio range matrix is the one in the books`() {
        val matrix = yuvToRgb(KR_709, KB_709, fullRange = false)
        val expected = floatArrayOf(
            1.1644f, 1.1644f, 1.1644f,
            0f, -0.2132f, 2.1124f,
            1.7927f, -0.5329f, 0f,
        )
        for (i in expected.indices) {
            assertTrue(abs(matrix[i] - expected[i]) < 0.0005f, "entry $i is ${matrix[i]}, expected ${expected[i]}")
        }
    }

    /**
     * Colours at the corners of the cube, through each matrix in both ranges.
     * A matrix read row for column, a range applied the other way or a black
     * level left out are each off by tens here.
     */
    @Test
    fun `a colour stored in any matrix and range is drawn as itself`() {
        val colours = listOf(
            Triple(255, 255, 255), Triple(0, 0, 0), Triple(255, 0, 0), Triple(0, 255, 0), Triple(0, 0, 255),
            Triple(255, 255, 0), Triple(0, 255, 255), Triple(255, 0, 255), Triple(40, 180, 40), Triple(200, 60, 90),
        )
        val matrices = listOf(KR_709 to KB_709, 0.299f to 0.114f, 0.2627f to 0.0593f)
        VideoPlanesImage().use { holder ->
            for ((kr, kb) in matrices) {
                for (fullRange in listOf(false, true)) {
                    for (colour in colours) {
                        val (r, g, b) = colour
                        val frame = holder.updateSolid(r, g, b, kr = kr, kb = kb, fullRange = fullRange)!!
                        assertNear(colour, drawn(frame).rgb(1, 1), "kr $kr, kb $kb, full range $fullRange")
                    }
                }
            }
        }
    }

    /**
     * How far along the way from the colour of one chroma sample to the next
     * each pixel of a row or column was drawn, in quarters.
     */
    private fun chromaWeights(across: Boolean, shiftX: Float, shiftY: Float): List<Double> {
        val width = if (across) 4 else 2
        val height = if (across) 2 else 4
        fun picture(first: Int, second: Int): ByteArray {
            val planes = solid(width, height, 128, 128, 128)
            // Two chroma samples, side by side or one above the other.
            planes[width * height] = first.toByte()
            planes[width * height + 1] = second.toByte()
            return planes
        }
        return VideoPlanesImage().use { holder ->
            fun blues(first: Int, second: Int): List<Int> {
                val frame = holder.update(width, height, picture(first, second), 0.299f, 0.114f, true, shiftX, shiftY)!!
                val picture = drawn(frame)
                return List(4) { if (across) picture.blue(it, 0) else picture.blue(0, it) }
            }
            val low = blues(100, 100).first()
            val high = blues(156, 156).first()
            blues(100, 156).map { (it - low).toDouble() / (high - low) }
        }
    }

    private fun assertWeights(expected: List<Double>, actual: List<Double>, what: String) {
        assertTrue(
            expected.indices.all { abs(expected[it] - actual[it]) < 0.04 },
            "$what: expected the chroma to move as $expected, it moved as $actual",
        )
    }

    /**
     * Where the chroma is read. A chroma sample beside the left luma sample
     * colours that pixel alone and the one after it half and half. One between
     * the two is a quarter away from each. Getting this wrong is not a wrong
     * colour but colour a fraction of a pixel out of register, on every edge.
     */
    @Test
    fun `chroma is sampled where its siting puts it`() {
        assertWeights(listOf(0.0, 0.5, 1.0, 1.0), chromaWeights(across = true, shiftX = 0.25f, shiftY = 0f), "left sited, across")
        assertWeights(listOf(0.0, 0.25, 0.75, 1.0), chromaWeights(across = true, shiftX = 0f, shiftY = 0f), "centred, across")
        assertWeights(listOf(0.0, 0.25, 0.75, 1.0), chromaWeights(across = false, shiftX = 0.25f, shiftY = 0f), "centred, down")
        assertWeights(listOf(0.0, 0.5, 1.0, 1.0), chromaWeights(across = false, shiftX = 0f, shiftY = 0.25f), "top sited, down")
        assertWeights(listOf(0.0, 0.0, 0.5, 1.0), chromaWeights(across = false, shiftX = 0f, shiftY = -0.25f), "bottom sited, down")
    }

    /** What [draw] leaves at the middle of a 2x2 surface in [space], or in none. */
    private fun drawnIn(space: ColorSpace?, draw: (Canvas) -> Unit): Triple<Int, Int, Int> {
        val surface = if (space == null) Surface.makeRasterN32Premul(2, 2) else Surface.makeRaster(ImageInfo.makeN32Premul(2, 2, space))
        return surface.use {
            draw(it.canvas)
            it.makeImageSnapshot().use { image ->
                val argb = assertNotNull(image.peekPixels()).getColor(1, 1)
                Triple((argb shr 16) and 0xFF, (argb shr 8) and 0xFF, argb and 0xFF)
            }
        }
    }

    /**
     * The picture is sRGB, as an RGBA frame is taken to be, and Skia brings an
     * RGBA image into whatever space the destination names. A shader's output
     * is taken to be in that space already, so the shader has to do the same
     * work itself or a Display P3 surface shows every colour oversaturated.
     * Held against the RGBA image drawn on the same surface, colour by colour.
     */
    @Test
    fun `a picture is brought into the destination's colour space as an RGBA image is`() {
        val colours = listOf(
            Triple(255, 0, 0), Triple(0, 255, 0), Triple(0, 0, 255), Triple(40, 180, 40), Triple(200, 60, 90), Triple(128, 128, 128),
        )
        VideoPlanesImage().use { holder ->
            for (space in listOf(null, ColorSpace.sRGB, ColorSpace.displayP3)) {
                for (colour in colours) {
                    val (r, g, b) = colour
                    val frame = holder.updateSolid(r, g, b)!!
                    val fromPlanes = drawnIn(space) { frame.draw(it, Rect.makeWH(2f, 2f)) }
                    val pixels = ByteArray(2 * 2 * 4) { listOf(r, g, b, 255)[it % 4].toByte() }
                    val fromRgba = Image.makeRaster(ImageInfo(2, 2, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL), pixels, 8).use { image ->
                        drawnIn(space) { it.drawImage(image, 0f, 0f) }
                    }
                    assertNear(fromRgba, fromPlanes, "$colour on a surface in ${space ?: "no space"}")
                }
            }
            // And the wide surface is a real conversion, or the comparison above proves nothing there.
            val red = holder.updateSolid(255, 0, 0)!!
            val inP3 = drawnIn(ColorSpace.displayP3) { red.draw(it, Rect.makeWH(2f, 2f)) }
            assertTrue(inP3.first < 245 && inP3.second > 30, "sRGB red inside Display P3 is not the corner of the cube, drew $inP3")
        }
    }

    /**
     * A copy made for a snapshot has to be the picture a screen showed. The
     * shader interpolates chroma and a plain conversion repeats it, so along
     * an edge of colour the two differ by the whole step.
     */
    @Test
    fun `the copy is the picture as it is drawn`() {
        VideoPlanesImage().use { holder ->
            assertNull(holder.copyRgba(), "there is nothing to copy before the first frame")
            val planes = solid(8, 4, 128, 128, 128)
            // Cb in stripes two samples wide, so every row has edges of colour.
            for (i in 0 until 8) planes[8 * 4 + i] = (if (i % 4 < 2) 60 else 200).toByte()
            val frame = holder.update(8, 4, planes, 0.299f, 0.114f, true, 0.25f, 0f)!!
            val picture = drawn(frame)
            assertFalse(picture.uniform, "the picture must have edges for this to mean anything")

            val copy = assertNotNull(holder.copyRgba())

            assertEquals(8 * 4 * 4, copy.size)
            for (y in 0 until 4) {
                for (x in 0 until 8) {
                    val at = (y * 8 + x) * 4
                    val copied = Triple(copy[at].toInt() and 0xFF, copy[at + 1].toInt() and 0xFF, copy[at + 2].toInt() and 0xFF)
                    assertEquals(picture.rgb(x, y), copied, "pixel ($x, $y)")
                    assertEquals(255, copy[at + 3].toInt() and 0xFF, "the copy is opaque at ($x, $y)")
                }
            }
            holder.clear()
            assertNull(holder.copyRgba(), "and nothing once the frame is gone")
        }
    }

    @Test
    fun `the picture fills the rectangle it is given and nothing else`() {
        VideoPlanesImage().use { holder ->
            val frame = holder.updateRed()!!
            val picture = drawn(frame, width = 16, height = 12, dst = Rect.makeXYWH(3f, 2f, 8f, 6f))
            for (y in 0 until 12) {
                for (x in 0 until 16) {
                    if (x in 3 until 11 && y in 2 until 8) {
                        assertNear(Triple(255, 0, 0), picture.rgb(x, y), "pixel ($x, $y) is inside the rectangle")
                    } else {
                        assertEquals(0, picture.at(x, y), "pixel ($x, $y) is outside the rectangle")
                    }
                }
            }
        }
    }

    /** Odd sizes have chroma planes that round up, and a last column and row with half a chroma sample to themselves. */
    @Test
    fun `a picture of odd size draws whole`() {
        VideoPlanesImage().use { holder ->
            val frame = holder.updateSolid(0, 255, 0, width = 5, height = 3)!!
            val picture = drawn(frame)
            assertTrue(picture.uniform && picture.isGreen(), "expected green to the last pixel, the corner is ${picture.rgb(4, 2)}")
        }
    }

    /**
     * The safety half of the contract. The buffers are written again and
     * again, and the one set that must not be is the set behind the frame the
     * drawing thread is holding: it may be in the middle of a draw.
     */
    @Test
    fun `the frame the drawing side took still shows its picture after every frame published behind it`() {
        VideoPlanesImage().use { holder ->
            holder.updateBlue()
            val held = holder.frame!!
            repeat(200) { holder.updateGreen() }

            assertTrue(drawn(held).isBlue(), "the borrowed frame's buffers were written over, it draws ${drawn(held).rgb(0, 0)}")
            assertEquals(1, holder.pending, "and nothing else is kept for it")
            assertEquals(3, holder.bufferSets, "the borrow, the current frame and one to write the next into")
        }
    }

    /** The memory is bounded by the ring, not by how many frames went through it. */
    @Test
    fun `a caller that never draws accumulates nothing`() {
        VideoPlanesImage().use { holder ->
            repeat(200) { holder.updateRed() }
            assertEquals(0, holder.pending, "nothing is spoken for when nobody has drawn")
            assertEquals(2, holder.bufferSets, "the current frame and one to write the next into")
        }
    }

    @Test
    fun `taking the next frame releases the one before it`() {
        VideoPlanesImage().use { holder ->
            holder.updateRed()
            val first = holder.frame!!
            holder.updateGreen()
            assertEquals(1, holder.pending, "still the drawer's, until it takes another")
            assertTrue(drawn(first).isRed())

            val second = holder.frame!!
            assertNotSame(first, second)
            assertEquals(0, holder.pending, "the borrow ended when the drawer took the next one")

            holder.updateBlue()
            assertEquals(1, holder.pending, "and moved onto that one")
            assertTrue(drawn(second).isGreen())
        }
    }

    /**
     * A frame given up is closed, and Skia takes a closed object for a null
     * pointer: drawing with one ends the process. A caller that kept a frame
     * past its draw is told so instead.
     */
    @Test
    fun `a frame kept past the next one refuses to draw`() {
        VideoPlanesImage().use { holder ->
            holder.updateRed()
            val kept = holder.frame!!
            holder.updateGreen()
            assertTrue(drawn(kept).isRed(), "still the drawer's, until it takes another")

            assertNotNull(holder.frame)

            assertFailsWith<IllegalStateException> { drawn(kept) }
        }
    }

    /**
     * Runs [work] over a fresh holder on one thread and closes the holder from
     * this one while it does. The picture is large, so that the work takes far
     * longer than the wait before the close, and the wait moves so that the
     * close lands in different places of it.
     */
    private fun <T> closedDuring(work: (VideoPlanesImage) -> T): List<T> = List(8) { round ->
        val holder = VideoPlanesImage()
        holder.updateSolid(0, 255, 0, width = 1280, height = 720)
        val started = CountDownLatch(1)
        val outcome = AtomicReference<Result<T>>()
        val worker = thread(name = "worker") {
            started.countDown()
            outcome.set(runCatching { work(holder) })
        }
        started.await()
        Thread.sleep(round * 3L)
        holder.close()
        worker.join()
        outcome.get().getOrThrow()
    }

    /**
     * Skia takes a closed object for a null pointer, so what a defect here does
     * is end the test process rather than fail the test.
     */
    @Test
    fun `a close during a copy lets the copy finish`() {
        val copies = closedDuring { it.copyRgba() }
        assertTrue(copies.any { it != null }, "no copy was under way when its holder closed")
        for (copy in copies.filterNotNull()) {
            val last = copy.size - 4
            val corners = listOf(0, last).map { Triple(copy[it].toInt() and 0xFF, copy[it + 1].toInt() and 0xFF, copy[it + 2].toInt() and 0xFF) }
            for (corner in corners) assertNear(Triple(0, 255, 0), corner, "the copy")
        }
    }

    @Test
    fun `a close during a draw lets the draw finish`() {
        val draws = closedDuring { holder ->
            val frame = holder.frame ?: return@closedDuring null
            try {
                drawn(frame)
            } catch (refused: IllegalStateException) {
                null
            }
        }
        assertTrue(draws.any { it != null }, "no draw was under way when its holder closed")
        for (picture in draws.filterNotNull()) assertTrue(picture.uniform && picture.isGreen())
    }

    /**
     * Whether a pixel is covered is decided by its middle, and a rectangle may
     * end exactly there. Then the picture has to cover what the same picture as
     * an image would, or a row of what lies behind shows at its edge.
     */
    @Test
    fun `the picture covers the pixels an image drawn into the same rectangle does`() {
        val random = Random(20261225)
        fun half() = random.nextInt(0, 120) / 2f
        val cases = listOf((12 to 158) to Rect.makeLTRB(24.5f, 18.5f, 35f, 103.5f), (13 to 150) to Rect.makeLTRB(12.5f, 0.5f, 73.5f, 89.5f)) +
            List(300) {
                val left = half()
                val top = half()
                (random.nextInt(1, 200) to random.nextInt(1, 200)) to Rect.makeLTRB(left, top, left + 0.5f + half(), top + 0.5f + half())
            }
        VideoPlanesImage().use { holder ->
            for ((size, dst) in cases) {
                val (width, height) = size
                val fromPlanes = drawn(holder.updateSolid(0, 255, 0, width, height)!!, 122, 122, dst)
                val fromImage = Image.makeRaster(
                    ImageInfo(width, height, ColorType.RGBA_8888, ColorAlphaType.OPAQUE), ByteArray(width * height * 4) { -1 }, width * 4,
                ).use { image -> covered(122, 122) { it.drawImageRect(image, dst) } }
                for (y in 0 until 122) {
                    for (x in 0 until 122) {
                        assertEquals(fromImage[y * 122 + x], fromPlanes.at(x, y) != 0, "${width}x$height into $dst at ($x, $y)")
                    }
                }
            }
        }
    }

    private fun covered(width: Int, height: Int, draw: (Canvas) -> Unit): List<Boolean> =
        Surface.makeRasterN32Premul(width, height).use { surface ->
            draw(surface.canvas)
            surface.makeImageSnapshot().use { image ->
                val pixels = assertNotNull(image.peekPixels())
                List(width * height) { pixels.getColor(it % width, it / width) != 0 }
            }
        }

    @Test
    fun `reclaim frees the borrow without waiting for a publish`() {
        VideoPlanesImage().use { holder ->
            holder.updateRed()
            assertNotNull(holder.frame)
            holder.updateGreen()
            assertEquals(1, holder.pending)

            holder.reclaim()

            assertEquals(0, holder.pending)
        }
    }

    @Test
    fun `update after close produces nothing`() {
        val holder = VideoPlanesImage()
        holder.close()
        assertNull(holder.updateRed())
        assertNull(holder.frame)
        assertEquals(0, holder.bufferSets, "and takes no memory to produce it")
    }

    @Test
    fun `update copies the planes, so the source array is free at once`() {
        VideoPlanesImage().use { holder ->
            val (y, cb, cr) = samplesOf(255, 0, 0, KR_709, KB_709, fullRange = false)
            val planes = solid(2, 2, y, cb, cr)
            val frame = holder.update(2, 2, planes, KR_709, KB_709, false, 0.25f, 0f)!!
            planes.fill(0)
            assertTrue(drawn(frame).isRed())
        }
    }

    /**
     * The old sets are let go of at once, and a frame still in the drawing
     * thread's hands keeps its own hold on the memory it draws from.
     */
    @Test
    fun `a change of geometry starts the ring again and leaves the borrowed frame drawable`() {
        VideoPlanesImage().use { holder ->
            holder.updateBlue()
            val held = holder.frame!!
            holder.updateGreen()
            holder.updateGreen()
            assertEquals(3, holder.bufferSets)

            val wide = holder.updateSolid(0, 255, 0, width = 4, height = 2)!!

            assertEquals(4 to 2, wide.width to wide.height)
            assertEquals(1, holder.bufferSets, "the sets of the old geometry are no use to the new one")
            assertTrue(drawn(wide).isGreen())
            assertTrue(drawn(held).isBlue(), "the borrowed frame is of the old geometry and must still draw")
        }
    }

    @Test
    fun `clear drops the current frame and keeps the borrow`() {
        VideoPlanesImage().use { holder ->
            holder.updateRed()
            val held = holder.frame!!

            holder.clear()

            assertEquals(1, holder.pending, "the drawing thread may be drawing it")
            assertEquals(0, holder.bufferSets, "the buffers go with the frame, or a holder fed some other way keeps them for good")
            assertTrue(drawn(held).isRed(), "and the borrowed frame holds the memory it draws from by itself")
            assertNull(holder.frame, "there is no current frame until the next update")
            assertEquals(0, holder.pending, "and reading that ended the borrow")

            assertNotNull(holder.updateGreen(), "a cleared holder takes frames again")
            assertTrue(drawn(holder.frame!!).isGreen())
        }
    }

    @Test
    fun `close with a borrow outstanding frees it too`() {
        val holder = VideoPlanesImage()
        holder.updateRed()
        assertNotNull(holder.frame)
        holder.updateGreen()

        holder.close()

        assertEquals(0, holder.pending)
        assertEquals(0, holder.bufferSets)
        assertNull(holder.frame)
    }

    /** The copy reads by the picture's size whatever the array holds, so a short one is refused first. */
    @Test
    fun `a picture that cannot be what it claims is refused`() {
        VideoPlanesImage().use { holder ->
            val planes = solid(4, 4, 128, 128, 128)
            assertFailsWith<IllegalArgumentException> { holder.update(4, 4, planes.copyOf(planes.size - 1), KR_709, KB_709, false, 0f, 0f) }
            assertFailsWith<IllegalArgumentException> { holder.update(0, 4, planes, KR_709, KB_709, false, 0f, 0f) }
            assertFailsWith<IllegalArgumentException> { holder.update(4, 4, planes, 0.7f, 0.4f, false, 0f, 0f) }
            // Sizes whose half, rounded up the short way, wraps around: the
            // check then passed and the native allocation was asked for a
            // negative size.
            assertFailsWith<IllegalArgumentException> { holder.update(Int.MAX_VALUE, 1, planes, KR_709, KB_709, false, 0f, 0f) }
            assertFailsWith<IllegalArgumentException> { holder.update(1, Int.MAX_VALUE, planes, KR_709, KB_709, false, 0f, 0f) }
            assertNull(holder.frame, "a refused update leaves nothing behind")
            assertEquals(0, holder.bufferSets)
        }
    }

    /**
     * The rule the ring rests on, with the two threads really running: a frame
     * just taken is drawn whole while frames are published behind it as fast
     * as they can be. Each published picture is one solid colour, so a set of
     * buffers written during a draw shows as two colours in one picture, and
     * one written between its planes as a colour nobody published.
     */
    @Test
    fun `a frame is drawn whole while others are published behind it`() {
        val colours = listOf(Triple(255, 0, 0), Triple(0, 255, 0), Triple(0, 0, 255), Triple(255, 255, 255))
        VideoPlanesImage().use { holder ->
            val expected = colours.map { (r, g, b) -> drawn(holder.updateSolid(r, g, b, width = 16, height = 16)!!).at(0, 0) }.toSet()
            assertEquals(colours.size, expected.size, "the colours must draw apart for this to mean anything")

            val done = AtomicBoolean(false)
            val failure = AtomicReference<String?>(null)
            // The publisher's work is what is counted, so that a thread slow to
            // start cannot leave the draws with nothing published behind them.
            val publisher = thread(name = "publisher") {
                try {
                    repeat(20_000) {
                        val (r, g, b) = colours[it % colours.size]
                        holder.updateSolid(r, g, b, width = 16, height = 16)
                    }
                } finally {
                    done.set(true)
                }
            }
            var round = 0
            while (!done.get()) {
                val picture = drawn(assertNotNull(holder.frame))
                if (!picture.uniform) failure.compareAndSet(null, "draw $round shows more than one picture")
                if (picture.at(0, 0) !in expected) {
                    failure.compareAndSet(null, "draw $round shows ${picture.at(0, 0).toUInt().toString(16)}, which nobody published")
                }
                round++
            }
            publisher.join()
            assertNull(failure.get())
            assertTrue(holder.bufferSets <= 3, "the ring grew to ${holder.bufferSets}")
        }
    }
}

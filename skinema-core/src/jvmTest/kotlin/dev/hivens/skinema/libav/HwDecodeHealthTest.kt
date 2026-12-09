package dev.hivens.skinema.libav

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The process-wide verdict on hardware decode: how many devices may stop
 * returning frames before no decoder is offered one.
 *
 * Worth its own test because it is the one part of the recovery that a runner
 * without a GPU can check at all. Whether a device actually stops answering is
 * the hardware suite's question, and whether the count is read before a device
 * is opened is [VideoDecoder]'s, but what the count DOES is pure arithmetic and
 * belongs where every row of the matrix runs it.
 */
class HwDecodeHealthTest {

    @BeforeTest
    @AfterTest
    fun isolate() {
        // Both ends, because this object is process-wide by design: a test
        // leaving a count behind would disable hardware decode for whatever
        // ran next in the same JVM, and inheriting one would make this test
        // pass or fail by ordering.
        HwDecodeHealth.reset()
    }

    @Test
    fun `a fresh process offers a device`() {
        assertTrue(HwDecodeHealth.offersDevice)
        assertEquals(0, HwDecodeHealth.lossCount)
    }

    @Test
    fun `the first losses still offer a device`() {
        assertFalse(HwDecodeHealth.deviceLost(), "one loss is not a verdict about the machine")
        assertTrue(HwDecodeHealth.offersDevice, "a single refused surface must not cost the GPU")
        assertFalse(HwDecodeHealth.deviceLost(), "two is still not")
        assertTrue(HwDecodeHealth.offersDevice)
        assertEquals(2, HwDecodeHealth.lossCount)
    }

    @Test
    fun `the third loss turns hardware decode off for the process`() {
        repeat(2) { HwDecodeHealth.deviceLost() }
        assertTrue(HwDecodeHealth.deviceLost(), "the third loss is the one that decides")
        assertFalse(HwDecodeHealth.offersDevice)
        assertEquals(3, HwDecodeHealth.lossCount)
    }

    @Test
    fun `losses past the threshold keep it off and keep counting`() {
        repeat(5) { HwDecodeHealth.deviceLost() }
        assertFalse(HwDecodeHealth.offersDevice)
        // Counted rather than clamped, so the refusal REQUIRE raises can say
        // how bad it was instead of only that it happened.
        assertEquals(5, HwDecodeHealth.lossCount)
    }
}

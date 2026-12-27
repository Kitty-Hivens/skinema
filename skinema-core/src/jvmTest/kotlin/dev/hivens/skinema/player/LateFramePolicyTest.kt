package dev.hivens.skinema.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LateFramePolicyTest {

    @Test
    fun `an on-time frame publishes`() {
        assertTrue(shouldPublishLateFrame(lateNanos = 0, sincePublishNanos = 0))
    }

    @Test
    fun `pacing slack within the drop threshold publishes`() {
        assertTrue(shouldPublishLateFrame(lateNanos = CHASE_DROP_NANOS, sincePublishNanos = 0))
    }

    @Test
    fun `a catch-up frame drops without converting`() {
        assertFalse(shouldPublishLateFrame(lateNanos = CHASE_DROP_NANOS + 1, sincePublishNanos = 0))
        assertFalse(shouldPublishLateFrame(lateNanos = 10_000_000_000L, sincePublishNanos = CHASE_PUBLISH_INTERVAL_NANOS - 1))
    }

    @Test
    fun `a frame lands in time until the one after it is due`() {
        val period = 16_700_000L
        assertTrue(landsInTime(lateNanos = -5_000_000L, pictureCostNanos = 0, rate = 1f, periodNanos = period), "early")
        assertTrue(landsInTime(lateNanos = 0, pictureCostNanos = 0, rate = 1f, periodNanos = period))
        assertTrue(landsInTime(lateNanos = period, pictureCostNanos = 0, rate = 1f, periodNanos = period), "as its successor comes due")
        assertFalse(landsInTime(lateNanos = period + 1, pictureCostNanos = 0, rate = 1f, periodNanos = period))
        // The same lateness is nothing to a file of ten frames a second.
        assertTrue(landsInTime(lateNanos = 50_000_000L, pictureCostNanos = 0, rate = 1f, periodNanos = 100_000_000L))
    }

    @Test
    fun `the picture still to be made counts, and for more the faster the file runs`() {
        val period = 20_000_000L
        val cost = 15_000_000L
        assertTrue(landsInTime(lateNanos = 5_000_000L, pictureCostNanos = cost, rate = 1f, periodNanos = period))
        assertFalse(landsInTime(lateNanos = 5_000_001L, pictureCostNanos = cost, rate = 1f, periodNanos = period))
        // An early frame can still come too late, by what its picture takes.
        assertFalse(landsInTime(lateNanos = -period, pictureCostNanos = 50_000_000L, rate = 1f, periodNanos = period))
        assertFalse(landsInTime(lateNanos = 0, pictureCostNanos = cost, rate = 2f, periodNanos = period))
        assertTrue(landsInTime(lateNanos = 10_000_000L, pictureCostNanos = cost, rate = 0.5f, periodNanos = period))
    }

    @Test
    fun `a gap that is no frame period lets every frame in`() {
        val late = 10_000_000_000L
        assertTrue(landsInTime(late, 0, 1f, periodNanos = 0), "nothing decoded before it")
        assertTrue(landsInTime(late, 0, 1f, periodNanos = -3_000_000_000L), "a seek back")
        assertTrue(landsInTime(late, 0, 1f, periodNanos = LONGEST_FRAME_NANOS + 1), "a seek on")
        assertFalse(landsInTime(late, 0, 1f, periodNanos = LONGEST_FRAME_NANOS))
    }

    @Test
    fun `the starvation guard surfaces one frame per interval`() {
        assertTrue(shouldPublishLateFrame(lateNanos = 10_000_000_000L, sincePublishNanos = CHASE_PUBLISH_INTERVAL_NANOS))
    }
}

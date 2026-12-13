package dev.caraalink.aa

import org.junit.Assert.assertEquals
import org.junit.Test

class DrivingStateTrackerTest {

    private class FakeClock(var nowMs: Long = 10_000L) {
        operator fun invoke(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    @Test
    fun `starts in PARKED and ignores stationary GPS noise at 0_8 mps`() {
        val clock = FakeClock()
        val transitions = mutableListOf<DrivingState>()
        val tracker = DrivingStateTracker(clock = clock::invoke, onStateChanged = { transitions += it })

        assertEquals(DrivingState.PARKED, tracker.currentState)

        repeat(10) {
            tracker.onLocationFix(MotionFix(speedMps = 0.8f, accuracyMeters = 5f))
            clock.advance(1_000L)
        }

        assertEquals(DrivingState.PARKED, tracker.currentState)
        assertEquals(emptyList<DrivingState>(), transitions)
    }

    @Test
    fun `speed at or above 1_4 mps sustained for 1_5s transitions PARKED to DRIVING`() {
        val clock = FakeClock()
        val transitions = mutableListOf<DrivingState>()
        val tracker = DrivingStateTracker(clock = clock::invoke, onStateChanged = { transitions += it })

        tracker.onLocationFix(MotionFix(speedMps = 1.4f, accuracyMeters = 6f))
        assertEquals(DrivingState.PARKED, tracker.currentState)

        clock.advance(1_499L)
        tracker.onLocationFix(MotionFix(speedMps = 1.6f, accuracyMeters = 6f))
        assertEquals(DrivingState.PARKED, tracker.currentState)

        clock.advance(1L)
        tracker.onLocationFix(MotionFix(speedMps = 1.4f, accuracyMeters = 6f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)
        assertEquals(listOf(DrivingState.DRIVING), transitions)
    }

    @Test
    fun `brief moving spike under 1_5s resets when speed drops below 1_4 mps`() {
        val clock = FakeClock()
        val tracker = DrivingStateTracker(clock = clock::invoke)

        tracker.onLocationFix(MotionFix(speedMps = 2.0f, accuracyMeters = 5f))
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 1.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.PARKED, tracker.currentState)

        // New spike starts its own 1.5s window from t=2000ms.
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 2.0f, accuracyMeters = 5f))
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 2.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.PARKED, tracker.currentState)

        clock.advance(500L)
        tracker.onLocationFix(MotionFix(speedMps = 2.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)
    }

    @Test
    fun `speed at or below 0_55 mps sustained for 4_0s transitions DRIVING to PARKED`() {
        val clock = FakeClock()
        val transitions = mutableListOf<DrivingState>()
        val tracker = DrivingStateTracker(clock = clock::invoke, onStateChanged = { transitions += it })

        // Enter DRIVING
        tracker.onLocationFix(MotionFix(speedMps = 3.0f, accuracyMeters = 5f))
        clock.advance(1_500L)
        tracker.onLocationFix(MotionFix(speedMps = 3.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        // Slow to <= 0.55 m/s
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.55f, accuracyMeters = 5f))
        clock.advance(3_999L)
        tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        clock.advance(1L)
        tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.PARKED, tracker.currentState)
        assertEquals(listOf(DrivingState.DRIVING, DrivingState.PARKED), transitions)
    }

    @Test
    fun `brief stop under 4_0s in slow traffic keeps DRIVING state`() {
        val clock = FakeClock()
        val tracker = DrivingStateTracker(clock = clock::invoke)

        tracker.onLocationFix(MotionFix(speedMps = 4.0f, accuracyMeters = 5f))
        clock.advance(1_500L)
        tracker.onLocationFix(MotionFix(speedMps = 4.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        // Stop for 3.5s, then creep forward at 0.8 m/s (above 0.55 m/s exit threshold)
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
        clock.advance(3_500L)
        tracker.onLocationFix(MotionFix(speedMps = 0.8f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        // Stopping again must wait a fresh 4.0s window
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
        clock.advance(3_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.PARKED, tracker.currentState)
    }

    @Test
    fun `poor accuracy fixes over 35m are ignored`() {
        val clock = FakeClock()
        val tracker = DrivingStateTracker(clock = clock::invoke)

        tracker.onLocationFix(MotionFix(speedMps = 10.0f, accuracyMeters = 35.1f))
        clock.advance(2_000L)
        tracker.onLocationFix(MotionFix(speedMps = 10.0f, accuracyMeters = 80f))

        assertEquals(DrivingState.PARKED, tracker.currentState)
    }

    @Test
    fun `tunnel signal loss over 5000ms holds DRIVING state and resets stop window`() {
        val clock = FakeClock()
        val tracker = DrivingStateTracker(clock = clock::invoke)

        // Enter DRIVING
        tracker.onLocationFix(MotionFix(speedMps = 10.0f, accuracyMeters = 5f))
        clock.advance(1_500L)
        tracker.onLocationFix(MotionFix(speedMps = 10.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        // Briefly slow down, then enter tunnel with > 5000ms gap
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.2f, accuracyMeters = 5f))
        clock.advance(6_000L)
        // First fix emerging from tunnel must hold DRIVING and NOT count pre-tunnel timer
        tracker.onLocationFix(MotionFix(speedMps = 0.2f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        // Must sustain a fresh 4.0s after emerging before parking
        clock.advance(3_500L)
        tracker.onLocationFix(MotionFix(speedMps = 0.2f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        clock.advance(500L)
        tracker.onLocationFix(MotionFix(speedMps = 0.2f, accuracyMeters = 5f))
        assertEquals(DrivingState.PARKED, tracker.currentState)
    }

    @Test
    fun `distance time delta fallback works when hasSpeed is false`() {
        val clock = FakeClock()
        val tracker = DrivingStateTracker(clock = clock::invoke)

        // ~11.1m per 0.0001 degree latitude; 0.0001 deg over 1s ~= 11.1 m/s (>= 1.4 m/s)
        tracker.onLocationFix(MotionFix(speedMps = null, accuracyMeters = 10f, latitude = 30.0000, longitude = 31.0000, fixTimeMs = 1_000L))
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = null, accuracyMeters = 10f, latitude = 30.0001, longitude = 31.0000, fixTimeMs = 2_000L))
        assertEquals(DrivingState.PARKED, tracker.currentState)

        clock.advance(1_500L)
        tracker.onLocationFix(MotionFix(speedMps = null, accuracyMeters = 10f, latitude = 30.00025, longitude = 31.0000, fixTimeMs = 3_500L))
        assertEquals(DrivingState.DRIVING, tracker.currentState)
    }

    @Test
    fun `always parked mode forces PARKED even with high speed`() {
        val clock = FakeClock()
        val tracker = DrivingStateTracker(clock = clock::invoke, initialMode = DrivingMode.AUTO_GPS)

        tracker.onLocationFix(MotionFix(speedMps = 5.0f, accuracyMeters = 5f))
        clock.advance(1_500L)
        tracker.onLocationFix(MotionFix(speedMps = 5.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.DRIVING, tracker.currentState)

        tracker.setMode(DrivingMode.ALWAYS_PARKED)
        assertEquals(DrivingState.PARKED, tracker.currentState)

        clock.advance(2_000L)
        tracker.onLocationFix(MotionFix(speedMps = 15.0f, accuracyMeters = 5f))
        assertEquals(DrivingState.PARKED, tracker.currentState)
    }
}

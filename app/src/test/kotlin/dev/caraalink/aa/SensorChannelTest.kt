package dev.caraalink.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorChannelTest {

    private class FakeClock(var nowMs: Long = 1_000L) {
        operator fun invoke(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private class RecordingTransport : SensorTransport {
        val responses = mutableListOf<ByteArray>()
        val events = mutableListOf<ByteArray>()

        override fun sendSensorResponse(payload: ByteArray) {
            responses += payload
        }

        override fun sendSensorEvent(payload: ByteArray) {
            events += payload
        }
    }

    private data class DecodedEvent(
        val fieldNumber: Int,
        val value: Long,
    )

    private fun decodeEvent(bytes: ByteArray): DecodedEvent {
        val outer = AaProtobuf.parse(bytes).single()
        val inner = AaProtobuf.parse(outer.bytes!!).single()
        return DecodedEvent(outer.number, inner.varint)
    }

    private fun sensorStartRequest(sensorType: Int): ByteArray =
        AaProtobuf.Writer()
            .int(1, sensorType)
            .int(2, 0)
            .build()

    @Test
    fun `sensor start requests emit response and initial PARKED and night payloads`() {
        val transport = RecordingTransport()
        var motionActive = false
        val nightProvider = NightModeProvider(
            modeProvider = { NightModeSetting.ALWAYS_DARK },
            sunNightProvider = { null },
            systemDarkProvider = { false },
        )
        val channel = SensorChannel(
            transport = transport,
            nightModeProvider = nightProvider,
            onMotionSubscriptionChanged = { motionActive = it },
        )

        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA))
        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_PARKING_BRAKE))
        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_GEAR))
        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_NIGHT_MODE))

        assertTrue(motionActive)
        assertEquals(4, transport.responses.size)
        transport.responses.forEach { resp ->
            assertEquals(SensorChannel.STATUS_SUCCESS.toLong(), AaProtobuf.parse(resp).single().varint)
        }

        assertEquals(
            listOf(
                DecodedEvent(SensorChannel.FIELD_DRIVING_STATUS_DATA, SensorChannel.DRIVE_STATUS_UNRESTRICTED.toLong()),
                DecodedEvent(SensorChannel.FIELD_PARKING_BRAKE_DATA, 1L),
                DecodedEvent(SensorChannel.FIELD_GEAR_DATA, SensorChannel.GEAR_PARK.toLong()),
                DecodedEvent(SensorChannel.FIELD_NIGHT_MODE_DATA, 1L),
            ),
            transport.events.map(::decodeEvent),
        )
    }

    @Test
    fun `tracker transitions emit GEAR_DRIVE, parkingBrake=false, restricted drivingStatus and deduplicate unchanged state`() {
        val clock = FakeClock()
        val transport = RecordingTransport()
        val nightProvider = NightModeProvider(
            modeProvider = { NightModeSetting.ALWAYS_LIGHT },
            sunNightProvider = { null },
            systemDarkProvider = { false },
        )
        val channel = SensorChannel(transport = transport, nightModeProvider = nightProvider)
        val tracker = DrivingStateTracker(
            clock = clock::invoke,
            onStateChanged = { newState -> channel.onDrivingStateChanged(newState) },
        )

        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA))
        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_PARKING_BRAKE))
        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_GEAR))
        transport.events.clear()

        // Stationary noise must emit nothing
        tracker.onLocationFix(MotionFix(speedMps = 0.8f, accuracyMeters = 5f))
        clock.advance(2_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.8f, accuracyMeters = 5f))
        assertEquals(emptyList<ByteArray>(), transport.events)

        // Redundant call with same state must emit nothing (deduplication)
        channel.onDrivingStateChanged(DrivingState.PARKED)
        assertEquals(emptyList<ByteArray>(), transport.events)

        // Speed >= 1.4 m/s for >= 1.5s transitions to DRIVING
        tracker.onLocationFix(MotionFix(speedMps = 2.0f, accuracyMeters = 5f))
        clock.advance(1_500L)
        tracker.onLocationFix(MotionFix(speedMps = 2.0f, accuracyMeters = 5f))

        assertEquals(
            listOf(
                DecodedEvent(SensorChannel.FIELD_DRIVING_STATUS_DATA, SensorChannel.DRIVE_STATUS_DRIVING_RESTRICTED.toLong()),
                DecodedEvent(SensorChannel.FIELD_PARKING_BRAKE_DATA, 0L),
                DecodedEvent(SensorChannel.FIELD_GEAR_DATA, SensorChannel.GEAR_DRIVE.toLong()),
            ),
            transport.events.map(::decodeEvent),
        )

        // Continuing to drive emits zero duplicates
        transport.events.clear()
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 15.0f, accuracyMeters = 5f))
        channel.onDrivingStateChanged(DrivingState.DRIVING)
        assertEquals(emptyList<ByteArray>(), transport.events)

        // Slowing to <= 0.55 m/s for >= 4.0s transitions back to PARKED
        clock.advance(1_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.3f, accuracyMeters = 5f))
        clock.advance(4_000L)
        tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))

        assertEquals(
            listOf(
                DecodedEvent(SensorChannel.FIELD_DRIVING_STATUS_DATA, SensorChannel.DRIVE_STATUS_UNRESTRICTED.toLong()),
                DecodedEvent(SensorChannel.FIELD_PARKING_BRAKE_DATA, 1L),
                DecodedEvent(SensorChannel.FIELD_GEAR_DATA, SensorChannel.GEAR_PARK.toLong()),
            ),
            transport.events.map(::decodeEvent),
        )
    }

    @Test
    fun `stop clears subscriptions and notifies motion inactive`() {
        val transport = RecordingTransport()
        val motionHistory = mutableListOf<Boolean>()
        val nightProvider = NightModeProvider(
            modeProvider = { NightModeSetting.AUTO },
            sunNightProvider = { false },
            systemDarkProvider = { false },
        )
        val channel = SensorChannel(
            transport = transport,
            nightModeProvider = nightProvider,
            onMotionSubscriptionChanged = { motionHistory += it },
        )

        channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_GEAR))
        assertTrue(channel.hasMotionSubscriptions())
        channel.stop()
        assertFalse(channel.hasMotionSubscriptions())
        assertEquals(emptySet<Int>(), channel.subscribedSensorTypes())
        assertEquals(listOf(true, false), motionHistory)
    }

    @Test
    fun `live switch to ALWAYS_PARKED while DRIVING immediately emits PARKED packets and honors startup mode`() {
        val clock = FakeClock()
        val transport = RecordingTransport()
        val nightProvider = NightModeProvider(
            modeProvider = { NightModeSetting.ALWAYS_LIGHT },
            sunNightProvider = { null },
            systemDarkProvider = { false },
        )
        val channel = SensorChannel(transport = transport, nightModeProvider = nightProvider)
        val tracker = DrivingStateTracker(
            clock = clock::invoke,
            initialMode = DrivingMode.AUTO_GPS,
            onStateChanged = { newState ->
                DrivingStatusHolder.updateState(newState)
                channel.onDrivingStateChanged(newState)
            },
        )
        val modeListener: (DrivingMode) -> Unit = { newMode -> tracker.setMode(newMode) }
        DrivingStatusHolder.addModeListener(modeListener)
        try {
            channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA))
            channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_PARKING_BRAKE))
            channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_GEAR))
            transport.events.clear()

            // Drive first
            tracker.onLocationFix(MotionFix(speedMps = 5.0f, accuracyMeters = 5f))
            clock.advance(1_500L)
            tracker.onLocationFix(MotionFix(speedMps = 5.0f, accuracyMeters = 5f))
            assertEquals(DrivingState.DRIVING, DrivingStatusHolder.currentState)
            transport.events.clear()

            // Live switch to ALWAYS_PARKED immediately emits PARKED packets without reconnect
            DrivingStatusHolder.notifyModeChanged(DrivingMode.ALWAYS_PARKED)
            assertEquals(DrivingState.PARKED, DrivingStatusHolder.currentState)
            assertEquals(
                listOf(
                    DecodedEvent(SensorChannel.FIELD_DRIVING_STATUS_DATA, SensorChannel.DRIVE_STATUS_UNRESTRICTED.toLong()),
                    DecodedEvent(SensorChannel.FIELD_PARKING_BRAKE_DATA, 1L),
                    DecodedEvent(SensorChannel.FIELD_GEAR_DATA, SensorChannel.GEAR_PARK.toLong()),
                ),
                transport.events.map(::decodeEvent),
            )

            // Startup with persisted ALWAYS_PARKED ignores GPS movement
            val startupTransport = RecordingTransport()
            val startupChannel = SensorChannel(transport = startupTransport, nightModeProvider = nightProvider)
            val startupTracker = DrivingStateTracker(
                clock = clock::invoke,
                initialMode = DrivingMode.ALWAYS_PARKED,
                onStateChanged = { startupChannel.onDrivingStateChanged(it) },
            )
            startupChannel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_PARKING_BRAKE))
            startupTransport.events.clear()
            startupTracker.onLocationFix(MotionFix(speedMps = 10.0f, accuracyMeters = 5f))
            clock.advance(2_000L)
            startupTracker.onLocationFix(MotionFix(speedMps = 10.0f, accuracyMeters = 5f))
            assertEquals(DrivingState.PARKED, startupTracker.currentState)
            assertEquals(emptyList<ByteArray>(), startupTransport.events)
        } finally {
            DrivingStatusHolder.removeModeListener(modeListener)
            DrivingStatusHolder.updateState(DrivingState.PARKED)
        }
    }
}

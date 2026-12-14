package dev.caraalink.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorPipelineEndToEndTest {

    private class FakeClock(var nowMs: Long = 10_000L) {
        operator fun invoke(): Long = nowMs
        fun advance(deltaMs: Long) {
            nowMs += deltaMs
        }
    }

    private data class WirePacket(
        val channelId: Int,
        val messageId: Int,
        val payload: ByteArray,
    )

    private class SpySensorTransport : SensorTransport {
        val writtenFrames = mutableListOf<ByteArray>()
        val packets = mutableListOf<WirePacket>()

        override fun sendSensorResponse(payload: ByteArray) {
            record(AaFraming.MSG_SENSOR_RESPONSE, payload)
        }

        override fun sendSensorEvent(payload: ByteArray) {
            record(AaFraming.MSG_SENSOR_EVENT, payload)
        }

        private fun record(messageId: Int, payload: ByteArray) {
            val plain = ByteArray(2 + payload.size)
            AaFraming.putU16(plain, 0, messageId)
            payload.copyInto(plain, 2)
            writtenFrames += AaFraming.frame(
                channelId = AaServiceDiscovery.CHANNEL_SENSOR,
                frameType = AaFraming.FRAME_BULK,
                encryption = AaFraming.ENCRYPTION_ENCRYPTED,
                messageType = AaFraming.MESSAGE_SPECIFIC,
                payload = plain,
            )
            packets += WirePacket(AaServiceDiscovery.CHANNEL_SENSOR, messageId, payload)
        }
    }

    private fun decodeEventFields(packet: WirePacket): Pair<Int, Long> {
        assertEquals(AaFraming.MSG_SENSOR_EVENT, packet.messageId)
        val outer = AaProtobuf.parse(packet.payload).single()
        val inner = AaProtobuf.parse(outer.bytes!!).single()
        return outer.number to inner.varint
    }

    private fun sensorStartRequest(sensorType: Int): ByteArray =
        AaProtobuf.Writer()
            .int(1, sensorType)
            .int(2, 0)
            .build()

    @Test
    fun `full pipeline from mode controller through tracker and sensor channel to wire transport`() {
        val clock = FakeClock()
        val transport = SpySensorTransport()
        val txLogs = mutableListOf<String>()
        val nightProvider = NightModeProvider(
            modeProvider = { NightModeSetting.ALWAYS_LIGHT },
            sunNightProvider = { null },
            systemDarkProvider = { false },
        )

        val channel = SensorChannel(
            transport = transport,
            nightModeProvider = nightProvider,
            initialDrivingState = DrivingState.PARKED,
            initialMode = DrivingMode.AUTO_GPS,
            log = { line ->
                if (line.startsWith(SensorChannel.TX_TAG)) txLogs += line
            },
        )
        val tracker = DrivingStateTracker(
            clock = clock::invoke,
            initialMode = DrivingMode.AUTO_GPS,
            onStateChanged = { newState ->
                DrivingStatusHolder.updateState(newState)
                channel.onDrivingStateChanged(newState)
            },
        )
        val modeListener: (DrivingMode) -> Unit = { newMode ->
            channel.setMode(newMode)
            tracker.setMode(newMode)
        }
        DrivingStatusHolder.updateState(DrivingState.PARKED)
        DrivingStatusHolder.addModeListener(modeListener)

        try {
            // Unsubscribed transitions must produce zero wire writes and zero AA_SENSOR_TX logs.
            tracker.onLocationFix(MotionFix(speedMps = 5.0f, accuracyMeters = 5f))
            clock.advance(1_500L)
            tracker.onLocationFix(MotionFix(speedMps = 5.0f, accuracyMeters = 5f))
            assertEquals(0, transport.writtenFrames.size)
            assertEquals(0, txLogs.size)

            // Reset back to PARKED before handshake
            clock.advance(1_000L)
            tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
            clock.advance(4_000L)
            tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))
            assertEquals(DrivingState.PARKED, tracker.currentState)
            assertEquals(0, transport.writtenFrames.size)
            assertEquals(0, txLogs.size)

            // 1. Handshake: Android Auto subscribes to PARKING_BRAKE, DRIVING_STATUS, GEAR
            channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_PARKING_BRAKE))
            channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA))
            channel.onSensorStartRequest(sensorStartRequest(AaServiceDiscovery.SENSOR_GEAR))

            val initialEvents = transport.packets.filter { it.messageId == AaFraming.MSG_SENSOR_EVENT }
            assertEquals(
                listOf(
                    SensorChannel.FIELD_PARKING_BRAKE_DATA to 1L,
                    SensorChannel.FIELD_DRIVING_STATUS_DATA to SensorChannel.DRIVE_STATUS_UNRESTRICTED.toLong(),
                    SensorChannel.FIELD_GEAR_DATA to SensorChannel.GEAR_PARK.toLong(),
                ),
                initialEvents.map(::decodeEventFields),
            )
            assertEquals(3, txLogs.size)
            assertTrue(txLogs.all { "mode=AUTO_GPS" in it && "subscribed=true" in it })

            // 2. Driving motion in Auto (GPS): speed >= 1.4 m/s for >= 1.5s
            transport.packets.clear()
            transport.writtenFrames.clear()
            txLogs.clear()

            clock.advance(1_000L)
            tracker.onLocationFix(MotionFix(speedMps = 3.0f, accuracyMeters = 5f))
            clock.advance(1_500L)
            tracker.onLocationFix(MotionFix(speedMps = 3.0f, accuracyMeters = 5f))

            assertEquals(DrivingState.DRIVING, DrivingStatusHolder.currentState)
            assertEquals(3, transport.writtenFrames.size)
            assertEquals(
                listOf(
                    SensorChannel.FIELD_PARKING_BRAKE_DATA to 0L,
                    SensorChannel.FIELD_DRIVING_STATUS_DATA to SensorChannel.DRIVE_STATUS_DRIVING_RESTRICTED.toLong(),
                    SensorChannel.FIELD_GEAR_DATA to SensorChannel.GEAR_DRIVE.toLong(),
                ),
                transport.packets.map(::decodeEventFields),
            )
            assertTrue(txLogs.any { "sensor=PARKING_BRAKE parking_brake=false" in it && "mode=AUTO_GPS" in it })
            assertTrue(txLogs.any { "sensor=DRIVING_STATUS" in it && "driving_status=27" in it })
            assertTrue(txLogs.any { "sensor=GEAR" in it && "gear=GEAR_DRIVE" in it })

            // 3. Live mid-session toggle to Always Parked while still moving -> immediately emits PARKED frames
            transport.packets.clear()
            transport.writtenFrames.clear()
            txLogs.clear()
            clock.advance(500L)
            DrivingStatusHolder.notifyModeChanged(DrivingMode.ALWAYS_PARKED)

            assertEquals(DrivingState.PARKED, DrivingStatusHolder.currentState)
            assertEquals(3, transport.writtenFrames.size)
            assertEquals(
                listOf(
                    SensorChannel.FIELD_PARKING_BRAKE_DATA to 1L,
                    SensorChannel.FIELD_DRIVING_STATUS_DATA to SensorChannel.DRIVE_STATUS_UNRESTRICTED.toLong(),
                    SensorChannel.FIELD_GEAR_DATA to SensorChannel.GEAR_PARK.toLong(),
                ),
                transport.packets.map(::decodeEventFields),
            )
            assertTrue(txLogs.all { "mode=ALWAYS_PARKED" in it && "parking_brake=true" in it && "driving_status=0" in it && "gear=GEAR_PARK" in it })

            // 4. Live toggle back to Auto (GPS) while still moving -> immediately emits DRIVING frames again
            transport.packets.clear()
            transport.writtenFrames.clear()
            txLogs.clear()
            clock.advance(500L)
            DrivingStatusHolder.notifyModeChanged(DrivingMode.AUTO_GPS)

            assertEquals(DrivingState.DRIVING, DrivingStatusHolder.currentState)
            assertEquals(3, transport.writtenFrames.size)
            assertEquals(
                listOf(
                    SensorChannel.FIELD_PARKING_BRAKE_DATA to 0L,
                    SensorChannel.FIELD_DRIVING_STATUS_DATA to SensorChannel.DRIVE_STATUS_DRIVING_RESTRICTED.toLong(),
                    SensorChannel.FIELD_GEAR_DATA to SensorChannel.GEAR_DRIVE.toLong(),
                ),
                transport.packets.map(::decodeEventFields),
            )
            assertTrue(txLogs.all { "mode=AUTO_GPS" in it && "parking_brake=false" in it && "gear=GEAR_DRIVE" in it })

            // 5. Stationary return: speed <= 0.55 m/s for >= 4.0s -> emits PARKED frames
            transport.packets.clear()
            transport.writtenFrames.clear()
            txLogs.clear()
            clock.advance(1_000L)
            tracker.onLocationFix(MotionFix(speedMps = 0.2f, accuracyMeters = 5f))
            clock.advance(4_000L)
            tracker.onLocationFix(MotionFix(speedMps = 0.0f, accuracyMeters = 5f))

            assertEquals(DrivingState.PARKED, DrivingStatusHolder.currentState)
            assertEquals(3, transport.writtenFrames.size)
            assertEquals(
                listOf(
                    SensorChannel.FIELD_PARKING_BRAKE_DATA to 1L,
                    SensorChannel.FIELD_DRIVING_STATUS_DATA to SensorChannel.DRIVE_STATUS_UNRESTRICTED.toLong(),
                    SensorChannel.FIELD_GEAR_DATA to SensorChannel.GEAR_PARK.toLong(),
                ),
                transport.packets.map(::decodeEventFields),
            )
        } finally {
            DrivingStatusHolder.removeModeListener(modeListener)
            DrivingStatusHolder.updateState(DrivingState.PARKED)
        }
    }
}

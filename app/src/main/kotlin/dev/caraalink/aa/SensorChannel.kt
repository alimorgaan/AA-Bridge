package dev.caraalink.aa

import android.util.Log

/**
 * Transport abstraction for AA's `SensorChannel` so [SensorChannel] can be
 * tested without sockets or TLS.
 */
interface SensorTransport {
    fun sendSensorResponse(payload: ByteArray)
    fun sendSensorEvent(payload: ByteArray)
}

/**
 * Handles Android Auto `SensorSourceService` requests (`MSG_SENSOR_REQUEST`)
 * and emits deduplicated `SensorBatch` / `SensorEventIndication` updates for:
 * - `SENSOR_DRIVING_STATUS_DATA` (13)
 * - `SENSOR_PARKING_BRAKE` (7)
 * - `SENSOR_GEAR` (8)
 * - `SENSOR_NIGHT_MODE` (10)
 */
class SensorChannel(
    private val transport: SensorTransport,
    private val nightModeProvider: NightModeProvider,
    initialDrivingState: DrivingState = DrivingState.PARKED,
    initialMode: DrivingMode = DrivingMode.AUTO_GPS,
    private val onMotionSubscriptionChanged: (Boolean) -> Unit = {},
    private val log: (String) -> Unit = {},
) {

    private val lock = Any()
    private val subscribedSensors = LinkedHashSet<Int>()
    private val lastEmitted = HashMap<Int, Any>()
    private var currentDrivingState: DrivingState = initialDrivingState
    private var currentMode: DrivingMode = initialMode
    private var motionSubscribed = false

    fun setMode(mode: DrivingMode) {
        synchronized(lock) {
            currentMode = mode
        }
    }

    fun hasMotionSubscriptions(): Boolean = synchronized(lock) { motionSubscribed }

    fun subscribedSensorTypes(): Set<Int> = synchronized(lock) { subscribedSensors.toSet() }

    fun onSensorStartRequest(requestBody: ByteArray) {
        val fields = runCatching { AaProtobuf.parse(requestBody) }.getOrNull() ?: return
        val sensorType = fields.firstOrNull { it.number == 1 }?.varint?.toInt() ?: return
        log("RX SENSOR_MESSAGE_REQUEST on SENSOR type=$sensorType")

        var notifyMotionStarted = false
        synchronized(lock) {
            transport.sendSensorResponse(buildSensorStartResponse(STATUS_SUCCESS))
            subscribedSensors.add(sensorType)

            when {
                isMotionSensor(sensorType) -> {
                    val state = currentDrivingState
                    emitMotionLocked(sensorType, state)
                    lastEmitted[sensorType] = state
                    if (!motionSubscribed) {
                        motionSubscribed = true
                        notifyMotionStarted = true
                    }
                }

                sensorType == AaServiceDiscovery.SENSOR_NIGHT_MODE -> {
                    val night = nightModeProvider.isNight()
                    emitNightLocked(night)
                    lastEmitted[sensorType] = night
                }
            }
        }

        if (notifyMotionStarted) {
            onMotionSubscriptionChanged(true)
        }
    }

    fun onDrivingStateChanged(newState: DrivingState) {
        synchronized(lock) {
            currentDrivingState = newState
            for (sensorType in subscribedSensors) {
                if (!isMotionSensor(sensorType)) continue
                if (lastEmitted[sensorType] == newState) continue
                emitMotionLocked(sensorType, newState)
                lastEmitted[sensorType] = newState
            }
        }
    }

    fun refreshNightMode() {
        val night = nightModeProvider.isNight()
        synchronized(lock) {
            if (AaServiceDiscovery.SENSOR_NIGHT_MODE !in subscribedSensors) return
            if (lastEmitted[AaServiceDiscovery.SENSOR_NIGHT_MODE] == night) return
            emitNightLocked(night)
            lastEmitted[AaServiceDiscovery.SENSOR_NIGHT_MODE] = night
        }
    }

    fun stop() {
        var notifyMotionStopped = false
        synchronized(lock) {
            subscribedSensors.clear()
            lastEmitted.clear()
            if (motionSubscribed) {
                motionSubscribed = false
                notifyMotionStopped = true
            }
        }
        if (notifyMotionStopped) {
            onMotionSubscriptionChanged(false)
        }
    }

    private fun emitMotionLocked(sensorType: Int, state: DrivingState) {
        val parked = state == DrivingState.PARKED
        val drivingStatus = if (parked) DRIVE_STATUS_UNRESTRICTED else DRIVE_STATUS_DRIVING_RESTRICTED
        val gear = if (parked) GEAR_PARK else GEAR_DRIVE
        val gearName = if (parked) "GEAR_PARK" else "GEAR_DRIVE"
        val (sensorName, payload) = when (sensorType) {
            AaServiceDiscovery.SENSOR_PARKING_BRAKE -> "PARKING_BRAKE" to buildParkingBrakeIndication(parked)
            AaServiceDiscovery.SENSOR_GEAR -> "GEAR" to buildGearIndication(gear)
            AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA -> "DRIVING_STATUS" to buildDrivingStatusIndication(drivingStatus)
            else -> return
        }
        val txLog = "mode=${currentMode.name} sensor=$sensorName parking_brake=$parked " +
            "driving_status=$drivingStatus gear=$gearName subscribed=true"
        log("$TX_TAG $txLog")
        runCatching { Log.i(TX_TAG, txLog) }
        transport.sendSensorEvent(payload)
    }

    private fun emitNightLocked(isNight: Boolean) {
        log("TX SENSOR_EVENT night=$isNight")
        transport.sendSensorEvent(buildNightModeIndication(isNight))
    }

    companion object {
        const val TX_TAG = "AA_SENSOR_TX"
        const val STATUS_SUCCESS = 0

        /** `aap_protobuf.service.sensorsource.message.DrivingStatus` */
        const val DRIVE_STATUS_UNRESTRICTED = 0
        const val DRIVE_STATUS_NO_VIDEO = 1
        const val DRIVE_STATUS_NO_KEYBOARD_INPUT = 2
        const val DRIVE_STATUS_NO_VOICE_INPUT = 4
        const val DRIVE_STATUS_NO_CONFIG = 8
        const val DRIVE_STATUS_LIMIT_MESSAGE_LEN = 16
        const val DRIVE_STATUS_DRIVING_RESTRICTED =
            DRIVE_STATUS_NO_VIDEO or
                DRIVE_STATUS_NO_KEYBOARD_INPUT or
                DRIVE_STATUS_NO_CONFIG or
                DRIVE_STATUS_LIMIT_MESSAGE_LEN

        /** `aap_protobuf.service.sensorsource.message.Gear` */
        const val GEAR_NEUTRAL = 0
        const val GEAR_DRIVE = 100
        const val GEAR_PARK = 101
        const val GEAR_REVERSE = 102

        /** `aap_protobuf.service.sensorsource.message.SensorBatch` field numbers */
        const val FIELD_PARKING_BRAKE_DATA = 7
        const val FIELD_GEAR_DATA = 8
        const val FIELD_NIGHT_MODE_DATA = 10
        const val FIELD_DRIVING_STATUS_DATA = 13

        fun isMotionSensor(sensorType: Int): Boolean =
            sensorType == AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA ||
                sensorType == AaServiceDiscovery.SENSOR_PARKING_BRAKE ||
                sensorType == AaServiceDiscovery.SENSOR_GEAR

        fun buildSensorStartResponse(status: Int = STATUS_SUCCESS): ByteArray =
            AaProtobuf.Writer().int(1, status).build()

        fun buildParkingBrakeIndication(parkingBrake: Boolean): ByteArray =
            AaProtobuf.Writer()
                .message(FIELD_PARKING_BRAKE_DATA, AaProtobuf.Writer().bool(1, parkingBrake).build())
                .build()

        fun buildGearIndication(gear: Int): ByteArray =
            AaProtobuf.Writer()
                .message(FIELD_GEAR_DATA, AaProtobuf.Writer().int(1, gear).build())
                .build()

        fun buildDrivingStatusIndication(status: Int): ByteArray =
            AaProtobuf.Writer()
                .message(FIELD_DRIVING_STATUS_DATA, AaProtobuf.Writer().int(1, status).build())
                .build()

        fun buildNightModeIndication(isNight: Boolean): ByteArray =
            AaProtobuf.Writer()
                .message(FIELD_NIGHT_MODE_DATA, AaProtobuf.Writer().bool(1, isNight).build())
                .build()
    }
}

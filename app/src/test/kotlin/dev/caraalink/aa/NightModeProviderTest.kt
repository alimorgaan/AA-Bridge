package dev.caraalink.aa

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NightModeProviderTest {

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

    @Test
    fun `auto uses sunrise sunset when available and falls back to system dark mode otherwise`() {
        var mode = NightModeSetting.AUTO
        var sunNight: Boolean? = true
        var systemDark = false

        val provider = NightModeProvider(
            modeProvider = { mode },
            sunNightProvider = { sunNight },
            systemDarkProvider = { systemDark },
        )

        assertTrue(provider.isNight())

        sunNight = null
        assertFalse(provider.isNight())

        systemDark = true
        assertTrue(provider.isNight())

        mode = NightModeSetting.ALWAYS_LIGHT
        assertFalse(provider.isNight())

        mode = NightModeSetting.ALWAYS_DARK
        systemDark = false
        assertTrue(provider.isNight())
    }

    @Test
    fun `sensor channel only emits night mode when state changes`() {
        var isNight = false
        val transport = RecordingTransport()
        val provider = NightModeProvider(
            modeProvider = { NightModeSetting.AUTO },
            sunNightProvider = { isNight },
            systemDarkProvider = { false },
        )
        val channel = SensorChannel(transport = transport, nightModeProvider = provider)

        // Subscribing emits initial night=false
        channel.onSensorStartRequest(AaProtobuf.Writer().int(1, AaServiceDiscovery.SENSOR_NIGHT_MODE).int(2, 0).build())
        assertEquals(1, transport.events.size)

        // Unchanged refresh emits nothing
        channel.refreshNightMode()
        assertEquals(1, transport.events.size)

        // Flip to night=true emits once
        isNight = true
        channel.refreshNightMode()
        channel.refreshNightMode()
        assertEquals(2, transport.events.size)

        val secondEvent = AaProtobuf.parse(transport.events[1]).single()
        assertEquals(SensorChannel.FIELD_NIGHT_MODE_DATA, secondEvent.number)
        assertEquals(1L, AaProtobuf.parse(secondEvent.bytes!!).single().varint)
    }
}

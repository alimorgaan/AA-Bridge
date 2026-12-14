package dev.caraalink.aa

import dev.caraalink.aa.AaServiceDiscovery.AaResolution
import dev.caraalink.aa.AaServiceDiscovery.VehicleIdentityPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * Headless coverage for the margin-autodetect geometry (claude/roadmap.md's
 * open per-side-vs-total question): this only tests the aspect-ratio math,
 * not which semantics AA actually gives `width_margin`/`height_margin` on
 * the wire -- that part still needs a live car (see AppSettings.aaAutoCrop).
 */
class AaServiceDiscoveryTest {

    @Test
    fun `this car (1920x720, 2point67-to-1) crops height off a 1920x1080 resolution`() {
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1920X1080, carWidth = 1920, carHeight = 720)

        assertEquals(0, widthMargin)
        // desiredHeight = 1920 / (1920/720) = 720 -> margin = 1080 - 720 = 360
        assertEquals(360, heightMargin)
    }

    @Test
    fun `a resolution wider than the car crops width instead`() {
        // Contrived: a car taller for its width than any real AA resolution (aspect 1.0),
        // so a 16:9 resolution is the one that's "too wide" and needs a width crop.
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1280X720, carWidth = 720, carHeight = 720)

        assertEquals(0, heightMargin)
        // desiredWidth = 720 * (720/720) = 720 -> margin = 1280 - 720 = 560
        assertEquals(560, widthMargin)
    }

    @Test
    fun `an exact aspect match needs no crop`() {
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1280X720, carWidth = 1280, carHeight = 720)

        assertEquals(0, widthMargin)
        assertEquals(0, heightMargin)
    }

    @Test
    fun `phone-plays-audio mode declares only a 16 kHz mono system sink, so AA keeps music on the phone`() {
        val response = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config(phoneMediaAudio = true)))
        val audioService = response.filter { it.number == 1 }.map { AaProtobuf.parse(it.bytes!!) }
            .first { svc -> svc.first { it.number == 1 }.varint == AaServiceDiscovery.CHANNEL_MEDIA_SINK_MEDIA_AUDIO.toLong() }
        val sink = AaProtobuf.parse(audioService.first { it.number == 3 }.bytes!!)
        val audioConfig = AaProtobuf.parse(sink.first { it.number == 3 }.bytes!!)

        assertEquals(AaServiceDiscovery.AUDIO_STREAM_SYSTEM.toLong(), sink.first { it.number == 2 }.varint)
        assertEquals(16_000L to 1L, audioConfig.first { it.number == 1 }.varint to audioConfig.first { it.number == 3 }.varint)
    }

    @Test
    fun `unknown car dimensions (no car connected yet) means no crop`() {
        val (widthMargin, heightMargin) = AaServiceDiscovery.autoMargin(AaResolution.R1920X1080, carWidth = 0, carHeight = 0)

        assertEquals(0, widthMargin)
        assertEquals(0, heightMargin)
    }

    @Test
    fun `sensor service advertises only driving status, parking brake, gear, and night mode`() {
        val response = AaProtobuf.parse(AaServiceDiscovery.build())
        val sensorService = response.filter { it.number == 1 }
            .map { AaProtobuf.parse(it.bytes!!) }
            .first { svc -> svc.first { it.number == 1 }.varint == AaServiceDiscovery.CHANNEL_SENSOR.toLong() }
        val sensorSource = AaProtobuf.parse(sensorService.first { it.number == 2 }.bytes!!)
        val advertisedTypes = sensorSource.filter { it.number == 1 }
            .map { AaProtobuf.parse(it.bytes!!).first { f -> f.number == 1 }.varint.toInt() }

        assertEquals(
            listOf(
                AaServiceDiscovery.SENSOR_DRIVING_STATUS_DATA,
                AaServiceDiscovery.SENSOR_PARKING_BRAKE,
                AaServiceDiscovery.SENSOR_GEAR,
                AaServiceDiscovery.SENSOR_NIGHT_MODE,
            ),
            advertisedTypes,
        )
        assertFalse(AaServiceDiscovery.SENSOR_SPEED in advertisedTypes)
        assertFalse(AaServiceDiscovery.SENSOR_LOCATION in advertisedTypes)
        assertFalse(AaServiceDiscovery.SENSOR_COMPASS in advertisedTypes)
    }

    @Test
    fun `default discovery response populates Hyundai OEM identity in top-level and headunit_info fields`() {
        val fields = AaProtobuf.parse(AaServiceDiscovery.build())
        fun topString(num: Int): String = AaProtobuf.utf8(fields.first { it.number == num })
        val headUnitInfo = AaProtobuf.parse(fields.first { it.number == 17 }.bytes!!)
        fun nestedString(num: Int): String = AaProtobuf.utf8(headUnitInfo.first { it.number == num })

        assertEquals("Hyundai", topString(2))
        assertEquals("IONIQ 5", topString(3))
        assertEquals("2026", topString(4))
        assertEquals("hyundai-ioniq5-ccnc-2026", topString(5))
        assertEquals("Hyundai", topString(7))
        assertEquals("ccNC", topString(8))
        assertEquals("NE_E.EUR.ccNC.001.002.260101", topString(9))
        assertEquals("1.0", topString(10))
        assertEquals("Hyundai IONIQ 5", topString(14))

        assertEquals("Hyundai", nestedString(1))
        assertEquals("IONIQ 5", nestedString(2))
        assertEquals("2026", nestedString(3))
        assertEquals("hyundai-ioniq5-ccnc-2026", nestedString(4))
        assertEquals("Hyundai", nestedString(5))
        assertEquals("ccNC", nestedString(6))
        assertEquals("NE_E.EUR.ccNC.001.002.260101", nestedString(7))
        assertEquals("1.0", nestedString(8))

        assertNotEquals("AA Bridge", topString(2))
        assertNotEquals("caraalink", topString(5))
        assertNotEquals("AA Bridge", topString(14))
    }

    @Test
    fun `alternative vehicle identity presets populate all non-default profiles`() {
        for (preset in VehicleIdentityPreset.values().filter { it != VehicleIdentityPreset.HYUNDAI_IONIQ_5 }) {
            val fields = AaProtobuf.parse(AaServiceDiscovery.build(AaServiceDiscovery.Config(vehicleProfile = preset)))
            val headUnitInfo = AaProtobuf.parse(fields.first { it.number == 17 }.bytes!!)

            assertEquals(preset.make, AaProtobuf.utf8(fields.first { it.number == 2 }))
            assertEquals(preset.model, AaProtobuf.utf8(fields.first { it.number == 3 }))
            assertEquals(preset.year, AaProtobuf.utf8(fields.first { it.number == 4 }))
            assertEquals(preset.vehicleId, AaProtobuf.utf8(fields.first { it.number == 5 }))
            assertEquals(preset.headUnitMake, AaProtobuf.utf8(fields.first { it.number == 7 }))
            assertEquals(preset.headUnitModel, AaProtobuf.utf8(fields.first { it.number == 8 }))
            assertEquals(preset.make, AaProtobuf.utf8(headUnitInfo.first { it.number == 1 }))
            assertEquals(preset.model, AaProtobuf.utf8(headUnitInfo.first { it.number == 2 }))
            assertEquals(preset.headUnitMake, AaProtobuf.utf8(headUnitInfo.first { it.number == 5 }))
            assertEquals(preset.headUnitModel, AaProtobuf.utf8(headUnitInfo.first { it.number == 6 }))
        }
    }
}

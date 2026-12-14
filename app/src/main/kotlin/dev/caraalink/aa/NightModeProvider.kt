package dev.caraalink.aa

import android.content.Context
import android.content.res.Configuration
import dev.caraalink.settings.AppSettings

enum class NightModeSetting {
    AUTO,
    ALWAYS_DARK,
    ALWAYS_LIGHT,
}

/**
 * Resolves day/night state for Android Auto's `SENSOR_NIGHT_MODE`.
 *
 * In [NightModeSetting.AUTO], computes local sunrise/sunset when a location fix
 * is available and falls back to the Android system dark-mode configuration
 * when location is unavailable (no raw light-sensor flicker).
 */
class NightModeProvider(
    private val modeProvider: () -> NightModeSetting,
    private val sunNightProvider: () -> Boolean?,
    private val systemDarkProvider: () -> Boolean,
) {

    fun isNight(): Boolean = when (modeProvider()) {
        NightModeSetting.ALWAYS_DARK -> true
        NightModeSetting.ALWAYS_LIGHT -> false
        NightModeSetting.AUTO -> sunNightProvider() ?: systemDarkProvider()
    }

    companion object {
        fun forContext(
            context: Context,
            clock: () -> Long = { System.currentTimeMillis() },
            latestCoordsProvider: () -> Pair<Double, Double>? = { null },
        ): NightModeProvider = NightModeProvider(
            modeProvider = { AppSettings.nightMode(context) },
            sunNightProvider = {
                val coords = latestCoordsProvider()
                    ?: NightMode.lastLocation(context)?.let { it.latitude to it.longitude }
                coords?.let { (lat, lon) -> NightMode.isNight(lat, lon, clock()) }
            },
            systemDarkProvider = {
                (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                    Configuration.UI_MODE_NIGHT_YES
            },
        )
    }
}

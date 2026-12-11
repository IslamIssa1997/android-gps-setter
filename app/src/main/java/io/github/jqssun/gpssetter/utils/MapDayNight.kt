package io.github.jqssun.gpssetter.utils

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.MapColorScheme
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Light/dark map colors.
 *
 * Maps SDK 20.1.0 changed the default color scheme to FOLLOW_SYSTEM, so the map simply mirrors
 * the phone's dark mode -- a phone kept in dark mode gets a dark map around the clock. [AUTO]
 * instead does what Google Maps does: light map by day, dark map after sunset, worked out from
 * the sun's position at the user's real location (falling back to the red pin).
 */
object MapDayNight {

    // Values stored in PrefManager.mapColorScheme (must match @array/map_color_scheme_values).
    const val AUTO = 0
    const val FOLLOW_SYSTEM = 1
    const val LIGHT = 2
    const val DARK = 3

    /** How often an open map re-checks whether the sun has crossed the horizon. */
    const val RECHECK_MS = 60_000L

    /**
     * Applies the chosen scheme to [map] if it differs from [current] and returns the scheme now
     * in effect (keep it and pass it back next time, so an unchanged map is left alone).
     * [fallbackLat]/[fallbackLng] are used for AUTO only when the device has no last-known
     * location (e.g. location permission not granted yet).
     */
    fun apply(
        context: Context, map: GoogleMap, current: Int?,
        fallbackLat: Double, fallbackLng: Double,
    ): Int {
        val scheme = when (PrefManager.mapColorScheme) {
            FOLLOW_SYSTEM -> MapColorScheme.FOLLOW_SYSTEM
            LIGHT -> MapColorScheme.LIGHT
            DARK -> MapColorScheme.DARK
            else -> {
                val (lat, lng) = realLocation(context) ?: (fallbackLat to fallbackLng)
                if (isNight(lat, lng, System.currentTimeMillis())) MapColorScheme.DARK
                else MapColorScheme.LIGHT
            }
        }
        if (scheme != current) runCatching { map.setMapColorScheme(scheme) }
        return scheme
    }

    /** Last fix the platform knows about. GPS Setter isn't a spoof target, so this is the real one. */
    @SuppressLint("MissingPermission") // checked just below
    private fun realLocation(context: Context): Pair<Double, Double>? {
        val granted = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ).any {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
        if (!granted) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        return runCatching {
            listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
                .mapNotNull { p -> runCatching { lm.getLastKnownLocation(p) }.getOrNull() }
                .maxByOrNull { it.time }
                ?.let { it.latitude to it.longitude }
        }.getOrNull()
    }

    // --- sunrise / sunset -------------------------------------------------
    // Same NOAA-style approximation AndroidX AppCompat uses for its auto day/night theme, but with
    // the standard sunrise/sunset altitude (-0.833 deg: refraction + sun radius) so the switch lands
    // at sunset like Google Maps, not at the end of civil twilight. Accurate to about a minute.

    private const val DAY_MS = 86_400_000L
    private const val UTC_2000 = 946_728_000_000L // 2000-01-01 12:00 UTC
    private const val J0 = 0.0009
    private const val C1 = 0.0334196
    private const val C2 = 0.000349066
    private const val C3 = 0.000005236
    private const val OBLIQUITY = 0.40927971
    private const val SUNSET_ALTITUDE = -0.833 * PI / 180.0

    /** True when the sun is below the horizon at [lat]/[lng] at [timeMs] (epoch millis, UTC). */
    fun isNight(lat: Double, lng: Double, timeMs: Long): Boolean {
        val days = (timeMs - UTC_2000).toDouble() / DAY_MS
        val meanAnomaly = 6.240059968 + days * 0.01720197
        val trueAnomaly = meanAnomaly + C1 * sin(meanAnomaly) +
            C2 * sin(2 * meanAnomaly) + C3 * sin(3 * meanAnomaly)
        val solarLng = trueAnomaly + 1.796593063 + PI
        val arcLongitude = -lng / 360.0
        val n = Math.round(days - J0 - arcLongitude).toDouble()
        val transit = n + J0 + arcLongitude + 0.0053 * sin(meanAnomaly) - 0.0069 * sin(2 * solarLng)
        val declination = asin(sin(solarLng) * sin(OBLIQUITY))
        val latRad = lat * PI / 180.0
        val cosHourAngle = (sin(SUNSET_ALTITUDE) - sin(latRad) * sin(declination)) /
            (cos(latRad) * cos(declination))
        if (cosHourAngle >= 1) return true   // polar night
        if (cosHourAngle <= -1) return false // midnight sun
        val hourAngle = acos(cosHourAngle) / (2 * PI)
        val sunrise = ((transit - hourAngle) * DAY_MS).roundToLong() + UTC_2000
        val sunset = ((transit + hourAngle) * DAY_MS).roundToLong() + UTC_2000
        return timeMs < sunrise || timeMs > sunset
    }
}

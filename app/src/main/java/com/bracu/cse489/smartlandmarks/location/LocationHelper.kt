package com.bracu.cse489.smartlandmarks.location

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull

/**
 * ============================================================================
 * LocationHelper.kt — FusedLocationProviderClient GPS Coordinate Helper
 * ============================================================================
 *
 * WHY THIS FILE EXISTS (Requirements 3 & 6):
 * Both "Visit Landmark" and "Add Landmark" require the user's current GPS coordinates.
 * Google Play Services' [FusedLocationProviderClient] balances accuracy and battery usage,
 * but Android location calls have several real-world edge cases:
 * 1. Runtime permissions (`ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`) may be denied.
 * 2. Fresh emulators or indoor devices may time out on `getCurrentLocation` before a fix arrives.
 * 3. `lastLocation` can be `null` on a newly booted emulator until Google Maps / Location is set.
 *
 * HOW IT WORKS:
 * 1. Checks runtime permissions via [hasLocationPermission].
 * 2. Requests a fresh high-accuracy fix with a bounded 8-second timeout (`withTimeoutOrNull`).
 * 3. Falls back to `lastLocation` if the active fix returns `null`.
 * 4. Only if permissions are denied or no device GPS exists at all, returns sensible Dhaka
 *    coordinates `(23.7806, 90.4070)` flagged with `isFallback = true` so the UI can warn the user.
 */

/**
 * Structured GPS result returned to UI screens so callers know whether real hardware GPS
 * coordinates or the Dhaka fallback were used.
 */
data class GpsLocationResult(
    val latitude: Double,
    val longitude: Double,
    val isFallback: Boolean,
    val message: String? = null
)

class LocationHelper(context: Context) {

    private val appContext: Context = context.applicationContext
    private val fusedClient: FusedLocationProviderClient =
        LocationServices.getFusedLocationProviderClient(appContext)

    /**
     * Returns `true` if either fine or coarse location permission is currently granted.
     */
    fun hasLocationPermission(): Boolean {
        val fineGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        return fineGranted || coarseGranted
    }

    /**
     * Fetches the current device GPS coordinates without blocking the main thread.
     *
     * Priority order:
     * 1. Active `getCurrentLocation(PRIORITY_HIGH_ACCURACY)` (8s timeout)
     * 2. Cached `lastLocation` (3s timeout)
     * 3. Sensible Dhaka fallback `(23.7806, 90.4070)` with `isFallback = true`
     */
    @SuppressLint("MissingPermission")
    suspend fun fetchCurrentLocation(): GpsLocationResult {
        if (!hasLocationPermission()) {
            return GpsLocationResult(
                latitude = FALLBACK_DHAKA_LAT,
                longitude = FALLBACK_DHAKA_LON,
                isFallback = true,
                message = "Location permission denied; using Dhaka fallback (23.7806, 90.4070)."
            )
        }

        val cancellationTokenSource = CancellationTokenSource()
        try {
            val freshLocation = withTimeoutOrNull(CURRENT_LOCATION_TIMEOUT_MS) {
                runCatching {
                    fusedClient.getCurrentLocation(
                        Priority.PRIORITY_HIGH_ACCURACY,
                        cancellationTokenSource.token
                    ).await()
                }.getOrNull()
            }

            if (freshLocation != null &&
                freshLocation.latitude.isFinite() &&
                freshLocation.longitude.isFinite()
            ) {
                return GpsLocationResult(
                    latitude = freshLocation.latitude,
                    longitude = freshLocation.longitude,
                    isFallback = false
                )
            }

            val lastKnown = withTimeoutOrNull(LAST_LOCATION_TIMEOUT_MS) {
                runCatching { fusedClient.lastLocation.await() }.getOrNull()
            }

            if (lastKnown != null &&
                lastKnown.latitude.isFinite() &&
                lastKnown.longitude.isFinite()
            ) {
                return GpsLocationResult(
                    latitude = lastKnown.latitude,
                    longitude = lastKnown.longitude,
                    isFallback = false,
                    message = "Used last known device GPS fix."
                )
            }
        } catch (_: SecurityException) {
            return GpsLocationResult(
                latitude = FALLBACK_DHAKA_LAT,
                longitude = FALLBACK_DHAKA_LON,
                isFallback = true,
                message = "Location permission revoked; using Dhaka fallback (23.7806, 90.4070)."
            )
        } finally {
            cancellationTokenSource.cancel()
        }

        return GpsLocationResult(
            latitude = FALLBACK_DHAKA_LAT,
            longitude = FALLBACK_DHAKA_LON,
            isFallback = true,
            message = "Device GPS unavailable (set emulator location or enable GPS); using Dhaka fallback (23.7806, 90.4070)."
        )
    }

    companion object {
        const val FALLBACK_DHAKA_LAT = 23.7806
        const val FALLBACK_DHAKA_LON = 90.4070
        private const val CURRENT_LOCATION_TIMEOUT_MS = 8_000L
        private const val LAST_LOCATION_TIMEOUT_MS = 3_000L
    }
}

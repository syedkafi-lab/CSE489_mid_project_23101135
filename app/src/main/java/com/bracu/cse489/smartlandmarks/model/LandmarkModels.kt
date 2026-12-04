package com.bracu.cse489.smartlandmarks.model

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import com.google.gson.annotations.SerializedName

/**
 * ============================================================================
 * LandmarkModels.kt — API Data Transfer Objects (DTOs) & Room Database Entities
 * ============================================================================
 *
 * WHY THIS FILE EXISTS:
 * This file defines the canonical data contract for the entire application:
 * 1. Retrofit/Gson DTOs that mirror the exact JSON schema from `openapi.json`
 *    for `https://labs.anontech.info/cse489/exm3/api.php`.
 * 2. Room `@Entity` classes that act as our local Single Source of Truth so
 *    the UI continues functioning seamlessly offline and across app restarts.
 * 3. Explicit mapping helpers and an API exception wrapper that safely handle
 *    nullable or malformed fields from PHP JSON responses.
 */

// ----------------------------------------------------------------------------
// 1. API DATA TRANSFER OBJECTS (Retrofit + Gson)
// ----------------------------------------------------------------------------

/**
 * Represents a single landmark object returned by `GET api.php?action=get_landmarks`.
 *
 * Fields are declared nullable where PHP `json_encode` might omit or return `null`
 * (for example, `image` when no photo was uploaded, or `avg_distance` before any visits),
 * preventing Gson from silently injecting `null` into non-nullable Kotlin properties.
 */
data class LandmarkDto(
    @SerializedName("id")
    val id: Int,
    @SerializedName("title")
    val title: String? = null,
    @SerializedName("lat")
    val lat: Double? = null,
    @SerializedName("lon")
    val lon: Double? = null,
    @SerializedName("image")
    val image: String? = null,
    @SerializedName("is_active")
    val isActive: Int? = 1,
    @SerializedName("visit_count")
    val visitCount: Int? = 0,
    @SerializedName("avg_distance")
    val avgDistance: Double? = 0.0,
    @SerializedName("score")
    val score: Double? = 0.0
) {
    /**
     * Converts this network DTO into a validated Room [LandmarkEntity].
     *
     * @param syncedAtMillis Epoch timestamp when this record was fetched.
     * @return A sanitized [LandmarkEntity], or `null` if coordinates are missing/non-finite.
     */
    fun toEntity(syncedAtMillis: Long = System.currentTimeMillis()): LandmarkEntity? {
        val safeLat = lat?.takeIf { it.isFinite() } ?: return null
        val safeLon = lon?.takeIf { it.isFinite() } ?: return null
        return LandmarkEntity(
            id = id,
            title = title?.trim()?.takeIf { it.isNotEmpty() } ?: "Landmark #$id",
            lat = safeLat,
            lon = safeLon,
            image = image?.trim().orEmpty(),
            isActive = isActive ?: 1,
            visitCount = (visitCount ?: 0).coerceAtLeast(0),
            avgDistance = avgDistance?.takeIf { it.isFinite() } ?: 0.0,
            score = score?.takeIf { it.isFinite() } ?: 0.0,
            lastSyncedAt = syncedAtMillis
        )
    }
}

/**
 * JSON request body for `POST api.php?action=visit_landmark`.
 * Matches `openapi.json`: `{ "landmark_id": 1, "user_lat": 23.7, "user_lon": 90.4 }`.
 */
data class VisitLandmarkRequest(
    @SerializedName("landmark_id")
    val landmarkId: Int,
    @SerializedName("user_lat")
    val userLat: Double,
    @SerializedName("user_lon")
    val userLon: Double
)

/**
 * Immediate asynchronous response from `POST api.php?action=visit_landmark`.
 * Example: `{ "job_id": 42, "status": "pending" }`.
 */
data class VisitLandmarkResponse(
    @SerializedName("job_id")
    val jobId: Int = 0,
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("error")
    val error: String? = null
)

/**
 * Polling response from `GET api.php?action=get_job_status&job_id=42`.
 * Represents the union of `VisitJobPending`, `VisitJobDone`, and `VisitJobFailed` in `openapi.json`.
 */
data class JobStatusResponse(
    @SerializedName("job_id")
    val jobId: Int,
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("distance")
    val distance: Double? = null,
    @SerializedName("error")
    val error: String? = null
)

/**
 * Response from `POST api.php?action=create_landmark`.
 * Note that `openapi.json` specifies `id` as a JSON string (e.g., `{"id": "11"}`).
 */
data class CreateLandmarkResponse(
    @SerializedName("id")
    val id: String? = null,
    @SerializedName("error")
    val error: String? = null
)

/**
 * Response from `POST api.php?action=delete_landmark` or `restore_landmark`.
 * Example: `{ "status": "deleted" }` or `{ "status": "restored" }`.
 */
data class ActionStatusResponse(
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("error")
    val error: String? = null
)

/**
 * Standard error payload returned on HTTP 400, 403, or 404.
 * Example: `{ "error": "invalid_or_expired_key" }`.
 */
data class ApiErrorResponse(
    @SerializedName("error")
    val error: String? = null,
    @SerializedName("message")
    val message: String? = null
)

// ----------------------------------------------------------------------------
// 2. ROOM ENTITIES (Local Single Source of Truth)
// ----------------------------------------------------------------------------

/**
 * Cached landmark stored in SQLite via Room (`landmarks` table).
 *
 * Keeping `isActive` locally allows us to perform instant optimistic soft-deletes
 * and restores while preserving referential context for past visits.
 */
@Entity(tableName = "landmarks")
data class LandmarkEntity(
    @PrimaryKey
    val id: Int,
    val title: String,
    val lat: Double,
    val lon: Double,
    val image: String,
    val isActive: Int,
    val visitCount: Int,
    val avgDistance: Double,
    val score: Double,
    val lastSyncedAt: Long
) {
    /**
     * Resolves the backend's relative `image` path (e.g., `"uploads/1786430640_5629.jpg"`)
     * into an absolute HTTPS URL suitable for Coil, or `null` if no image is available.
     *
     * @param baseUrl Base URL ending with `/`, e.g. `"https://labs.anontech.info/cse489/exm3/"`.
     */
    fun resolvedImageUrl(baseUrl: String): String? {
        val trimmed = image.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return trimmed
        }
        val normalizedBase = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        val normalizedPath = trimmed.trimStart('/')
        return normalizedBase + normalizedPath
    }
}

/**
 * State machine for an asynchronous landmark visit tracked locally in Room.
 *
 * Lifecycle:
 * - [QUEUED_OFFLINE]: User clicked Visit while offline (or initial post failed transiently);
 *   waiting for [com.bracu.cse489.smartlandmarks.worker.VisitSyncWorker] to call `visit_landmark`.
 * - [PENDING_JOB]: `visit_landmark` succeeded and returned `job_id`; WorkManager is polling
 *   `get_job_status` until the server finishes processing.
 * - [DONE]: Server returned `status = "done"` with a computed `distance` in meters.
 * - [FAILED]: Terminal error (e.g. `404 landmark_not_found`, `404 job_not_found`, or `status = "failed"`).
 */
enum class VisitStatus {
    QUEUED_OFFLINE,
    PENDING_JOB,
    DONE,
    FAILED
}

/**
 * Local visit log + persistent offline/background job queue stored in Room (`visit_history` table).
 *
 * Unifying visit history and the pending visit queue in a single Room entity guarantees atomic
 * state transitions (no synchronization drift between separate history and queue tables) and
 * gives the Activity screen real-time visibility into offline-queued and background-polling visits.
 */
@Entity(
    tableName = "visit_history",
    indices = [
        Index(value = ["status"]),
        Index(value = ["landmarkId"])
    ]
)
data class VisitHistoryEntity(
    @PrimaryKey(autoGenerate = true)
    val localId: Long = 0L,
    val landmarkId: Int,
    val landmarkTitle: String,
    val visitTimestamp: Long,
    val jobId: Int? = null,
    val status: VisitStatus,
    val distanceMeters: Double? = null,
    val userLat: Double,
    val userLon: Double,
    val errorMessage: String? = null,
    val retryCount: Int = 0
)

/**
 * Alias highlighting that [VisitHistoryEntity] also serves as the persistent
 * PendingVisitQueue queried by WorkManager when connectivity is restored.
 */
typealias PendingVisitQueue = VisitHistoryEntity

// ----------------------------------------------------------------------------
// 3. DOMAIN / ERROR MODELS
// ----------------------------------------------------------------------------

/**
 * Structured HTTP/API exception preserving the HTTP status code and server `error` field.
 * Allows the Repository and UI to distinguish HTTP 403 (`invalid_or_expired_key`) from
 * 404 (`landmark_not_found` / `job_not_found`) or transient 5xx/network errors.
 */
class ApiException(
    val httpCode: Int,
    val errorCode: String?,
    override val message: String
) : Exception(message) {
    /** True when the backend rejected the student API key (HTTP 403). */
    val isInvalidKey: Boolean
        get() = httpCode == 403 || errorCode == "invalid_or_expired_key"

    /** True when the server explicitly rejected the target resource as missing (HTTP 404). */
    val isNotFound: Boolean
        get() = httpCode == 404

    /** True when the server reported a client-side validation error (HTTP 400). */
    val isBadRequest: Boolean
        get() = httpCode == 400
}

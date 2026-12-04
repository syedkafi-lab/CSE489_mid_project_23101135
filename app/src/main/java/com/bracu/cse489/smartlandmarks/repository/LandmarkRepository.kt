package com.bracu.cse489.smartlandmarks.repository

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.work.WorkManager
import com.bracu.cse489.smartlandmarks.database.AppDatabase
import com.bracu.cse489.smartlandmarks.database.LandmarkDao
import com.bracu.cse489.smartlandmarks.database.VisitHistoryDao
import com.bracu.cse489.smartlandmarks.model.ApiException
import com.bracu.cse489.smartlandmarks.model.LandmarkEntity
import com.bracu.cse489.smartlandmarks.model.VisitHistoryEntity
import com.bracu.cse489.smartlandmarks.model.VisitLandmarkRequest
import com.bracu.cse489.smartlandmarks.model.VisitStatus
import com.bracu.cse489.smartlandmarks.network.LandmarkApiService
import com.bracu.cse489.smartlandmarks.network.LandmarkNetworkClient
import com.bracu.cse489.smartlandmarks.network.LandmarkNetworkClient.toPlainTextBody
import com.bracu.cse489.smartlandmarks.worker.VisitSyncWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException

/**
 * ============================================================================
 * LandmarkRepository.kt — Offline-First Single Source of Truth & Sync Manager
 * ============================================================================
 *
 * WHY THIS FILE EXISTS:
 * The Repository coordinates between three subsystems so UI screens never deal with
 * raw HTTP calls, SQLite queries, or WorkManager internals:
 * 1. **Room DAOs** (`LandmarkDao`, `VisitHistoryDao`): Local Single Source of Truth.
 * 2. **Retrofit API** (`LandmarkApiService`): Remote backend communication.
 * 3. **WorkManager** (`VisitSyncWorker`): Guaranteed background queue for offline visits
 *    and asynchronous `get_job_status` polling.
 *
 * It also monitors real-time network availability via [ConnectivityManager.NetworkCallback]
 * so the UI can display an accurate Online/Offline indicator and automatically flush
 * queued visits as soon as connectivity returns.
 */

/**
 * Outcome returned immediately to the UI when the user initiates a landmark visit.
 */
sealed class VisitSubmitOutcome {
    /** Device was online and server accepted the visit asynchronously with `jobId`. */
    data class SubmittedAsync(
        val localId: Long,
        val jobId: Int,
        val landmarkTitle: String
    ) : VisitSubmitOutcome()

    /** Device was offline (or network dropped); visit is persisted locally for WorkManager sync. */
    data class QueuedOffline(
        val localId: Long,
        val landmarkTitle: String
    ) : VisitSubmitOutcome()

    /** Server explicitly rejected the visit (e.g., 403 invalid key or 404 landmark deleted). */
    data class Failed(
        val error: Throwable,
        val landmarkTitle: String
    ) : VisitSubmitOutcome()
}

/**
 * One-shot repository events observed by `MainActivity` to show Snackbars or AlertDialogs
 * when background WorkManager jobs complete, fail, or encounter HTTP 403 key errors.
 */
sealed class RepoUiEvent {
    data class VisitCompleted(val landmarkTitle: String, val distanceMeters: Double) : RepoUiEvent()
    data class VisitFailed(val landmarkTitle: String, val reason: String) : RepoUiEvent()
    data class AuthError(val exception: ApiException) : RepoUiEvent()
}

class LandmarkRepository(
    context: Context,
    private val apiService: LandmarkApiService,
    private val database: AppDatabase,
    private val workManager: WorkManager? = WorkManager.getInstance(context.applicationContext),
    registerConnectivityCallback: Boolean = true
) {
    private val appContext = context.applicationContext
    private val landmarkDao: LandmarkDao = database.landmarkDao()
    private val visitHistoryDao: VisitHistoryDao = database.visitHistoryDao()
    private val connectivityManager: ConnectivityManager? =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** Live Room stream of active (`isActive == 1`) landmarks ordered by score descending. */
    val activeLandmarks: Flow<List<LandmarkEntity>> = landmarkDao.observeActiveLandmarks()

    /** Live Room stream of all visit records (newest first) for the Activity screen. */
    val visitHistory: Flow<List<VisitHistoryEntity>> = visitHistoryDao.observeAllVisits()

    /** Live count of queued offline visits + pending background server jobs. */
    val pendingWorkCount: Flow<Int> = visitHistoryDao.observePendingWorkCount()

    private val _isOnline = MutableStateFlow(computeIsOnline())

    /** Live network status observed by top app bar and offline banners across tabs. */
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _events = MutableSharedFlow<RepoUiEvent>(extraBufferCapacity = 16)

    /** Buffered stream of background completion/error notifications for the UI host. */
    val events: SharedFlow<RepoUiEvent> = _events.asSharedFlow()

    init {
        if (registerConnectivityCallback) {
            registerNetworkObserver()
        }
    }

    /** Serializes initial visit POSTs with VisitSyncWorker Step A so offline queue drain never double-posts an in-flight visit. */
    internal val visitSubmissionMutex = Mutex()

    /**
     * Registers a lightweight [ConnectivityManager.NetworkCallback] that updates [isOnline]
     * whenever Wi-Fi/cellular connectivity changes and wakes up [VisitSyncWorker] on reconnect.
     */
    private fun registerNetworkObserver() {
        val cm = connectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    updateOnlineStateAndSyncIfRecovered(computeIsOnline())
                }

                override fun onLost(network: Network) {
                    _isOnline.value = computeIsOnline()
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities
                ) {
                    updateOnlineStateAndSyncIfRecovered(hasUsableInternet(networkCapabilities))
                }
            })
        }
    }

    private fun updateOnlineStateAndSyncIfRecovered(nowOnline: Boolean) {
        val wasOffline = !_isOnline.value
        _isOnline.value = nowOnline
        if (wasOffline && nowOnline) {
            workManager?.let { VisitSyncWorker.enqueue(it) }
        }
    }

    /**
     * Checks current network status synchronously using [NetworkCapabilities].
     */
    fun computeIsOnline(): Boolean {
        val cm = connectivityManager ?: return false
        val activeNetwork = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(activeNetwork) ?: return false
        return hasUsableInternet(capabilities)
    }

    private fun hasUsableInternet(capabilities: NetworkCapabilities): Boolean {
        // Require INTERNET capability plus an active transport; avoid blocking on
        // NET_CAPABILITY_VALIDATED alone because emulator/proxy networks can pass HTTPS
        // traffic even before Android's captive-portal probe completes.
        val hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        val hasTransport = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        return hasInternet && hasTransport
    }

    /**
     * Emits a [RepoUiEvent] from either repository calls or [VisitSyncWorker].
     */
    internal fun emitEvent(event: RepoUiEvent) {
        _events.tryEmit(event)
    }

    /**
     * Fetches the latest active landmarks from `GET api.php?action=get_landmarks` and atomically
     * reconciles the local Room cache so soft-deleted landmarks disappear without crashes.
     *
     * When offline or on network failure, existing cached landmarks in Room are preserved intact.
     */
    suspend fun refreshLandmarks(): Result<Int> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getLandmarks()
            if (response.isSuccessful) {
                val now = System.currentTimeMillis()
                val entities = response.body()
                    .orEmpty()
                    .mapNotNull { it.toEntity(syncedAtMillis = now) }
                landmarkDao.reconcileActiveLandmarks(entities)
                _isOnline.value = true
                Result.success(entities.size)
            } else {
                val apiEx = LandmarkNetworkClient.parseError(response.code(), response.errorBody())
                if (apiEx.isInvalidKey) {
                    emitEvent(RepoUiEvent.AuthError(apiEx))
                }
                Result.failure(apiEx)
            }
        } catch (e: Exception) {
            Result.failure(LandmarkNetworkClient.toFriendlyNetworkException(e))
        }
    }

    /**
     * Initiates an asynchronous visit for [landmark] at ([userLat], [userLon]).
     *
     * Why insert into Room FIRST?
     * 1. The user immediately sees feedback on the Activity screen even on slow/offline networks.
     * 2. If the app crashes mid-request, the visit is already persisted as `QUEUED_OFFLINE`.
     * 3. If online, we post `visit_landmark`, record the returned `job_id` (`PENDING_JOB`),
     *    and hand off `get_job_status` polling to [VisitSyncWorker].
     */
    suspend fun initiateVisit(
        landmark: LandmarkEntity,
        userLat: Double,
        userLon: Double
    ): VisitSubmitOutcome = withContext(Dispatchers.IO) {
        visitSubmissionMutex.withLock {
            val initialRecord = VisitHistoryEntity(
                landmarkId = landmark.id,
                landmarkTitle = landmark.title,
                visitTimestamp = System.currentTimeMillis(),
                jobId = null,
                status = VisitStatus.QUEUED_OFFLINE,
                distanceMeters = null,
                userLat = userLat,
                userLon = userLon
            )
            val localId = visitHistoryDao.insertVisit(initialRecord)

            if (!computeIsOnline()) {
                workManager?.let { VisitSyncWorker.enqueue(it) }
                return@withContext VisitSubmitOutcome.QueuedOffline(localId, landmark.title)
            }

            try {
                val response = apiService.visitLandmark(
                    request = VisitLandmarkRequest(
                        landmarkId = landmark.id,
                        userLat = userLat,
                        userLon = userLon
                    )
                )
                if (response.isSuccessful) {
                    val body = response.body()
                    val serverError = body?.error?.takeIf { it.isNotBlank() }
                    if (serverError != null) {
                        val apiEx = LandmarkNetworkClient.buildApiException(response.code(), serverError)
                        visitHistoryDao.markVisitFailed(localId, apiEx.message)
                        if (apiEx.isInvalidKey) {
                            emitEvent(RepoUiEvent.AuthError(apiEx))
                        }
                        VisitSubmitOutcome.Failed(apiEx, landmark.title)
                    } else {
                        val jobId = body?.jobId
                        if (jobId != null && jobId > 0) {
                            visitHistoryDao.markSubmittedAsPendingJob(localId = localId, jobId = jobId)
                            workManager?.let { VisitSyncWorker.enqueue(it) }
                            VisitSubmitOutcome.SubmittedAsync(localId, jobId, landmark.title)
                        } else {
                            val err = IllegalStateException("Server returned 200 without a valid job_id")
                            visitHistoryDao.markVisitFailed(localId, err.message)
                            VisitSubmitOutcome.Failed(err, landmark.title)
                        }
                    }
                } else {
                    val apiEx = LandmarkNetworkClient.parseError(response.code(), response.errorBody())
                    when {
                        apiEx.isInvalidKey -> {
                            visitHistoryDao.markVisitFailed(localId, apiEx.message)
                            emitEvent(RepoUiEvent.AuthError(apiEx))
                            VisitSubmitOutcome.Failed(apiEx, landmark.title)
                        }
                        apiEx.isBadRequest || apiEx.isNotFound -> {
                            visitHistoryDao.markVisitFailed(localId, apiEx.message)
                            if (apiEx.isNotFound) {
                                landmarkDao.setLandmarkActive(landmark.id, 0)
                            }
                            VisitSubmitOutcome.Failed(apiEx, landmark.title)
                        }
                        else -> {
                            // Transient 5xx: keep queued offline for WorkManager exponential backoff
                            workManager?.let { VisitSyncWorker.enqueue(it) }
                            VisitSubmitOutcome.QueuedOffline(localId, landmark.title)
                        }
                    }
                }
            } catch (_: IOException) {
                // Network dropped mid-request: preserve as QUEUED_OFFLINE for WorkManager retry
                workManager?.let { VisitSyncWorker.enqueue(it) }
                VisitSubmitOutcome.QueuedOffline(localId, landmark.title)
            } catch (e: Exception) {
                visitHistoryDao.markVisitFailed(localId, e.message ?: "Unexpected visit submission error")
                VisitSubmitOutcome.Failed(e, landmark.title)
            }
        }
    }

    /**
     * Uploads a new landmark using `@Multipart` (`multipart/form-data`) so PHP receives
     * `$_POST['title']`, `$_POST['lat']`, `$_POST['lon']`, and optional `$_FILES['image']`.
     *
     * Enforces the server's 2 MB image limit before sending bytes over the wire.
     */
    suspend fun createLandmark(
        title: String,
        lat: Double,
        lon: Double,
        imageFile: File?
    ): Result<String> = withContext(Dispatchers.IO) {
        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("Title cannot be empty."))
        }
        if (!lat.isFinite() || lat !in -90.0..90.0 || !lon.isFinite() || lon !in -180.0..180.0) {
            return@withContext Result.failure(IllegalArgumentException("Invalid GPS coordinates."))
        }
        if (imageFile != null && imageFile.length() > MAX_IMAGE_UPLOAD_BYTES) {
            return@withContext Result.failure(
                IllegalArgumentException("Selected image exceeds the 2 MB server upload limit.")
            )
        }

        try {
            val imagePart = imageFile?.let { file ->
                val mediaType = resolveImageMediaType(file.name).toMediaType()
                val fileBody = file.asRequestBody(mediaType)
                MultipartBody.Part.createFormData("image", file.name, fileBody)
            }

            val response = apiService.createLandmark(
                title = cleanTitle.toPlainTextBody(),
                lat = lat.toString().toPlainTextBody(),
                lon = lon.toString().toPlainTextBody(),
                image = imagePart
            )

            if (response.isSuccessful) {
                val body = response.body()
                val serverError = body?.error?.takeIf { it.isNotBlank() }
                if (serverError != null) {
                    val apiEx = LandmarkNetworkClient.buildApiException(response.code(), serverError)
                    if (apiEx.isInvalidKey) {
                        emitEvent(RepoUiEvent.AuthError(apiEx))
                    }
                    Result.failure(apiEx)
                } else {
                    val createdId = body?.id.orEmpty()
                    // Refresh Room immediately so the new landmark appears on Map and Landmarks List
                    refreshLandmarks()
                    Result.success(createdId)
                }
            } else {
                val apiEx = LandmarkNetworkClient.parseError(response.code(), response.errorBody())
                if (apiEx.isInvalidKey) {
                    emitEvent(RepoUiEvent.AuthError(apiEx))
                }
                Result.failure(apiEx)
            }
        } catch (e: Exception) {
            Result.failure(LandmarkNetworkClient.toFriendlyNetworkException(e))
        }
    }

    /**
     * Soft-deletes a landmark via `POST api.php?action=delete_landmark` (`@FormUrlEncoded`)
     * and immediately hides it in Room so UI observers update cleanly without crashes.
     */
    suspend fun softDeleteLandmark(landmarkId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.deleteLandmark(id = landmarkId)
            if (response.isSuccessful) {
                val serverError = response.body()?.error?.takeIf { it.isNotBlank() }
                if (serverError != null) {
                    val apiEx = LandmarkNetworkClient.buildApiException(response.code(), serverError)
                    if (apiEx.isInvalidKey) {
                        emitEvent(RepoUiEvent.AuthError(apiEx))
                    }
                    Result.failure(apiEx)
                } else {
                    landmarkDao.setLandmarkActive(landmarkId, 0)
                    Result.success(Unit)
                }
            } else {
                val apiEx = LandmarkNetworkClient.parseError(response.code(), response.errorBody())
                if (apiEx.isInvalidKey) {
                    emitEvent(RepoUiEvent.AuthError(apiEx))
                }
                Result.failure(apiEx)
            }
        } catch (e: Exception) {
            Result.failure(LandmarkNetworkClient.toFriendlyNetworkException(e))
        }
    }

    /**
     * Restores a soft-deleted landmark via `POST api.php?action=restore_landmark` (`@FormUrlEncoded`),
     * reactivates any cached row in Room, and refreshes from the server so restored items appear immediately.
     */
    suspend fun restoreLandmark(landmarkId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val response = apiService.restoreLandmark(id = landmarkId)
            if (response.isSuccessful) {
                val serverError = response.body()?.error?.takeIf { it.isNotBlank() }
                if (serverError != null) {
                    val apiEx = LandmarkNetworkClient.buildApiException(response.code(), serverError)
                    if (apiEx.isInvalidKey) {
                        emitEvent(RepoUiEvent.AuthError(apiEx))
                    }
                    Result.failure(apiEx)
                } else {
                    landmarkDao.setLandmarkActive(landmarkId, 1)
                    refreshLandmarks()
                    Result.success(Unit)
                }
            } else {
                val apiEx = LandmarkNetworkClient.parseError(response.code(), response.errorBody())
                if (apiEx.isInvalidKey) {
                    emitEvent(RepoUiEvent.AuthError(apiEx))
                }
                Result.failure(apiEx)
            }
        } catch (e: Exception) {
            Result.failure(LandmarkNetworkClient.toFriendlyNetworkException(e))
        }
    }

    /**
     * Enqueues [VisitSyncWorker] immediately (constrained to [androidx.work.NetworkType.CONNECTED])
     * to drain any offline visits or poll pending server jobs.
     */
    fun triggerSyncNow() {
        workManager?.let { VisitSyncWorker.enqueue(it) }
    }

    private fun resolveImageMediaType(fileName: String): String {
        return when (fileName.substringAfterLast('.', "").lowercase()) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
    }

    companion object {
        const val MAX_IMAGE_UPLOAD_BYTES: Long = 2L * 1024L * 1024L

        @Volatile
        private var INSTANCE: LandmarkRepository? = null

        /**
         * Returns the process-wide [LandmarkRepository] singleton shared by Compose UI
         * and [VisitSyncWorker] so both communicate through the same event bus and Room instance.
         */
        fun getInstance(context: Context): LandmarkRepository {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: LandmarkRepository(
                    context = context.applicationContext,
                    apiService = LandmarkNetworkClient.create(),
                    database = AppDatabase.getInstance(context.applicationContext)
                ).also { INSTANCE = it }
            }
        }
    }
}

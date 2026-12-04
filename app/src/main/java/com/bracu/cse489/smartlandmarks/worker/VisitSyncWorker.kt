package com.bracu.cse489.smartlandmarks.worker

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.bracu.cse489.smartlandmarks.database.AppDatabase
import com.bracu.cse489.smartlandmarks.model.VisitLandmarkRequest
import com.bracu.cse489.smartlandmarks.model.VisitStatus
import com.bracu.cse489.smartlandmarks.network.LandmarkApiService
import com.bracu.cse489.smartlandmarks.network.LandmarkNetworkClient
import com.bracu.cse489.smartlandmarks.repository.LandmarkRepository
import com.bracu.cse489.smartlandmarks.repository.RepoUiEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * ============================================================================
 * VisitSyncWorker.kt — Guaranteed Background Offline Queue & Async Job Poller
 * ============================================================================
 *
 * WHY THIS FILE EXISTS (Requirements 3, 8, and 10):
 * 1. The backend `visit_landmark` endpoint is asynchronous: it immediately returns
 *    `{ "job_id": 42, "status": "pending" }` without computing distance inline.
 *    Blocking the UI thread or spinning a raw `Thread`/`Timer` violates Requirement 10
 *    and fails when the user backgrounds the app or loses connectivity.
 * 2. Offline visits queued while disconnected must survive app restarts and drain
 *    automatically when network connectivity returns.
 *
 * HOW IT WORKS:
 * Scheduled via `WorkManager` with `NetworkType.CONNECTED` and `ExistingWorkPolicy.APPEND_OR_REPLACE`:
 * - **Step A (Drain Offline Queue):** Queries all `QUEUED_OFFLINE` entries in Room,
 *   posts `visit_landmark` for each, and transitions each one to `PENDING_JOB` with its
 *   returned `job_id` immediately so it is never double-submitted.
 * - **Step B (Poll Pending Jobs):** Queries all `PENDING_JOB` entries and polls
 *   `get_job_status?job_id=...` in a non-blocking coroutine `delay(...)` loop.
 * - **Step C (Resolve & Refresh):** On `"done"`, stores the distance in Room (`DONE`),
 *   emits a UI completion event, and triggers `refreshLandmarks()` so updated landmark scores
 *   appear across Map & Landmarks screens. Terminal errors (404 `job_not_found`, 404
 *   `landmark_not_found`, or `status == "failed"`) mark `FAILED` cleanly without infinite retries.
 *   If jobs remain `"pending"` or a transient network error occurs, returns `Result.retry()`
 *   with exponential backoff.
 */
class VisitSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val database = AppDatabase.getInstance(applicationContext)
        val repository = LandmarkRepository.getInstance(applicationContext)
        val apiService = LandmarkNetworkClient.create()
        return executeSync(
            database = database,
            apiService = apiService,
            onRefreshLandmarks = { repository.refreshLandmarks() },
            onEmitEvent = { repository.emitEvent(it) },
            submissionMutex = repository.visitSubmissionMutex,
            runAttempt = runAttemptCount
        )
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "visit_sync_queue"
        private const val POLL_INTERVAL_MS = 2_500L
        private const val MAX_POLL_CYCLES = 12 // ~30s active polling per worker run
        private const val MAX_TRANSIENT_ITEM_RETRIES = 8
        private const val MAX_WORKER_RUN_ATTEMPTS = 10

        /**
         * Enqueues this worker under a unique name using [ExistingWorkPolicy.APPEND_OR_REPLACE].
         *
         * Why `APPEND_OR_REPLACE`?
         * - If a worker is already running Step A/B, a newly queued visit will be chained
         *   right after the active run finishes (never cancelling an active run mid-HTTP call
         *   and never dropping new items that arrived after Step A already queried Room).
         */
        fun enqueue(workManager: WorkManager) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val request = OneTimeWorkRequestBuilder<VisitSyncWorker>()
                .setConstraints(constraints)
                .setBackoffCriteria(
                    BackoffPolicy.EXPONENTIAL,
                    10L,
                    TimeUnit.SECONDS
                )
                .build()

            workManager.enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                request
            )
        }

        /**
         * Core testable sync state machine extracted for clean unit testing with `MockWebServer`
         * and in-memory/mocked DAOs without requiring WorkManager instrumentation setup.
         */
        internal suspend fun executeSync(
            database: AppDatabase,
            apiService: LandmarkApiService,
            onRefreshLandmarks: suspend () -> Unit,
            onEmitEvent: (RepoUiEvent) -> Unit,
            submissionMutex: Mutex = Mutex(),
            runAttempt: Int = 0,
            pollIntervalMs: Long = POLL_INTERVAL_MS,
            maxPollCycles: Int = MAX_POLL_CYCLES
        ): Result {
            val visitDao = database.visitHistoryDao()
            val landmarkDao = database.landmarkDao()

            var authBlocked = false
            var hitDrainNetworkError = false

            // ----------------------------------------------------------------
            // STEP A: Drain QUEUED_OFFLINE visits (FIFO) -> PENDING_JOB
            // Protected by submissionMutex so an active UI initiateVisit call
            // cannot be double-submitted by a concurrent worker trigger.
            // ----------------------------------------------------------------
            submissionMutex.withLock {
                val queuedVisits = visitDao.getVisitsByStatus(VisitStatus.QUEUED_OFFLINE)
                for (visit in queuedVisits) {
                    try {
                        val response = apiService.visitLandmark(
                            request = VisitLandmarkRequest(
                                landmarkId = visit.landmarkId,
                                userLat = visit.userLat,
                                userLon = visit.userLon
                            )
                        )
                        if (response.isSuccessful) {
                            val body = response.body()
                            val serverError = body?.error?.takeIf { it.isNotBlank() }
                            if (serverError != null) {
                                val apiEx = LandmarkNetworkClient.buildApiException(response.code(), serverError)
                                visitDao.markVisitFailed(visit.localId, apiEx.message)
                                if (apiEx.isInvalidKey) {
                                    onEmitEvent(RepoUiEvent.AuthError(apiEx))
                                    authBlocked = true
                                    break
                                } else {
                                    onEmitEvent(RepoUiEvent.VisitFailed(visit.landmarkTitle, apiEx.message))
                                }
                            } else {
                                val jobId = body?.jobId
                                if (jobId != null && jobId > 0) {
                                    visitDao.markSubmittedAsPendingJob(visit.localId, jobId)
                                } else {
                                    val msg = "Invalid server response: missing job_id"
                                    visitDao.markVisitFailed(visit.localId, msg)
                                    onEmitEvent(RepoUiEvent.VisitFailed(visit.landmarkTitle, msg))
                                }
                            }
                        } else {
                            val apiEx = LandmarkNetworkClient.parseError(
                                response.code(),
                                response.errorBody()
                            )
                            when {
                                apiEx.isInvalidKey -> {
                                    visitDao.markVisitFailed(visit.localId, apiEx.message)
                                    onEmitEvent(RepoUiEvent.AuthError(apiEx))
                                    authBlocked = true
                                    break
                                }
                                apiEx.isNotFound || apiEx.isBadRequest -> {
                                    visitDao.markVisitFailed(visit.localId, apiEx.message)
                                    if (apiEx.isNotFound) {
                                        landmarkDao.setLandmarkActive(visit.landmarkId, 0)
                                    }
                                    onEmitEvent(RepoUiEvent.VisitFailed(visit.landmarkTitle, apiEx.message))
                                }
                                else -> {
                                    visitDao.incrementRetryCount(visit.localId)
                                    if (visit.retryCount + 1 >= MAX_TRANSIENT_ITEM_RETRIES) {
                                        val msg = "Sync gave up after repeated server errors (HTTP ${apiEx.httpCode})."
                                        visitDao.markVisitFailed(visit.localId, msg)
                                        onEmitEvent(RepoUiEvent.VisitFailed(visit.landmarkTitle, msg))
                                    }
                                }
                            }
                        }
                    } catch (_: IOException) {
                        hitDrainNetworkError = true
                        break
                    } catch (e: Exception) {
                        val msg = e.message ?: "Unexpected offline drain error"
                        visitDao.markVisitFailed(visit.localId, msg)
                        onEmitEvent(RepoUiEvent.VisitFailed(visit.landmarkTitle, msg))
                    }
                }
            }

            if (authBlocked) {
                return Result.failure()
            }
            if (hitDrainNetworkError) {
                return Result.retry()
            }

            // ----------------------------------------------------------------
            // STEP B & C: Poll PENDING_JOB entries via get_job_status
            // ----------------------------------------------------------------
            var anyCompleted = false
            var encounteredTransientNetworkIssue = false

            for (cycle in 0 until maxPollCycles) {
                val pendingJobs = visitDao.getVisitsByStatus(VisitStatus.PENDING_JOB)
                if (pendingJobs.isEmpty()) {
                    break
                }

                // Wait one poll interval between consecutive cycles (no double-delay on cycle 0/1)
                if (cycle > 0 && pollIntervalMs > 0L) {
                    delay(pollIntervalMs)
                }

                for (job in pendingJobs) {
                    val jobId = job.jobId
                    if (jobId == null || jobId <= 0) {
                        val msg = "Missing job_id for pending visit"
                        visitDao.markVisitFailed(job.localId, msg)
                        onEmitEvent(RepoUiEvent.VisitFailed(job.landmarkTitle, msg))
                        continue
                    }

                    try {
                        val response = apiService.getJobStatus(jobId = jobId)
                        if (response.isSuccessful) {
                            val body = response.body()
                            when (body?.status?.lowercase()) {
                                "done" -> {
                                    val distance = body.distance?.takeIf { it.isFinite() } ?: 0.0
                                    visitDao.markVisitDone(job.localId, distance)
                                    anyCompleted = true
                                    onEmitEvent(
                                        RepoUiEvent.VisitCompleted(
                                            landmarkTitle = job.landmarkTitle,
                                            distanceMeters = distance
                                        )
                                    )
                                }
                                "failed" -> {
                                    val reason = body.error?.takeIf { it.isNotBlank() }
                                        ?: "Visit job failed on server"
                                    visitDao.markVisitFailed(job.localId, reason)
                                    onEmitEvent(RepoUiEvent.VisitFailed(job.landmarkTitle, reason))
                                }
                                "pending" -> {
                                    // Still processing asynchronously on server; poll next cycle
                                }
                                null -> {
                                    val err = body?.error?.takeIf { it.isNotBlank() }
                                    if (err != null) {
                                        val apiEx = LandmarkNetworkClient.buildApiException(response.code(), err)
                                        visitDao.markVisitFailed(job.localId, apiEx.message)
                                        if (apiEx.isInvalidKey) {
                                            onEmitEvent(RepoUiEvent.AuthError(apiEx))
                                            return Result.failure()
                                        }
                                        onEmitEvent(RepoUiEvent.VisitFailed(job.landmarkTitle, apiEx.message))
                                    }
                                }
                                else -> {
                                    val msg = "Unknown job status '${body.status}'"
                                    visitDao.markVisitFailed(job.localId, msg)
                                    onEmitEvent(RepoUiEvent.VisitFailed(job.landmarkTitle, msg))
                                }
                            }
                        } else {
                            val apiEx = LandmarkNetworkClient.parseError(
                                response.code(),
                                response.errorBody()
                            )
                            when {
                                apiEx.isInvalidKey -> {
                                    visitDao.markVisitFailed(job.localId, apiEx.message)
                                    onEmitEvent(RepoUiEvent.AuthError(apiEx))
                                    return Result.failure()
                                }
                                apiEx.isNotFound || apiEx.isBadRequest -> {
                                    // 404 job_not_found is terminal; never loop infinitely
                                    visitDao.markVisitFailed(job.localId, apiEx.message)
                                    onEmitEvent(RepoUiEvent.VisitFailed(job.landmarkTitle, apiEx.message))
                                }
                                else -> {
                                    encounteredTransientNetworkIssue = true
                                }
                            }
                        }
                    } catch (_: IOException) {
                        encounteredTransientNetworkIssue = true
                        break
                    } catch (e: Exception) {
                        val msg = e.message ?: "Unexpected polling error"
                        visitDao.markVisitFailed(job.localId, msg)
                        onEmitEvent(RepoUiEvent.VisitFailed(job.landmarkTitle, msg))
                    }
                }

                if (anyCompleted) {
                    // Refresh landmarks right away so updated score & visit_count reflect in UI
                    runCatching { onRefreshLandmarks() }
                    anyCompleted = false
                }

                if (encounteredTransientNetworkIssue) {
                    break
                }

                val remaining = visitDao.getVisitsByStatus(VisitStatus.PENDING_JOB)
                if (remaining.isEmpty()) {
                    break
                }
            }

            val remainingQueued = visitDao.getVisitsByStatus(VisitStatus.QUEUED_OFFLINE)
            val remainingPending = visitDao.getVisitsByStatus(VisitStatus.PENDING_JOB)

            if (remainingQueued.isEmpty() && remainingPending.isEmpty()) {
                return Result.success()
            }

            if (runAttempt >= MAX_WORKER_RUN_ATTEMPTS) {
                val timeoutMsg = "Background sync timed out after $MAX_WORKER_RUN_ATTEMPTS attempts."
                (remainingQueued + remainingPending).forEach { item ->
                    visitDao.markVisitFailed(item.localId, timeoutMsg)
                    onEmitEvent(RepoUiEvent.VisitFailed(item.landmarkTitle, timeoutMsg))
                }
                return Result.failure()
            }

            return Result.retry()
        }
    }
}

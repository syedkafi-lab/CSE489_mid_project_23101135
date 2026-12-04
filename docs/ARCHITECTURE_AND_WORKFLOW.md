# Architecture & Workflow Guide — Smart Geo-Tagged Landmarks (CSE 489 v5)

## 1. High-Level Architecture (MVVM + Offline-First Repository + Room SSOT)

This application strictly follows Android's recommended **Single Source of Truth (SSOT)** offline-first architecture paired with **WorkManager** for guaranteed asynchronous background execution.

```text
+-------------------------------------------------------------------------+
|                        UI Layer (Jetpack Compose)                       |
|  MainActivity.kt (4-Tab Bottom Navigation + Snackbar/AlertDialog Host)  |
|   ├── MapScreen.kt            (OSMDroid Bangladesh Map & Score Pins)    |
|   ├── LandmarksListScreen.kt  (Sort, Min Score Filter, Soft Delete)     |
|   ├── ActivityScreen.kt       (Visit History & Live Queue Badges)       |
|   └── AddLandmarkScreen.kt    (GPS Auto-Fetch, Compression, Multipart)  |
+-----------------------------------+-------------------------------------+
                                    | observes StateFlow / calls actions
                                    v
+-------------------------------------------------------------------------+
|                    ViewModel (SmartLandmarksViewModel)                  |
|  Holds UI state, runtime GPS permission flow & RepoUiEvent collector    |
+--------------------+----------------------------------+-----------------+
                     |                                  |
                     v                                  v
+--------------------+------------------+   +-----------+-----------------+
|     LocationHelper.kt                 |   |    LandmarkRepository.kt    |
| FusedLocationProviderClient + timeout |   |  - NetworkCallback Monitor  |
| + Dhaka (23.7806, 90.4070) fallback   |   |  - visitSubmissionMutex     |
+---------------------------------------+   |  - Soft-Delete Reconcile    |
                                            +--+-----------+-----------+--+
                                               |           |           |
                         writes/observes Flow  |           |           | enqueues
                                               v           |           v
                          +--------------------+----+      |   +-------+------------------+
                          |    AppDatabase.kt       |      |   |    VisitSyncWorker.kt    |
                          |  (Room SQLite SSOT)     |      |   |  (WorkManager Coroutine) |
                          |  - landmarks table      |      |   |  Step A: Drain Offline   |
                          |  - visit_history table  |      |   |  Step B: Poll Job Status |
                          +-------------------------+      |   |  Step C: Resolve & Sync  |
                                                           |   +-------+------------------+
                                                           v           |
                                            +--------------+-----------+--+
                                            |   LandmarkApiService.kt     |
                                            | Retrofit + OkHttpClient     |
                                            | ApiKeyInterceptor (?key=..) |
                                            +--------------+--------------+
                                                           | HTTPS
                                                           v
                                     https://labs.anontech.info/cse489/exm3/api.php
```

### Mermaid End-to-End Visit & Offline Sync State Machine

```mermaid
flowchart TD
    U[User taps Visit Landmark] --> G[LocationHelper fetches GPS]
    G --> R[LandmarkRepository.initiateVisit]
    R --> DB1[(Insert VisitHistoryEntity: QUEUED_OFFLINE)]
    DB1 --> NET{Online?}
    NET -- No --> WM[Enqueue VisitSyncWorker: NetworkType.CONNECTED]
    NET -- Yes --> POST[POST api.php?action=visit_landmark]
    POST -- 200 job_id --> DB2[(Update Row: PENDING_JOB + jobId)]
    DB2 --> WM
    POST -- IOException / 5xx --> WM
    POST -- 403 / 404 / 400 --> DBF[(Update Row: FAILED)]
    WM --> SA[Step A: Drain QUEUED_OFFLINE FIFO under visitSubmissionMutex]
    SA --> SB[Step B: Poll GET api.php?action=get_job_status every 2.5s]
    SB -- status = pending --> SB
    SB -- status = done --> DBD[(Update Row: DONE + distanceMeters)]
    DBD --> REF[Refresh landmarks -> updated score & visit_count]
    SB -- 404 job_not_found / status = failed --> DBF2[(Update Row: FAILED)]
```

---

## 2. Module & File-by-File Breakdown

### `app/build.gradle.kts` & `local.properties`
- Reads `API_KEY` from `local.properties` (defaulting safely to `"23101135"` if absent on a fresh clone).
- Exposes `BuildConfig.API_KEY` and `BuildConfig.BASE_URL` (`"https://labs.anontech.info/cse489/exm3/"`) so keys can be updated in a single line.

### `model/LandmarkModels.kt`
- **Network DTOs:** `LandmarkDto`, `VisitLandmarkRequest`, `VisitLandmarkResponse`, `JobStatusResponse`, `CreateLandmarkResponse`, `ActionStatusResponse`, `ApiErrorResponse`.
  - `LandmarkDto.toEntity()` sanitizes nullable PHP JSON fields and discards non-finite coordinates (`NaN`/`Infinite`).
- **Room Entities:**
  - `LandmarkEntity` (`landmarks` table): Caches active landmarks locally and provides `resolvedImageUrl(baseUrl)` to prefix relative `uploads/...` paths for Coil.
  - `VisitHistoryEntity` (aliased as `PendingVisitQueue`, `visit_history` table): Unified persistent table storing both historical visits and queued/pending background jobs using `VisitStatus` (`QUEUED_OFFLINE`, `PENDING_JOB`, `DONE`, `FAILED`).
- **`ApiException`:** Preserves HTTP status codes and server `error` strings (`invalid_or_expired_key`, `landmark_not_found`, `job_not_found`).

### `network/LandmarkApiService.kt`
- `LandmarkApiService` defines all 6 actions routed via `api.php?action=...`:
  1. `getLandmarks`: `GET` returning `List<LandmarkDto>`.
  2. `visitLandmark`: `POST` sending JSON `@Body VisitLandmarkRequest`.
  3. `getJobStatus`: `GET` with `job_id` query parameter.
  4. `createLandmark`: `POST` with `@Multipart` (`RequestBody` with `text/plain` for `title`, `lat`, `lon` to prevent Gson from adding JSON quotes + optional `MultipartBody.Part` for `image`).
  5. `deleteLandmark`: `POST` with `@FormUrlEncoded` (`@Field("id")`).
  6. `restoreLandmark`: `POST` with `@FormUrlEncoded` (`@Field("id")`).
- `ApiKeyInterceptor`: Automatically appends `?key=<BuildConfig.API_KEY>` and `Accept: application/json` to every outgoing HTTP request.
- `LandmarkNetworkClient`: Builds the `OkHttpClient`/`Retrofit` instance and parses error responses via `parseError(...)`.

### `database/AppDatabase.kt`
- `LandmarkTypeConverters`: Serializes `VisitStatus` enum values safely.
- `LandmarkDao`:
  - `observeActiveLandmarks()` emits active landmarks (`isActive = 1`) ordered by `score DESC`.
  - `reconcileActiveLandmarks(freshLandmarks)` runs inside a `@Transaction` calling `markAllInactive()` followed by `upsertLandmarks(freshLandmarks)` — guaranteeing soft-deleted server items disappear atomically without hitting SQLite's parameter limit.
- `VisitHistoryDao`: Streams visits newest-first (`observeAllVisits()`), tracks pending work count (`observePendingWorkCount()`), and provides atomic state-transition updates (`markSubmittedAsPendingJob`, `markVisitDone`, `markVisitFailed`, `incrementRetryCount`).

### `repository/LandmarkRepository.kt`
- Coordinates Room, Retrofit, WorkManager, and `ConnectivityManager.NetworkCallback`.
- Exposes reactive `activeLandmarks`, `visitHistory`, `pendingWorkCount`, `isOnline: StateFlow<Boolean>`, and `events: SharedFlow<RepoUiEvent>`.
- `visitSubmissionMutex` serializes foreground `initiateVisit` HTTP calls against `VisitSyncWorker` Step A so a queued visit can never be double-submitted while in flight.
- Automatically triggers `VisitSyncWorker.enqueue(...)` whenever device connectivity transitions from offline to online.

### `worker/VisitSyncWorker.kt`
- `CoroutineWorker` scheduled with `NetworkType.CONNECTED`, `ExistingWorkPolicy.APPEND_OR_REPLACE`, and exponential backoff (`10s` initial delay).
- **Step A:** Drains `QUEUED_OFFLINE` entries FIFO and transitions each to `PENDING_JOB` immediately upon receiving `job_id`.
- **Step B & C:** Polls `get_job_status` in a non-blocking `delay(2500L)` loop (up to 12 cycles per run). Resolves `"done"` into `DONE` + distance and refreshes landmarks; handles 404/400/403 terminally without infinite retry loops; returns `Result.retry()` if still `"pending"` or if transient network errors occur.

### `location/LocationHelper.kt`
- Wraps `FusedLocationProviderClient` with runtime permission validation, bounded timeouts (`8s` fresh fix -> `3s` `lastLocation`), and Dhaka fallback (`23.7806, 90.4070`) clearly marked via `GpsLocationResult.isFallback`.

### UI Screens (`ui/` & `MainActivity.kt`)
- **`MainActivity.kt`:** Houses `SmartLandmarksViewModel`, 4-tab Material 3 `NavigationBar` (`Map`, `Landmarks`, `Activity`, `Add/View`), live connectivity badge in `TopAppBar`, runtime GPS permission launcher for visits, `SnackbarHost` (with Undo), and `AlertDialog` error host.
- **`MapScreen.kt`:** OSMDroid map centered on Bangladesh (`23.6850, 90.3563`, zoom `7.0`), score-interpolated marker pins (Red -> Amber -> Emerald Green) with legend, and a soft-delete-safe `ModalBottomSheet` using `selectedLandmarkId`.
- **`LandmarksListScreen.kt`:** Pull-to-refresh list, score sort toggle (High->Low / Low->High), min-score `Slider`, soft-delete with Snackbar Undo, and manual Restore-by-ID dialog.
- **`ActivityScreen.kt`:** Newest-first visit cards showing Landmark Name, formatted Visit Time, live status pills (`Queued (Offline)`, `Processing (Job #id)`, distance in meters, or `Failed`), and manual `Sync Now` trigger.
- **`AddLandmarkScreen.kt`:** Title/Lat/Lon inputs, automatic + on-demand GPS fetch, Gallery/Camera image pickers, EXIF rotation fix + JPEG compression under `2 MB`, and `@Multipart` upload.

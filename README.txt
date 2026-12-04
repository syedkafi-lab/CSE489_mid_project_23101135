================================================================================
CSE 489: Mobile Application Development — Lab Exam (Smart Geo-Tagged Landmarks v5)
================================================================================

Student Information
-------------------
- Name: Syed Kafi
- Student ID: 23101135
- Course: CSE 489 (Mobile Application Development)
- Assigned API Key: 23101135 (configurable in one line via local.properties / app/build.gradle.kts)

Project Overview
----------------
Smart Geo-Tagged Landmarks is an offline-first Android application built in Kotlin
and Jetpack Compose (Material 3) that interacts exclusively with the faculty-hosted
REST backend at https://labs.anontech.info/cse489/exm3/api.php.
Users can explore landmarks across Bangladesh on an interactive score-colored map,
filter and sort landmarks by server-computed activity score, check in ("visit")
using live GPS coordinates with asynchronous WorkManager job polling, create new
geo-tagged landmarks with compressed photo uploads, and soft-delete or restore
landmarks seamlessly even across unreliable or offline network conditions.

Features Implemented
--------------------
1. Landmarks Display (Req 1):
   Fetches active landmarks from the backend, persists them in Room, and renders
   Title, resolved Thumbnail Image (with Coil + offline/empty fallback), Score,
   Visit Count, and Avg Distance.
2. Interactive Bangladesh Map View (Req 2):
   Uses OSMDroid centered on Bangladesh (23.6850, 90.3563, zoom 7.0) with custom
   markers dynamically colored along a Red -> Amber -> Emerald Green score gradient,
   an on-map legend, zoom/recenter controls, and a marker detail ModalBottomSheet.
3. Asynchronous Visit & Background Polling (Req 3 & Req 10):
   Acquires current GPS via FusedLocationProviderClient (with Dhaka fallback if
   unavailable), submits visit_landmark to receive a job_id without blocking the
   UI thread, and uses WorkManager (VisitSyncWorker) to poll get_job_status until
   resolved, displaying the returned distance and updating landmark scores.
4. Landmarks List Sorting & Filtering (Req 4):
   Supports toggling score sort (High -> Low and Low -> High), real-time minimum
   score filtering via Slider, and pull-to-refresh.
5. Activity Screen / Visit History (Req 5):
   Streams Room visit history newest-first, showing Landmark Name, formatted Visit
   Time, and Returned Distance in meters (or live Queued / Processing / Failed
   status badges), plus a manual "Sync Now" action.
6. Add Landmark with Auto-GPS & @Multipart Photo Upload (Req 6):
   Auto-populates Latitude/Longitude on screen entry and via "Auto-Fetch GPS",
   supports Gallery (PickVisualMedia) and Camera (TakePicture + FileProvider),
   normalizes EXIF orientation, compresses images below 2 MB JPEG, and uploads
   via multipart/form-data.
7. Soft Delete & Restore Handling (Req 7):
   Calls delete_landmark, removes deleted landmarks atomically from Room so open
   map sheets dismiss cleanly without crashes, provides an immediate Snackbar
   "Undo" button calling restore_landmark, and includes a Restore-by-ID dialog.
8. Mandatory Offline Support (Req 8):
   Caches landmarks and visit history locally in Room, displays cached data when
   cold-started offline, persists offline visit requests as QUEUED_OFFLINE, and
   drains + resolves them automatically via WorkManager once internet returns.
9. Comprehensive Error Handling (Req 9):
   Uses Snackbar notifications for success/undo flows and AlertDialogs for HTTP
   403 (invalid_or_expired_key), 404 (landmark_not_found / job_not_found), 400,
   and validation failures.
10. 4-Tab Bottom Navigation (UI Requirement):
   Single-activity Material 3 host with tabs: Map, Landmarks, Activity, Add/View.

API Usage
---------
Base URL: https://labs.anontech.info/cse489/exm3/
Physical Script: api.php
Authentication: OkHttp ApiKeyInterceptor attaches ?key=23101135 (from BuildConfig.API_KEY)
to every request automatically.

Endpoints Used:
1. GET  api.php?action=get_landmarks&key=23101135
   - Fetches active landmarks JSON array.
2. POST api.php?action=visit_landmark&key=23101135 (Content-Type: application/json)
   - Body: {"landmark_id": Int, "user_lat": Double, "user_lon": Double}
   - Immediate response: {"job_id": Int, "status": "pending"}
3. GET  api.php?action=get_job_status&key=23101135&job_id=<id>
   - Polled by WorkManager until status == "done" (with distance) or "failed" / 404.
4. POST api.php?action=create_landmark&key=23101135 (Content-Type: multipart/form-data)
   - @Multipart with text/plain RequestBody parts (title, lat, lon) and optional
     binary image part so PHP $_FILES['image'] receives the compressed JPEG.
5. POST api.php?action=delete_landmark&key=23101135 (Content-Type: application/x-www-form-urlencoded)
   - @FormUrlEncoded with id=<Int>.
6. POST api.php?action=restore_landmark&key=23101135 (Content-Type: application/x-www-form-urlencoded)
   - @FormUrlEncoded with id=<Int>.

Offline Strategy
----------------
- Room SQLite (AppDatabase) acts as the Single Source of Truth with two tables:
  `landmarks` and `visit_history`.
- Reading/UI observation always comes from Room Flows; network errors during
  refresh never wipe existing cached landmarks.
- Every visit immediately inserts a VisitHistoryEntity into Room. If offline (or
  on transient IOException), it stays in status QUEUED_OFFLINE and enqueues
  VisitSyncWorker with Constraints(NetworkType.CONNECTED) and exponential backoff.
- A live ConnectivityManager.NetworkCallback monitors internet availability,
  updates the TopAppBar Online/Offline indicator, and triggers sync/refresh when
  connectivity returns.

Architecture Used
-----------------
MVVM + Offline-First Repository Pattern + Reactive StateFlow/Room Flow:
- UI Layer: Jetpack Compose screens (MapScreen, LandmarksListScreen,
  ActivityScreen, AddLandmarkScreen) hosted by MainActivity.kt.
- ViewModel: SmartLandmarksViewModel bridges UI actions, runtime permissions,
  Snackbar/AlertDialog state, and Repository StateFlows.
- Repository: LandmarkRepository coordinates Room DAOs, Retrofit API service,
  ConnectivityManager callbacks, and WorkManager scheduling.
- Background Queue: VisitSyncWorker (CoroutineWorker) drains offline visits and
  polls asynchronous server jobs reliably across app restarts.

Challenges Faced
----------------
1. Asynchronous Visit Polling Without Blocking UI:
   `visit_landmark` only returns a `job_id`. Solved by persisting visits in Room
   immediately and delegating `get_job_status` polling to VisitSyncWorker using
   non-blocking coroutine delays and bounded retries with exponential backoff.
2. PHP $_FILES Multipart Upload Requirement:
   Sending JSON causes PHP $_FILES to remain empty, and passing raw Kotlin
   Strings to Retrofit @Multipart causes Gson to wrap scalar parts in JSON quotes.
   Solved by encoding title/lat/lon as `text/plain` RequestBody parts alongside
   a compressed <= 2 MB JPEG MultipartBody.Part.
3. Offline Queue Idempotency & Race Prevention:
   Concurrent connectivity callbacks and user taps could double-submit a visit
   while an initial POST is still in flight. Solved using a shared repository
   Mutex (`visitSubmissionMutex`) around initial POST + Step A drain, paired
   with `ExistingWorkPolicy.APPEND_OR_REPLACE` and immediate `PENDING_JOB` transition.
4. Soft-Delete State Consistency:
   If a landmark is deleted while its detail sheet is open on the Map, holding a
   direct object reference can cause stale data or crashes. Solved by storing
   only `selectedLandmarkId` in UI state and performing atomic `@Transaction`
   deactivation + upsert reconciliation in `LandmarkDao`.

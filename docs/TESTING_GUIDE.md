# Testing & Verification Guide — Smart Geo-Tagged Landmarks (CSE 489 v5)

## 1. Automated Unit Tests (JVM)

Run the full debug build and unit test suite from the project root:

```powershell
.\gradlew.bat assembleDebug testDebugUnitTest --console=plain
```

### Included Unit Tests (`app/src/test/.../LandmarkNetworkAndModelTest.kt`)
1. `getLandmarks_injectsApiKeyAndMapsNullablePhpFieldsSafely`: Verifies `?action=get_landmarks&key=23101135`, nullable field sanitization, and relative `uploads/...` URL resolution.
2. `visitLandmark_andGetJobStatus_verifyAsyncJsonContract`: Verifies `application/json` body on `visit_landmark` and `job_id` polling payload parsing (`pending` -> `done` with `distance`).
3. `createLandmark_usesMultipartFormDataWithUnquotedTextParts`: Verifies `multipart/form-data` with clean unquoted `text/plain` parts and binary `image` part (`$_FILES` compatibility).
4. `deleteAndRestoreLandmark_useFormUrlEncoded`: Verifies `application/x-www-form-urlencoded` (`id=7`) for both endpoints.
5. `parseError_identifies403InvalidKeyAnd404AndNonJsonBodies`: Verifies HTTP 403 `invalid_or_expired_key`, 404 `job_not_found`, and non-JSON HTML error safety.
6. `dtoValidation_rejectsNonFiniteCoordinates`: Verifies `NaN`/non-finite coordinates are safely dropped.
7. `filterAndSortLandmarks_andScoreColors_workDeterministically`: Verifies score sorting (High->Low, Low->High), minimum-score filtering, and low->high marker color interpolation.

---

## 2. Manual & End-to-End Verification Checklist (All 10 Core Requirements)

### Pre-Test Setup
- Confirm `local.properties` (or `app/build.gradle.kts`) contains your active semester `API_KEY` (`23101135` by default).
- On Android Emulator, open **Extended Controls (`...`) -> Location** and set a point in Bangladesh (e.g., `23.7806, 90.4070` or `23.8103, 90.4125`) and click **Set Location**.

### Test Matrix

| Req # | Scenario | Steps | Expected Result |
|---|---|---|---|
| **UI** | 4-Tab Bottom Navigation | Launch app and tap **Map**, **Landmarks**, **Activity**, **Add/View** | All 4 tabs switch cleanly; state and active tab survive rotation. |
| **Req 1** | Landmarks Display | Open **Landmarks** tab while online; pull down to refresh | Active landmarks render with Title, Thumbnail Image (or placeholder if empty), Score badge, Visit Count, Avg Distance. |
| **Req 2** | Map View | Open **Map** tab | Map centers on Bangladesh (`23.6850, 90.3563`, zoom `7.0`); markers show Red->Amber->Green colors matching score legend; clicking a marker opens bottom sheet details. |
| **Req 3** | Async Visit + Poll | Tap a landmark on Map or List -> tap **Visit Landmark** | Grants GPS permission; immediately shows `"Visit queued (Job #id)"`; **Activity** tab shows `Processing (Job #id)...`; after a few seconds WorkManager finishes `get_job_status`, updates distance (`XX.XX m`), shows Snackbar, and refreshes landmark score. |
| **Req 4** | Sort & Min-Score Filter | On **Landmarks** tab, toggle **Score High -> Low** / **Low -> High** and drag **Min Score** slider | List reorders immediately and filters to `score >= minScore`; Reset clears filter. |
| **Req 5** | Activity Screen | Open **Activity** tab after multiple visits | Visits ordered newest-first; each card displays Landmark Name, formatted Visit Time, and Distance in meters (or live status pill). |
| **Req 6** | Add Landmark (`@Multipart`) | Open **Add/View** tab -> verify GPS auto-populates -> enter Title -> pick >3 MB Gallery photo -> tap **Submit Landmark** | Image compresses under 2 MB JPEG; `@Multipart` POST succeeds; new landmark immediately appears on **Map** and **Landmarks** tabs with its uploaded photo. |
| **Req 7** | Soft Delete & Restore | Tap Delete icon on a landmark -> tap **Undo** in Snackbar; also test **Restore** dialog icon with an ID | Landmark disappears immediately from both **Landmarks** and **Map**; if its Map bottom sheet was open, it closes cleanly without crashing; Undo / Restore brings it back. |
| **Req 8** | Offline Support (Mandatory) | 1. Load app online once.<br>2. Enable Airplane Mode.<br>3. Force-close and reopen app offline.<br>4. Visit a landmark while offline.<br>5. Disable Airplane Mode. | 1. Cold start offline shows all cached landmarks without crash.<br>2. Offline visit saves immediately as `Queued (Offline)` in Room + Activity badge.<br>3. Reconnecting triggers WorkManager to drain queue, poll `get_job_status`, resolve distance, and update landmark scores. |
| **Req 9** | Error Handling (403/404/400) | Temporarily set `API_KEY=invalid_test` in `local.properties`, rebuild, and refresh | App surfaces informative `AlertDialog`: *"Invalid or Expired API Key (HTTP 403)"* without crashing. |
| **Req 10** | Background Job Queue | Queue an offline visit, background or swipe-kill the app, then restore internet | WorkManager wakes up automatically under `NetworkType.CONNECTED`, resolves the job in SQLite, and displays the finished distance next time Activity is opened. |

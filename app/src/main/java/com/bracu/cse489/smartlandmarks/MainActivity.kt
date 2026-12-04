package com.bracu.cse489.smartlandmarks

import android.Manifest
import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.bracu.cse489.smartlandmarks.location.LocationHelper
import com.bracu.cse489.smartlandmarks.model.ApiException
import com.bracu.cse489.smartlandmarks.model.LandmarkEntity
import com.bracu.cse489.smartlandmarks.model.VisitHistoryEntity
import com.bracu.cse489.smartlandmarks.repository.LandmarkRepository
import com.bracu.cse489.smartlandmarks.repository.RepoUiEvent
import com.bracu.cse489.smartlandmarks.repository.VisitSubmitOutcome
import com.bracu.cse489.smartlandmarks.ui.ActivityScreen
import com.bracu.cse489.smartlandmarks.ui.AddLandmarkScreen
import com.bracu.cse489.smartlandmarks.ui.LandmarksListScreen
import com.bracu.cse489.smartlandmarks.ui.MapScreen
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * ============================================================================
 * MainActivity.kt — Single-Activity Host, ViewModel & 4-Tab Bottom Navigation
 * ============================================================================
 *
 * WHY THIS FILE EXISTS (UI Requirements + Requirements 1, 3, 7, 8, 9, 10):
 * Serves as the thin Material 3 shell coordinating:
 * 1. Four Bottom Navigation tabs strictly matching the exam UI spec:
 *    - **Map** (`MapScreen`)
 *    - **Landmarks** (`LandmarksListScreen`)
 *    - **Activity** (`ActivityScreen` with live badge for queued/pending background jobs)
 *    - **Add/View** (`AddLandmarkScreen`)
 * 2. Top App Bar showing live Online / Offline status from `ConnectivityManager`.
 * 3. Centralized `SnackbarHost` (supporting Soft-Delete "Undo" actions) and
 *    `AlertDialog` host (gracefully reporting HTTP 403 `invalid_or_expired_key` and errors).
 * 4. Runtime GPS permission flow before `visit_landmark` submissions.
 */

enum class AppTab(val label: String, val icon: ImageVector) {
    MAP("Map", Icons.Default.Map),
    LANDMARKS("Landmarks", Icons.AutoMirrored.Filled.List),
    ACTIVITY("Activity", Icons.Default.History),
    ADD_VIEW("Add/View", Icons.Default.AddLocationAlt)
}

data class SnackbarCommand(
    val message: String,
    val actionLabel: String? = null,
    val onAction: (() -> Unit)? = null
)

data class ErrorDialogState(
    val title: String,
    val message: String
)

/**
 * Application-scoped [AndroidViewModel] wiring [LandmarkRepository] and [LocationHelper]
 * to the 4 Compose tabs using lifecycle-aware `StateFlow` streams.
 */
class SmartLandmarksViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = LandmarkRepository.getInstance(application)
    val locationHelper = LocationHelper(application)

    val landmarks: StateFlow<List<LandmarkEntity>> = repository.activeLandmarks
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val visitHistory: StateFlow<List<VisitHistoryEntity>> = repository.visitHistory
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), emptyList())

    val pendingWorkCount: StateFlow<Int> = repository.pendingWorkCount
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), 0)

    val isOnline: StateFlow<Boolean> = repository.isOnline

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _visitingLandmarkId = MutableStateFlow<Int?>(null)
    val visitingLandmarkId: StateFlow<Int?> = _visitingLandmarkId.asStateFlow()

    private val _lastDeletedLandmarkId = MutableStateFlow<Int?>(null)
    val lastDeletedLandmarkId: StateFlow<Int?> = _lastDeletedLandmarkId.asStateFlow()

    private val _errorDialog = MutableStateFlow<ErrorDialogState?>(null)
    val errorDialog: StateFlow<ErrorDialogState?> = _errorDialog.asStateFlow()

    private val _snackbarEvents = MutableSharedFlow<SnackbarCommand>(extraBufferCapacity = 12)
    val snackbarEvents: SharedFlow<SnackbarCommand> = _snackbarEvents.asSharedFlow()

    private var previouslyOnline: Boolean = repository.isOnline.value

    init {
        // Cold start: fetch fresh landmarks if online, or silently keep cached Room data if offline
        refreshLandmarks(userInitiated = false)
        // Resume any pending/queued WorkManager jobs surviving app restarts
        if (repository.computeIsOnline()) {
            repository.triggerSyncNow()
        }
        observeRepositoryEvents()
        observeConnectivityRecovery()
    }

    private fun observeConnectivityRecovery() {
        viewModelScope.launch {
            isOnline.collect { onlineNow ->
                if (!previouslyOnline && onlineNow) {
                    refreshLandmarks(userInitiated = false)
                }
                previouslyOnline = onlineNow
            }
        }
    }

    private fun observeRepositoryEvents() {
        viewModelScope.launch {
            repository.events.collect { event ->
                when (event) {
                    is RepoUiEvent.VisitCompleted -> {
                        showSnackbar(
                            String.format(
                                Locale.US,
                                "Visited %s — Distance: %.2f m",
                                event.landmarkTitle,
                                event.distanceMeters
                            )
                        )
                    }
                    is RepoUiEvent.VisitFailed -> {
                        showError(
                            title = "Visit Sync Failed (${event.landmarkTitle})",
                            message = event.reason
                        )
                    }
                    is RepoUiEvent.AuthError -> {
                        showAuthErrorDialog(event.exception)
                    }
                }
            }
        }
    }

    /**
     * Triggers an asynchronous landmark refresh from `get_landmarks`.
     * When offline on cold start, leaves Room data intact without intrusive popups.
     */
    fun refreshLandmarks(userInitiated: Boolean = true) {
        if (_isRefreshing.value) return
        viewModelScope.launch {
            _isRefreshing.value = true
            val result = repository.refreshLandmarks()
            _isRefreshing.value = false

            result.onFailure { err ->
                when {
                    err is ApiException && err.isInvalidKey -> showAuthErrorDialog(err)
                    userInitiated && !isOnline.value ->
                        showSnackbar("Offline: Showing cached Room landmarks.")
                    userInitiated ->
                        showError(
                            title = "Refresh Failed",
                            message = err.message ?: "Unable to fetch landmarks from server."
                        )
                }
            }
        }
    }

    /**
     * Fetches GPS coordinates and submits an asynchronous visit (`visit_landmark` -> WorkManager).
     */
    fun visitLandmark(landmark: LandmarkEntity) {
        if (_visitingLandmarkId.value != null) {
            showSnackbar("Finishing previous GPS visit request, please wait...")
            return
        }
        viewModelScope.launch {
            _visitingLandmarkId.value = landmark.id
            val gps = locationHelper.fetchCurrentLocation()
            val outcome = repository.initiateVisit(
                landmark = landmark,
                userLat = gps.latitude,
                userLon = gps.longitude
            )
            _visitingLandmarkId.value = null

            when (outcome) {
                is VisitSubmitOutcome.SubmittedAsync -> {
                    val fallbackPrefix = if (gps.isFallback) " (Dhaka fallback GPS)" else ""
                    showSnackbar(
                        "Visit queued for ${outcome.landmarkTitle} (Job #${outcome.jobId})$fallbackPrefix. Polling result..."
                    )
                }
                is VisitSubmitOutcome.QueuedOffline -> {
                    showSnackbar(
                        "Offline: Queued visit for ${outcome.landmarkTitle}. Will sync automatically."
                    )
                }
                is VisitSubmitOutcome.Failed -> {
                    val err = outcome.error
                    if (err is ApiException && err.isInvalidKey) {
                        showAuthErrorDialog(err)
                    } else {
                        showError(
                            title = "Visit Failed",
                            message = err.message ?: "Could not submit visit."
                        )
                    }
                }
            }
        }
    }

    /**
     * Soft-deletes [landmark] via `delete_landmark` and offers an instant Snackbar "Undo"
     * calling `restore_landmark`.
     */
    fun softDeleteLandmark(landmark: LandmarkEntity) {
        viewModelScope.launch {
            val result = repository.softDeleteLandmark(landmark.id)
            result.onSuccess {
                _lastDeletedLandmarkId.value = landmark.id
                _snackbarEvents.tryEmit(
                    SnackbarCommand(
                        message = "Deleted \"${landmark.title}\"",
                        actionLabel = "Undo",
                        onAction = { restoreLandmarkById(landmark.id) }
                    )
                )
            }.onFailure { err ->
                if (err is ApiException && err.isInvalidKey) {
                    showAuthErrorDialog(err)
                } else {
                    showError(
                        title = "Soft Delete Failed",
                        message = err.message ?: "Could not delete landmark (check internet)."
                    )
                }
            }
        }
    }

    /**
     * Restores a soft-deleted landmark by ID via `restore_landmark`.
     */
    fun restoreLandmarkById(landmarkId: Int) {
        viewModelScope.launch {
            val result = repository.restoreLandmark(landmarkId)
            result.onSuccess {
                if (_lastDeletedLandmarkId.value == landmarkId) {
                    _lastDeletedLandmarkId.value = null
                }
                showSnackbar("Restored Landmark #$landmarkId.")
            }.onFailure { err ->
                if (err is ApiException && err.isInvalidKey) {
                    showAuthErrorDialog(err)
                } else {
                    showError(
                        title = "Restore Failed",
                        message = err.message ?: "Could not restore Landmark #$landmarkId."
                    )
                }
            }
        }
    }

    suspend fun createLandmark(
        title: String,
        lat: Double,
        lon: Double,
        imageFile: File?
    ): Result<String> {
        val result = repository.createLandmark(title, lat, lon, imageFile)
        result.onFailure { err ->
            if (err is ApiException && err.isInvalidKey) {
                showAuthErrorDialog(err)
            }
        }
        return result
    }

    fun syncPendingVisitsNow() {
        repository.triggerSyncNow()
        showSnackbar("Background WorkManager sync triggered.")
    }

    fun showSnackbar(message: String) {
        _snackbarEvents.tryEmit(SnackbarCommand(message = message))
    }

    fun showError(title: String, message: String) {
        _errorDialog.value = ErrorDialogState(title = title, message = message)
    }

    fun dismissError() {
        _errorDialog.value = null
    }

    private fun showAuthErrorDialog(exception: ApiException) {
        _errorDialog.value = ErrorDialogState(
            title = "Invalid or Expired API Key (HTTP 403)",
            message = exception.message
        )
    }
}

private val SmartLandmarksColorScheme = lightColorScheme(
    primary = Color(0xFF0F766E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCCFBF1),
    onPrimaryContainer = Color(0xFF134E4A),
    secondary = Color(0xFF0284C7),
    onSecondary = Color.White,
    tertiaryContainer = Color(0xFFFEF3C7),
    onTertiaryContainer = Color(0xFF92400E),
    error = Color(0xFFDC2626)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = SmartLandmarksColorScheme) {
                SmartLandmarksApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartLandmarksApp(
    viewModel: SmartLandmarksViewModel = viewModel()
) {
    val landmarks by viewModel.landmarks.collectAsStateWithLifecycle()
    val visitHistory by viewModel.visitHistory.collectAsStateWithLifecycle()
    val pendingWorkCount by viewModel.pendingWorkCount.collectAsStateWithLifecycle()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val isRefreshing by viewModel.isRefreshing.collectAsStateWithLifecycle()
    val visitingLandmarkId by viewModel.visitingLandmarkId.collectAsStateWithLifecycle()
    val lastDeletedLandmarkId by viewModel.lastDeletedLandmarkId.collectAsStateWithLifecycle()
    val errorDialog by viewModel.errorDialog.collectAsStateWithLifecycle()

    var selectedTab by rememberSaveable { mutableStateOf(AppTab.MAP) }
    var pendingPermissionVisitLandmark by remember { mutableStateOf<LandmarkEntity?>(null) }

    val snackbarHostState = remember { SnackbarHostState() }

    val visitPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val target = pendingPermissionVisitLandmark
        pendingPermissionVisitLandmark = null
        if (target != null) {
            viewModel.visitLandmark(target)
        }
    }

    fun requestLocationAndVisit(landmark: LandmarkEntity) {
        if (viewModel.locationHelper.hasLocationPermission()) {
            viewModel.visitLandmark(landmark)
        } else {
            pendingPermissionVisitLandmark = landmark
            visitPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    LaunchedEffect(Unit) {
        viewModel.snackbarEvents.collectLatest { command ->
            // collectLatest cancels any suspended showSnackbar immediately so new alerts/Undos show right away
            val result = snackbarHostState.showSnackbar(
                message = command.message,
                actionLabel = command.actionLabel,
                duration = if (command.actionLabel != null) {
                    SnackbarDuration.Long
                } else {
                    SnackbarDuration.Short
                }
            )
            if (result == SnackbarResult.ActionPerformed) {
                command.onAction?.invoke()
            }
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                ),
                title = {
                    Column {
                        Text(
                            text = "Smart Landmarks",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "CSE 489 • Key ${BuildConfig.API_KEY}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    ConnectivityPill(isOnline = isOnline)
                    Spacer(modifier = Modifier.width(4.dp))
                    IconButton(onClick = { viewModel.refreshLandmarks(userInitiated = true) }) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Refresh landmarks"
                        )
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                AppTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = {
                            if (tab == AppTab.ACTIVITY && pendingWorkCount > 0) {
                                BadgedBox(
                                    badge = {
                                        Badge { Text(pendingWorkCount.toString()) }
                                    }
                                ) {
                                    Icon(tab.icon, contentDescription = tab.label)
                                }
                            } else {
                                Icon(tab.icon, contentDescription = tab.label)
                            }
                        },
                        label = { Text(tab.label) }
                    )
                }
            }
        }
    ) { innerPadding ->
        val contentModifier = Modifier
            .fillMaxSize()
            .padding(innerPadding)

        when (selectedTab) {
            AppTab.MAP -> MapScreen(
                landmarks = landmarks,
                isOnline = isOnline,
                isRefreshing = isRefreshing,
                visitingLandmarkId = visitingLandmarkId,
                onRefresh = { viewModel.refreshLandmarks(userInitiated = true) },
                onVisitLandmark = ::requestLocationAndVisit,
                modifier = contentModifier
            )
            AppTab.LANDMARKS -> LandmarksListScreen(
                landmarks = landmarks,
                isOnline = isOnline,
                isRefreshing = isRefreshing,
                visitingLandmarkId = visitingLandmarkId,
                lastDeletedLandmarkId = lastDeletedLandmarkId,
                onRefresh = { viewModel.refreshLandmarks(userInitiated = true) },
                onVisitLandmark = ::requestLocationAndVisit,
                onDeleteLandmark = { viewModel.softDeleteLandmark(it) },
                onRestoreLandmarkById = { viewModel.restoreLandmarkById(it) },
                modifier = contentModifier
            )
            AppTab.ACTIVITY -> ActivityScreen(
                visits = visitHistory,
                pendingCount = pendingWorkCount,
                isOnline = isOnline,
                onSyncNow = { viewModel.syncPendingVisitsNow() },
                modifier = contentModifier
            )
            AppTab.ADD_VIEW -> AddLandmarkScreen(
                locationHelper = viewModel.locationHelper,
                isOnline = isOnline,
                onCreateLandmark = { title, lat, lon, file ->
                    viewModel.createLandmark(title, lat, lon, file)
                },
                onShowMessage = { viewModel.showSnackbar(it) },
                onShowError = { title, msg -> viewModel.showError(title, msg) },
                modifier = contentModifier
            )
        }
    }

    errorDialog?.let { dialog ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissError() },
            title = { Text(dialog.title) },
            text = { Text(dialog.message) },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissError() }) {
                    Text("OK")
                }
            }
        )
    }
}

@Composable
private fun ConnectivityPill(isOnline: Boolean) {
    val bgColor = if (isOnline) {
        Color(0xFF059669).copy(alpha = 0.14f)
    } else {
        Color(0xFFF59E0B).copy(alpha = 0.18f)
    }
    val fgColor = if (isOnline) Color(0xFF047857) else Color(0xFFB45309)

    Surface(
        shape = RoundedCornerShape(50),
        color = bgColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = if (isOnline) Icons.Default.CloudDone else Icons.Default.CloudOff,
                contentDescription = null,
                tint = fgColor,
                modifier = Modifier.size(14.dp)
            )
            Text(
                text = if (isOnline) "Online" else "Offline",
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = fgColor
            )
        }
    }
}

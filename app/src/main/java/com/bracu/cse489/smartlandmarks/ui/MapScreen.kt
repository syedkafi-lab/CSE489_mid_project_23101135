package com.bracu.cse489.smartlandmarks.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.SubcomposeAsyncImage
import com.bracu.cse489.smartlandmarks.BuildConfig
import com.bracu.cse489.smartlandmarks.model.LandmarkEntity
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.io.File
import java.util.Locale

/**
 * ============================================================================
 * MapScreen.kt — Bangladesh-Centered OSMDroid Map with Score-Colored Markers
 * ============================================================================
 *
 * WHY THIS FILE EXISTS (Requirements 2, 3, 7, and 9):
 * Renders an interactive OpenStreetMap (OSMDroid) canvas centered on Bangladesh
 * (`23.6850, 90.3563`, zoom `7.0`) requiring zero Google Maps API keys.
 *
 * KEY BEHAVIORS:
 * 1. **Score-Colored Markers:** Smoothly interpolates marker colors from Crimson Red
 *    (low score) -> Warm Amber (medium score) -> Emerald Green (high score) with
 *    an on-screen legend card.
 * 2. **Safe Soft-Delete Reactivity:** Tracks `selectedLandmarkId: Int?` instead of a
 *    stale object reference; if a landmark is soft-deleted while its sheet is open,
 *    the sheet dismisses automatically without crashing.
 * 3. **Non-Blocking Visit Trigger:** Clicking "Visit Landmark" starts GPS lookup +
 *    async `visit_landmark` submission while keeping the UI responsive.
 */

private val BANGLADESH_CENTER = GeoPoint(23.6850, 90.3563)
private const val BANGLADESH_DEFAULT_ZOOM = 7.0

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapScreen(
    landmarks: List<LandmarkEntity>,
    isOnline: Boolean,
    isRefreshing: Boolean,
    visitingLandmarkId: Int?,
    onRefresh: () -> Unit,
    onVisitLandmark: (LandmarkEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // Configure OSMDroid tile cache in app-private storage so no storage permissions are needed
    remember(context) {
        configureOsmdroid(context)
        true
    }

    var selectedLandmarkId by remember { mutableStateOf<Int?>(null) }
    val selectedLandmark = remember(landmarks, selectedLandmarkId) {
        landmarks.firstOrNull { it.id == selectedLandmarkId }
    }

    // Close bottom sheet automatically if the selected landmark disappears (e.g. soft-deleted)
    LaunchedEffect(selectedLandmark) {
        if (selectedLandmarkId != null && selectedLandmark == null) {
            selectedLandmarkId = null
        }
    }

    val mapView = remember {
        MapView(context).apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setMultiTouchControls(true)
            zoomController.setVisibility(CustomZoomButtonsController.Visibility.NEVER)
            minZoomLevel = 4.0
            maxZoomLevel = 19.0
            controller.setZoom(BANGLADESH_DEFAULT_ZOOM)
            controller.setCenter(BANGLADESH_CENTER)
        }
    }

    DisposableEffect(lifecycleOwner, mapView) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onDetach()
        }
    }

    var lastSyncedSnapshot by remember { mutableStateOf<List<LandmarkEntity>?>(null) }

    Box(modifier = modifier.fillMaxSize()) {
        AndroidView(
            factory = { mapView },
            update = { view ->
                if (lastSyncedSnapshot != landmarks) {
                    lastSyncedSnapshot = landmarks
                    syncMarkersOnMap(
                        context = context,
                        mapView = view,
                        landmarks = landmarks,
                        onMarkerClicked = { landmark ->
                            selectedLandmarkId = landmark.id
                        }
                    )
                }
            },
            modifier = Modifier.fillMaxSize()
        )

        // Top overlay: Legend + Offline warning / Empty state notice
        Column(
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ScoreLegendCard(landmarkCount = landmarks.size)

            if (!isOnline) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.94f),
                    tonalElevation = 4.dp
                ) {
                    Text(
                        text = "Offline: Showing cached pins (${landmarks.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                    )
                }
            } else if (landmarks.isEmpty() && !isRefreshing) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                    tonalElevation = 4.dp
                ) {
                    Text(
                        text = "No active landmarks yet. Tap refresh or add one.",
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                    )
                }
            }
        }

        // Right-side map controls: Refresh, Zoom In/Out, Recenter Bangladesh
        Column(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalAlignment = Alignment.End
        ) {
            SmallFloatingActionButton(
                onClick = onRefresh,
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                if (isRefreshing) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh landmarks")
                }
            }

            SmallFloatingActionButton(
                onClick = { mapView.controller.zoomIn() },
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                Icon(Icons.Default.Add, contentDescription = "Zoom in")
            }

            SmallFloatingActionButton(
                onClick = { mapView.controller.zoomOut() },
                containerColor = MaterialTheme.colorScheme.surface
            ) {
                Icon(Icons.Default.Remove, contentDescription = "Zoom out")
            }

            FilledTonalIconButton(
                onClick = {
                    mapView.controller.animateTo(BANGLADESH_CENTER)
                    mapView.controller.setZoom(BANGLADESH_DEFAULT_ZOOM)
                }
            ) {
                Icon(Icons.Default.MyLocation, contentDescription = "Center on Bangladesh")
            }
        }
    }

    val (minScore, maxScore) = remember(landmarks) {
        val min = landmarks.minOfOrNull { it.score } ?: 0.0
        val max = landmarks.maxOfOrNull { it.score } ?: 50.0
        min to max
    }

    // Marker detail bottom sheet (Title, Image, Score, Visit Count, Avg Distance, Visit button)
    if (selectedLandmark != null) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { selectedLandmarkId = null },
            sheetState = sheetState
        ) {
            LandmarkDetailSheetContent(
                landmark = selectedLandmark,
                minScore = minScore,
                maxScore = maxScore,
                isSubmittingVisit = visitingLandmarkId == selectedLandmark.id,
                onVisitClick = { onVisitLandmark(selectedLandmark) }
            )
        }
    }
}

@Composable
private fun ScoreLegendCard(landmarkCount: Int) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.93f)
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 4.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = "Score Legend ($landmarkCount pins)",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(6.dp))
            Box(
                modifier = Modifier
                    .width(140.dp)
                    .height(8.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.horizontalGradient(
                            colors = listOf(
                                Color(0xFFDC2626),
                                Color(0xFFF59E0B),
                                Color(0xFF059669)
                            )
                        )
                    )
            )
            Spacer(modifier = Modifier.height(4.dp))
            Row(
                modifier = Modifier.width(140.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Low", style = MaterialTheme.typography.labelSmall)
                Text("Med", style = MaterialTheme.typography.labelSmall)
                Text("High", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun LandmarkDetailSheetContent(
    landmark: LandmarkEntity,
    minScore: Double,
    maxScore: Double,
    isSubmittingVisit: Boolean,
    onVisitClick: () -> Unit
) {
    val imageUrl = remember(landmark.image) {
        landmark.resolvedImageUrl(BuildConfig.BASE_URL)
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        LandmarkThumbnail(
            imageUrl = imageUrl,
            contentDescription = landmark.title,
            emptyLabel = "No image uploaded",
            modifier = Modifier
                .fillMaxWidth()
                .height(180.dp)
                .clip(RoundedCornerShape(16.dp))
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = landmark.title,
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "ID #%d • %.4f, %.4f",
                        landmark.id,
                        landmark.lat,
                        landmark.lon
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            ScoreBadge(score = landmark.score, minScore = minScore, maxScore = maxScore)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            MetricChip(
                label = "Visits",
                value = landmark.visitCount.toString(),
                modifier = Modifier.weight(1f)
            )
            MetricChip(
                label = "Avg Distance",
                value = String.format(Locale.US, "%.1f m", landmark.avgDistance),
                modifier = Modifier.weight(1f)
            )
        }

        Button(
            onClick = onVisitClick,
            enabled = !isSubmittingVisit,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isSubmittingVisit) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Getting GPS & Queuing Visit...")
            } else {
                Icon(Icons.Default.CheckCircle, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Visit Landmark")
            }
        }
    }
}

@Composable
private fun MetricChip(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = value,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

/**
 * Configures OSMDroid storage inside app-private files/cache directories and sets
 * a valid HTTP User-Agent as required by OpenStreetMap tile usage policies.
 */
private fun configureOsmdroid(context: Context) {
    val appCtx = context.applicationContext
    val config = Configuration.getInstance()
    config.userAgentValue = appCtx.packageName
    val baseDir = File(appCtx.filesDir, "osmdroid").apply { mkdirs() }
    val tileDir = File(appCtx.cacheDir, "osmdroid/tiles").apply { mkdirs() }
    config.osmdroidBasePath = baseDir
    config.osmdroidTileCache = tileDir
}

/**
 * Replaces map markers safely whenever [landmarks] changes in Room, coloring each pin
 * smoothly by score without altering the user's current map pan or zoom level.
 */
private fun syncMarkersOnMap(
    context: Context,
    mapView: MapView,
    landmarks: List<LandmarkEntity>,
    onMarkerClicked: (LandmarkEntity) -> Unit
) {
    // Remove only Marker overlays so default map tile/gesture layers remain untouched
    mapView.overlays.removeAll { it is Marker }

    val minScore = landmarks.minOfOrNull { it.score } ?: 0.0
    val maxScore = landmarks.maxOfOrNull { it.score } ?: 0.0
    val spread = maxScore - minScore

    landmarks.forEach { landmark ->
        val normalizedScore = if (spread > 0.001) {
            ((landmark.score - minScore) / spread).toFloat().coerceIn(0f, 1f)
        } else {
            (landmark.score / 50.0).toFloat().coerceIn(0f, 1f)
        }

        val markerColor = interpolateScoreColor(normalizedScore).toArgb()
        val marker = Marker(mapView).apply {
            position = GeoPoint(landmark.lat, landmark.lon)
            title = landmark.title
            snippet = String.format(Locale.US, "Score: %.1f", landmark.score)
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            icon = createPinDrawable(context, markerColor)
            setOnMarkerClickListener { _, _ ->
                onMarkerClicked(landmark)
                true
            }
        }
        mapView.overlays.add(marker)
    }

    mapView.invalidate()
}

/**
 * Smoothly blends Crimson Red (0.0) -> Warm Amber (0.5) -> Emerald Green (1.0).
 * Uses Compose's pure-Kotlin [lerp] so color mapping is unit-testable on the JVM.
 */
internal fun interpolateScoreColor(normalized: Float): Color {
    val t = normalized.coerceIn(0f, 1f)
    val low = Color(0xFFDC2626)
    val mid = Color(0xFFF59E0B)
    val high = Color(0xFF059669)
    return if (t < 0.5f) {
        lerp(low, mid, t * 2f)
    } else {
        lerp(mid, high, (t - 0.5f) * 2f)
    }
}

/**
 * Renders a crisp teardrop map pin drawable tinted with [fillColorArgb] and a white border.
 */
private fun createPinDrawable(context: Context, fillColorArgb: Int): BitmapDrawable {
    val density = context.resources.displayMetrics.density
    val widthPx = (32 * density).toInt().coerceAtLeast(24)
    val heightPx = (42 * density).toInt().coerceAtLeast(32)
    val bitmap = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)

    val cx = widthPx / 2f
    val radius = widthPx * 0.38f
    val circleCenterY = radius + 3f * density
    val tipY = heightPx - 2f * density

    val pinPath = Path().apply {
        addCircle(cx, circleCenterY, radius, Path.Direction.CW)
        moveTo(cx - radius * 0.72f, circleCenterY + radius * 0.55f)
        lineTo(cx, tipY)
        lineTo(cx + radius * 0.72f, circleCenterY + radius * 0.55f)
        close()
    }

    val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColorArgb
        style = Paint.Style.FILL
    }
    val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }
    val innerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.FILL
    }

    canvas.drawPath(pinPath, fillPaint)
    canvas.drawPath(pinPath, strokePaint)
    canvas.drawCircle(cx, circleCenterY, radius * 0.34f, innerDotPaint)

    return BitmapDrawable(context.resources, bitmap)
}

/**
 * Shared Coil image component that gracefully handles empty paths, loading spinners,
 * and offline/HTTP image load failures without crashing or showing blank boxes.
 */
@Composable
internal fun LandmarkThumbnail(
    imageUrl: String?,
    contentDescription: String,
    modifier: Modifier = Modifier,
    emptyLabel: String? = null
) {
    if (imageUrl == null) {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            contentAlignment = Alignment.Center
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Default.LocationOn,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                if (!emptyLabel.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = emptyLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    } else {
        SubcomposeAsyncImage(
            model = imageUrl,
            contentDescription = contentDescription,
            contentScale = ContentScale.Crop,
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceVariant),
            loading = {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            },
            error = {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = Icons.Default.BrokenImage,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (!emptyLabel.isNullOrBlank()) {
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = "Image unavailable offline",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        )
    }
}

/**
 * Shared reusable score pill badge displayed on both Map details and Landmarks list cards.
 * Uses dataset [minScore]..[maxScore] when spread > 0 so badge colors match map marker colors.
 */
@Composable
fun ScoreBadge(
    score: Double,
    modifier: Modifier = Modifier,
    minScore: Double = 0.0,
    maxScore: Double = 50.0
) {
    val spread = maxScore - minScore
    val normalized = if (spread > 0.001) {
        ((score - minScore) / spread).toFloat().coerceIn(0f, 1f)
    } else {
        (score / 50.0).toFloat().coerceIn(0f, 1f)
    }
    val badgeColor = interpolateScoreColor(normalized)
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(50),
        color = badgeColor.copy(alpha = 0.16f)
    ) {
        Text(
            text = String.format(Locale.US, "Score %.1f", score),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = badgeColor,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

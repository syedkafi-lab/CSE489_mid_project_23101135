package com.bracu.cse489.smartlandmarks.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Explore
import androidx.compose.material.icons.filled.RestoreFromTrash
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bracu.cse489.smartlandmarks.BuildConfig
import com.bracu.cse489.smartlandmarks.model.LandmarkEntity
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * ============================================================================
 * LandmarksListScreen.kt — Landmarks Display, Score Sort/Filter & Soft Delete
 * ============================================================================
 *
 * WHY THIS FILE EXISTS (Requirements 1, 4, 7, 8, and 9):
 * Displays the active landmarks cached in Room with:
 * - Pull-to-refresh (`PullToRefreshBox`) + live offline cache banner.
 * - **Score Sorting:** Toggle between High -> Low and Low -> High.
 * - **Minimum Score Filtering:** Interactive slider filtering cached landmarks in real time.
 * - **Soft Delete & Restore:** Deleting sends `delete_landmark` and hides the item via Room,
 *   paired with an Undo Snackbar (`restore_landmark`) and a manual "Restore ID" dialog so
 *   soft-delete and restore can be verified end-to-end.
 */

enum class LandmarkSortOrder {
    SCORE_DESC,
    SCORE_ASC
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LandmarksListScreen(
    landmarks: List<LandmarkEntity>,
    isOnline: Boolean,
    isRefreshing: Boolean,
    visitingLandmarkId: Int?,
    lastDeletedLandmarkId: Int?,
    onRefresh: () -> Unit,
    onVisitLandmark: (LandmarkEntity) -> Unit,
    onDeleteLandmark: (LandmarkEntity) -> Unit,
    onRestoreLandmarkById: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    var sortOrder by remember { mutableStateOf(LandmarkSortOrder.SCORE_DESC) }
    // Null means "no minimum score filter applied", so even negative-scored landmarks appear initially
    var minScoreFilter by remember { mutableStateOf<Float?>(null) }
    var showRestoreDialog by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    // Scroll back to top whenever the user toggles sort order so newly ranked items are visible immediately
    LaunchedEffect(sortOrder) {
        listState.scrollToItem(0)
    }

    val datasetMinScore = remember(landmarks) {
        landmarks.minOfOrNull { it.score } ?: 0.0
    }
    val datasetMaxScore = remember(landmarks) {
        landmarks.maxOfOrNull { it.score } ?: 50.0
    }
    val sliderMinScore = remember(datasetMinScore) {
        min(0f, floor(datasetMinScore).toFloat())
    }
    val sliderMaxScore = remember(datasetMaxScore, sliderMinScore) {
        max(sliderMinScore + 50f, ceil(datasetMaxScore).toFloat())
    }

    // Clamp active slider value into current [sliderMinScore, sliderMaxScore] range safely
    val effectiveMinScore = (minScoreFilter ?: sliderMinScore)
        .coerceIn(sliderMinScore, sliderMaxScore)

    val filteredSortedLandmarks = remember(landmarks, sortOrder, minScoreFilter, effectiveMinScore) {
        if (minScoreFilter == null) {
            filterAndSortLandmarks(
                landmarks = landmarks,
                minScore = Double.NEGATIVE_INFINITY,
                sortOrder = sortOrder
            )
        } else {
            filterAndSortLandmarks(
                landmarks = landmarks,
                minScore = effectiveMinScore.toDouble(),
                sortOrder = sortOrder
            )
        }
    }

    Column(modifier = modifier.fillMaxSize()) {
        if (!isOnline) {
            Surface(
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.CloudOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Offline Mode — displaying cached Room landmarks",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }
        }

        // Controls card: Sort order + Minimum Score slider + Restore by ID action
        Surface(
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = sortOrder == LandmarkSortOrder.SCORE_DESC,
                            onClick = { sortOrder = LandmarkSortOrder.SCORE_DESC },
                            label = { Text("Score High → Low") }
                        )
                        FilterChip(
                            selected = sortOrder == LandmarkSortOrder.SCORE_ASC,
                            onClick = { sortOrder = LandmarkSortOrder.SCORE_ASC },
                            label = { Text("Low → High") }
                        )
                    }
                    IconButton(onClick = { showRestoreDialog = true }) {
                        Icon(
                            imageVector = Icons.Default.RestoreFromTrash,
                            contentDescription = "Restore soft-deleted landmark"
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (minScoreFilter == null) {
                            "Min Score: All (${filteredSortedLandmarks.size}/${landmarks.size} shown)"
                        } else {
                            String.format(
                                Locale.US,
                                "Min Score: %.1f (%d/%d shown)",
                                effectiveMinScore,
                                filteredSortedLandmarks.size,
                                landmarks.size
                            )
                        },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium
                    )
                    if (minScoreFilter != null) {
                        TextButton(onClick = { minScoreFilter = null }) {
                            Text("Reset")
                        }
                    }
                }

                Slider(
                    value = effectiveMinScore,
                    onValueChange = { minScoreFilter = it },
                    valueRange = sliderMinScore..sliderMaxScore
                )
            }
        }

        PullToRefreshBox(
            isRefreshing = isRefreshing,
            onRefresh = onRefresh,
            modifier = Modifier.fillMaxSize()
        ) {
            if (filteredSortedLandmarks.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Explore,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp)
                        )
                        Text(
                            text = if (landmarks.isEmpty()) {
                                "No active landmarks cached yet."
                            } else {
                                "No landmarks match Min Score ≥ ${String.format(Locale.US, "%.1f", effectiveMinScore)}."
                            },
                            style = MaterialTheme.typography.titleMedium
                        )
                        if (landmarks.isNotEmpty()) {
                            OutlinedButton(onClick = { minScoreFilter = null }) {
                                Text("Clear Score Filter")
                            }
                        } else {
                            OutlinedButton(onClick = onRefresh) {
                                Text("Refresh Landmarks")
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(
                        items = filteredSortedLandmarks,
                        key = { it.id }
                    ) { landmark ->
                        LandmarkListCard(
                            landmark = landmark,
                            minScore = datasetMinScore,
                            maxScore = datasetMaxScore,
                            isVisiting = visitingLandmarkId == landmark.id,
                            onVisitClick = { onVisitLandmark(landmark) },
                            onDeleteClick = { onDeleteLandmark(landmark) }
                        )
                    }
                }
            }
        }
    }

    if (showRestoreDialog) {
        RestoreLandmarkDialog(
            suggestedId = lastDeletedLandmarkId,
            onDismiss = { showRestoreDialog = false },
            onConfirmRestore = { id ->
                showRestoreDialog = false
                onRestoreLandmarkById(id)
            }
        )
    }
}

@Composable
private fun LandmarkListCard(
    landmark: LandmarkEntity,
    minScore: Double,
    maxScore: Double,
    isVisiting: Boolean,
    onVisitClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val imageUrl = remember(landmark.image) {
        landmark.resolvedImageUrl(BuildConfig.BASE_URL)
    }

    Card(
        shape = RoundedCornerShape(16.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            LandmarkThumbnail(
                imageUrl = imageUrl,
                contentDescription = landmark.title,
                modifier = Modifier
                    .size(84.dp)
                    .clip(RoundedCornerShape(12.dp))
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = landmark.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    ScoreBadge(score = landmark.score, minScore = minScore, maxScore = maxScore)
                }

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

                Text(
                    text = String.format(
                        Locale.US,
                        "Visits: %d • Avg: %.1f m",
                        landmark.visitCount,
                        landmark.avgDistance
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(modifier = Modifier.height(2.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = onVisitClick,
                        enabled = !isVisiting,
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        if (isVisiting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Visiting...")
                        } else {
                            Text("Visit")
                        }
                    }

                    IconButton(onClick = onDeleteClick) {
                        Icon(
                            imageVector = Icons.Default.DeleteOutline,
                            contentDescription = "Soft delete ${landmark.title}",
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RestoreLandmarkDialog(
    suggestedId: Int?,
    onDismiss: () -> Unit,
    onConfirmRestore: (Int) -> Unit
) {
    var idInput by remember { mutableStateOf(suggestedId?.toString().orEmpty()) }
    val parsedId = idInput.trim().toIntOrNull()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Restore Soft-Deleted Landmark") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Enter the ID of a soft-deleted landmark to invoke restore_landmark.",
                    style = MaterialTheme.typography.bodySmall
                )
                OutlinedTextField(
                    value = idInput,
                    onValueChange = { idInput = it },
                    label = { Text("Landmark ID") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { parsedId?.let(onConfirmRestore) },
                enabled = parsedId != null && parsedId > 0
            ) {
                Text("Restore")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

/**
 * Pure filtering and sorting helper extracted for deterministic unit testing.
 */
internal fun filterAndSortLandmarks(
    landmarks: List<LandmarkEntity>,
    minScore: Double,
    sortOrder: LandmarkSortOrder
): List<LandmarkEntity> {
    val filtered = landmarks.filter { it.score >= minScore }
    return when (sortOrder) {
        LandmarkSortOrder.SCORE_DESC ->
            filtered.sortedWith(compareByDescending<LandmarkEntity> { it.score }.thenBy { it.id })
        LandmarkSortOrder.SCORE_ASC ->
            filtered.sortedWith(compareBy<LandmarkEntity> { it.score }.thenBy { it.id })
    }
}

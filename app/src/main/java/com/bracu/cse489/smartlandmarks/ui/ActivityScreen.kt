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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudQueue
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bracu.cse489.smartlandmarks.model.VisitHistoryEntity
import com.bracu.cse489.smartlandmarks.model.VisitStatus
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * ============================================================================
 * ActivityScreen.kt — Visit History & Live Background Queue Status (Req 5)
 * ============================================================================
 *
 * WHY THIS FILE EXISTS (Requirements 3, 5, 8, and 10):
 * Displays every recorded visit directly from Room's reactive `visit_history` table
 * newest-first. Each card clearly presents:
 * - Landmark Name
 * - Formatted Visit Time
 * - Returned Distance in meters (or live state badge: `Queued (Offline)`,
 *   `Processing (Job #id)...`, or `Failed` with reason).
 *
 * Because this screen observes Room `Flow`, any state update written by `VisitSyncWorker`
 * in the background refreshes the distance and badge immediately without manual reloads.
 */
@Composable
fun ActivityScreen(
    visits: List<VisitHistoryEntity>,
    pendingCount: Int,
    isOnline: Boolean,
    onSyncNow: () -> Unit,
    modifier: Modifier = Modifier
) {
    val formatter = remember {
        DateTimeFormatter.ofPattern("MMM dd, yyyy • hh:mm:ss a", Locale.getDefault())
            .withZone(ZoneId.systemDefault())
    }

    Column(modifier = modifier.fillMaxSize()) {
        // Sync queue summary header with manual "Sync Now" trigger
        Surface(
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Visit Activity (${visits.size})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = when {
                            pendingCount > 0 && !isOnline ->
                                "$pendingCount queued offline — waiting for connection"
                            pendingCount > 0 ->
                                "$pendingCount background job(s) syncing via WorkManager..."
                            else ->
                                "All visits synced"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = onSyncNow,
                    enabled = isOnline || pendingCount > 0
                ) {
                    Icon(
                        imageVector = Icons.Default.Sync,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Sync Now")
                }
            }
        }

        if (visits.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.History,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = "No visits recorded yet.",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Tap any landmark on the Map or Landmarks tab and click Visit.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(
                    items = visits,
                    key = { it.localId }
                ) { visit ->
                    VisitActivityCard(
                        visit = visit,
                        formattedTime = formatter.format(Instant.ofEpochMilli(visit.visitTimestamp))
                    )
                }
            }
        }
    }
}

@Composable
private fun VisitActivityCard(
    visit: VisitHistoryEntity,
    formattedTime: String
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = visit.landmarkTitle,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(8.dp))
                VisitStatusPill(visit = visit)
            }

            Text(
                text = "Visited: $formattedTime",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = String.format(
                        Locale.US,
                        "GPS: %.4f, %.4f",
                        visit.userLat,
                        visit.userLon
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                when (visit.status) {
                    VisitStatus.DONE -> {
                        val meters = visit.distanceMeters ?: 0.0
                        Text(
                            text = String.format(Locale.US, "Distance: %.2f m", meters),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF059669)
                        )
                    }
                    VisitStatus.PENDING_JOB -> {
                        Text(
                            text = "Distance: calculating...",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    VisitStatus.QUEUED_OFFLINE -> {
                        Text(
                            text = "Distance: pending sync",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    VisitStatus.FAILED -> {
                        Text(
                            text = "Distance: unavailable",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            if (visit.status == VisitStatus.FAILED && !visit.errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = visit.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun VisitStatusPill(visit: VisitHistoryEntity) {
    val (bgColor, textColor, label) = when (visit.status) {
        VisitStatus.QUEUED_OFFLINE -> Triple(
            Color(0xFFF59E0B).copy(alpha = 0.16f),
            Color(0xFFB45309),
            "Queued (Offline)"
        )
        VisitStatus.PENDING_JOB -> Triple(
            MaterialTheme.colorScheme.primary.copy(alpha = 0.14f),
            MaterialTheme.colorScheme.primary,
            "Processing (Job #${visit.jobId ?: "?"})"
        )
        VisitStatus.DONE -> Triple(
            Color(0xFF059669).copy(alpha = 0.16f),
            Color(0xFF047857),
            String.format(Locale.US, "%.2f m", visit.distanceMeters ?: 0.0)
        )
        VisitStatus.FAILED -> Triple(
            MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
            MaterialTheme.colorScheme.error,
            "Failed"
        )
    }

    Surface(
        shape = RoundedCornerShape(50),
        color = bgColor
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            when (visit.status) {
                VisitStatus.QUEUED_OFFLINE -> Icon(
                    imageVector = Icons.Default.CloudQueue,
                    contentDescription = null,
                    tint = textColor,
                    modifier = Modifier.size(14.dp)
                )
                VisitStatus.PENDING_JOB -> CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 2.dp,
                    color = textColor
                )
                VisitStatus.DONE -> Icon(
                    imageVector = Icons.Default.CheckCircle,
                    contentDescription = null,
                    tint = textColor,
                    modifier = Modifier.size(14.dp)
                )
                VisitStatus.FAILED -> Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    tint = textColor,
                    modifier = Modifier.size(14.dp)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = textColor
            )
        }
    }
}

package com.bracu.cse489.smartlandmarks.ui

import android.Manifest
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import coil.compose.AsyncImage
import com.bracu.cse489.smartlandmarks.location.LocationHelper
import com.bracu.cse489.smartlandmarks.model.ApiException
import com.bracu.cse489.smartlandmarks.repository.LandmarkRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * ============================================================================
 * AddLandmarkScreen.kt — Create Landmark via GPS & @Multipart Form-Data (Req 6)
 * ============================================================================
 *
 * WHY THIS FILE EXISTS (Requirements 6 & 9):
 * Allows creating a new geo-tagged landmark with:
 * - Title, Latitude, Longitude inputs.
 * - Automatic GPS fetch on first screen entry + manual "Auto-Fetch GPS" button.
 * - Gallery Photo Picker (`PickVisualMedia`) and Camera capture (`TakePicture`).
 * - Client-side EXIF orientation normalization + JPEG compression so any uploaded
 *   image stays well under the backend's 2 MB limit (`<= 1.85 MB`), then submits via
 *   `@Multipart` (`multipart/form-data`) so PHP `$_FILES['image']` receives the file.
 */
@Composable
fun AddLandmarkScreen(
    locationHelper: LocationHelper,
    isOnline: Boolean,
    onCreateLandmark: suspend (title: String, lat: Double, lon: Double, imageFile: File?) -> Result<String>,
    onShowMessage: (String) -> Unit,
    onShowError: (String, String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var title by rememberSaveable { mutableStateOf("") }
    var latText by rememberSaveable { mutableStateOf("") }
    var lonText by rememberSaveable { mutableStateOf("") }
    var gpsStatusNote by rememberSaveable { mutableStateOf<String?>(null) }
    var isFetchingGps by remember { mutableStateOf(false) }

    var selectedImageUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var compressedFilePath by rememberSaveable { mutableStateOf<String?>(null) }
    val compressedFile = remember(compressedFilePath) {
        compressedFilePath?.let { path -> File(path).takeIf { it.exists() } }
    }
    var isCompressing by remember { mutableStateOf(false) }
    var isSubmitting by remember { mutableStateOf(false) }

    // Temporary URI and backing file used while waiting for the system camera app
    var pendingCameraUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var pendingCameraFilePath by rememberSaveable { mutableStateOf<String?>(null) }

    fun triggerGpsFetch() {
        if (isFetchingGps) return
        scope.launch {
            isFetchingGps = true
            val result = locationHelper.fetchCurrentLocation()
            latText = String.format(Locale.US, "%.6f", result.latitude)
            lonText = String.format(Locale.US, "%.6f", result.longitude)
            gpsStatusNote = result.message
                ?: if (!result.isFallback) "GPS coordinates updated from device." else null
            isFetchingGps = false
        }
    }

    fun processSelectedUri(uri: Uri, deleteSourceCameraPath: String? = null) {
        selectedImageUri = uri
        scope.launch {
            isCompressing = true
            val prepared = compressUriToUploadJpeg(context, uri)
            deleteSourceCameraPath?.let { File(it).delete() }
            compressedFilePath?.let { File(it).delete() }
            compressedFilePath = prepared.getOrNull()?.absolutePath
            isCompressing = false
            prepared.onFailure { err ->
                selectedImageUri = null
                compressedFilePath = null
                onShowError(
                    "Image Preparation Failed",
                    err.message ?: "Could not compress image below 2 MB."
                )
            }
        }
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // Fetch regardless of grant/deny so LocationHelper uses hardware GPS or Dhaka fallback cleanly
        triggerGpsFetch()
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            processSelectedUri(uri)
        }
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val capturedUri = pendingCameraUri
        val capturedPath = pendingCameraFilePath
        pendingCameraUri = null
        pendingCameraFilePath = null
        if (success && capturedUri != null) {
            processSelectedUri(capturedUri, deleteSourceCameraPath = capturedPath)
        } else {
            capturedPath?.let { File(it).delete() }
        }
    }

    // Auto-populate GPS coordinates when the screen opens
    LaunchedEffect(Unit) {
        if (latText.isBlank() && lonText.isBlank()) {
            if (locationHelper.hasLocationPermission()) {
                triggerGpsFetch()
            } else {
                locationPermissionLauncher.launch(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    )
                )
            }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            text = "Create New Landmark",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )

        if (!isOnline) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "You are offline. Creating a new landmark requires an internet connection.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        OutlinedTextField(
            value = title,
            onValueChange = { title = it },
            label = { Text("Landmark Title *") },
            placeholder = { Text("e.g., Ahsan Manzil") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            )
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Coordinates",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    FilledTonalButton(
                        onClick = {
                            if (locationHelper.hasLocationPermission()) {
                                triggerGpsFetch()
                            } else {
                                locationPermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION
                                    )
                                )
                            }
                        },
                        enabled = !isFetchingGps
                    ) {
                        if (isFetchingGps) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Locating...")
                        } else {
                            Icon(
                                imageVector = Icons.Default.MyLocation,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Auto-Fetch GPS")
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = latText,
                        onValueChange = { latText = it },
                        label = { Text("Latitude *") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = lonText,
                        onValueChange = { lonText = it },
                        label = { Text("Longitude *") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }

                if (!gpsStatusNote.isNullOrBlank()) {
                    Text(
                        text = gpsStatusNote!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // Image picker card (Gallery + Camera + automatic <= 2 MB compression preview)
        Card(
            shape = RoundedCornerShape(14.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
            )
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "Landmark Photo (Optional, auto-compressed ≤ 2 MB)",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            photoPickerLauncher.launch(
                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                            )
                        },
                        enabled = !isSubmitting,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.PhotoLibrary,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Gallery")
                    }

                    OutlinedButton(
                        onClick = {
                            val cameraFile = createTempCameraFile(context)
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                cameraFile
                            )
                            pendingCameraFilePath = cameraFile.absolutePath
                            pendingCameraUri = uri
                            cameraLauncher.launch(uri)
                        },
                        enabled = !isSubmitting,
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AddAPhoto,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Camera")
                    }
                }

                if (isCompressing) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text("Compressing image under 2 MB...", style = MaterialTheme.typography.bodySmall)
                    }
                } else if (selectedImageUri != null) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        AsyncImage(
                            model = compressedFile ?: selectedImageUri,
                            contentDescription = "Selected landmark photo",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(180.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)
                        )
                        IconButton(
                            onClick = {
                                selectedImageUri = null
                                compressedFilePath?.let { File(it).delete() }
                                compressedFilePath = null
                            },
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(6.dp)
                                .background(
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                                    shape = RoundedCornerShape(50)
                                )
                        ) {
                            Icon(Icons.Default.Clear, contentDescription = "Remove selected image")
                        }
                    }

                    compressedFile?.let { file ->
                        val sizeKb = file.length() / 1024.0
                        Text(
                            text = String.format(
                                Locale.US,
                                "Ready for @Multipart upload: %.0f KB JPEG",
                                sizeKb
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        Button(
            onClick = {
                val cleanTitle = title.trim()
                val lat = latText.trim().replace(',', '.').toDoubleOrNull()
                val lon = lonText.trim().replace(',', '.').toDoubleOrNull()

                when {
                    cleanTitle.isEmpty() -> {
                        onShowError("Validation Error", "Please enter a landmark title.")
                    }
                    lat == null || !lat.isFinite() || lat !in -90.0..90.0 -> {
                        onShowError("Validation Error", "Latitude must be between -90 and 90.")
                    }
                    lon == null || !lon.isFinite() || lon !in -180.0..180.0 -> {
                        onShowError("Validation Error", "Longitude must be between -180 and 180.")
                    }
                    isCompressing -> {
                        onShowMessage("Please wait for image compression to finish.")
                    }
                    else -> {
                        scope.launch {
                            isSubmitting = true
                            val result = onCreateLandmark(cleanTitle, lat, lon, compressedFile)
                            isSubmitting = false
                            result.onSuccess { createdId ->
                                title = ""
                                selectedImageUri = null
                                compressedFilePath?.let { File(it).delete() }
                                compressedFilePath = null
                                val idText = if (createdId.isNotBlank()) " (ID #$createdId)" else ""
                                onShowMessage("Landmark created$idText and synced!")
                            }.onFailure { err ->
                                // Preserve the dedicated 403 AuthError dialog triggered by ViewModel
                                if (err !is ApiException || !err.isInvalidKey) {
                                    onShowError(
                                        "Create Landmark Failed",
                                        err.message ?: "Unable to upload landmark."
                                    )
                                }
                            }
                        }
                    }
                }
            },
            enabled = !isSubmitting && !isCompressing,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (isSubmitting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Uploading Landmark...")
            } else {
                Icon(Icons.Default.CloudUpload, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("Submit Landmark")
            }
        }
    }
}

private fun createTempCameraFile(context: Context): File {
    val dir = File(context.cacheDir, "camera").apply { mkdirs() }
    return File(dir, "capture_${System.currentTimeMillis()}.jpg")
}

/**
 * Decodes, rotates (per EXIF), downscales, and compresses [uri] into a temporary JPEG file
 * guaranteed to stay under the backend's 2 MB (`2,097,152` bytes) upload limit.
 */
private suspend fun compressUriToUploadJpeg(context: Context, uri: Uri): Result<File> =
    withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            } ?: error("Unable to read selected image.")

            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                error("Selected file is not a valid image.")
            }

            // Downsample large camera photos to <= 1600px on the longest edge
            var sampleSize = 1
            val maxDim = 1600
            while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val rawBitmap = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: error("Failed to decode selected image.")

            val orientation = resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL

            var workingBitmap = applyExifRotation(rawBitmap, orientation)
            if (workingBitmap !== rawBitmap) {
                rawBitmap.recycle()
            }

            val targetMaxBytes = minOf(1_850_000L, LandmarkRepository.MAX_IMAGE_UPLOAD_BYTES)
            val compressedDir = File(context.cacheDir, "compressed").apply { mkdirs() }
            val outFile = File(compressedDir, "landmark_${System.currentTimeMillis()}.jpg")

            val byteStream = ByteArrayOutputStream()
            try {
                var scaleAttempts = 0
                while (true) {
                    var quality = 88
                    while (quality >= 35) {
                        byteStream.reset()
                        workingBitmap.compress(Bitmap.CompressFormat.JPEG, quality, byteStream)
                        if (byteStream.size() <= targetMaxBytes) {
                            break
                        }
                        quality -= 12
                    }

                    if (byteStream.size() <= targetMaxBytes || scaleAttempts >= 2) {
                        break
                    }

                    // Still over target size: scale down dimensions and re-try JPEG pass
                    scaleAttempts++
                    val nextW = (workingBitmap.width * 0.65f).toInt().coerceAtLeast(320)
                    val nextH = (workingBitmap.height * 0.65f).toInt().coerceAtLeast(320)
                    val scaled = Bitmap.createScaledBitmap(workingBitmap, nextW, nextH, true)
                    if (scaled !== workingBitmap) {
                        workingBitmap.recycle()
                        workingBitmap = scaled
                    }
                }
            } finally {
                if (!workingBitmap.isRecycled) {
                    workingBitmap.recycle()
                }
            }

            if (byteStream.size() > LandmarkRepository.MAX_IMAGE_UPLOAD_BYTES) {
                error("Image could not be compressed below 2 MB.")
            }

            FileOutputStream(outFile).use { fos ->
                fos.write(byteStream.toByteArray())
            }
            outFile
        }
    }

private fun applyExifRotation(bitmap: Bitmap, orientation: Int): Bitmap {
    val degrees = when (orientation) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return bitmap
    }
    val matrix = Matrix().apply { postRotate(degrees) }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
}

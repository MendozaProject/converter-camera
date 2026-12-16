package com.devsquid.convertercamera.ui.camera

import android.content.Context
import android.graphics.Bitmap
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CurrencyExchange
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.devsquid.convertercamera.R
import com.devsquid.convertercamera.ui.dialog.PermissionRequestDialog
import com.devsquid.convertercamera.ui.dialog.SettingsDialog
import com.devsquid.convertercamera.ui.theme.Dimens
import org.koin.androidx.compose.koinViewModel

private const val TOP_SCRIM_ALPHA = 0.5f

@Composable
fun CaptureButton(viewModel: CameraViewModel = koinViewModel()) {
    with (viewModel) {
        val state by captureUiState.collectAsStateWithLifecycle()
        if (state is CaptureUiState.Camera && !state.processing) {
            CaptureButton(::captureImage)
        }
    }
}

@Composable
fun CaptureButton(onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .padding(Dimens.paddingHuge)
            .height(Dimens.iconButtonSize)
            .width(Dimens.iconButtonSize)
            .background(
                color = MaterialTheme.colorScheme.secondary,
                shape = CircleShape
            )
    ) {
        Box(
            Modifier
                .height(Dimens.innerFabSize)
                .width(Dimens.innerFabSize)
                .background(
                    color = MaterialTheme.colorScheme.primary,
                    shape = CircleShape
                )
        )
        Icon(
            imageVector = Icons.Default.CurrencyExchange,
            contentDescription = "Capture",
            tint = MaterialTheme.colorScheme.onPrimary
        )
    }
}


@Composable
fun CameraViewer(
    bindCamera: suspend (
        context: Context,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView
    ) -> Unit,
    onZoom: (Float) -> Unit,
    frozen: Boolean = false,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember { PreviewView(context) }
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    // Snapshot of the preview shown on top of the live feed while frozen.
    var frozenFrame by remember { mutableStateOf<Bitmap?>(null) }


    LaunchedEffect(Unit) { bindCamera(context, lifecycleOwner, previewView) }

    LaunchedEffect(frozen) {
        frozenFrame = if (frozen) previewView.bitmap else null
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .clip(viewfinderBorder)
            .pointerInput(Unit) {
                detectTransformGestures { _, _, zoom, _ ->
                    zoomRatio = (zoomRatio * zoom).coerceIn(1f, 10f)
                    onZoom(zoomRatio)
                }
            }
    ) {
        AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
        frozenFrame?.let {
            // The snapshot is already view-sized, so draw it 1:1 over the preview.
            Image(
                bitmap = it.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box (
            Modifier
                // Slight scrim so the title stays readable over the camera/image.
                .background(
                    Brush.verticalGradient(
                        listOf(Color.Black.copy(alpha = TOP_SCRIM_ALPHA), Color.Transparent)
                    )
                )
        )
    }
}

@Composable
fun ScannerToggleSwitch(
    isAiEnabled: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    LabeledToggleSwitch(
        leftLabel = "ML Kit",
        rightLabel = "AI Enhanced",
        checked = isAiEnabled,
        enabled = enabled,
        onToggle = onToggle,
        modifier = modifier
    )
}

@Composable
fun OverlayToggleSwitch(
    showConverted: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    LabeledToggleSwitch(
        leftLabel = stringResource(R.string.label_original),
        rightLabel = stringResource(R.string.label_converted),
        checked = showConverted,
        enabled = enabled,
        onToggle = onToggle,
        modifier = modifier
    )
}

@Composable
fun LabeledToggleSwitch(
    leftLabel: String,
    rightLabel: String,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        tonalElevation = 4.dp
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = leftLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (!checked) FontWeight.Bold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface
            )
            Switch(
                checked = checked,
                onCheckedChange = onToggle,
                enabled = enabled,
                modifier = Modifier.padding(horizontal = 8.dp)
            )
            Text(
                text = rightLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (checked) FontWeight.Bold else FontWeight.Normal,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}



@Composable
fun RationaleDialog(onConfirm: () -> Unit, onCancel: () -> Unit) {
    PermissionRequestDialog(
        onConfirm = onConfirm,
        onCancel = onCancel,
        title = stringResource(R.string.dialog_camera_access_required_title),
        text = stringResource(R.string.dialog_camera_access_required_message)
    )
}

@Composable
fun SettingsDialog(onCancel: () -> Unit, onDismiss: () -> Unit) {
    SettingsDialog(
        onCancel = onCancel,
        text = stringResource(R.string.enable_camera_dialog_message)
    )
}
package com.devsquid.convertercamera.ui.appframe

import android.Manifest
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material3.BottomAppBar
import androidx.compose.material3.Button
import androidx.compose.material3.FabPosition
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.devsquid.convertercamera.R
import com.devsquid.convertercamera.ui.CurrencyListItemData
import com.devsquid.convertercamera.ui.MODE_SET_CONVERT_CURRENCY
import com.devsquid.convertercamera.ui.MODE_SET_ORIGINAL_CURRENCY
import com.devsquid.convertercamera.ui.camera.CameraViewModel
import com.devsquid.convertercamera.ui.camera.CameraViewer
import com.devsquid.convertercamera.ui.camera.CaptureButton
import com.devsquid.convertercamera.ui.camera.CaptureUiState
import com.devsquid.convertercamera.ui.camera.LoadingOverlay
import com.devsquid.convertercamera.ui.camera.RationaleDialog
import com.devsquid.convertercamera.ui.camera.SettingsDialog
import com.devsquid.convertercamera.ui.dialog.PermissionStatus
import com.devsquid.convertercamera.ui.dialog.rememberPermissionState
import com.devsquid.convertercamera.ui.imageviewer.DisplayImage
import com.devsquid.convertercamera.ui.theme.DarkGray
import com.devsquid.convertercamera.ui.theme.Dimens
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel


@Composable
fun AppFrame(
    appFrameViewModel: AppFrameViewModel = koinViewModel(),
    onNavigateToSelectorRoute: (Int) -> Unit,
    onBack: () -> Unit,
    onClose: () -> Unit) {

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    with(appFrameViewModel) {
        val currencyConverterState by currencyConverterState.collectAsStateWithLifecycle()
        val contentState by contentState.collectAsStateWithLifecycle()
        val handleOnBack = {
            when (contentState) {

                ContentState.CAMERA -> {
                    setContentState(ContentState.CALCULATOR)
                }

                ContentState.CALCULATOR -> {
                    // Do nothing
                }

                else -> onBack()
            }
        }

        val showBackButton = contentState == ContentState.CAMERA

        BackHandler(enabled = showBackButton) { handleOnBack() }


        AppFrame(
            onBack = handleOnBack,
            showBackButton = showBackButton,
            snackbarHostState = snackbarHostState,
            actionButton = {
                if (contentState == ContentState.CAMERA) {
                    CaptureButton()
                }
            },
            bottomBar = {
                ConversionBar(
                    onNavigateToSelectorRoute = onNavigateToSelectorRoute,
                    fromCurrencyData = currencyConverterState.fromCurrency,
                    toCurrencyData = currencyConverterState.toCurrencyData,
                    onSwapCurrencies = ::swapCurrencies
                )
            }
        ) { topBarHeight ->
            // Content Area
            when (contentState) {
                ContentState.CALCULATOR -> {

                }
                ContentState.CAMERA -> {
                    CaptureRoute(
                        topBarHeight = topBarHeight,
                        modifier = Modifier.fillMaxSize(),
                        snackbarHostState = snackbarHostState,
                        coroutineScope = scope,
                        onBack = onBack,
                        onClose = onClose
                    )
                }
            }
            // End Content Area
        }
    }
}

@Composable
fun CaptureRoute(
    topBarHeight: Dp,
    modifier: Modifier = Modifier,
    viewModel: CameraViewModel = koinViewModel(),
    snackbarHostState: SnackbarHostState,
    coroutineScope: CoroutineScope,
    onBack: () -> Unit,
    onClose: () -> Unit
) {
    val [status, requestPermission] = rememberPermissionState(Manifest.permission.CAMERA)
//        val isAiScannerEnabled by isAiScannerEnabled.collectAsStateWithLifecycle()
//        val isAiAvailable by isAiAvailable.collectAsStateWithLifecycle()
    when (status) {
        PermissionStatus.Granted -> {
            with(viewModel) {
                val state by captureUiState.collectAsStateWithLifecycle()

                Box(modifier) {
                    if (state is CaptureUiState.Camera) {
                        val cameraState = state as CaptureUiState.Camera
                        CameraViewer(
                            bindCamera = ::bindCamera,
                            onZoom = ::setZoom,
                            frozen = cameraState.processing
                        )
                    } else if (state is CaptureUiState.Viewer) {
                        val viewerState = state as CaptureUiState.Viewer
                        DisplayImage(
                            coroutineScope = coroutineScope,
                            capturedImage = viewerState.image,
                            overlays = viewerState.overlays,
                            snackbarHostState = snackbarHostState,
                            topBarHeight = topBarHeight,
                            setOverlayHidden = ::setOverlayHidden
                        )
                    }
                    with(state) {
                        if (processing) {
                            LoadingOverlay()
                        }
                        LaunchedEffect(errorMsg) {
                            if (errorMsg.isNotEmpty())
                                coroutineScope.launch {
                                    snackbarHostState.currentSnackbarData?.dismiss()
                                    snackbarHostState.showSnackbar(
                                        message = errorMsg,
                                        duration = SnackbarDuration.Short
                                    )
                                }
                        }
                    }
                    val handleOnBack = {
                        if (state.processing) {
                            cancelProcessing()
                            clearCapturedImage()
                        } else if (state is CaptureUiState.Viewer) {
                            clearCapturedImage()
                        } else {
                            onBack()
                        }
                    }
                    BackHandler(enabled = true) { handleOnBack() }
                }
            }
        }

        PermissionStatus.Unknown -> LaunchedEffect(Unit) { requestPermission() }
        PermissionStatus.Denied -> RationaleDialog(
            onConfirm = requestPermission,
            onCancel = onClose
        )
        PermissionStatus.PermanentlyDenied -> SettingsDialog(onClose, onBack)
    }
}


@Composable
fun AppFrame(
    onBack: () -> Unit,
    showBackButton: Boolean = false,
    bottomBar: @Composable () -> Unit = {},
    actionButton: @Composable () -> Unit = {},
    snackbarHostState: SnackbarHostState = remember { SnackbarHostState() },
    /** Drawn behind the top bar; receives the top bar's height so it can inset its own UI. */
    content: @Composable BoxScope.(topBarHeight: Dp) -> Unit
) {
    val layoutDirection = LocalLayoutDirection.current
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                // Always dark, regardless of the system light/dark theme.
                Snackbar(
                    snackbarData = data,
                    containerColor = DarkGray,
                    contentColor = Color.White,
                    actionColor = Color.White
                )
            }
        },
        floatingActionButtonPosition = FabPosition.Center,
        topBar = {
            Box(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.titleLarge,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .statusBarsPadding()
                        .padding(Dimens.paddingLarge)
                        .fillMaxWidth()
                )
                if (showBackButton) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .statusBarsPadding()
                            .padding(start = Dimens.paddingSmall)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Default.ArrowBack,
                            contentDescription = stringResource(R.string.back),
                            tint = Color.White
                        )
                    }
                }
            }
        },
        floatingActionButton = { actionButton() },
        content = { contentPadding ->
            Box(modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = contentPadding.calculateStartPadding(layoutDirection),
                    end = contentPadding.calculateEndPadding(layoutDirection),
                )) {
                content(contentPadding.calculateTopPadding())
            }
        },
        bottomBar = {
            BottomAppBar(
                containerColor = MaterialTheme.colorScheme.surface,
                contentColor = MaterialTheme.colorScheme.primary,
            ) {
                bottomBar()
            }
        },
    )
}

@Composable
fun ConversionBar(
    fromCurrencyData: CurrencyListItemData,
    toCurrencyData: CurrencyListItemData,
    onSwapCurrencies: () -> Unit,
    onNavigateToSelectorRoute: (Int) -> Unit
) {
    Row(modifier = Modifier
        .fillMaxWidth()
        .padding(Dimens.spacingMedium)) {
        CurrencyButton(
            modifier = Modifier.weight(1f),
            onClick = { onNavigateToSelectorRoute(MODE_SET_CONVERT_CURRENCY) },
            isoCode = fromCurrencyData.isoCode,
            symbol = fromCurrencyData.currencySymbol
        )
        IconButton(onClick = { onSwapCurrencies() }) {
            Icon(
                imageVector = Icons.AutoMirrored.Default.ArrowForward,
                stringResource(R.string.tooltip_swap_currencies_icon)
            )
        }
        CurrencyButton(
            modifier = Modifier.weight(1f),
            onClick = { onNavigateToSelectorRoute(MODE_SET_ORIGINAL_CURRENCY) },
            isoCode = toCurrencyData.isoCode,
            symbol = toCurrencyData.currencySymbol
        )
    }
}

@Composable
fun CurrencyButton(modifier: Modifier, onClick: () -> Unit, isoCode: String, symbol: String) {
    Button(
        modifier = modifier.background(
            MaterialTheme.colorScheme.primary,
            RoundedCornerShape(Dimens.cornerRadiusLarge)
        ),
        onClick = onClick,
    ) {
        Text(
            text = "$isoCode ($symbol)",
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(Dimens.paddingMedium)
        )
    }
}


@Preview
@Composable
fun Preview() {
    AppFrame(
        onBack = {},
        content = {},
        actionButton = {
            CaptureButton(onClick = {})
        },
        bottomBar = {
            ConversionBar(
                fromCurrencyData = CurrencyListItemData("YEN", "Japanese Yen"),
                toCurrencyData = CurrencyListItemData("USD", "United States Dollar"),
                onSwapCurrencies = {},
                onNavigateToSelectorRoute = {}
            )
        }
    )
}

@Preview
@Composable
fun PreviewDisplayImage() {
    AppFrame(
        onBack = {},
        content = {},
        bottomBar = {
            ConversionBar(
                fromCurrencyData = CurrencyListItemData("YEN", "Japanese Yen"),
                toCurrencyData = CurrencyListItemData("USD", "United States Dollar"),
                onSwapCurrencies = {},
                onNavigateToSelectorRoute = {}
            )
        }
    )
}
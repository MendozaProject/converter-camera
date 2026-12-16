package com.devsquid.convertercamera.ui.camera


import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.RectF
import android.util.Log
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.devsquid.convertercamera.business.AITextScanner
import com.devsquid.convertercamera.business.MLKitTextScanner
import com.devsquid.convertercamera.business.PriceConverter
import com.devsquid.convertercamera.business.TextScanner
import com.devsquid.convertercamera.business.TextScanner.ScannedTextData
import com.devsquid.convertercamera.business.isPossibleYenSignMisread
import com.devsquid.convertercamera.ui.CurrencyListItemData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.math.BigDecimal

class CameraViewModel(
    private val mlKitTextScanner: MLKitTextScanner,
    private val aiTextScanner: AITextScanner,
    private val priceConverter: PriceConverter,
    private val camera: Camera
): ViewModel() {

    private val _captureUiState = MutableStateFlow<CaptureUiState>(CaptureUiState.Camera())
    val captureUiState: StateFlow<CaptureUiState> = _captureUiState

    /**
     * Releases the text scanners' native resources when the ViewModel is destroyed.
     */
    override fun onCleared() {
        mlKitTextScanner.close()
        aiTextScanner.close()
    }

    /** The running capture or rescan, if any; see [cancelProcessing]. */
    private var processingJob: Job? = null

    /**
     * Cancels the running capture or rescan (e.g. on system back). Does nothing if no job is
     * running. A cancelled capture resets the UI to [CaptureUiState.Camera].
     */
    fun cancelProcessing() {
        processingJob?.cancel()
    }

    /**
     * Discards the captured image and its overlays and returns the UI to the live camera preview
     * ([CaptureUiState.Camera]) with no error or processing indicator.
     */
    fun clearCapturedImage() {
        _captureUiState.update { CaptureUiState.Camera() }
    }

    /**
     * Sets the zoom level of the bound camera.
     *
     * @param zoomRatio The desired zoom ratio (1.0 = no zoom), forwarded to [Camera.setZoom].
     */
    fun setZoom(zoomRatio: Float) {
        camera.setZoom(zoomRatio)
    }

    /**
     * Captures one frame and recognizes its prices with the selected scanner (currently always
     * ML Kit, which reads it twice, see [MLKitTextScanner]). The frame is displayed as soon as it
     * has been decoded; overlays appear once recognition finishes.
     *
     * Runs in [viewModelScope] and is tracked as [processingJob] so it can be stopped with
     * [cancelProcessing]; on cancellation the UI returns to the camera preview. Progress, the
     * captured image, overlays and errors are all reported through [captureUiState].
     */
    fun captureImage() {
        processingJob = viewModelScope.launch {
            _captureUiState.value = CaptureUiState.Camera(processing = true)
            try {
                val scanner = mlKitTextScanner //  if (_isAiScannerEnabled.value) aiTextScanner else
                captureAndScan(scanner)
            } catch (e: CancellationException) {
                clearCapturedImage()
                throw e
            }
        }
    }

    /**
     * Captures one frame, shows it, and publishes the prices [scanner] finds on it. The display
     * decode runs in parallel with recognition: the frame's JPEG is copied out first (a memcpy),
     * because the scanner closes the frame once it has decoded it.
     *
     * If the capture itself fails, the UI is set to [CaptureUiState.Camera] with an error message
     * and nothing is scanned.
     *
     * @param scanner The text scanner used to recognize prices on the captured frame.
     */
    private suspend fun captureAndScan(scanner: TextScanner) = coroutineScope {
        val image = try {
            camera.captureImage()
        } catch (e: ImageCaptureException) {
            Log.e(TAG, "Capture failed", e)
            _captureUiState.update { CaptureUiState.Camera(errorMsg = "Image capture failed")}
            null
        } ?: return@coroutineScope

        val displayJob = showForDisplay(image)

        val results = recognize { scanner.recognizePrices(image) }
        // publish() only applies to the Viewer state, so wait for the image to be shown first;
        // otherwise a fast recognition would be dropped and the spinner never cleared.
        displayJob?.join()
        publish(results)
    }

    /**
     * Decodes [image] for display off the main thread and publishes it when ready. Must be called
     * before the frame is handed to a scanner, which closes it.
     *
     * JPEG frames are copied and decoded in a child coroutine of the receiver scope on
     * [Dispatchers.Default]; other formats are decoded synchronously. On success the UI moves to
     * [CaptureUiState.Viewer] (still processing); if decoding fails it returns to
     * [CaptureUiState.Camera] with an error message.
     *
     * @receiver The scope the background decode is launched in.
     * @param image The captured frame; it is read but not closed.
     * @return The background decode job, or null if the frame was decoded synchronously.
     */
    private fun CoroutineScope.showForDisplay(image: ImageProxy): Job? {
        val rotationDegrees = image.imageInfo.rotationDegrees
        val jpeg = image.jpegBytesOrNull()
        if (jpeg == null) {
            // Not JPEG (unusual for ImageCapture): decode now, while the frame is still open.
            _captureUiState.update { CaptureUiState.Viewer(
                image = image.toUprightBitmap(),
                processing = true
            ) }
            return null
        }
        return launch {
            val display = withContext(Dispatchers.Default) { decodeUpright(jpeg, rotationDegrees) }
            if (display != null) {
                _captureUiState.update { CaptureUiState.Viewer(
                    image = display,
                    processing = true
                ) }
            } else {
                Log.e(TAG, "Could not decode the captured JPEG for display")
                _captureUiState.update { CaptureUiState.Camera(errorMsg = "Problem decoding bitmap") }
            }
        }
    }

    /**
     * Converts this frame to a bitmap rotated by the frame's rotation so it displays upright.
     *
     * @receiver The camera frame to convert; it is not closed.
     * @return An upright [Bitmap] of the frame.
     */
    private fun ImageProxy.toUprightBitmap(): Bitmap = toBitmap().rotated(imageInfo.rotationDegrees)

    /**
     * Copies out the frame's JPEG bytes. Doesn't consume or close the frame: the plane buffer is
     * duplicated, so its position is left untouched.
     *
     * @receiver The camera frame to read.
     * @return The encoded JPEG bytes, or null if the frame isn't in [ImageFormat.JPEG] format.
     */
    private fun ImageProxy.jpegBytesOrNull(): ByteArray? {
        if (format != ImageFormat.JPEG) return null
        val buffer = planes[0].buffer.duplicate().apply { rewind() }
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    /**
     * Decodes a camera JPEG (not yet rotated, like [ImageProxy.toBitmap]) into an upright bitmap.
     *
     * @param jpeg The encoded JPEG bytes as delivered by the camera.
     * @param rotationDegrees Clockwise rotation needed to make the image upright.
     * @return The decoded, upright [Bitmap], or null if the bytes couldn't be decoded.
     */
    private fun decodeUpright(jpeg: ByteArray, rotationDegrees: Int): Bitmap? =
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.rotated(rotationDegrees)

    /**
     * Rotates this bitmap clockwise. The unrotated original is recycled, so it must not be used
     * after this call (unless [degrees] is 0, in which case it is returned as-is).
     *
     * @receiver The bitmap to rotate.
     * @param degrees Clockwise rotation in degrees.
     * @return The rotated bitmap, or the receiver itself if [degrees] is 0.
     */
    private fun Bitmap.rotated(degrees: Int): Bitmap {
        if (degrees == 0) return this
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(this, 0, 0, width, height, matrix, true)
            .also { if (it !== this) recycle() }
    }

    /**
     * Runs a price recognition [block], turning failures into an error state instead of a crash.
     * Cancellation is rethrown; any other exception is logged and the UI is set to
     * [CaptureUiState.Camera] with an error message.
     *
     * @param block The recognition to run, typically a call to [TextScanner.recognizePrices].
     * @return The recognized prices, or an empty list if recognition failed.
     */
    private suspend fun recognize(block: suspend () -> List<ScannedTextData>): List<ScannedTextData> =
        try {
            block()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Error recognizing prices", e)
            _captureUiState.update { CaptureUiState.Camera(errorMsg = "Image processing failed")}
            emptyList()
        }

    /**
     * Shows [results] as the overlays for the current image. Results whose converted amount isn't
     * positive (a "0" read off the tag, or a missing rate) are dropped: format() renders them as
     * "null".
     *
     * Only applies while the UI is showing a [CaptureUiState.Viewer]; otherwise the state is left
     * unchanged. Sets a "No price tags found" error when nothing displayable remains, and clears
     * the processing flag.
     *
     * @param results The prices recognized on the current image.
     */
    private fun publish(results: List<ScannedTextData>) {
        val fromIsoCode = priceConverter.fromIsoCode()
        val displayable = results.filter { priceConverter.convertPrice(it.originalValue) > BigDecimal.ZERO }

        _captureUiState.update { current ->
            if (current is CaptureUiState.Viewer)
                current.copy(
                    overlays = displayable.map { it.toOverlayText(fromIsoCode) },
                    errorMsg = if (displayable.isEmpty()) "No price tags found" else "",
                    processing = false
                )
            else current
        }
    }

    /**
     * Maps a recognized price to the overlay drawn on top of the captured image.
     *
     * @receiver The recognized price and its location in bitmap coordinates.
     * @param fromIsoCode ISO 4217 code of the source currency, used to flag a possible ¥ misread.
     * @return The [OverlayText] for this price; it starts hidden if it is likely not a price.
     */
    private fun ScannedTextData.toOverlayText(fromIsoCode: String) = OverlayText(
        id = id,
        rectInBitmapCoords = RectF(rect),
        originalText = originalText,
        replacementText = replacementText,
        originalValue = originalValue,
        converted = true,
        hidden = likelyNotPrice,
        possibleMisread = isPossibleYenSignMisread(originalValue, fromIsoCode),
        sign = sign,
    )

    /**
     * Shows or hides a single overlay on the captured image. Has no effect unless the UI is
     * showing a [CaptureUiState.Viewer].
     *
     * @param id The [OverlayText.id] of the overlay to change.
     * @param hidden True to hide the overlay, false to show it.
     */
    fun setOverlayHidden(id: String, hidden: Boolean) {
        _captureUiState.update { current ->
            if (current is CaptureUiState.Viewer)
                current.copy(
                    overlays =
                        current.overlays.map { if (it.id == id) it.copy(hidden = hidden) else it }
                )
            else current
        }
    }

    /**
     * Binds the camera's preview and capture use cases to [lifecycleOwner] and starts rendering the
     * preview into [previewView].
     *
     * @param context Context used to obtain the camera provider.
     * @param lifecycleOwner Lifecycle the camera is bound to; it is released when this is destroyed.
     * @param previewView The view the live camera preview is shown in.
     */
    @OptIn(ExperimentalGetImage::class)
    suspend fun bindCamera(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView
    ) {
        camera.bindCamera(context, lifecycleOwner, previewView)
    }

    data class CurrencyConverterState(
        val fromCurrency: CurrencyListItemData = CurrencyListItemData(),
        val toCurrencyData: CurrencyListItemData = CurrencyListItemData()
    )

    companion object {
        private const val TAG = "CameraViewModel"
    }
}

data class OverlayText(
    val id: String,
    val rectInBitmapCoords: RectF,
    val originalValue: BigDecimal,
    val originalText: String,
    val replacementText: String,
    val converted: Boolean,
    val hidden: Boolean = false,
    /** The value may contain a misread ¥ (see [isPossibleYenSignMisread]); drawn in red. */
    val possibleMisread: Boolean = false,
    /** "-" or "+" printed before the price, kept in front of [replacementText]. */
    val sign: String = "",
)



sealed interface CaptureUiState {
    val processing: Boolean
    val errorMsg: String
    data class Camera(
        override val processing: Boolean = false,
        override val errorMsg: String = ""
    ): CaptureUiState
    data class Viewer(
        val image: Bitmap,
        val overlays: List<OverlayText> = emptyList(),
        override val processing: Boolean = false,
        override val errorMsg: String = "",
    ) : CaptureUiState
}


//    private val _capturedImageState = MutableStateFlow<Bitmap?>(null)
//    val capturedImageState = _capturedImageState.asStateFlow()

/** One-shot event: a capture was processed but no price tags were recognized. */
//    private val _noPriceTagsFound = Channel<Unit>(Channel.BUFFERED)
//    val noPriceTagsFound: Flow<Unit> = _noPriceTagsFound.receiveAsFlow()
//
//    fun refreshData(scannedTextData: List<OverlayText>): List<OverlayText> {
//        val newTextData = mutableListOf<OverlayText>()
//        scannedTextData.forEach {
//            val converted = priceConverter.convertPrice(it.originalValue)
//            // format() renders a non-positive amount as "null"; don't show those.
//            if (converted <= BigDecimal.ZERO) return@forEach
//            newTextData.add(
//                it.copy(
//                    replacementText = it.sign + converted.format(priceConverter.toIsoCode()),
//                    // The source currency may have changed (e.g. swapped), so re-check.
//                    possibleMisread = isPossibleYenSignMisread(it.originalValue, priceConverter.fromIsoCode())
//                )
//            )
//        }
//        return newTextData
//    }
//
/** Re-runs recognition on the currently displayed image with the selected scanner. */
//    private fun rescan(image: Bitmap, useAi: Boolean) {
//        processingJob = viewModelScope.launch {
//            _captureUiState.value = CaptureUiState.Viewer(image = image, processing = true)
//            try {
//                val scanner = if (useAi) aiTextScanner else mlKitTextScanner
//                val result = recognize { scanner.recognizePrices(image) }
//                // Ignore the result if the image was cleared or replaced while scanning.
//                if (_capturedImageState.value !== image) return@launch
//                publish(image, result)
//            } catch (e: CancellationException) {
//                // Cancelled: keep the current overlays and put the switch back to match them.
//                _isAiScannerEnabled.update { !useAi }
//                _captureUiState.value = CaptureUiState.Error("An error occurred")
//                throw e
//            }
//        }
//    }

//    private val _isAiScannerEnabled = MutableStateFlow(false)
//    val isAiScannerEnabled: StateFlow<Boolean> = _isAiScannerEnabled.asStateFlow()
//
//    private val _isAiAvailable = MutableStateFlow(false)
//    val isAiAvailable: StateFlow<Boolean> = _isAiAvailable.asStateFlow()
//
//    fun setAiScannerEnabled(enabled: Boolean) {
//        if (_isAiScannerEnabled.value == enabled) return
//        _isAiScannerEnabled.update { enabled }
//        // Load Gemini Nano now so the first AI scan doesn't pay the model load cost.
//        if (enabled) viewModelScope.launch { aiTextScanner.warmup() }
//        _capturedImageState.value?.let { rescan(it, useAi = enabled) }
//    }

//    init {
//            viewModelScope.launch {
//                try {
//                    val status = generativeModel.checkStatus()
//                    @Suppress("DEPRECATION")
//                    val structuredOutput = generativeModel.isStructuredOutputFeatureAvailable()
//                    val available = status == FeatureStatus.AVAILABLE && structuredOutput
//                    _isAiAvailable.update { available }
//                    if (!available) {
//                        _isAiScannerEnabled.update { false }
//                    }
//                } catch (e: Exception) {
//                    Log.e(TAG, "Error checking AI availability", e)
//                    _isAiAvailable.update { false }
//                    _isAiScannerEnabled.update { false }
//                }
//            }
//    }
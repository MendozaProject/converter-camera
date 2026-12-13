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
import com.devsquid.convertercamera.business.format
import com.devsquid.convertercamera.business.isPossibleYenSignMisread
import com.devsquid.convertercamera.database.SessionRepository
import com.devsquid.convertercamera.ui.CurrencyListItemData
import com.google.mlkit.genai.common.ExperimentalGenAiApi
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.GenerativeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import java.math.BigDecimal

@kotlin.OptIn(ExperimentalGenAiApi::class)
class CameraViewModel(
    private val sessionRepository: SessionRepository,
    private val mlKitTextScanner: MLKitTextScanner,
    private val aiTextScanner: AITextScanner,
    private val generativeModel: GenerativeModel,
    private val priceConverter: PriceConverter,
    private val camera: Camera
): ViewModel() {

    private val _currencyConverterState = MutableStateFlow(CurrencyConverterState())
    val currencyConverterState = _currencyConverterState.asStateFlow()

    private val _isAiScannerEnabled = MutableStateFlow(false)
    val isAiScannerEnabled: StateFlow<Boolean> = _isAiScannerEnabled.asStateFlow()

    private val _isAiAvailable = MutableStateFlow(false)
    val isAiAvailable: StateFlow<Boolean> = _isAiAvailable.asStateFlow()

    fun setAiScannerEnabled(enabled: Boolean) {
        if (_isAiScannerEnabled.value == enabled) return
        _isAiScannerEnabled.update { enabled }
        // Load Gemini Nano now so the first AI scan doesn't pay the model load cost.
        if (enabled) viewModelScope.launch { aiTextScanner.warmup() }
        _capturedImageState.value?.let { rescan(it, useAi = enabled) }
    }

    private val _overlays = MutableStateFlow(emptyList<OverlayText>())
    val priceBoxes: StateFlow<List<OverlayText>> = _overlays.asStateFlow()

    private val _isProcessing = MutableStateFlow(false)
    val isProcessing: StateFlow<Boolean> = _isProcessing.asStateFlow()

    private val _capturedImageState = MutableStateFlow<Bitmap?>(null)
    val capturedImageState = _capturedImageState.asStateFlow()

    /** One-shot event: a capture was processed but no price tags were recognized. */
    private val _noPriceTagsFound = Channel<Unit>(Channel.BUFFERED)
    val noPriceTagsFound: Flow<Unit> = _noPriceTagsFound.receiveAsFlow()


    init {
        if (false) {
            viewModelScope.launch {
                try {
                    val status = generativeModel.checkStatus()
                    @Suppress("DEPRECATION")
                    val structuredOutput = generativeModel.isStructuredOutputFeatureAvailable()
                    val available = status == FeatureStatus.AVAILABLE && structuredOutput
                    _isAiAvailable.update { available }
                    if (!available) {
                        _isAiScannerEnabled.update { false }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error checking AI availability", e)
                    _isAiAvailable.update { false }
                    _isAiScannerEnabled.update { false }
                }
            }

        }

        viewModelScope.launch {
            sessionRepository.currencyDataState.collect { state ->
                if (state?.fromCurrencyData != null && state.toCurrencyData != null) {
                    _currencyConverterState.update {
                        CurrencyConverterState(
                            fromCurrency = CurrencyListItemData(
                                isoCode = state.fromCurrencyData.isoCode,
                                name = state.fromCurrencyData.name,
                                currencySymbol = state.fromCurrencyData.symbol,
                            ),
                            toCurrencyData = CurrencyListItemData(
                                isoCode = state.toCurrencyData.isoCode,
                                name = state.toCurrencyData.name,
                                currencySymbol = state.toCurrencyData.symbol
                            )
                        )
                    }
                    _capturedImageState.let {
                        _overlays.update { refreshData(it) }
                    }
                }
            }
        }
    }

    override fun onCleared() {
        mlKitTextScanner.close()
        aiTextScanner.close()
    }

    /** Re-runs recognition on the currently displayed image with the selected scanner. */
    private fun rescan(image: Bitmap, useAi: Boolean) {
        processingJob = viewModelScope.launch {
            _isProcessing.update { true }
            try {
                val scanner = if (useAi) aiTextScanner else mlKitTextScanner
                val result = recognize { scanner.recognizePrices(image) }
                // Ignore the result if the image was cleared or replaced while scanning.
                if (_capturedImageState.value !== image) return@launch
                publish(result)
            } catch (e: CancellationException) {
                // Cancelled: keep the current overlays and put the switch back to match them.
                _isAiScannerEnabled.update { !useAi }
                throw e
            } finally {
                _isProcessing.update { false }
            }
        }
    }

    /** The running capture or rescan, if any; see [cancelProcessing]. */
    private var processingJob: Job? = null

    /** Cancels the running capture or rescan (e.g. on system back). */
    fun cancelProcessing() {
        processingJob?.cancel()
    }


    fun swapCurrencies() {
        sessionRepository.swapCurrency()
    }

    fun clearCapturedImage() {
        _capturedImageState.update { null }
        _overlays.update { emptyList() }
    }

    fun setZoom(zoomRatio: Float) {
        camera.setZoom(zoomRatio)
    }

    /**
     * Captures one frame and recognizes its prices with the selected scanner (ML Kit reads it
     * twice, see [MLKitTextScanner]). The frame is displayed as soon as it has been decoded;
     * overlays appear once recognition finishes.
     */
    fun captureImage() {
        processingJob = viewModelScope.launch {
            try {
                val scanner = if (_isAiScannerEnabled.value) aiTextScanner else mlKitTextScanner

                _isProcessing.update { true }
                captureAndScan(scanner)

                if (_capturedImageState.value != null && _overlays.value.isEmpty()) {
                    _noPriceTagsFound.send(Unit)
                }

            } catch (e: CancellationException) {
                clearCapturedImage()
                throw e
            } finally {
                _isProcessing.update { false }
            }
        }
    }


    /**
     * Captures one frame, shows it, and publishes the prices [scanner] finds on it. The display
     * decode runs in parallel with recognition: the frame's JPEG is copied out first (a memcpy),
     * because the scanner closes the frame once it has decoded it.
     */
    private suspend fun captureAndScan(scanner: TextScanner) = coroutineScope {
        val image = try {
            camera.captureImage()
        } catch (e: ImageCaptureException) {
            Log.e(TAG, "Capture failed", e)
            null
        } ?: return@coroutineScope
        showForDisplay(image)
        publish(recognize { scanner.recognizePrices(image) })
    }

    /**
     * Decodes [image] for display off the main thread and publishes it when ready. Must be called
     * before the frame is handed to a scanner, which closes it.
     */
    private fun CoroutineScope.showForDisplay(image: ImageProxy) {
        val rotationDegrees = image.imageInfo.rotationDegrees
        val jpeg = image.jpegBytesOrNull()
        if (jpeg == null) {
            // Not JPEG (unusual for ImageCapture): decode now, while the frame is still open.
            _capturedImageState.value = image.toUprightBitmap()
            return
        }
        launch {
            val display = withContext(Dispatchers.Default) { decodeUpright(jpeg, rotationDegrees) }
            if (display == null) Log.e(TAG, "Could not decode the captured JPEG for display")
            _capturedImageState.value = display
        }
    }

    private fun ImageProxy.toUprightBitmap(): Bitmap = toBitmap().rotated(imageInfo.rotationDegrees)

    /** The frame's JPEG bytes, or null if it isn't a JPEG. Doesn't consume or close the frame. */
    private fun ImageProxy.jpegBytesOrNull(): ByteArray? {
        if (format != ImageFormat.JPEG) return null
        val buffer = planes[0].buffer.duplicate().apply { rewind() }
        return ByteArray(buffer.remaining()).also { buffer.get(it) }
    }

    /** Decodes a camera JPEG (not yet rotated, like [ImageProxy.toBitmap]) into an upright bitmap. */
    private fun decodeUpright(jpeg: ByteArray, rotationDegrees: Int): Bitmap? =
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)?.rotated(rotationDegrees)

    /** This bitmap rotated clockwise by [degrees]; the unrotated original is recycled. */
    private fun Bitmap.rotated(degrees: Int): Bitmap {
        if (degrees == 0) return this
        val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(this, 0, 0, width, height, matrix, true)
            .also { if (it !== this) recycle() }
    }

    fun refreshData(scannedTextData: List<OverlayText>): List<OverlayText> {
        val newTextData = mutableListOf<OverlayText>()
        scannedTextData.forEach {
            val converted = priceConverter.convertPrice(it.originalValue)
            // format() renders a non-positive amount as "null"; don't show those.
            if (converted <= BigDecimal.ZERO) return@forEach
            newTextData.add(
                it.copy(
                    replacementText = it.sign + converted.format(priceConverter.toIsoCode()),
                    // The source currency may have changed (e.g. swapped), so re-check.
                    possibleMisread = isPossibleYenSignMisread(it.originalValue, priceConverter.fromIsoCode())
                )
            )
        }
        return newTextData
    }

    private suspend fun recognize(block: suspend () -> List<ScannedTextData>): List<ScannedTextData> =
        try {
            block()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Error recognizing prices", e)
            emptyList()
        }

    /**
     * Shows [results] as the overlays for the current image. Results whose converted amount isn't
     * positive (a "0" read off the tag, or a missing rate) are dropped: format() renders them as
     * "null".
     */
    private fun publish(results: List<ScannedTextData>) {
        val fromIsoCode = priceConverter.fromIsoCode()
        val displayable = results.filter { priceConverter.convertPrice(it.originalValue) > BigDecimal.ZERO }
        _overlays.update { displayable.map { it.toOverlayText(fromIsoCode) } }
    }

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

    fun setOverlayHidden(id: String, hidden: Boolean) {
        _overlays.update { boxes ->
            boxes.map { if (it.id == id) it.copy(hidden = hidden) else it }
        }
    }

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
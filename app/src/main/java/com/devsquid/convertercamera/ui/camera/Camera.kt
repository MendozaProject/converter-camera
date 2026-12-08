package com.devsquid.convertercamera.ui.camera

import android.content.Context
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.core.CameraControl
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ExperimentalZeroShutterLag
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.lifecycle.awaitInstance
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@OptIn(ExperimentalGetImage::class, ExperimentalZeroShutterLag::class)
class Camera(private val executor: Executor) {

    private var imageCapture: ImageCapture? = null
    private var cameraControl: CameraControl? = null

    fun setZoom(zoomRatio: Float) {
        cameraControl?.setZoomRatio(zoomRatio)
    }

    suspend fun bindCamera(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView
    ) {
        val cameraProvider = ProcessCameraProvider.awaitInstance(context)
        val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
        // OCR needs a sharp frame quickly, not maximum image quality. Zero shutter lag returns a
        // frame already in the camera's ring buffer; elsewhere, minimize latency skips the
        // AE/AF convergence wait and multi-frame processing that MAXIMIZE_QUALITY does.
        val zslSupported = cameraProvider.getCameraInfo(cameraSelector).isZslSupported
        val imageCapture = ImageCapture.Builder()
            .setCaptureMode(
                if (zslSupported) ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
                else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
            )
            .setResolutionSelector(CAPTURE_RESOLUTION)
            .build()
        this.imageCapture = imageCapture
        val preview = Preview.Builder()
            .build()
            .also { it.surfaceProvider = previewView.surfaceProvider }
        cameraProvider.unbindAll()
        val camera = cameraProvider.bindToLifecycle(
            lifecycleOwner,
            cameraSelector,
            preview,
            imageCapture
        )
        this.cameraControl = camera.cameraControl
    }

    suspend fun captureImage(): ImageProxy? {
        if (imageCapture == null) return null
        return imageCapture!!.takePictureSuspend()
    }

    private suspend fun ImageCapture.takePictureSuspend(): ImageProxy =
        suspendCancellableCoroutine { cont ->
            takePicture(executor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(imageProxy: ImageProxy) {
                    if (cont.isActive) cont.resume(imageProxy)
                }

                override fun onError(exception: ImageCaptureException) {
                    if (cont.isActive) cont.resumeWithException(exception)
                }
            })
        }

    companion object {
        private const val TAG = "Camera"

        /**
         * ~3.3 MP 4:3 instead of the sensor's full 12-50+ MP: OCR only uses ~2000px, and this
         * still leaves detail for pinch-zoom, while cutting JPEG encode and decode time several
         * times over. Sizes are in the sensor's (landscape) orientation; the closest supported
         * size is used, preferring larger.
         */
        private val CAPTURE_RESOLUTION = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(2112, 1584),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()
    }
}
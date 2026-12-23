package com.quasslabs.kidlock

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.display.DisplayManager
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc

/**
 * Runs the front camera and reports every picture it can keep up with, together with the face in it.
 * All callbacks arrive on the main thread, and none after [stop].
 */
class FaceCamera(private val context: Context, private val listener: Listener) {
    interface Listener {
        /** [picture] is mirrored, the way people expect to see themselves. */
        fun onPicture(now: Long, picture: Bitmap, frame: FaceFrame?)

        /** The camera or the face models cannot be used now. */
        fun onUnavailable()
    }

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("face-camera").apply { start() }
    private val worker = Handler(thread.looper)
    @Volatile private var stopped = false

    // Only touched on the worker thread.
    private var camera: CameraDevice? = null
    private var reader: ImageReader? = null
    private var engine: FaceEngine? = null
    private var rotation = 0

    fun start() = worker.post {
        guarded {
            engine = FaceEngine.get(context) ?: return@guarded unavailable()
            open()
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        main.removeCallbacksAndMessages(null)
        worker.post {
            camera?.close()
            reader?.close()
            thread.quitSafely()
        }
    }

    @SuppressLint("MissingPermission") // a missing permission throws, which guarded() reports
    private fun open() {
        if (stopped) return
        val manager = context.getSystemService(CameraManager::class.java)
        val id = manager.cameraIdList.firstOrNull {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        } ?: return unavailable()
        val info = manager.getCameraCharacteristics(id)
        val screen = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation * 90
        rotation = ((info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + screen) % 360
        val size = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)?.minByOrNull { abs(it.width * it.height - WIDTH * HEIGHT) } ?: return unavailable()
        val images = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2).also { reader = it }
        images.setOnImageAvailableListener({ source ->
            // Only the newest picture: a slow tablet skips frames instead of falling behind.
            source.acquireLatestImage()?.use { image -> if (!stopped) guarded { process(image) } }
        }, worker)
        manager.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(device: CameraDevice) {
                camera = device
                if (stopped) device.close() else guarded { startStream(device, images) }
            }

            override fun onDisconnected(device: CameraDevice) {
                device.close()
                unavailable()
            }

            override fun onError(device: CameraDevice, error: Int) {
                Log.w(TAG, "Camera error $error")
                device.close()
                unavailable()
            }
        }, worker)
    }

    @Suppress("DEPRECATION") // the replacement needs API 28; this one works on every version
    private fun startStream(device: CameraDevice, images: ImageReader) {
        device.createCaptureSession(listOf(images.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) = guarded {
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(images.surface) }
                session.setRepeatingRequest(request.build(), null, worker)
            }

            override fun onConfigureFailed(session: CameraCaptureSession) = unavailable()
        }, worker)
    }

    private fun process(image: Image) {
        val yuv = Mat(image.height * 3 / 2, image.width, CvType.CV_8UC1)
        val picture = Mat()
        try {
            yuv.put(0, 0, nv21(image))
            Imgproc.cvtColor(yuv, picture, Imgproc.COLOR_YUV2BGR_NV21)
            when (rotation) {
                90 -> Core.rotate(picture, picture, Core.ROTATE_90_CLOCKWISE)
                180 -> Core.rotate(picture, picture, Core.ROTATE_180)
                270 -> Core.rotate(picture, picture, Core.ROTATE_90_COUNTERCLOCKWISE)
            }
            val now = SystemClock.elapsedRealtime()
            val frame = engine?.read(picture)
            Core.flip(picture, picture, 1)
            Imgproc.cvtColor(picture, picture, Imgproc.COLOR_BGR2RGBA)
            val bitmap = Bitmap.createBitmap(picture.cols(), picture.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(picture, bitmap)
            main.post { if (!stopped) listener.onPicture(now, bitmap, frame) }
        } finally {
            yuv.release()
            picture.release()
        }
    }

    /** Copies the picture out of the camera's buffers, which may have padding between rows and pixels. */
    private fun nv21(image: Image): ByteArray {
        val width = image.width
        val height = image.height
        val out = ByteArray(width * height * 3 / 2)
        val (y, u, v) = image.planes
        for (row in 0 until height) {
            y.buffer.position(row * y.rowStride)
            y.buffer.get(out, row * width, width)
        }
        var at = width * height
        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                out[at++] = v.buffer.get(row * v.rowStride + col * v.pixelStride)
                out[at++] = u.buffer.get(row * u.rowStride + col * u.pixelStride)
            }
        }
        return out
    }

    private fun unavailable() {
        main.post { if (!stopped) listener.onUnavailable() }
    }

    private fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) { // camera in use, switched off, or no permission
            Log.w(TAG, "Face camera stopped", e)
            unavailable()
        }
    }

    companion object {
        private const val TAG = "FaceCamera"
        private const val WIDTH = 640
        private const val HEIGHT = 480

        fun jpeg(picture: Bitmap): ByteArray =
            ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
    }
}

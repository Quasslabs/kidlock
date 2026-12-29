package com.quasslabs.kidlock

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.display.DisplayManager
import android.media.ImageReader
import android.os.Handler
import android.util.Log
import android.view.Display
import android.view.Surface
import java.io.File

/** Takes one photo with the front camera for the unlock log. A failure leaves the log entry without one. */
object UnlockCamera {
    private const val TAG = "UnlockCamera"

    /** Lets the exposure settle first, or a photo in a dark room comes out black. */
    private const val WARM_UP_MS = 1000L

    /** Gives up, so the camera is never held open. */
    private const val TIMEOUT_MS = 8000L
    private const val TARGET_WIDTH = 1280

    fun hasPermission(context: Context) =
        context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun hasFrontCamera(context: Context) = context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)

    /** Photos still to take. Only touched on the handler's thread, one camera session at a time. */
    private val waiting = ArrayDeque<File>()
    private var busy = false

    /** Call on [handler]'s thread. A photo asked for while another is being taken waits its turn. */
    fun capture(context: Context, target: File, handler: Handler) {
        waiting.addLast(target)
        if (!busy) next(context, handler)
    }

    private fun next(context: Context, handler: Handler) {
        busy = false
        val target = waiting.removeFirstOrNull() ?: return
        if (!hasPermission(context)) return next(context, handler)
        busy = true
        try {
            val rotation = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).rotation
            Shot(context.getSystemService(CameraManager::class.java), target, handler, rotation * 90) {
                handler.post { next(context, handler) }
            }.start()
        } catch (e: Exception) { // camera in use, disabled, or missing
            Log.w(TAG, "No photo", e)
            if (busy) handler.post { next(context, handler) }
        }
    }

    private class Shot(
        private val manager: CameraManager,
        private val target: File,
        private val handler: Handler,
        private val screenDegrees: Int,
        private val onDone: () -> Unit,
    ) {
        private var orientation = 0
        private var camera: CameraDevice? = null
        private var reader: ImageReader? = null
        private var texture: SurfaceTexture? = null
        private var preview: Surface? = null
        private var closed = false
        private val timeout = Runnable { close() }

        @SuppressLint("MissingPermission") // checked in capture()
        fun start() {
            val id = manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            } ?: return close()
            val info = manager.getCameraCharacteristics(id)
            val sizes = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(ImageFormat.JPEG) ?: return close()
            val size = sizes.filter { it.width <= TARGET_WIDTH }.maxByOrNull { it.width * it.height } ?: sizes.last()
            // A front camera faces the other way, so the screen's rotation adds to the sensor's.
            orientation = ((info.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0) + screenDegrees) % 360
            handler.postDelayed(timeout, TIMEOUT_MS)
            reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 1).apply {
                setOnImageAvailableListener({ source ->
                    source.acquireLatestImage()?.use { image ->
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining()).also { buffer.get(it) }
                        guarded { target.writeBytes(bytes) }
                    }
                    close()
                }, handler)
            }
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(device: CameraDevice) {
                        camera = device
                        if (closed) device.close() else guarded { startSession(device) }
                    }

                    override fun onDisconnected(device: CameraDevice) {
                        camera = device
                        close()
                    }

                    override fun onError(device: CameraDevice, error: Int) {
                        Log.w(TAG, "Camera error $error")
                        camera = device
                        close()
                    }
                }, handler)
            } catch (e: Exception) { // camera in use, disabled, or missing
                Log.w(TAG, "No photo", e)
                close()
            }
        }

        @Suppress("DEPRECATION") // the replacement needs API 28; this one works on every version
        private fun startSession(device: CameraDevice) {
            // Never drawn anywhere. The camera only adjusts its exposure while something receives frames.
            val offscreen = SurfaceTexture(0).apply { setDefaultBufferSize(640, 480) }
            texture = offscreen
            val previewSurface = Surface(offscreen).also { preview = it }
            val photoSurface = reader!!.surface
            device.createCaptureSession(listOf(previewSurface, photoSurface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) = guarded {
                    val warmUp = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(previewSurface) }
                    session.setRepeatingRequest(warmUp.build(), null, handler)
                    handler.postDelayed({
                        if (!closed) guarded {
                            val still = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                addTarget(photoSurface)
                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                set(CaptureRequest.JPEG_ORIENTATION, orientation)
                            }
                            session.capture(still.build(), null, handler)
                        }
                    }, WARM_UP_MS)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) = close()
            }, handler)
        }

        private fun guarded(action: () -> Unit) {
            try {
                action()
            } catch (e: Exception) {
                Log.w(TAG, "No photo", e)
                close()
            }
        }

        private fun close() {
            val first = !closed
            closed = true
            handler.removeCallbacks(timeout)
            camera?.close()
            reader?.close()
            preview?.release()
            texture?.release()
            if (first) onDone()
        }
    }
}

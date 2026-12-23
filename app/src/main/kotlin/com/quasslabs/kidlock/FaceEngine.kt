package com.quasslabs.kidlock

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.math.abs
import kotlin.math.hypot
import org.opencv.android.OpenCVLoader
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.objdetect.FaceDetectorYN
import org.opencv.objdetect.FaceRecognizerSF

/** The saved faces, in the app's private storage. */
object FaceStore {
    private const val TAG = "FaceStore"

    private fun file(context: Context) = AtomicFile(File(context.filesDir, "faces.tsv"))

    @Synchronized
    fun load(context: Context): List<SavedFace> = try {
        val file = file(context)
        if (file.baseFile.exists()) {
            file.openRead().use { it.readBytes().decodeToString() }.lines().mapNotNull { SavedFace.decode(it) }
        } else {
            emptyList()
        }
    } catch (e: IOException) {
        Log.e(TAG, "Saved faces not readable", e)
        emptyList()
    }

    /** Saves [faces] in place of what was there. Returns false when storage refused, for example because it is full. */
    @Synchronized
    fun save(context: Context, faces: List<SavedFace>): Boolean {
        val file = file(context)
        return try {
            val out = file.startWrite()
            try {
                out.write(faces.joinToString("\n") { it.encode() }.toByteArray())
                file.finishWrite(out)
            } catch (e: IOException) {
                file.failWrite(out)
                throw e
            }
            true
        } catch (e: IOException) {
            Log.e(TAG, "Faces not saved", e)
            false
        }
    }

    fun hasParent(context: Context) = load(context).any { it.role == FaceRole.PARENT }
}

/**
 * Finds the nearest face in a picture and turns it into the recognizer's numbers, entirely on the device,
 * with OpenCV's YuNet and SFace models. Slow to create; use from one background thread only.
 */
class FaceEngine private constructor(private val detector: FaceDetectorYN, private val recognizer: FaceRecognizerSF) {
    private var size = Size(0.0, 0.0)

    /**
     * The face in [bgr], an upright picture. Null when there is none that is clear and near enough, when a
     * second face is nearly as near, or when the head is tilted far to one side.
     */
    @Synchronized
    fun read(bgr: Mat): FaceFrame? {
        val faces = Mat()
        val aligned = Mat()
        val feature = Mat()
        try {
            if (bgr.size() != size) {
                size = bgr.size()
                detector.inputSize = size
            }
            detector.detect(bgr, faces)
            // Each row: x, y, width, height, right eye, left eye, nose, two mouth corners (x and y each), score.
            val row = (0 until faces.rows()).maxByOrNull { faces.get(it, 2)[0] } ?: return null
            val v = FloatArray(15).also { faces.get(row, 0, it) }
            if ((0 until faces.rows()).any { it != row && faces.get(it, 2)[0] > v[2] * SECOND_FACE }) return null
            val eyesX = v[6] - v[4]
            val eyesY = v[7] - v[5]
            val eyes = hypot(eyesX, eyesY)
            if (v[2] < MIN_FACE || eyes < 1f || abs(eyesY) > eyes * MAX_TILT) return null
            recognizer.alignCrop(bgr, faces.row(row), aligned)
            recognizer.feature(aligned, feature)
            val numbers = FloatArray(feature.total().toInt()).also { feature.get(0, 0, it) }
            val noseX = v[8] - (v[4] + v[6]) / 2
            val noseY = v[9] - (v[5] + v[7]) / 2
            val turn = (noseX * eyesX + noseY * eyesY) / (eyes * eyes)
            return FaceFrame(turn, v[0] + v[2] / 2, v[1] + v[3] / 2, v[2], numbers)
        } finally {
            faces.release()
            aligned.release()
            feature.release()
        }
    }

    companion object {
        private const val TAG = "FaceEngine"
        private const val DETECTOR = "face_detection_yunet_2023mar.onnx"
        private const val RECOGNIZER = "face_recognition_sface_2021dec.onnx"

        /** The recognizer works on 112 pixels; a smaller face gives unreliable numbers. */
        private const val MIN_FACE = 90f

        /** A second face at least this large, compared with the first, makes it unclear who is being checked. */
        private const val SECOND_FACE = 0.5f

        /** The sine of the steepest accepted tilt, about 25 degrees. */
        private const val MAX_TILT = 0.42f
        private var loaded: FaceEngine? = null

        /** Loads the models on first use, which takes a few seconds on a slow tablet. Null if that fails. */
        @Synchronized
        fun get(context: Context): FaceEngine? {
            loaded?.let { return it }
            return try {
                check(OpenCVLoader.initLocal()) { "OpenCV did not load" }
                val detector = FaceDetectorYN.create(model(context, DETECTOR), "", Size(320.0, 320.0), 0.8f, 0.3f, 50)
                FaceEngine(detector, FaceRecognizerSF.create(model(context, RECOGNIZER), "")).also { loaded = it }
            } catch (e: Exception) {
                Log.e(TAG, "Face check not available", e)
                null
            }
        }

        /** OpenCV needs a real file, so the model is copied out of the app once per version. */
        private fun model(context: Context, name: String): String {
            val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
            val folder = File(context.noBackupFilesDir, "models")
            val file = File(folder, "$version-$name")
            if (!file.exists()) {
                folder.mkdirs()
                folder.listFiles { old -> old.name.endsWith(name) || old.name.endsWith(".part") }?.forEach { it.delete() }
                val part = File(folder, "$name.part")
                context.assets.open(name).use { input -> FileOutputStream(part).use {
                    input.copyTo(it)
                    it.fd.sync() // or a power cut could leave a broken model under the final name
                } }
                if (!part.renameTo(file)) throw IOException("Could not unpack $name")
            }
            return file.path
        }
    }
}

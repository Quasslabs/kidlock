package com.quasslabs.kidlock

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import kotlin.math.abs

/** Shows the middle of a camera picture in an upright oval, so it is clear where the face goes. */
class OvalPicture(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()
    private val oval = RectF()

    var picture: Bitmap? = null
        set(value) {
            field = value
            paint.shader = value?.let { BitmapShader(it, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP) }
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val shown = picture ?: return
        val tall = minOf(height.toFloat(), width / SHAPE)
        val wide = tall * SHAPE
        oval.set((width - wide) / 2, (height - tall) / 2, (width + wide) / 2, (height + tall) / 2)
        val scale = maxOf(wide / shown.width, tall / shown.height)
        matrix.setScale(scale, scale)
        matrix.postTranslate((width - shown.width * scale) / 2, (height - shown.height * scale) / 2)
        paint.shader.setLocalMatrix(matrix)
        canvas.drawOval(oval, paint)
    }

    companion object {
        /** Width divided by height, about that of a face with some room around it. */
        private const val SHAPE = 0.78f

        /** Whether the middle of the face is in the part of a wide picture that the oval shows. */
        fun shows(picture: Bitmap, frame: FaceFrame) =
            abs(frame.x - picture.width / 2f) < picture.height * SHAPE / 2
    }
}

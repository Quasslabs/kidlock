package com.quasslabs.kidlock

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File

/** Rows of the unlock log: the photo, if there is one, then when and what. */
class UnlockLogAdapter(private val context: Context, private val entries: List<UnlockEntry>) : BaseAdapter() {
    override fun getCount() = entries.size
    override fun getItem(position: Int) = entries[position]
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val density = context.resources.displayMetrics.density
        val row = convertView as? LinearLayout ?: LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            val pad = (12 * density).toInt()
            setPadding(pad * 2, pad, pad * 2, pad)
            addView(ImageView(context), LinearLayout.LayoutParams((96 * density).toInt(), (72 * density).toInt()))
            addView(TextView(context).apply { setPadding(pad, 0, 0, 0) })
        }
        val entry = entries[position]
        val photo = photo(context, entry, full = false)
        (row.getChildAt(0) as ImageView).setImageBitmap(photo)
        val missing = if (entry.photo.isNotEmpty() && photo == null) "Photo not taken" else ""
        val time = Bedtime.dateTimeText(context, entry.time)
        (row.getChildAt(1) as TextView).text = listOf(time, entry.what, entry.how, missing).filter { it.isNotEmpty() }.joinToString("\n")
        return row
    }

    companion object {
        /** The entry's photo, or null when there is none or it cannot be read. */
        fun photo(context: Context, entry: UnlockEntry, full: Boolean): Bitmap? {
            val file = File(UnlockLog.folder(context), entry.photo)
            if (entry.photo.isEmpty() || !file.isFile) return null
            val sample = if (full) 1 else 8
            return runCatching {
                // ImageDecoder turns the photo the right way up; BitmapFactory ignores the camera's rotation mark.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, _, _ -> decoder.setTargetSampleSize(sample) }
                } else {
                    BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                }
            }.getOrNull()
        }
    }
}

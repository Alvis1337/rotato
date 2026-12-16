package com.chrisalvis.rotato.data

import android.content.Context
import android.graphics.PointF
import java.io.File

/**
 * Focus points people set by hand for Library images, as fractions of the image's width and
 * height, by file name. A saved point replaces smart crop's guess for that image on every
 * screen: home, lock, folded and unfolded.
 */
object FocusPoints {
    private const val PREFS = "focus_points"

    private fun sp(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun get(context: Context, file: File): PointF? = get(context, file.name)

    fun get(context: Context, fileName: String): PointF? {
        val raw = sp(context).getString(fileName, null) ?: return null
        val parts = raw.split(',')
        val x = parts.getOrNull(0)?.toFloatOrNull() ?: return null
        val y = parts.getOrNull(1)?.toFloatOrNull() ?: return null
        return PointF(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
    }

    fun set(context: Context, file: File, point: PointF?) {
        sp(context).edit().apply {
            if (point == null) remove(file.name)
            else putString(file.name, "%.4f,%.4f".format(java.util.Locale.US, point.x.coerceIn(0f, 1f), point.y.coerceIn(0f, 1f)))
        }.apply()
    }
}

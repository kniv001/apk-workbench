package io.github.kniv001.apkworkbench.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import androidx.core.graphics.PathParser
import androidx.core.graphics.createBitmap
import io.github.kniv001.apkworkbench.core.resources.*

/** R0: a bounded raster, literal color or simple filled path layer, never a target drawable class. */
internal fun TraceImage.bitmap(): Bitmap? = try {
    when {
        bytes != null -> {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            valid(options.outMimeType in setOf("image/png", "image/jpeg", "image/webp"))
            valid(options.outWidth in 1..4096 && options.outHeight in 1..4096)
            options.inJustDecodeBounds = false
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize.coerceAtLeast(1) > 256) {
                options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        }
        color != null -> createBitmap(64, 64).apply { eraseColor(color) }
        vector != null -> drawVector(vector)
        else -> null
    }
} catch (_: Exception) {
    null
}

private fun drawVector(root: XmlNode): Bitmap {
    val width = root.attr("viewportWidth")?.label?.toFloatOrNull() ?: throw DecodeFailure(Gap.UNSUPPORTED)
    val height = root.attr("viewportHeight")?.label?.toFloatOrNull() ?: throw DecodeFailure(Gap.UNSUPPORTED)
    valid(width in 0.01f..8192f && height in 0.01f..8192f && root.children.size in 1..64)
    valid(root.attr("tint") == null)
    val image = createBitmap(192, 192)
    val canvas = Canvas(image)
    val scale = 192f / maxOf(width, height)
    canvas.translate((192f - width * scale) / 2f, (192f - height * scale) / 2f)
    canvas.scale(scale, scale)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var budget = 16384
    for (node in root.children) {
        valid(node.name == "path" && node.attr("strokeColor") == null && node.children.isEmpty())
        val data = node.attr("pathData")?.text ?: throw DecodeFailure(Gap.UNSUPPORTED)
        budget -= data.length
        valid(budget >= 0 && data.all { it in "0123456789.,+- \t\r\nMmLlHhVvCcSsQqTtZz" })
        val fill = node.attr("fillColor") ?: throw DecodeFailure(Gap.UNSUPPORTED)
        valid(fill.type in 28..31)
        paint.color = fill.data
        node.attr("fillAlpha")?.label?.toFloatOrNull()?.let { paint.alpha = (paint.alpha * it.coerceIn(0f, 1f)).toInt() }
        val path = PathParser.createPathFromPathData(data)
        if (node.attr("fillType")?.data == 1) path.fillType = Path.FillType.EVEN_ODD
        canvas.drawPath(path, paint)
    }
    return image
}

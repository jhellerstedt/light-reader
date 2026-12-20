package com.yarosz.reader

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import java.io.Closeable
import java.io.File
import java.util.zip.ZipFile
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "Reader"

/** A picture decoded at one width, and whether it is line art ([isLineArt]). */
class DecodedImage(val bitmap: ImageBitmap, val lineArt: Boolean)

/** How many decoded pictures are kept: a Page's, the ones either side, and the full-screen one, at a few MB each. */
private const val MAX_DECODED = 8

/** The side, in pixels, of the sample [isLineArt] judges a picture by. */
private const val LINE_ART_SAMPLE = 64

/**
 * The pictures of the Book in [file], decoded on [io] as they are asked for and kept a few at a time
 * ([MAX_DECODED]). [get] is read while drawing: it answers null until a picture is in, then the draw that asked
 * runs again, as the map it reads is Compose state. Call [get] and [close] on the main thread.
 */
class BookImages(private val file: File, private val scope: CoroutineScope, private val io: CoroutineDispatcher) : Closeable {
    private data class Key(val path: String, val width: Int)

    private val decoded = mutableStateMapOf<Key, DecodedImage>()
    private val order = ArrayDeque<Key>()
    private val asked = HashSet<Key>()
    private var zip: ZipFile? = null
    private var closed = false

    /** [image] decoded [width] pixels wide, null until it is; one that can't be decoded stays null. */
    fun get(image: BookImage, width: Int): DecodedImage? {
        val key = Key(image.path, width.coerceAtLeast(1))
        decoded[key]?.let { return it }
        if (closed || !asked.add(key)) return null
        scope.launch {
            val result = withContext(io) { runCatching { decode(image, key.width) }.getOrNull() }
            if (result == null) {
                Log.w(TAG, "image: couldn't decode ${image.path.substringAfterLast('/')}")
                return@launch
            }
            if (closed) return@launch
            decoded[key] = result
            order.addLast(key)
            while (order.size > MAX_DECODED) order.removeFirst().let { decoded.remove(it); asked.remove(it) }
        }
        return null
    }

    private fun decode(image: BookImage, width: Int): DecodedImage? {
        val zip = synchronized(this) { if (closed) return null else zip ?: ZipFile(file).also { zip = it } }
        val entry = zip.getEntry(image.path)?.takeIf { it.size <= MAX_IMAGE_BYTES } ?: return null
        val height = (image.height.toLong() * width / image.width).toInt().coerceAtLeast(1)
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(image.width, width)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val sized = if (raw.width == width) raw else Bitmap.createScaledBitmap(raw, width, height, true).also { if (it !== raw) raw.recycle() }
        val sample = Bitmap.createScaledBitmap(sized, LINE_ART_SAMPLE, (LINE_ART_SAMPLE * height / width).coerceIn(1, 4 * LINE_ART_SAMPLE), true)
        val pixels = IntArray(sample.width * sample.height).also { sample.getPixels(it, 0, sample.width, 0, 0, sample.width, sample.height) }
        if (sample !== sized) sample.recycle()
        return DecodedImage(sized.asImageBitmap(), isLineArt(IntArray(pixels.size) { lumaOf(pixels[it]) }))
    }

    override fun close() {
        closed = true
        decoded.clear()
        synchronized(this) { zip?.close() }
    }
}

/** The largest power of two to decode a picture [width] wide by, keeping it at least [target] wide. */
internal fun sampleSize(width: Int, target: Int): Int {
    var sample = 1
    while (width / (sample * 2) >= target) sample *= 2
    return sample
}

/** Draws [decoded] in [left], [top], [width] × [height], toned as DESIGN.md "What a Book shows" says for a [dark] theme. */
fun DrawScope.drawBookImage(decoded: DecodedImage, left: Float, top: Float, width: Float, height: Float, dark: Boolean) {
    drawImage(
        image = decoded.bitmap,
        dstOffset = IntOffset(left.roundToInt(), top.roundToInt()),
        dstSize = IntSize(width.roundToInt(), height.roundToInt()),
        colorFilter = ColorFilter.colorMatrix(ColorMatrix(toneMatrix(decoded.lineArt, dark))),
    )
}

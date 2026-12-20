package com.yarosz.reader

import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import kotlin.math.roundToInt

/** The largest picture file read: a scan of a plate runs to a few MB, so this bounds a hostile one, not a real one. */
const val MAX_IMAGE_BYTES = 32L * 1024 * 1024

/** The most pixels a picture may have; a bigger one, or one whose header says so, is no picture. */
const val MAX_IMAGE_PIXELS = 50_000_000L

/** How far into a JPEG its size is looked for: past any EXIF or colour profile, never the whole file. */
private const val MAX_HEADER_BYTES = 1L * 1024 * 1024

/**
 * A picture's width and height in pixels, from its header: PNG, GIF, JPEG or WebP. Null for anything else, or a
 * size of zero or past [MAX_IMAGE_PIXELS].
 */
fun readImageSize(input: InputStream): Pair<Int, Int>? {
    val data = DataInputStream(LimitedStream(input, MAX_HEADER_BYTES))
    val head = ByteArray(12)
    try {
        data.readFully(head, 0, 4)
        val size = when {
            head.startsWith(0x89, 'P'.code, 'N'.code, 'G'.code) -> {
                data.readFully(head, 4, 8) // rest of the signature, the IHDR length
                data.skipFully(4) // "IHDR"
                data.readInt() to data.readInt()
            }
            head.startsWith('G'.code, 'I'.code, 'F'.code, '8'.code) -> {
                data.readFully(head, 4, 2)
                littleShort(data) to littleShort(data)
            }
            head.startsWith(0xFF, 0xD8) -> jpegSize(data, head[2].toInt() and 0xFF, head[3].toInt() and 0xFF)
            head.startsWith('R'.code, 'I'.code, 'F'.code, 'F'.code) -> webpSize(data)
            else -> null
        } ?: return null
        val (w, h) = size
        return size.takeIf { w > 0 && h > 0 && w.toLong() * h <= MAX_IMAGE_PIXELS }
    } catch (e: EOFException) {
        return null
    }
}

private fun ByteArray.startsWith(vararg bytes: Int) = bytes.indices.all { (this[it].toInt() and 0xFF) == bytes[it] }

private fun littleShort(data: DataInputStream) = data.readUnsignedByte() or (data.readUnsignedByte() shl 8)

/** A JPEG's size from its first start-of-frame marker; [first] and [second] are the two bytes after its SOI. */
private fun jpegSize(data: DataInputStream, first: Int, second: Int): Pair<Int, Int>? {
    var prefix = first
    var marker = second
    while (true) {
        if (prefix != 0xFF) return null
        while (marker == 0xFF) marker = data.readUnsignedByte()
        if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) {
            prefix = data.readUnsignedByte()
            marker = data.readUnsignedByte()
            continue
        }
        if (marker == 0xD9 || marker == 0xDA) return null
        val length = data.readUnsignedShort()
        if (length < 2) return null
        if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
            data.readUnsignedByte() // precision
            val height = data.readUnsignedShort()
            val width = data.readUnsignedShort()
            return width to height
        }
        data.skipFully(length - 2)
        prefix = data.readUnsignedByte()
        marker = data.readUnsignedByte()
    }
}

/** A WebP's size from its first chunk, lossy (`VP8 `), lossless (`VP8L`) or extended (`VP8X`). */
private fun webpSize(data: DataInputStream): Pair<Int, Int>? {
    val header = ByteArray(8)
    data.readFully(header) // file size, "WEBP"
    if (String(header, 4, 4, Charsets.US_ASCII) != "WEBP") return null
    val chunk = ByteArray(4).also(data::readFully).toString(Charsets.US_ASCII)
    data.skipFully(4) // chunk size
    return when (chunk) {
        "VP8 " -> {
            data.skipFully(6) // frame tag, start code
            (littleShort(data) and 0x3FFF) to (littleShort(data) and 0x3FFF)
        }
        "VP8L" -> {
            if (data.readUnsignedByte() != 0x2F) return null
            val bits = data.readUnsignedByte() or (data.readUnsignedByte() shl 8) or (data.readUnsignedByte() shl 16) or (data.readUnsignedByte() shl 24)
            ((bits and 0x3FFF) + 1) to (((bits shr 14) and 0x3FFF) + 1)
        }
        "VP8X" -> {
            data.skipFully(4) // flags, reserved
            fun threeBytes() = data.readUnsignedByte() or (data.readUnsignedByte() shl 8) or (data.readUnsignedByte() shl 16)
            (threeBytes() + 1) to (threeBytes() + 1)
        }
        else -> null
    }
}

private fun DataInputStream.skipFully(n: Int) {
    var left = n
    while (left > 0) {
        val skipped = skipBytes(left)
        if (skipped <= 0) {
            if (read() < 0) throw EOFException()
            left--
        } else {
            left -= skipped
        }
    }
}

/** Reads at most [limit] bytes of [inner], then ends, as a cut file does. */
private class LimitedStream(private val inner: InputStream, private var limit: Long) : InputStream() {
    override fun read(): Int = if (limit <= 0) -1 else inner.read().also { if (it >= 0) limit-- }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (limit <= 0) return -1
        val n = inner.read(b, off, minOf(len.toLong(), limit).toInt())
        if (n > 0) limit -= n
        return n
    }
}

/**
 * The size, in whole pixels, a picture of [width] × [height] is drawn at on a Page (DESIGN.md "What a Book shows"):
 * the column's [columnWidth] at most, never past [maxScale] times its own pixels (the screen's density, so a small
 * ornament isn't blown up past how a browser shows it), and no taller than [pageHeight], so it fits one Page.
 */
fun pageImageSize(width: Int, height: Int, columnWidth: Int, pageHeight: Int, maxScale: Float): Pair<Int, Int> {
    var scale = minOf(columnWidth.toFloat() / width, maxScale)
    if (height * scale > pageHeight) scale = pageHeight.toFloat() / height
    return maxOf((width * scale).roundToInt(), 1) to maxOf((height * scale).roundToInt(), 1)
}

/**
 * Whether a picture whose pixels have the luma values [luma] (0–255) is line art: mostly paper, at least 60% of
 * it light, with at most 30% mid-tones. A drawing or engraving on white is; a photograph or a dark plate isn't.
 */
fun isLineArt(luma: IntArray): Boolean {
    if (luma.isEmpty()) return false
    var light = 0
    var dark = 0
    for (value in luma) {
        if (value >= LIGHT_LUMA) light++ else if (value < DARK_LUMA) dark++
    }
    val mid = luma.size - light - dark
    return light >= 0.6 * luma.size && mid <= 0.3 * luma.size
}

private const val LIGHT_LUMA = 0xC8
private const val DARK_LUMA = 0x50

/** The luma (0–255) of an ARGB pixel, Rec. 601 weights. */
fun lumaOf(argb: Int): Int = (299 * ((argb shr 16) and 0xFF) + 587 * ((argb shr 8) and 0xFF) + 114 * (argb and 0xFF)) / 1000

/**
 * The colour matrix a picture is drawn through (DESIGN.md "What a Book shows"): greyscale, and for line art in
 * the dark theme inverted, its paper lifted to white first so it inverts to the background's black. Row-major
 * 4 × 5, as Android's ColorMatrix takes it.
 */
fun toneMatrix(lineArt: Boolean, dark: Boolean): FloatArray {
    val (r, g, b) = Triple(0.299f, 0.587f, 0.114f)
    if (!(lineArt && dark)) {
        return floatArrayOf(
            r, g, b, 0f, 0f,
            r, g, b, 0f, 0f,
            r, g, b, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )
    }
    val k = PAPER_LIFT
    return floatArrayOf(
        -k * r, -k * g, -k * b, 0f, 255f,
        -k * r, -k * g, -k * b, 0f, 255f,
        -k * r, -k * g, -k * b, 0f, 255f,
        0f, 0f, 0f, 1f, 0f,
    )
}

/** How much line art's greys are scaled up before inverting, so a scan's off-white paper (luma ~0xDE) reaches white. */
private const val PAPER_LIFT = 1.15f

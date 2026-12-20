package com.yarosz.reader

import androidx.compose.ui.geometry.Rect
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A PNG header of [w] × [h], enough for [readImageSize]. */
internal fun png(w: Int, h: Int): ByteArray = bytes(0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 'I', 'H', 'D', 'R') +
    int32(w) + int32(h) + bytes(8, 2, 0, 0, 0)

private fun gif(w: Int, h: Int) = "GIF89a".toByteArray() + bytes(w and 0xFF, w shr 8, h and 0xFF, h shr 8, 0, 0, 0)

/** A JPEG with an APP0 and a DQT segment before its baseline start of frame. */
private fun jpeg(w: Int, h: Int, sof: Int = 0xC0) = bytes(0xFF, 0xD8, 0xFF, 0xE0, 0, 16) + ByteArray(14) +
    bytes(0xFF, 0xDB, 0, 4, 0, 0, 0xFF, sof, 0, 17, 8, h shr 8, h and 0xFF, w shr 8, w and 0xFF, 3) + ByteArray(9)

private fun riff(chunk: String, payload: ByteArray) = "RIFF".toByteArray() + int32le(4 + 8 + payload.size) + "WEBP".toByteArray() +
    chunk.toByteArray() + int32le(payload.size) + payload

private fun bytes(vararg values: Any) = ByteArray(values.size) { i -> values[i].let { if (it is Char) it.code.toByte() else (it as Int).toByte() } }
private fun int32(v: Int) = bytes(v ushr 24, (v shr 16) and 0xFF, (v shr 8) and 0xFF, v and 0xFF)
private fun int32le(v: Int) = bytes(v and 0xFF, (v shr 8) and 0xFF, (v shr 16) and 0xFF, v ushr 24)

/** A zip of text and binary entries, for EPUBs that carry pictures. */
internal fun zipOf(files: Map<String, Any>): ByteArray = ByteArrayOutputStream().also { out ->
    ZipOutputStream(out).use { zip ->
        files.forEach { (name, content) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(if (content is ByteArray) content else (content as String).toByteArray())
            zip.closeEntry()
        }
    }
}.toByteArray()

class ImagesTest {
    private fun size(data: ByteArray) = readImageSize(data.inputStream())

    @Test
    fun `a picture's size comes from its header, whatever its format`() {
        assertEquals(1200 to 1165, size(png(1200, 1165)))
        assertEquals(640 to 480, size(gif(640, 480)))
        assertEquals(967 to 1200, size(jpeg(967, 1200)))
        assertEquals(300 to 200, size(jpeg(300, 200, sof = 0xC2)))
        val vp8 = bytes(0, 0, 0, 0x9D, 0x01, 0x2A, 0x20, 0x03, 0x58, 0x02)
        assertEquals(800 to 600, size(riff("VP8 ", vp8)))
        val bits = (800 - 1) or ((600 - 1) shl 14)
        assertEquals(800 to 600, size(riff("VP8L", bytes(0x2F) + int32le(bits))))
        assertEquals(4000 to 3000, size(riff("VP8X", bytes(0, 0, 0, 0, 3999 and 0xFF, (3999 shr 8) and 0xFF, 0, 2999 and 0xFF, (2999 shr 8) and 0xFF, 0))))
    }

    @Test
    fun `anything else, a cut header, an empty picture or a huge one has no size`() {
        assertNull(size("<svg/>".toByteArray()))
        assertNull(size(png(1200, 1165).copyOf(18)))
        assertNull(size(jpeg(100, 100).copyOf(30)))
        assertNull(size(png(0, 10)))
        assertNull(size(png(100_000, 100_000)))
        assertNull(size(ByteArray(0)))
        assertNull(size(bytes(0xFF, 0xD8, 0xFF, 0xDA, 0, 2)))
    }

    @Test
    fun `a picture fills the column at most, never past the density, and fits one Page`() {
        forAll(2_000) { rnd ->
            val w = rnd.nextInt(1, 5_000)
            val h = rnd.nextInt(1, 5_000)
            val column = rnd.nextInt(200, 1_100)
            val page = rnd.nextInt(200, 1_300)
            val scale = rnd.nextDouble(1.0, 3.5).toFloat()
            val (dw, dh) = pageImageSize(w, h, column, page, scale)
            assertTrue(dw <= column && dh <= page, "$w×$h in $column×$page gave $dw×$dh")
            assertTrue(dw <= (w * scale).roundToInt() + 1, "$w×$h at $scale gave $dw")
            assertTrue(dw >= 1 && dh >= 1)
            val bound = minOf(column.toFloat() / w, scale, page.toFloat() / h)
            assertTrue(dw >= (w * bound).roundToInt() - 1, "$w×$h is no smaller than it must be: $dw")
        }
        assertEquals(1000 to 971, pageImageSize(1200, 1165, 1000, 1100, 3f))
        assertEquals(300 to 258, pageImageSize(100, 86, 1000, 1100, 3f))
        assertEquals(704 to 1100, pageImageSize(1200, 1875, 1000, 1100, 3f))
    }

    @Test
    fun `line art is mostly light with few mid-tones, and a photograph or a dark plate isn't`() {
        fun luma(light: Int, mid: Int, dark: Int) = IntArray(light) { 0xF0 } + IntArray(mid) { 0x90 } + IntArray(dark) { 0x10 }
        assertTrue(isLineArt(luma(80, 17, 3)))
        assertTrue(isLineArt(luma(90, 9, 1)))
        assertFalse(isLineArt(luma(5, 56, 40)))
        assertFalse(isLineArt(luma(55, 45, 0)))
        assertFalse(isLineArt(luma(65, 31, 4)))
        assertFalse(isLineArt(IntArray(0)))
        assertEquals(0xFF, lumaOf(0xFFFFFFFF.toInt()))
        assertEquals(0, lumaOf(0xFF000000.toInt()))
    }

    @Test
    fun `pictures are greyscale, and line art in the dark theme inverts with its paper lifted to black`() {
        fun apply(m: FloatArray, r: Int, g: Int, b: Int) = (0 until 3).map { row ->
            (m[row * 5] * r + m[row * 5 + 1] * g + m[row * 5 + 2] * b + m[row * 5 + 4]).coerceIn(0f, 255f).roundToInt()
        }
        val grey = toneMatrix(lineArt = true, dark = false)
        apply(grey, 200, 30, 90).let { assertTrue(it.distinct().size == 1, "grey: $it") }
        assertEquals(listOf(255, 255, 255), apply(grey, 255, 255, 255))
        assertEquals(toneMatrix(lineArt = false, dark = true).toList(), grey.toList())
        val inverted = toneMatrix(lineArt = true, dark = true)
        assertEquals(listOf(0, 0, 0), apply(inverted, 0xDE, 0xDE, 0xDE))
        assertEquals(listOf(255, 255, 255), apply(inverted, 0, 0, 0))
    }

    @Test
    fun `a picture is decoded at the largest power-of-two step that keeps it as wide as asked`() {
        assertEquals(1, sampleSize(1200, 1000))
        assertEquals(2, sampleSize(2400, 1000))
        assertEquals(4, sampleSize(5000, 1000))
        assertEquals(1, sampleSize(100, 1000))
    }

    @Test
    fun `a drop cap's alt is a letter or two, nothing longer`() {
        assertTrue(isDropCap("T"))
        assertTrue(isDropCap("“I"))
        assertFalse(isDropCap("“"))
        assertFalse(isDropCap("Mr. Collins"))
        assertFalse(isDropCap("Fig"))
    }

    @Test
    fun `a tap opens an Image only in the centre zone, never in the strips at the Page's top and bottom`() {
        val page = 1000f
        assertEquals(
            Rect(300f, 150f, 550f, 850f),
            imageTapArea(Rect(0f, 0f, 1000f, 1000f), 300f, 550f, page),
        )
        assertEquals(
            Rect(300f, 400f, 550f, 600f),
            imageTapArea(Rect(0f, 400f, 1000f, 600f), 300f, 550f, page),
        )
        assertNull(imageTapArea(Rect(0f, 860f, 1000f, 1000f), 300f, 550f, page))
        assertNull(imageTapArea(Rect(600f, 200f, 900f, 600f), 300f, 550f, page))
    }

    @Test
    fun `a Page never splits a picture's line, however tall, and never runs past the Page`() {
        forAll(1_000) { rnd ->
            val pageHeight = randomPageHeight(rnd)
            var y = 0f
            var start = 0
            val lines = List(rnd.nextInt(1, 200)) {
                val picture = rnd.nextDouble() < 0.15
                val height = if (picture) rnd.nextInt(1, pageHeight.toInt() + 1).toFloat() else 30f
                LineMetrics(start, y, y + height, endsAtBreak = true, heading = picture && rnd.nextBoolean()).also {
                    y += height
                    start += if (picture) 2 else 40
                }
            }
            val pages = pack(listOf(wholeWindow(start)), listOf(lines), -1, pageHeight).pages
            assertEquals(lines.size, lineRanges(lines, pages).sumOf { it.count() })
            assertEquals(lines.map { it.start }.first(), pages.first().start)
            pages.zipWithNext().forEach { (a, b) -> assertEquals(a.end, b.start) }
            pages.forEach { assertTrue(it.height <= pageHeight + 0.01f, "page ${it.height} > $pageHeight") }
        }
    }
}

class ImageParseTest {
    private val dir: File = Files.createTempDirectory("images").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private val pictures = mapOf(
        "OEBPS/images/plate.png" to png(1200, 955),
        "OEBPS/images/head.jpg" to jpeg(1200, 1165),
        "OEBPS/images/t.png" to png(100, 86),
        "OEBPS/images/cover.jpg" to jpeg(1482, 2304),
        "OEBPS/images/broken.png" to "not a png",
        "OEBPS/images/art.svg" to "<svg xmlns=\"http://www.w3.org/2000/svg\"/>",
    )

    /** An EPUB of [bodies] carrying [pictures], all in its manifest but the unlisted one; the cover marked `cover-image`. */
    private fun open(vararg bodies: String, ncx: String? = null): OpenBook {
        val files = tocEpubFiles(bodies.toList(), ncx = ncx).toMutableMap<String, Any>()
        val items = """<item id="plate" href="images/plate.png" media-type="image/png"/>""" +
            """<item id="head" href="images/head.jpg" media-type="image/jpeg"/>""" +
            """<item id="t" href="images/t.png" media-type="image/png"/>""" +
            """<item id="cover" href="images/cover.jpg" media-type="image/jpeg" properties="cover-image"/>""" +
            """<item id="broken" href="images/broken.png" media-type="image/png"/>""" +
            """<item id="art" href="images/art.svg" media-type="image/svg+xml"/>"""
        files["OEBPS/content.opf"] = (files.getValue("OEBPS/content.opf") as String).replace("</manifest>", "$items</manifest>")
        files += pictures
        files["OEBPS/images/unlisted.png"] = png(10, 10)
        return parseEpub(File(dir, "b.epub").apply { writeBytes(zipOf(files)) })
    }

    private fun plate(alt: String? = null) = BookImage("OEBPS/images/plate.png", 1200, 955, alt)

    @Test
    fun `a picture standing alone is an Image block, its caption after it as before`() {
        val blocks = open(
            "<p>Before.</p><div class=\"figcenter\"><img alt=\"\" src=\"../images/plate.png\"/>" +
                "<div class=\"caption\"><p>“they entered the breakfast room”</p></div></div><p>After.</p>"
        ).spineItems.single().blocks
        assertEquals(
            listOf(
                Block(BlockKind.Paragraph, "Before."),
                Block(BlockKind.Image, IMAGE_TEXT, image = plate()),
                Block(BlockKind.Paragraph, "“they entered the breakfast room”"),
                Block(BlockKind.Paragraph, "After."),
            ),
            blocks,
        )
    }

    @Test
    fun `a headpiece in a heading comes before it, kept with it, and its Chapter starts at the picture`() {
        val book = open(
            "<p>The end of one.</p><h2><a id=\"CHAPTER_II\"/><img alt=\"\" src=\"../images/head.jpg\"/><br/><br/>CHAPTER II.</h2><p>Text.</p>",
            ncx = ncx(navPoint("Title", "text/c0.xhtml"), navPoint("Chapter II", "text/c0.xhtml#CHAPTER_II")),
        )
        val item = book.spineItems.single()
        assertEquals(
            listOf(
                Block(BlockKind.Paragraph, "The end of one."),
                Block(BlockKind.Image, IMAGE_TEXT, headingCaption = true, image = BookImage("OEBPS/images/head.jpg", 1200, 1165)),
                Block(BlockKind.Heading, "CHAPTER II."),
                Block(BlockKind.Paragraph, "Text."),
            ),
            item.blocks,
        )
        assertEquals(SpinePoint(0, item.blockStarts[1]), book.chapters.single { it.title == "Chapter II" }.start)
        assertTrue(item.keepsWithNext(item.blockStarts[1]))
    }

    @Test
    fun `a drop cap reads as its letter, and an alt in running text as its words`() {
        val blocks = open(
            "<p class=\"nind\"><span class=\"letra\">\n<img alt=\"T\" src=\"../images/t.png\"/></span>HE discussion was over.</p>" +
                "<p>A star <img alt=\"(a star)\" src=\"../images/plate.png\"/> shone.</p>" +
                "<div><img alt=\"I\" src=\"../images/t.png\"/>t was loose.</div>"
        ).spineItems.single().blocks
        assertEquals(listOf("THE discussion was over.", "A star (a star) shone.", "It was loose."), blocks.map { it.text })
        assertTrue(blocks.none { it.kind == BlockKind.Image })
    }

    @Test
    fun `a picture opening a paragraph keeps its alt text for a screen reader`() {
        val blocks = open("<p class=\"center\"><img alt=\"Mr. Collins\" src=\"../images/plate.png\"/></p>").spineItems.single().blocks
        assertEquals(listOf(Block(BlockKind.Image, IMAGE_TEXT, image = plate("Mr. Collins"))), blocks)
    }

    @Test
    fun `the cover, a picture that can't be read, one not in the manifest and an SVG show only their alt text`() {
        val blocks = open(
            "<div><img alt=\"\" src=\"../images/cover.jpg\"/></div><div><img alt=\"Cover\" src=\"../images/cover.jpg\"/></div>" +
                "<div><img alt=\"\" src=\"../images/broken.png\"/><img alt=\"\" src=\"../images/unlisted.png\"/>" +
                "<img alt=\"\" src=\"../images/art.svg\"/><img alt=\"\" src=\"../images/missing.png\"/></div><p>Text.</p>"
        ).spineItems.single().blocks
        assertEquals(listOf(Block(BlockKind.Caption, "Cover"), Block(BlockKind.Paragraph, "Text.")), blocks)
    }

    @Test
    fun `a Spine item of only a picture is kept`() {
        val book = open("<p>One.</p>", "<div><img alt=\"\" src=\"../images/plate.png\"/></div>", "<p>Two.</p>")
        assertEquals(3, book.spineItems.size)
        assertEquals(listOf(Block(BlockKind.Image, IMAGE_TEXT, image = plate())), book.spineItems[1].blocks)
    }

    @Test
    fun `a picture is no word, and the text sent to OPDShelf passes over it`() {
        val book = open("<p>One two.</p><div><img alt=\"\" src=\"../images/plate.png\"/></div><p>Three four.</p>")
        val item = book.spineItems.single()
        assertEquals(4, WordIndex(book.spineItems).between(SpinePoint(0, 0), SpinePoint(0, item.text.length)))
        val sent = book.syncedPosition(SpinePoint(0, item.text.indexOf("Three")), listOf("c0"), 0)
        assertEquals("One two. ", sent.before)
        assertFalse(IMAGE_CHAR in sent.before || IMAGE_CHAR in sent.after)
        assertEquals(SpinePoint(0, item.text.indexOf("Three")), book.pointOf(sent, listOf("c0")))
    }
}

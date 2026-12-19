package com.yarosz.reader

import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PositionSyncTest {
    private val dir: File = Files.createTempDirectory("sync").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun book(vararg items: List<String>) = OpenBook(
        "urn:uuid:sync", "Sync",
        items.mapIndexed { i, blocks -> SpineItem("c$i", blocks.map { Block(BlockKind.Paragraph, it) }) },
    )

    @Test
    fun `the partial MD5 reads 1 KiB at 0 and at 1024 shl 2i, as KOReader and OPDShelf do`() {
        val vectors = mapOf(300_000 to "3e53b613def422b326c240820288f5ef", 700 to "21fa64ac328b81498defd452a2fcfbbc", 5000 to "47c161c92e3628990d2674a8d716b10d")
        vectors.forEach { (size, expected) ->
            val file = File(dir, "b$size").apply { writeBytes(ByteArray(size) { ((it * 7 + 3) % 251).toByte() }) }
            assertEquals(expected, partialMd5(file), "size $size")
        }
    }

    @Test
    fun `itemrefs keep every Spine entry in order, whatever its media type or linear, as KOReader numbers them`() {
        val files = epubFiles(spineItems = listOf("One.", "Two.")).toMutableMap()
        files["OEBPS/content.opf"] = files.getValue("OEBPS/content.opf")
            .replace("<spine>", "<spine><itemref idref=\"cover\" linear=\"no\"/><itemref idref=\"svg\"/>")
            .replace("</manifest>", "<item id=\"cover\" href=\"cover.xhtml\" media-type=\"application/xhtml+xml\"/><item id=\"svg\" href=\"p.svg\" media-type=\"image/svg+xml\"/></manifest>")
        files["OEBPS/cover.xhtml"] = """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><body><p>Cover</p></body></html>"""
        val pkg = ZipFile(File(dir, "b.epub").writeEpub(files)).use { readPackage(it, "b") }
        assertEquals(listOf("cover", "svg", "c0", "c1"), pkg.itemrefs)
        assertEquals(listOf("cover", "c0", "c1"), pkg.spine.map { it.idref })
        val opened = book(listOf("One."), listOf("Two."))
        assertEquals("/body/DocFragment[4]/body", opened.syncedPosition(SpinePoint(1, 0), pkg.itemrefs, 0).progress)
        assertEquals("c1", spineIdOf(SyncedPosition("/body/DocFragment[4]/body/p[1]/text().2", 0.0, "", "", 0), pkg.itemrefs))
        assertEquals("c0", spineIdOf(SyncedPosition("", 0.0, "", "", 0, cfi = "epubcfi(/6/6!/4/2/1:0)"), pkg.itemrefs))
        assertEquals("c1", spineIdOf(SyncedPosition("", 0.0, "", "", 0, cfi = "epubcfi(/6/2[c1]!/4)"), pkg.itemrefs))
    }

    @Test
    fun `a position sent from any point is found again at that point`() {
        val letters = "abcdefghijklmnopqrstuvwxyz"
        forAll(500) { rnd ->
            fun word() = String(CharArray(rnd.nextInt(2, 9)) { letters[rnd.nextInt(letters.length)] })
            val items = List(rnd.nextInt(1, 4)) { List(rnd.nextInt(1, 6)) { List(rnd.nextInt(3, 40)) { word() }.joinToString(" ") } }
            val opened = book(*items.toTypedArray())
            val itemrefs = listOf("cover") + opened.spineItems.map { it.spineId }
            val item = rnd.nextInt(opened.spineItems.size)
            val text = opened.spineItems[item].text
            val char = text.indices.filter { !text[it].isWhitespace() }.random(rnd)
            val sent = opened.syncedPosition(SpinePoint(item, char), itemrefs, 100)
            assertTrue(sent.after.length <= SYNC_CONTEXT_CHARS && sent.before.length <= SYNC_CONTEXT_CHARS)
            assertEquals(SpinePoint(item, char), opened.pointOf(sent, itemrefs), "seed text: $text at $char")
        }
    }

    @Test
    fun `text another reader squeezed or broke differently is found, the nearer of two alike wins, and no text falls back to the share`() {
        val opened = book(listOf("Front matter here."), listOf("It was late.\nThe rain fell on the roof.", "Later, the rain fell on the roof again."))
        val itemrefs = listOf("c0", "c1")
        val squeezed = SyncedPosition("/body/DocFragment[2]/body/p[2]", 0.4, "It was late. ", "The rain fell on the roof.", 0)
        assertEquals(SpinePoint(1, 13), opened.pointOf(squeezed, itemrefs))
        val second = SyncedPosition("/body/DocFragment[2]/body", 0.9, "Later, ", "the rain fell on the roof", 0)
        assertEquals(SpinePoint(1, opened.spineItems[1].text.indexOf("the rain fell on the roof again")), opened.pointOf(second, itemrefs))
        val elsewhere = SyncedPosition("/body/DocFragment[2]/body", 0.5, "", "Nothing like this is here.", 0)
        assertEquals(1, opened.pointOf(elsewhere, itemrefs)?.item)
        val nameless = SyncedPosition("", 0.0, "", "", 0)
        assertEquals(SpinePoint(0, 0), opened.pointOf(nameless, itemrefs))
        assertNull(OpenBook("x", "x", emptyList()).pointOf(nameless, itemrefs))
    }

    @Test
    fun `a pulled position is moved into this phone's clock, and this phone's own is ignored`() {
        val answer = """{"current":{"progress":"/body/DocFragment[2]/body","percentage":0.42,"device":"Kobo Libra","device_id":"kobo",
            "context":{"before":"b","after":"a"},"timestamp":1000},"mark":{"state":"read","at":1100},"server_time":1200}"""
        val pulled = decodePulled(answer, "phone", now = 1_500_000)
        assertEquals("Kobo Libra", pulled.position?.device)
        assertEquals((1000 + 300) * 1000L, pulled.readAt)
        assertTrue(pulled.markedRead)
        assertEquals((1100 + 300) * 1000L, pulled.markedAt)
        val own = decodePulled(answer.replace("\"kobo\"", "\"phone\""), "phone", now = 1_500_000)
        assertNull(own.position)
        assertNull(decodePulled("""{"current":null,"history":[],"mark":null,"server_time":5}""", "phone", 5000).position)
    }

    private val shelf = HttpsUrl.parse("https://shelf.example.org/")!!
    private val signIn = SignIn("ana", "secret")

    private fun sync(transport: FakeTransport, clock: () -> Long = { 2_000_000L }) =
        PositionSync(dir, transport, signIns = { SignIns.NONE.with(shelf.origin, signIn) }, now = clock)

    private fun epub(): File = File(dir, "book.epub").apply { writeBytes(ByteArray(3000) { it.toByte() }) }

    @Test
    fun `only a Book from an origin known to be OPDShelf and signed in to syncs, and that is remembered`() {
        val sync = sync(FakeTransport(emptyMap()))
        sync.load()
        assertFalse(sync.syncs("https://shelf.example.org/b.epub"))
        sync.markOpdshelf(shelf.origin)
        assertTrue(sync.syncs("https://shelf.example.org/b.epub"))
        assertFalse(sync.syncs("https://other.example.org/b.epub"))
        assertFalse(sync.syncs(null))
        val again = PositionSync(dir, FakeTransport(emptyMap()), signIns = { SignIns.NONE })
        again.load()
        assertEquals(setOf(shelf.origin), again.origins)
        assertFalse(again.syncs("https://shelf.example.org/b.epub"))
    }

    @Test
    fun `a push sends the position with this device and the Sign-in, and a read mark only when Finished changes`() {
        val file = epub()
        val doc = partialMd5(file)
        val transport = FakeTransport(emptyMap())
        transport.putAnswers["https://shelf.example.org/api/progress/$doc"] = Answer(body = """{"accepted":true}""".toByteArray())
        transport.putAnswers["https://shelf.example.org/api/marks"] = Answer(body = "{}".toByteArray())
        val sync = sync(transport)
        val position = SyncedPosition("/body/DocFragment[3]/body", 0.25, "before it", "after it", 1_900)
        sync.push("id", "https://shelf.example.org/b.epub", file, position, finished = false)
        sync.push("id", "https://shelf.example.org/b.epub", file, position, finished = true)
        sync.push("id", "https://shelf.example.org/b.epub", file, position, finished = true)
        sync.push("id", "https://shelf.example.org/b.epub", file, position, finished = false)
        val urls = transport.puts.map { it.first.value.substringAfter(".org") }
        assertEquals(listOf("/api/progress/$doc", "/api/progress/$doc", "/api/marks", "/api/progress/$doc", "/api/progress/$doc", "/api/marks"), urls)
        assertTrue(transport.puts.all { it.third == signIn })
        val body = Json.parseToJsonElement(transport.puts[0].second).jsonObject
        assertEquals("/body/DocFragment[3]/body", body.getValue("progress").jsonPrimitive.content)
        assertEquals("0.25", body.getValue("percentage").jsonPrimitive.content)
        assertEquals("after it", body.getValue("context").jsonObject.getValue("after").jsonPrimitive.content)
        assertEquals(SYNC_DEVICE, body.getValue("device").jsonPrimitive.content)
        assertEquals("1900", body.getValue("timestamp").jsonPrimitive.content)
        assertEquals("2000", body.getValue("sent_at").jsonPrimitive.content)
        assertFalse("cfi" in body || "manual" in body)
        val read = Json.parseToJsonElement(transport.puts[2].second).jsonObject
        assertEquals("read", read.getValue("state").jsonPrimitive.content)
        assertEquals(doc, read.getValue("documents").toString().trim('[', ']', '"'))
        assertEquals(JsonNull, Json.parseToJsonElement(transport.puts[5].second).jsonObject.getValue("state"))
    }

    @Test
    fun `a push that can't be sent waits, survives a restart, and goes before the next pull`() {
        val file = epub()
        val doc = partialMd5(file)
        val transport = FakeTransport(mapOf("https://shelf.example.org/api/progress/$doc" to Answer(body = """{"current":null,"server_time":2000}""".toByteArray())))
        transport.putAnswers["https://shelf.example.org/api/progress/$doc"] = Answer(body = "{}".toByteArray())
        transport.offline = true
        sync(transport).push("id", "https://shelf.example.org/b.epub", file, SyncedPosition("/body/DocFragment[1]/body", 0.5, "", "words here", 1_900), finished = false)
        assertTrue(transport.puts.isEmpty())
        transport.offline = false
        val restarted = sync(transport).apply { load() }
        val pulled = restarted.pull("id", "https://shelf.example.org/b.epub", file)
        assertEquals(1, transport.puts.size)
        assertEquals(signIn, transport.sent.single())
        assertNull(pulled?.position)
        restarted.pull("id", "https://shelf.example.org/b.epub", file)
        assertEquals(1, transport.puts.size)
    }

    @Test
    fun `an OPDShelf feed says so by its namespace`() {
        val feed = """<?xml version="1.0"?><feed xmlns="http://www.w3.org/2005/Atom" xmlns:opdshelf="$OPDSHELF_NAMESPACE"><title>Books</title></feed>"""
        assertTrue(parseFeed(feed.byteInputStream(), shelf)!!.opdshelf)
        assertFalse(parseFeed(feed.replace(OPDSHELF_NAMESPACE, "urn:other").byteInputStream(), shelf)!!.opdshelf)
    }

    @Test
    fun `the offer names the device and the share, ahead or behind`() {
        assertEquals("Further on Kobo Libra, 47%", syncOfferLine(SyncOffer(SpinePoint(0, 0), "Kobo Libra", 47, ahead = true)))
        assertEquals("Earlier on another device, 3%", syncOfferLine(SyncOffer(SpinePoint(0, 0), SYNC_OTHER_DEVICE, 3, ahead = false)))
    }

    @Test
    fun `a share of the Book lands in the Spine item holding it`() {
        val opened = book(listOf("aaaa"), listOf("bbbbbb"))
        assertEquals(SpinePoint(0, 0), opened.pointAtShare(0.0))
        assertEquals(SpinePoint(1, 1), opened.pointAtShare(0.5))
        assertEquals(SpinePoint(1, 6), opened.pointAtShare(1.0))
        Random(1).let { rnd -> repeat(100) { assertTrue(opened.pointAtShare(rnd.nextDouble()).item in 0..1) } }
    }
}

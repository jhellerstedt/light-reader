package com.yarosz.reader

import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

private const val TAG = "Reader"

/** The namespace OPDShelf's feeds declare: a Catalogue whose feed declares it is an OPDShelf (ADR 0011). */
const val OPDSHELF_NAMESPACE = "https://github.com/danielpereod/opdshelf/ns"

/** How this phone names itself to OPDShelf, which shows it beside a position. */
const val SYNC_DEVICE = "Light Phone III"

/** The characters of text sent each side of a position, and the fewest of them that re-find one. */
const val SYNC_CONTEXT_CHARS = 40
private const val MIN_CONTEXT_CHARS = 6

/** "Go there", which moves to a position read on another device. */
const val SYNC_GO_THERE = "Go there"

/** The device an offered position names when OPDShelf gives it no name. */
const val SYNC_OTHER_DEVICE = "another device"

/** The least time between two asks of OPDShelf for one Book's position, so coming back from Contents doesn't ask again. */
const val PULL_INTERVAL_MS = 30_000L

/**
 * KOReader's partial MD5 of [file], OPDShelf's id for a Book's file: the MD5 of 1 KiB read at 0 and at
 * 1024 << 2i for i = 0..10, stopping at the file's end. A Book downloaded from OPDShelf has the same bytes,
 * so the same id there.
 */
fun partialMd5(file: File): String {
    val md5 = MessageDigest.getInstance("MD5")
    RandomAccessFile(file, "r").use { raf ->
        val length = raf.length()
        val buffer = ByteArray(1024)
        for (i in -1..10) {
            val offset = if (i < 0) 0L else 1024L shl (2 * i)
            if (offset >= length) break
            raf.seek(offset)
            var read = 0
            while (read < buffer.size) {
                val n = raf.read(buffer, read, buffer.size - read)
                if (n < 0) break
                read += n
            }
            md5.update(buffer, 0, read)
        }
    }
    return md5.digest().joinToString("") { "%02x".format(it) }
}

/**
 * A reading position as OPDShelf exchanges it. [progress] is KOReader's path, of which only the Spine item
 * (`DocFragment[n]`) is read or written here; [before] and [after] are up to [SYNC_CONTEXT_CHARS] characters
 * of text each side of it, whitespace runs as one space, which both of OPDShelf's readers re-find it by.
 * [readAt] is when it was read, epoch seconds. [device] and [deviceId] name the device a pulled one came from.
 */
data class SyncedPosition(
    val progress: String,
    val percentage: Double,
    val before: String,
    val after: String,
    val readAt: Long,
    val cfi: String? = null,
    val device: String? = null,
    val deviceId: String? = null,
)

/**
 * The position at [point] for OPDShelf: its Spine item as KOReader numbers it among [itemrefs] (every
 * itemref, [Package.itemrefs]), the share of the Book before it ([progressAt]), and the text each side.
 */
fun OpenBook.syncedPosition(point: SpinePoint, itemrefs: List<String>, readAt: Long): SyncedPosition {
    val item = spineItems[point.item]
    val text = item.text
    val char = point.char.coerceIn(0, text.length)
    val fragment = itemrefs.indexOf(item.spineId) + 1
    val before = text.substring(maxOf(0, char - 2 * SYNC_CONTEXT_CHARS), char).contextText().takeLast(SYNC_CONTEXT_CHARS)
    val after = text.substring(char, minOf(text.length, char + 2 * SYNC_CONTEXT_CHARS)).contextText().take(SYNC_CONTEXT_CHARS)
    return SyncedPosition("/body/DocFragment[${fragment.coerceAtLeast(1)}]/body", progressAt(point), before, after, readAt)
}

/** Text as other readers see it: whitespace runs as one space, pictures ([IMAGE_CHAR]) as whitespace. */
private fun String.contextText() = replace(IMAGE_CHAR, ' ').replace(WHITESPACE_RUN, " ")

private val DOC_FRAGMENT = Regex("DocFragment\\[(\\d+)]")
private val CFI_SPINE = Regex("^epubcfi\\(/6/(\\d+)(?:\\[([^\\]]*)])?")

/** The Spine item [position] names: by KOReader's `DocFragment[n]` among [itemrefs], else by its EPUB CFI's spine step. */
internal fun spineIdOf(position: SyncedPosition, itemrefs: List<String>): String? {
    DOC_FRAGMENT.find(position.progress)?.groupValues?.get(1)?.toIntOrNull()?.let { n -> itemrefs.getOrNull(n - 1)?.let { return it } }
    val cfi = position.cfi?.let(CFI_SPINE::find) ?: return null
    cfi.groupValues[2].takeIf { it.isNotBlank() }?.let { return it }
    return cfi.groupValues[1].toIntOrNull()?.let { step -> itemrefs.getOrNull(step / 2 - 1) }
}

/** The point [percentage] of the way through the Book's characters ([OpenBook.charsBefore]). */
internal fun OpenBook.pointAtShare(percentage: Double): SpinePoint {
    val total = charsBefore.last()
    if (spineItems.isEmpty() || total == 0L) return SpinePoint(0, 0)
    val target = (percentage.coerceIn(0.0, 1.0) * total).toLong()
    val item = (spineItems.indices.lastOrNull { charsBefore[it] <= target } ?: 0)
    return SpinePoint(item, (target - charsBefore[item]).toInt().coerceIn(0, spineItems[item].text.length))
}

/** [text] without its whitespace and pictures, and each kept character's offset in [text]. */
private class Stripped(text: String) {
    val at: IntArray
    val chars: String

    init {
        val offsets = IntArray(text.length)
        val kept = StringBuilder(text.length)
        text.forEachIndexed { i, c -> if (!c.isWhitespace() && c != IMAGE_CHAR) { offsets[kept.length] = i; kept.append(c) } }
        at = offsets.copyOf(kept.length)
        chars = kept.toString()
    }
}

/**
 * Where [position], read on another device, is in this Book. Its text is found as OPDShelf's readers find it,
 * whitespace aside: the start of [SyncedPosition.after], preferring a spot whose text before it ends as
 * [SyncedPosition.before] does, then the one nearest the share it was read at, searching the Spine item it
 * names first and then the others, nearest first; else the end of [SyncedPosition.before]. With no text found,
 * the share of the Book it was read at, kept in the Spine item it names. Null for a Book with no text.
 */
fun OpenBook.pointOf(position: SyncedPosition, itemrefs: List<String>): SpinePoint? {
    if (spineItems.isEmpty()) return null
    val named = spineIdOf(position, itemrefs)?.let { id -> spineItems.indexOfFirst { it.spineId == id }.takeIf { it >= 0 } }
    val share = pointAtShare(position.percentage)
    val after = position.after.filterNot(Char::isWhitespace).take(SYNC_CONTEXT_CHARS)
    val before = position.before.filterNot(Char::isWhitespace).takeLast(SYNC_CONTEXT_CHARS)
    val centre = named ?: share.item
    val order = spineItems.indices.sortedWith(compareBy({ it != named }, { abs(it - centre) }))
    val needle = after.takeIf { it.length >= MIN_CONTEXT_CHARS } ?: before.takeIf { it.length >= MIN_CONTEXT_CHARS }
    if (needle != null) {
        val atStart = needle === after
        val lead = before.takeLast(SYNC_CONTEXT_CHARS / 2).takeIf { atStart && it.length >= MIN_CONTEXT_CHARS }
        for (i in order) {
            val stripped = Stripped(spineItems[i].text)
            val hits = generateSequence(stripped.chars.indexOf(needle).takeIf { it >= 0 }) { from ->
                stripped.chars.indexOf(needle, from + 1).takeIf { it >= 0 }
            }.toList()
            if (hits.isEmpty()) continue
            val anchor = if (i == share.item) stripped.at.indexOfFirst { it >= share.char }.let { if (it < 0) stripped.at.size else it } else 0
            val hit = hits.minWith(compareBy({ lead != null && !stripped.chars.startsWith(lead, it - lead.length) }, { abs(it - anchor) }))
            val char = if (atStart) stripped.at[hit] else stripped.at.getOrNull(hit + needle.length) ?: (stripped.at[hit + needle.length - 1] + 1)
            return SpinePoint(i, char)
        }
    }
    return if (named == null || share.item == named) share else SpinePoint(named, 0)
}

/**
 * What OPDShelf holds for a Book: the newest [position] read on another device (null when there is none, or it
 * was this phone's), [readAt] when it was read in this phone's clock, epoch millis, and whether the Book is
 * marked read, [markedAt] millis.
 */
data class PulledSync(val position: SyncedPosition?, val readAt: Long?, val markedRead: Boolean, val markedAt: Long?)

/**
 * Two-way progress sync with the reader's own OPDShelf (ADR 0011), over its `/api/progress` and `/api/marks`,
 * with the origin's Sign-in. Its state lives in `catalogue-sync.json` in [dir], apart from the reading data and
 * holding no Sign-in: this install's device id, the origins known to be OPDShelf, each Book's file id
 * ([partialMd5]) cached by its file's size and time, whether each Book was last sent as Finished, and the
 * pushes not yet sent, which go before the next request. Blocking: call on an IO thread. [now] is epoch millis.
 */
class PositionSync(
    dir: File,
    private val transport: Transport,
    private val signIns: () -> SignIns,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val file = File(dir, "catalogue-sync.json")
    private val temp = File(dir, "catalogue-sync.json.tmp")
    private var state: SyncState? = null

    private val loaded: SyncState
        get() = state ?: load()

    /** Reads the state; a missing or unreadable file starts afresh with a new device id. */
    fun load(): SyncState = synchronized(this) {
        state?.let { return it }
        val read = runCatching { if (file.exists()) decodeSyncState(file.readText()) else null }
            .onFailure { Log.w(TAG, "progress sync: couldn't read ${file.name}") }
            .getOrNull()
        (read ?: SyncState(UUID.randomUUID().toString())).also { state = it; knownOrigins = it.origins }
    }

    /** The origins known to be OPDShelf; read without the lock a request holds, so the main thread never waits on the network. */
    @Volatile
    private var knownOrigins = emptySet<String>()

    val origins: Set<String> get() = knownOrigins

    /** Records that [origin]'s Catalogue is OPDShelf. */
    fun markOpdshelf(origin: String) = synchronized(this) {
        if (origin in loaded.origins) return
        change(loaded.copy(origins = loaded.origins + origin))
    }

    /** Whether a Book from [source] syncs: its origin is OPDShelf and has a Sign-in. */
    fun syncs(source: String?): Boolean {
        val url = source?.let(HttpsUrl::parse) ?: return false
        return url.origin in origins && signIns().at(url) != null
    }

    /** OPDShelf's position and mark for the Book [identifier] in [file], from [source]; null when it can't be asked. */
    fun pull(identifier: String, source: String, file: File): PulledSync? = synchronized(this) {
        val origin = HttpsUrl.parse(source)?.origin ?: return null
        sendPending()
        val document = documentId(identifier, file) ?: return null
        val url = HttpsUrl.parse("$origin/api/progress/$document") ?: return null
        val body = try {
            transport.get(url, signIns()).use { response ->
                if (response.status !in 200..299) return null.also { Log.w(TAG, "progress sync: pull answered ${response.status}") }
                response.body.readBytes().decodeToString()
            }
        } catch (e: IOException) {
            return null
        }
        runCatching { decodePulled(body, loaded.deviceId, now()) }.getOrNull()
    }

    /**
     * Sends [position] for the Book [identifier] in [file], from [source], and its read mark when [finished]
     * changed since it was last sent (a Book never sent as Finished sends no unread mark). Kept as pending
     * until OPDShelf takes it, so a push that fails offline goes before the next request.
     */
    fun push(identifier: String, source: String, file: File, position: SyncedPosition, finished: Boolean) = synchronized(this) {
        val origin = HttpsUrl.parse(source)?.origin ?: return
        val document = documentId(identifier, file) ?: return
        val progress = buildJsonObject {
            put("progress", position.progress)
            put("percentage", position.percentage)
            put("context", buildJsonObject {
                if (position.before.isNotEmpty()) put("before", position.before)
                if (position.after.isNotEmpty()) put("after", position.after)
            })
            put("device", SYNC_DEVICE)
            put("device_id", loaded.deviceId)
            put("timestamp", position.readAt)
        }
        val wasFinished = loaded.finished[identifier]
        val mark = if (finished == (wasFinished ?: false)) null else buildJsonObject {
            put("documents", buildJsonArray { add(JsonPrimitive(document)) })
            put("state", if (finished) JsonPrimitive("read") else JsonNull)
            put("at", position.readAt)
        }
        change(loaded.copy(pending = loaded.pending + (identifier to PendingPush(origin, document, progress, mark, finished))))
        sendPending()
    }

    /** Sends every pending push, oldest first, keeping those that fail to connect or are refused for want of a Sign-in. */
    private fun sendPending() {
        for ((identifier, push) in loaded.pending) {
            val sent = send("${push.origin}/api/progress/${push.document}", push.progress) &&
                (push.mark == null || send("${push.origin}/api/marks", push.mark))
            if (!sent) continue
            change(loaded.copy(pending = loaded.pending - identifier, finished = loaded.finished + (identifier to push.finished)))
        }
    }

    /** PUTs [json] with the send time added; false to try again later, true once done (taken, or refused for good). */
    private fun send(at: String, json: JsonObject): Boolean {
        val url = HttpsUrl.parse(at) ?: return true
        val body = JsonObject(json + ("sent_at" to JsonPrimitive(now() / 1000))).toString()
        return try {
            transport.put(url, body, signIns()).use { response ->
                if (response.status !in 200..299) Log.w(TAG, "progress sync: push answered ${response.status}")
                response.status in 200..299 || response.status in 400..499 && response.status != 401 && response.status != 408 && response.status != 429
            }
        } catch (e: IOException) {
            false
        }
    }

    /** The Book's OPDShelf id, from the cache while its file's size and time hold; null when the file can't be read. */
    private fun documentId(identifier: String, file: File): String? {
        val size = file.length()
        val modified = file.lastModified()
        loaded.documents[identifier]?.takeIf { it.file == file.name && it.size == size && it.modified == modified }?.let { return it.document }
        val document = runCatching { partialMd5(file) }.getOrNull() ?: return null
        change(loaded.copy(documents = loaded.documents + (identifier to DocumentId(file.name, size, modified, document))))
        return document
    }

    private fun change(changed: SyncState) {
        state = changed
        knownOrigins = changed.origins
        runCatching {
            FileOutputStream(temp).use { out ->
                out.write(encodeSyncState(changed).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("couldn't rename ${temp.name}")
        }.onFailure { Log.w(TAG, "progress sync: couldn't save ${file.name}") }
    }
}

/** A Book's file id ([partialMd5]), for its file named [file] at [size] bytes, modified at [modified]. */
data class DocumentId(val file: String, val size: Long, val modified: Long, val document: String)

/** A push not yet taken: the position's JSON, and the read mark's when Finished changed ([PositionSync.push]). */
data class PendingPush(val origin: String, val document: String, val progress: JsonObject, val mark: JsonObject?, val finished: Boolean)

data class SyncState(
    val deviceId: String,
    val origins: Set<String> = emptySet(),
    val documents: Map<String, DocumentId> = emptyMap(),
    val finished: Map<String, Boolean> = emptyMap(),
    val pending: Map<String, PendingPush> = emptyMap(),
)

internal fun encodeSyncState(state: SyncState): String = buildJsonObject {
    put("deviceId", state.deviceId)
    put("origins", buildJsonArray { state.origins.forEach { add(JsonPrimitive(it)) } })
    put("documents", buildJsonObject {
        state.documents.forEach { (id, doc) ->
            put(id, buildJsonObject { put("file", doc.file); put("size", doc.size); put("modified", doc.modified); put("document", doc.document) })
        }
    })
    put("finished", buildJsonObject { state.finished.forEach { (id, finished) -> put(id, finished) } })
    put("pending", buildJsonObject {
        state.pending.forEach { (id, push) ->
            put(id, buildJsonObject {
                put("origin", push.origin)
                put("document", push.document)
                put("progress", push.progress)
                push.mark?.let { put("mark", it) }
                put("finished", push.finished)
            })
        }
    })
}.toString()

internal fun decodeSyncState(text: String): SyncState {
    val root = Json.parseToJsonElement(text).jsonObject
    fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    return SyncState(
        deviceId = root.text("deviceId"),
        origins = (root["origins"] as? kotlinx.serialization.json.JsonArray)?.map { it.jsonPrimitive.content }?.toSet().orEmpty(),
        documents = (root["documents"] as? JsonObject)?.mapValues { (_, v) ->
            val doc = v.jsonObject
            DocumentId(doc.text("file"), doc.getValue("size").jsonPrimitive.longOrNull ?: -1, doc.getValue("modified").jsonPrimitive.longOrNull ?: -1, doc.text("document"))
        }.orEmpty(),
        finished = (root["finished"] as? JsonObject)?.mapValues { (_, v) -> v.jsonPrimitive.booleanOrNull == true }.orEmpty(),
        pending = (root["pending"] as? JsonObject)?.mapValues { (_, v) ->
            val push = v.jsonObject
            PendingPush(push.text("origin"), push.text("document"), push.getValue("progress").jsonObject, push["mark"] as? JsonObject, push["finished"]?.jsonPrimitive?.booleanOrNull == true)
        }.orEmpty(),
    )
}

/**
 * Reads `GET /api/progress/{doc}`'s answer: its `current` position unless it is this phone's ([deviceId]), its
 * read time moved into this phone's clock by the gap between OPDShelf's `server_time` and [now] (millis), and
 * its `mark`.
 */
internal fun decodePulled(text: String, deviceId: String, now: Long): PulledSync {
    val root = Json.parseToJsonElement(text).jsonObject
    val skew = (root["server_time"] as? JsonPrimitive)?.longOrNull?.let { now / 1000 - it } ?: 0L
    val current = root["current"] as? JsonObject
    val position = current?.takeIf { (it["device_id"] as? JsonPrimitive)?.content != deviceId }?.let { record ->
        val context = record["context"] as? JsonObject
        fun JsonObject?.string(key: String) = (this?.get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
        SyncedPosition(
            progress = record.string("progress").orEmpty(),
            percentage = (record["percentage"] as? JsonPrimitive)?.doubleOrNull?.coerceIn(0.0, 1.0) ?: 0.0,
            before = context.string("before").orEmpty(),
            after = context.string("after") ?: context.string("selected").orEmpty(),
            readAt = (record["timestamp"] as? JsonPrimitive)?.longOrNull ?: 0L,
            cfi = record.string("cfi"),
            device = record.string("device"),
            deviceId = record.string("device_id"),
        )
    }
    val mark = root["mark"] as? JsonObject
    val markedRead = (mark?.get("state") as? JsonPrimitive)?.content == "read"
    return PulledSync(
        position,
        position?.let { (it.readAt + skew) * 1000 },
        markedRead,
        (mark?.get("at") as? JsonPrimitive)?.longOrNull?.let { (it + skew) * 1000 },
    )
}

/** What a newer position read elsewhere offers: [point] in this Book, [percent] through it on [device], [ahead] of the Page. */
data class SyncOffer(val point: SpinePoint, val device: String, val percent: Int, val ahead: Boolean)

/** The offer's line: "Further on Kobo Libra, 47%", or "Earlier on …" for a position behind the Page. */
fun syncOfferLine(offer: SyncOffer): String = (if (offer.ahead) "Further on " else "Earlier on ") + "${offer.device}, ${offer.percent}%"

package com.yarosz.reader

import java.io.IOException
import java.io.InputStream

/** One canned answer: a status and body, or a failure to connect. [landsAt] is where redirects ended. */
class Answer(
    val status: Int = 200,
    val body: ByteArray = ByteArray(0),
    val length: Long? = body.size.toLong(),
    val landsAt: String? = null,
    val connectFailure: IOException? = null,
    val readFailureAfter: Int? = null,
)

/**
 * Answers GETs from [answers] by URL; an unknown URL refuses the connection. A test that means a host
 * with no DNS record answers with an UnknownHostException. Records what was asked and closed.
 */
class FakeTransport(private val answers: Map<String, Answer>) : Transport {
    val asked = mutableListOf<HttpsUrl>()

    /** The Sign-in each request in [asked] sent for its own origin. */
    val sent = mutableListOf<SignIn?>()
    var closed = 0

    /** URLs answered with 401 unless sent this Sign-in. */
    val guarded = mutableMapOf<String, SignIn>()

    override fun get(url: HttpsUrl, signIns: SignIns): Response {
        if (offline) throw java.net.ConnectException("offline")
        asked += url
        sent += signIns.at(url)
        guarded[url.value]?.let { if (signIns.at(url) != it) return Response(401, url, 0, ByteArray(0).inputStream()) { closed++ } }
        val answer = answers[url.value] ?: throw java.net.ConnectException("refused: ${url.value}")
        answer.connectFailure?.let { throw it }
        val body = answer.body.inputStream().let { stream -> answer.readFailureAfter?.let { FailingStream(stream, it) } ?: stream }
        return Response(answer.status, answer.landsAt?.let { HttpsUrl.parse(it) } ?: url, answer.length, body) { closed++ }
    }

    /** Each PUT's URL, JSON and the Sign-in it sent for its own origin. */
    val puts = mutableListOf<Triple<HttpsUrl, String, SignIn?>>()

    /** PUT answers by URL; an unknown URL refuses the connection, as does every PUT while [offline]. */
    val putAnswers = mutableMapOf<String, Answer>()
    var offline = false

    override fun put(url: HttpsUrl, json: String, signIns: SignIns): Response {
        if (offline) throw java.net.ConnectException("offline")
        puts += Triple(url, json, signIns.at(url))
        val answer = putAnswers[url.value] ?: throw java.net.ConnectException("refused: ${url.value}")
        return Response(answer.status, url, answer.length, answer.body.inputStream()) { closed++ }
    }
}

/** Reads [limit] bytes of [inner], then fails as a dropped connection does. */
private class FailingStream(private val inner: InputStream, private var limit: Int) : InputStream() {
    override fun read(): Int = if (limit-- <= 0) throw IOException("connection reset") else inner.read()

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (limit <= 0) throw IOException("connection reset")
        val n = inner.read(b, off, minOf(len, limit))
        if (n > 0) limit -= n
        return n
    }
}

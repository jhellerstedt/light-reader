package com.yarosz.reader

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val TAG = "Reader"

/** Encrypts the Sign-ins file's bytes. */
interface SignInCipher {
    fun encrypt(plain: ByteArray): ByteArray

    /** Throws when [sealed] wasn't made by this cipher's key, or was changed since. */
    fun decrypt(sealed: ByteArray): ByteArray
}

/**
 * AES-256-GCM under a key that lives in the phone's Android Keystore and never leaves it, made the
 * first time it is needed. A sealed blob is the 12-byte IV, then the ciphertext and its tag. Data
 * restored to another phone can't be opened there, so its Sign-ins are lost, never exposed.
 */
class KeystoreCipher(private val alias: String = "catalogue-sign-ins") : SignInCipher {
    private fun key(): SecretKey {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return generator.generateKey()
    }

    override fun encrypt(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
        return cipher.iv + cipher.doFinal(plain)
    }

    override fun decrypt(sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
        return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val IV_BYTES = 12
        const val TAG_BITS = 128
    }
}

/**
 * The Sign-ins file in [dir], `catalogue-sign-ins`, sealed by [cipher] (ADR 0010): never part of the
 * reading data, so never in a backup or an export of it. Saved as [ReadingStore] saves, through a
 * temp file renamed over it. A file that can't be read or opened counts as no Sign-ins, and is
 * logged without its contents.
 */
class SignInStore(dir: File, private val cipher: SignInCipher = KeystoreCipher()) {
    private val file = File(dir, "catalogue-sign-ins")
    private val temp = File(dir, "catalogue-sign-ins.tmp")

    fun load(): SignIns = synchronized(this) {
        if (!file.exists()) return SignIns.NONE
        runCatching { decodeSignIns(cipher.decrypt(file.readBytes()).decodeToString()) }
            // No cause: a parse error's message can quote the decrypted text.
            .onFailure { Log.w(TAG, "sign-ins: couldn't open ${file.name}") }
            .getOrDefault(SignIns.NONE)
    }

    /** Replaces the file with [signIns]; deletes it when there are none. Throws IOException when it can't. */
    fun save(signIns: SignIns): Unit = synchronized(this) {
        if (signIns.byOrigin.isEmpty()) {
            if (file.exists() && !file.delete()) throw IOException("couldn't delete ${file.name}")
            return
        }
        val sealed = cipher.encrypt(encodeSignIns(signIns).toByteArray(Charsets.UTF_8))
        FileOutputStream(temp).use { out ->
            out.write(sealed)
            out.flush()
            out.fd.sync()
        }
        if (!temp.renameTo(file)) throw IOException("couldn't rename ${temp.name} to ${file.name}")
    }
}

internal fun encodeSignIns(signIns: SignIns): String = buildJsonObject {
    signIns.byOrigin.forEach { (origin, signIn) ->
        put(origin, buildJsonObject {
            put("username", signIn.username)
            put("password", signIn.password)
        })
    }
}.toString()

internal fun decodeSignIns(text: String): SignIns = SignIns(
    Json.parseToJsonElement(text).jsonObject.mapValues { (_, value) ->
        val fields = value as JsonObject
        SignIn(fields.getValue("username").jsonPrimitive.content, fields.getValue("password").jsonPrimitive.content)
    },
)

/** What a scanned code holds: a Catalogue's address, and the Sign-in for it when the code carries one. */
data class ScannedCatalogue(val address: String, val signIn: SignIn?)

/**
 * Reads a scanned code. OPDShelf's panel shows `opdshelf://connect?server=…&username=…&password=…`
 * (form-encoded): its server is the Catalogue's address, at its root. Any other text is taken as a
 * typed address. Null for an OPDShelf code with no server, or an empty code.
 */
fun parseScannedCode(text: String): ScannedCatalogue? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    if (!trimmed.startsWith("opdshelf:", ignoreCase = true)) return ScannedCatalogue(trimmed, null)
    val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
    if (!uri.host.equals("connect", ignoreCase = true)) return null
    val params = uri.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { pair ->
        val parts = pair.split('=', limit = 2)
        formDecode(parts[0]) to formDecode(parts.getOrElse(1) { "" })
    }
    val server = params["server"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val username = params["username"].orEmpty()
    val password = params["password"].orEmpty()
    return ScannedCatalogue(server, if (username.isEmpty() && password.isEmpty()) null else SignIn(username, password))
}

private fun formDecode(s: String) = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

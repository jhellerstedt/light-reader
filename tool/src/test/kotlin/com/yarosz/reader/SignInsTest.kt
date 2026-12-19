package com.yarosz.reader

import java.io.File
import java.util.Base64
import kotlin.io.path.createTempDirectory
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Stands in for the Android Keystore, which the JVM lacks: a marked XOR, so a test can see the file isn't plain text and tamper with it. */
class FakeCipher : SignInCipher {
    override fun encrypt(plain: ByteArray) = byteArrayOf(MARK) + plain.map { (it.toInt() xor 0x5a).toByte() }

    override fun decrypt(sealed: ByteArray): ByteArray {
        if (sealed.firstOrNull() != MARK) throw javax.crypto.AEADBadTagException("not sealed by this key")
        return sealed.drop(1).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()
    }

    private companion object {
        const val MARK: Byte = 0x7f
    }
}

class CatalogueSignInsTest {

    private val dir: File = createTempDirectory("signIns").toFile()

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    private fun url(value: String) = HttpsUrl.parse(value)!!

    @Test
    fun `an origin is the scheme, the lowercased host and a port other than 443`() {
        assertEquals("https://books.example.org", url("https://Books.Example.org:443/opds/").origin)
        assertEquals("https://books.example.org", url("http://books.example.org/b.epub?x=1").origin)
        assertEquals("https://books.example.org:8443", url("https://books.example.org:8443/opds").origin)
    }

    @Test
    fun `a Sign-in is sent as HTTP Basic, and never printed`() {
        val signIn = SignIn("ana", "p:ss wörd")
        assertEquals("Basic " + Base64.getEncoder().encodeToString("ana:p:ss wörd".toByteArray()), signIn.header)
        assertFalse("p:ss" in signIn.toString() || "ana" in signIn.toString())
        assertFalse("p:ss" in SignIns.NONE.with("https://h", signIn).toString())
    }

    @Test
    fun `Sign-ins round-trip through the sealed file, whatever their text`() {
        val random = Random(7)
        repeat(300) {
            val text = { (0 until random.nextInt(0, 24)).map { random.nextInt(0x20, 0x2FFF).toChar() }.joinToString("") }
            val signIns = (0 until random.nextInt(1, 4)).fold(SignIns.NONE) { acc, i -> acc.with("https://host$i.example.org", SignIn(text(), text())) }
            val store = SignInStore(dir, FakeCipher())
            store.save(signIns)
            assertEquals(signIns, SignInStore(dir, FakeCipher()).load())
        }
    }

    @Test
    fun `the file holds no Sign-in in plain text, and none in the reading data`() {
        SignInStore(dir, FakeCipher()).save(SignIns.NONE.with("https://books.example.org", SignIn("ana", "secret-password")))
        val bytes = File(dir, "catalogue-sign-ins").readBytes().decodeToString()
        assertFalse("secret-password" in bytes || "ana" in bytes)
        assertFalse(File(dir, "reading-data.json").exists())
    }

    @Test
    fun `a file that can't be opened, or isn't there, is no Sign-ins`() {
        assertEquals(SignIns.NONE, SignInStore(dir, FakeCipher()).load())
        File(dir, "catalogue-sign-ins").writeText("tampered")
        assertEquals(SignIns.NONE, SignInStore(dir, FakeCipher()).load())
        File(dir, "catalogue-sign-ins").writeBytes(FakeCipher().encrypt("{not json".toByteArray()))
        assertEquals(SignIns.NONE, SignInStore(dir, FakeCipher()).load())
    }

    @Test
    fun `saving no Sign-ins deletes the file`() {
        val store = SignInStore(dir, FakeCipher())
        store.save(SignIns.NONE.with("https://h.example.org", SignIn("a", "b")))
        assertTrue(File(dir, "catalogue-sign-ins").exists())
        store.save(SignIns.NONE)
        assertFalse(File(dir, "catalogue-sign-ins").exists())
    }

    @Test
    fun `OPDShelf's code gives its server and Sign-in, as its panel writes it`() {
        assertEquals(
            ScannedCatalogue("http://host:3000", SignIn("ana", "p&ss word")),
            parseScannedCode("opdshelf://connect?server=http%3A%2F%2Fhost%3A3000&username=ana&password=p%26ss+word"),
        )
        assertEquals(ScannedCatalogue("https://h.example.org", null), parseScannedCode(" OPDSHELF://connect?server=https%3A%2F%2Fh.example.org "))
    }

    @Test
    fun `any other code is an address, and an OPDShelf code with no server or an empty code is nothing`() {
        assertEquals(ScannedCatalogue("https://books.example.org/opds", null), parseScannedCode("https://books.example.org/opds\n"))
        assertNull(parseScannedCode("opdshelf://connect?username=ana"))
        assertNull(parseScannedCode("opdshelf://other?server=x"))
        assertNull(parseScannedCode("   "))
    }
}

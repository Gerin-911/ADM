package com.adm.core.crypto

import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import com.google.crypto.tink.subtle.XChaCha20Poly1305
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class TinkApiCheckTest {

    @Test
    fun testX25519Api() {
        val alicePrivate = X25519.generatePrivateKey()
        val alicePublic = X25519.publicFromPrivate(alicePrivate)

        val bobPrivate = X25519.generatePrivateKey()
        val bobPublic = X25519.publicFromPrivate(bobPrivate)

        val aliceShared = X25519.computeSharedSecret(alicePrivate, bobPublic)
        val bobShared = X25519.computeSharedSecret(bobPrivate, alicePublic)

        assertArrayEquals(aliceShared, bobShared)
        assertEquals(32, aliceShared.size)
    }

    @Test
    fun testHkdfApi() {
        val ikm = ByteArray(32) { 0x01 }
        val salt = ByteArray(16) { 0x02 }
        val info = "ADM-Test".toByteArray()

        val derivedKey = Hkdf.computeHkdf("HmacSha256", ikm, salt, info, 32)
        assertEquals(32, derivedKey.size)
    }

    @Test
    fun testXChaCha20Poly1305Api() {
        val key = ByteArray(32) { 0x05 }
        val cipher = XChaCha20Poly1305(key)

        val plaintext = "Hello ADM Secure Chat".toByteArray()
        val aad = "Room123:A->B:1".toByteArray()

        val ciphertext = cipher.encrypt(plaintext, aad)
        val decrypted = cipher.decrypt(ciphertext, aad)

        assertArrayEquals(plaintext, decrypted)
    }

    @Test
    fun testAesGcmHkdfStreamingApi() {
        val ikm = ByteArray(32) { 0x07 }
        val streaming = AesGcmHkdfStreaming(ikm, "HmacSha256", 32, 4096, 0)

        val plaintext = "File Content Test Stream".toByteArray()
        val aad = "File123".toByteArray()

        val bos = ByteArrayOutputStream()
        val os = streaming.newEncryptingStream(bos, aad)
        os.write(plaintext)
        os.close()

        val encryptedBytes = bos.toByteArray()

        val bis = ByteArrayInputStream(encryptedBytes)
        val isStream = streaming.newDecryptingStream(bis, aad)
        val decryptedBytes = isStream.readBytes()
        isStream.close()

        assertArrayEquals(plaintext, decryptedBytes)
    }
}

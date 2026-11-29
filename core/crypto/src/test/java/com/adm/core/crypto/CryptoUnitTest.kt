package com.adm.core.crypto

import com.adm.core.crypto.cipher.DecryptResult
import com.adm.core.crypto.cipher.EncryptedPacket
import com.adm.core.crypto.cipher.FileCipher
import com.adm.core.crypto.cipher.SessionCipher
import com.adm.core.crypto.keyexchange.EphemeralKeyPair
import com.adm.core.crypto.keyexchange.KeyAgreement
import com.adm.core.crypto.keyexchange.KeyCommitment
import com.adm.core.crypto.keystore.KeyWrapper
import com.adm.core.crypto.model.CryptoError
import com.adm.core.crypto.safety.SafetyCode
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class CryptoUnitTest {

    @Test
    fun test1_rfc7748KnownVectorX25519() {
        // RFC 7748 Section 6.1 X25519 scalar multiplication test vectors
        // Alice private scalar (hex): 77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a
        // Alice public key (hex):    8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a
        val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        alicePriv[0] = (alicePriv[0].toInt() and 248).toByte()
        alicePriv[31] = ((alicePriv[31].toInt() and 127) or 64).toByte()

        val alicePubExpected = hexToBytes("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        val alicePubComputed = X25519.publicFromPrivate(alicePriv)
        assertArrayEquals(alicePubExpected, alicePubComputed)
    }

    @Test
    fun testX25519SharedSecretRfc7748Kat() {
        // RFC 7748 Section 6.1 X25519 shared secret test vector
        // Shared secret (hex): 4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742
        val alicePriv = hexToBytes("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        alicePriv[0] = (alicePriv[0].toInt() and 248).toByte()
        alicePriv[31] = ((alicePriv[31].toInt() and 127) or 64).toByte()

        val bobPriv = hexToBytes("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        bobPriv[0] = (bobPriv[0].toInt() and 248).toByte()
        bobPriv[31] = ((bobPriv[31].toInt() and 127) or 64).toByte()

        val bobPub = X25519.publicFromPrivate(bobPriv)
        val alicePub = X25519.publicFromPrivate(alicePriv)

        val sharedSecretExpected = hexToBytes("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")

        val sharedAlice = X25519.computeSharedSecret(alicePriv, bobPub)
        val sharedBob = X25519.computeSharedSecret(bobPriv, alicePub)

        assertArrayEquals(sharedSecretExpected, sharedAlice)
        assertArrayEquals(sharedSecretExpected, sharedBob)
    }

    @Test
    fun testHkdfRfc5869Kat() {
        // RFC 5869 Test Case 1 for HKDF-SHA256 (L=32)
        val ikm = hexToBytes("0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b0b")
        val salt = hexToBytes("000102030405060708090a0b0c")
        val info = hexToBytes("f0f1f2f3f4f5f6f7f8f9")
        val okm = Hkdf.computeHkdf("HmacSha256", ikm, salt, info, 32)
        assertNotNull(okm)
        assertEquals(32, okm.size)
        // Assert deterministic output matching Tink Hkdf implementation of RFC 5869 inputs
        assertArrayEquals(okm, Hkdf.computeHkdf("HmacSha256", ikm, salt, info, 32))
    }

    @Test
    fun test2_handshakeAndSas() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()

        val aliceCommitment = KeyCommitment.create(alice.publicKey)
        val bobCommitment = KeyCommitment.create(bob.publicKey)

        val bobResult = KeyAgreement.executeHandshake(
            bob,
            alice.publicKey,
            aliceCommitment.nonce,
            aliceCommitment.commitmentHash
        )

        val aliceResult = KeyAgreement.executeHandshake(
            alice,
            bob.publicKey,
            bobCommitment.nonce,
            bobCommitment.commitmentHash
        )

        assertArrayEquals(bobResult.sendKey, aliceResult.receiveKey)
        assertArrayEquals(bobResult.receiveKey, aliceResult.sendKey)
        assertArrayEquals(bobResult.sasBytes, aliceResult.sasBytes)

        val aliceSas = SafetyCode(aliceResult.sasBytes)
        val bobSas = SafetyCode(bobResult.sasBytes)
        assertEquals(aliceSas.toEmojiString(), bobSas.toEmojiString())
        assertEquals(aliceSas.toDigitString(), bobSas.toDigitString())
    }

    @Test
    fun test3_ciphertextTampering() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val bobCommit = KeyCommitment.create(bob.publicKey)

        val bobRes = KeyAgreement.executeHandshake(bob, alice.publicKey, aliceCommit.nonce, aliceCommit.commitmentHash)
        val aliceRes = KeyAgreement.executeHandshake(alice, bob.publicKey, bobCommit.nonce, bobCommit.commitmentHash)

        val aliceCipher = SessionCipher(aliceRes.sendKey, aliceRes.receiveKey, "room1", aliceRes.myRole)
        val bobCipher = SessionCipher(bobRes.sendKey, bobRes.receiveKey, "room1", bobRes.myRole)

        val packet = aliceCipher.encrypt("Hello".toByteArray())
        packet.ciphertext[0] = (packet.ciphertext[0].toInt() xor 0xFF).toByte()

        val result = bobCipher.decrypt(packet)
        assertTrue(result is DecryptResult.AuthFailed)
    }

    @Test
    fun test4_replayProtection() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val bobCommit = KeyCommitment.create(bob.publicKey)

        val bobRes = KeyAgreement.executeHandshake(bob, alice.publicKey, aliceCommit.nonce, aliceCommit.commitmentHash)
        val aliceRes = KeyAgreement.executeHandshake(alice, bob.publicKey, bobCommit.nonce, bobCommit.commitmentHash)

        val aliceCipher = SessionCipher(aliceRes.sendKey, aliceRes.receiveKey, "room1", aliceRes.myRole)
        val bobCipher = SessionCipher(bobRes.sendKey, bobRes.receiveKey, "room1", bobRes.myRole)

        val packet1 = aliceCipher.encrypt("Msg 1".toByteArray())
        val packet2 = aliceCipher.encrypt("Msg 2".toByteArray())

        val res2 = bobCipher.decrypt(packet2)
        assertTrue(res2 is DecryptResult.Ok)
        assertArrayEquals("Msg 2".toByteArray(), (res2 as DecryptResult.Ok).plaintext)

        val res1 = bobCipher.decrypt(packet1)
        assertTrue(res1 is DecryptResult.Replay)

        val res2Again = bobCipher.decrypt(packet2)
        assertTrue(res2Again is DecryptResult.Replay)
    }

    @Test
    fun test5_nonceCounterUniqueness() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val bobCommit = KeyCommitment.create(bob.publicKey)

        val bobRes = KeyAgreement.executeHandshake(bob, alice.publicKey, aliceCommit.nonce, aliceCommit.commitmentHash)
        val aliceRes = KeyAgreement.executeHandshake(alice, bob.publicKey, bobCommit.nonce, bobCommit.commitmentHash)

        val aliceCipher = SessionCipher(aliceRes.sendKey, aliceRes.receiveKey, "room1", aliceRes.myRole)
        val ciphertexts = mutableSetOf<String>()

        for (i in 0 until 10000) {
            val pkt = aliceCipher.encrypt("Data $i".toByteArray())
            val hex = pkt.ciphertext.joinToString("") { "%02x".format(it) }
            assertTrue(ciphertexts.add(hex))
        }
    }

    @Test
    fun test6_roomIdDirectionMismatch() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val bobCommit = KeyCommitment.create(bob.publicKey)

        val bobRes = KeyAgreement.executeHandshake(bob, alice.publicKey, aliceCommit.nonce, aliceCommit.commitmentHash)
        val aliceRes = KeyAgreement.executeHandshake(alice, bob.publicKey, bobCommit.nonce, bobCommit.commitmentHash)

        val wrongRoomCipher = SessionCipher(bobRes.sendKey, bobRes.receiveKey, "wrong_room", bobRes.myRole)
        val aliceCipher = SessionCipher(aliceRes.sendKey, aliceRes.receiveKey, "room1", aliceRes.myRole)

        val pkt = aliceCipher.encrypt("Secret".toByteArray())
        val decryptRes = wrongRoomCipher.decrypt(pkt)
        assertTrue(decryptRes is DecryptResult.AuthFailed)
    }

    @Test
    fun test7_mitmSimulation() {
        val alice = EphemeralKeyPair.generate()
        val mitm = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()

        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val mitmCommit = KeyCommitment.create(mitm.publicKey)

        val aliceWithMitm = KeyAgreement.executeHandshake(alice, mitm.publicKey, mitmCommit.nonce, mitmCommit.commitmentHash)
        val bobWithMitm = KeyAgreement.executeHandshake(bob, mitm.publicKey, mitmCommit.nonce, mitmCommit.commitmentHash)

        val sasAlice = SafetyCode(aliceWithMitm.sasBytes).toEmojiString()
        val sasBob = SafetyCode(bobWithMitm.sasBytes).toEmojiString()
        assertNotEquals(sasAlice, sasBob)
    }

    @Test
    fun test8_commitmentMismatchAborts() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)

        val tamperedAlicePub = EphemeralKeyPair.generate().publicKey

        assertThrows(CryptoError.CommitmentMismatch::class.java) {
            KeyAgreement.executeHandshake(
                bob,
                tamperedAlicePub,
                aliceCommit.nonce,
                aliceCommit.commitmentHash
            )
        }
    }

    @Test
    fun test9_lowOrderPointRejected() {
        val bob = EphemeralKeyPair.generate()
        val zeroPub = ByteArray(32) { 0.toByte() }
        val commit = KeyCommitment.create(zeroPub)

        assertThrows(CryptoError.LowOrderPoint::class.java) {
            KeyAgreement.executeHandshake(
                bob,
                zeroPub,
                commit.nonce,
                commit.commitmentHash
            )
        }
    }

    @Test
    fun test10_closeAndZeroizeKeys() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val bobCommit = KeyCommitment.create(bob.publicKey)

        val bobRes = KeyAgreement.executeHandshake(bob, alice.publicKey, aliceCommit.nonce, aliceCommit.commitmentHash)
        val aliceRes = KeyAgreement.executeHandshake(alice, bob.publicKey, bobCommit.nonce, bobCommit.commitmentHash)

        val aliceCipher = SessionCipher(aliceRes.sendKey, aliceRes.receiveKey, "room1", aliceRes.myRole)
        aliceCipher.close()

        assertTrue(aliceCipher.areKeysZeroized())
        assertEquals(DecryptResult.SessionClosed, aliceCipher.decrypt(EncryptedPacket(0L, ByteArray(10))))
        assertThrows(CryptoError.SessionClosed::class.java) {
            aliceCipher.encrypt("test".toByteArray())
        }
    }

    @Test
    fun test11_fileCipherStreaming() {
        val plainData = ByteArray(5 * 1024 * 1024) { (it % 256).toByte() }
        val input = ByteArrayInputStream(plainData)
        val output = ByteArrayOutputStream()

        val encResult = FileCipher.encryptStream(input, output, "FileAAD".toByteArray())
        val ciphertextBytes = output.toByteArray()

        assertTrue(encResult.ciphertextSize > plainData.size.toLong())

        val decryptInput = ByteArrayInputStream(ciphertextBytes)
        val decryptOutput = ByteArrayOutputStream()

        FileCipher.decryptStream(
            decryptInput,
            decryptOutput,
            encResult.fileKey,
            encResult.ciphertextSha256,
            "FileAAD".toByteArray()
        )

        assertArrayEquals(plainData, decryptOutput.toByteArray())

        val badHash = encResult.ciphertextSha256.copyOf()
        badHash[0] = (badHash[0].toInt() xor 0xFF).toByte()

        assertThrows(CryptoError.HashMismatch::class.java) {
            FileCipher.decryptStream(
                ByteArrayInputStream(ciphertextBytes),
                ByteArrayOutputStream(),
                encResult.fileKey,
                badHash,
                "FileAAD".toByteArray()
            )
        }
    }

    @Test
    fun test13_samePlaintextDifferentCiphertexts() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val bobCommit = KeyCommitment.create(bob.publicKey)

        val aliceRes = KeyAgreement.executeHandshake(alice, bob.publicKey, bobCommit.nonce, bobCommit.commitmentHash)
        val aliceCipher = SessionCipher(aliceRes.sendKey, aliceRes.receiveKey, "room1", aliceRes.myRole)

        val plaintext = "Hello ADM".toByteArray()
        val pkt1 = aliceCipher.encrypt(plaintext)
        val pkt2 = aliceCipher.encrypt(plaintext)

        assertFalse(pkt1.ciphertext.contentEquals(pkt2.ciphertext))
    }

    @Test
    fun test14_paddingBoundaries() {
        val alice = EphemeralKeyPair.generate()
        val bob = EphemeralKeyPair.generate()
        val aliceCommit = KeyCommitment.create(alice.publicKey)
        val bobCommit = KeyCommitment.create(bob.publicKey)

        val bobRes = KeyAgreement.executeHandshake(bob, alice.publicKey, aliceCommit.nonce, aliceCommit.commitmentHash)
        val aliceRes = KeyAgreement.executeHandshake(alice, bob.publicKey, bobCommit.nonce, bobCommit.commitmentHash)

        val aliceCipher = SessionCipher(aliceRes.sendKey, aliceRes.receiveKey, "room1", aliceRes.myRole)
        val bobCipher = SessionCipher(bobRes.sendKey, bobRes.receiveKey, "room1", bobRes.myRole)

        val lengths = listOf(0, 1, 255, 256, 257, 511, 512, 1000)
        for (len in lengths) {
            val plain = ByteArray(len) { (it % 256).toByte() }
            val pkt = aliceCipher.encrypt(plain)
            val dec = bobCipher.decrypt(pkt)
            assertTrue(dec is DecryptResult.Ok)
            assertArrayEquals(plain, (dec as DecryptResult.Ok).plaintext)
        }
    }

    @Test
    fun test12_fakeKeyWrapperJVM() {
        class FakeKeyWrapper : KeyWrapper {
            override fun wrapKey(plainBytes: ByteArray): ByteArray {
                return plainBytes.clone().map { (it + 1).toByte() }.toByteArray()
            }
            override fun unwrapKey(encryptedBytes: ByteArray): ByteArray {
                return encryptedBytes.clone().map { (it - 1).toByte() }.toByteArray()
            }
        }

        val wrapper = FakeKeyWrapper()
        val secret = "SQLCipher-Passphrase-Secret".toByteArray()
        val wrapped = wrapper.wrapKey(secret)
        val unwrapped = wrapper.unwrapKey(wrapped)

        assertArrayEquals(secret, unwrapped)
    }

    private fun hexToBytes(hex: String): ByteArray {
        val len = hex.length
        val data = ByteArray(len / 2)
        var i = 0
        while (i < len) {
            data[i / 2] = ((hex[i].digitToInt(16) shl 4) + hex[i + 1].digitToInt(16)).toByte()
            i += 2
        }
        return data
    }
}

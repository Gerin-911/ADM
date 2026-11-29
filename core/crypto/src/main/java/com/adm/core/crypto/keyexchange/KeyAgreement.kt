package com.adm.core.crypto.keyexchange

import com.adm.core.crypto.model.CryptoError
import com.adm.core.crypto.model.SessionRole
import com.google.crypto.tink.subtle.Hkdf
import com.google.crypto.tink.subtle.X25519

object KeyAgreement {

    private val PROTOCOL_SALT = "ADM-v1-Salt-2026".toByteArray(Charsets.UTF_8)
    private val HANDSHAKE_INFO_PREFIX = "ADM-v1-Handshake".toByteArray(Charsets.UTF_8)

    fun executeHandshake(
        myKeyPair: EphemeralKeyPair,
        peerPublicKey: ByteArray,
        peerCommitmentNonce: ByteArray,
        peerCommitmentHash: ByteArray
    ): HandshakeResult {
        // 1. Verify Commitment
        if (!KeyCommitment.verify(peerPublicKey, peerCommitmentNonce, peerCommitmentHash)) {
            throw CryptoError.CommitmentMismatch
        }

        // 2. Lexicographical comparison for role assignment
        val comp = compareUnsigned(myKeyPair.publicKey, peerPublicKey)
        if (comp == 0) {
            throw CryptoError.InvalidKey("Public keys are identical")
        }

        val (pubA, pubB, isMyKeyA) = if (comp < 0) {
            Triple(myKeyPair.publicKey, peerPublicKey, true)
        } else {
            Triple(peerPublicKey, myKeyPair.publicKey, false)
        }

        // 3. Compute Shared Secret with low-order point protection
        val sharedSecret: ByteArray
        try {
            sharedSecret = X25519.computeSharedSecret(myKeyPair.privateKey, peerPublicKey)
        } catch (e: Exception) {
            myKeyPair.privateKey.fill(0)
            throw CryptoError.LowOrderPoint
        } finally {
            myKeyPair.privateKey.fill(0)
        }

        if (sharedSecret.all { it == 0.toByte() }) {
            sharedSecret.fill(0)
            throw CryptoError.LowOrderPoint
        }

        // 4. HKDF Derivation
        val info = HANDSHAKE_INFO_PREFIX + pubA + pubB
        val derived: ByteArray
        try {
            derived = Hkdf.computeHkdf("HmacSha256", sharedSecret, PROTOCOL_SALT, info, 96)
        } finally {
            sharedSecret.fill(0)
        }

        val keyAToB = derived.copyOfRange(0, 32)
        val keyBToA = derived.copyOfRange(32, 64)
        val sasBytes = derived.copyOfRange(64, 96)

        val myRole = if (isMyKeyA) SessionRole.ROLE_A else SessionRole.ROLE_B
        val sendKey = if (isMyKeyA) keyAToB else keyBToA
        val receiveKey = if (isMyKeyA) keyBToA else keyAToB

        return HandshakeResult(
            myRole = myRole,
            sendKey = sendKey,
            receiveKey = receiveKey,
            sasBytes = sasBytes
        )
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val b1 = a[i].toInt() and 0xFF
            val b2 = b[i].toInt() and 0xFF
            if (b1 != b2) return b1 - b2
        }
        return a.size - b.size
    }
}

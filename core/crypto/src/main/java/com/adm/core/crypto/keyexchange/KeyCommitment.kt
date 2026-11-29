package com.adm.core.crypto.keyexchange

import com.google.crypto.tink.subtle.Random
import java.security.MessageDigest

class KeyCommitment(
    val commitmentHash: ByteArray,
    val nonce: ByteArray
) {
    companion object {
        fun create(publicKey: ByteArray): KeyCommitment {
            val nonce = Random.randBytes(16)
            val hash = computeHash(publicKey, nonce)
            return KeyCommitment(hash, nonce)
        }

        fun verify(publicKey: ByteArray, nonce: ByteArray, expectedCommitment: ByteArray): Boolean {
            if (nonce.size != 16) return false
            val computed = computeHash(publicKey, nonce)
            return MessageDigest.isEqual(computed, expectedCommitment)
        }

        private fun computeHash(publicKey: ByteArray, nonce: ByteArray): ByteArray {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(publicKey)
            digest.update(nonce)
            return digest.digest()
        }
    }
}

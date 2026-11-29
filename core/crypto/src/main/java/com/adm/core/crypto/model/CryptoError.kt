package com.adm.core.crypto.model

sealed class CryptoError : Exception() {
    object CommitmentMismatch : CryptoError() {
        private fun readResolve(): Any = CommitmentMismatch
        override val message: String = "Key commitment mismatch"
    }
    object LowOrderPoint : CryptoError() {
        private fun readResolve(): Any = LowOrderPoint
        override val message: String = "Low order point detected in public key or shared secret"
    }
    object CounterExhausted : CryptoError() {
        private fun readResolve(): Any = CounterExhausted
        override val message: String = "Session counter exhausted, re-keying required"
    }
    object SessionClosed : CryptoError() {
        private fun readResolve(): Any = SessionClosed
        override val message: String = "Crypto session is closed"
    }
    object HashMismatch : CryptoError() {
        private fun readResolve(): Any = HashMismatch
        override val message: String = "Ciphertext hash mismatch"
    }
    class InvalidKey(msg: String) : CryptoError() {
        override val message: String = msg
    }
}

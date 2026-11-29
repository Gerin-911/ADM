package com.adm.core.crypto.cipher

sealed class DecryptResult {
    class Ok(val plaintext: ByteArray) : DecryptResult()
    object AuthFailed : DecryptResult() {
        private fun readResolve(): Any = AuthFailed
    }
    object Replay : DecryptResult() {
        private fun readResolve(): Any = Replay
    }
    object SessionClosed : DecryptResult() {
        private fun readResolve(): Any = SessionClosed
    }
}

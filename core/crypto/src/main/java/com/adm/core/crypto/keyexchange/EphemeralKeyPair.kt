package com.adm.core.crypto.keyexchange

import com.google.crypto.tink.subtle.X25519

class EphemeralKeyPair(
    val privateKey: ByteArray,
    val publicKey: ByteArray
) {
    companion object {
        fun generate(): EphemeralKeyPair {
            val priv = X25519.generatePrivateKey()
            val pub = X25519.publicFromPrivate(priv)
            return EphemeralKeyPair(priv, pub)
        }
    }
}

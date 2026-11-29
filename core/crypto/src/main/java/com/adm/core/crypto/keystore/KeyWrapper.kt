package com.adm.core.crypto.keystore

interface KeyWrapper {
    fun wrapKey(plainBytes: ByteArray): ByteArray
    fun unwrapKey(encryptedBytes: ByteArray): ByteArray
}

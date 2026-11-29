package com.adm.core.crypto.cipher

class FileEncryptionResult(
    val fileKey: ByteArray,
    val ciphertextSha256: ByteArray,
    val ciphertextSize: Long
)

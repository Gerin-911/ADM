package com.adm.core.crypto.cipher

import com.adm.core.crypto.model.CryptoError
import com.google.crypto.tink.subtle.AesGcmHkdfStreaming
import com.google.crypto.tink.subtle.Random
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

class FileCipher {
    companion object {
        private const val SEGMENT_SIZE = 4096

        fun encryptStream(
            inputStream: InputStream,
            outputStream: OutputStream,
            associatedData: ByteArray
        ): FileEncryptionResult {
            val fileKey = Random.randBytes(32)
            val streaming = AesGcmHkdfStreaming(fileKey, "HmacSha256", 32, SEGMENT_SIZE, 0)

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytesWritten = 0L

            val countingHashingOutputStream = object : OutputStream() {
                override fun write(b: Int) {
                    digest.update(b.toByte())
                    outputStream.write(b)
                    totalBytesWritten++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    digest.update(b, off, len)
                    outputStream.write(b, off, len)
                    totalBytesWritten += len
                }
                override fun close() {
                    outputStream.close()
                }
                override fun flush() {
                    outputStream.flush()
                }
            }

            val encryptingStream = streaming.newEncryptingStream(countingHashingOutputStream, associatedData)
            inputStream.copyTo(encryptingStream)
            encryptingStream.close()

            val ciphertextSha256 = digest.digest()
            return FileEncryptionResult(fileKey, ciphertextSha256, totalBytesWritten)
        }

        fun decryptStream(
            inputStream: InputStream,
            outputStream: OutputStream,
            fileKey: ByteArray,
            expectedCiphertextSha256: ByteArray,
            associatedData: ByteArray
        ) {
            val ciphertextBytes = inputStream.readBytes()
            val digest = MessageDigest.getInstance("SHA-256")
            val computedHash = digest.digest(ciphertextBytes)

            if (!MessageDigest.isEqual(computedHash, expectedCiphertextSha256)) {
                throw CryptoError.HashMismatch
            }

            val streaming = AesGcmHkdfStreaming(fileKey, "HmacSha256", 32, SEGMENT_SIZE, 0)
            val decryptingStream = streaming.newDecryptingStream(ciphertextBytes.inputStream(), associatedData)
            decryptingStream.copyTo(outputStream)
            decryptingStream.close()
        }
    }
}

package com.adm.core.crypto.cipher

import com.adm.core.crypto.model.CryptoError
import com.adm.core.crypto.model.ProtocolVersion
import com.adm.core.crypto.model.SessionRole
import com.google.crypto.tink.subtle.XChaCha20Poly1305

class SessionCipher(
    private var sendKey: ByteArray,
    private var receiveKey: ByteArray,
    private val roomId: String,
    private val myRole: SessionRole
) {
    private var sendCounter: Long = 0L
    private var highestReceivedCounter: Long = -1L
    private var isClosed: Boolean = false

    private val sendCipher: XChaCha20Poly1305 = XChaCha20Poly1305(sendKey)
    private val receiveCipher: XChaCha20Poly1305 = XChaCha20Poly1305(receiveKey)

    private val directionByte: Byte = if (myRole == SessionRole.ROLE_A) 0x01 else 0x02
    private val peerDirectionByte: Byte = if (myRole == SessionRole.ROLE_A) 0x02 else 0x01

    @Synchronized
    fun encrypt(plaintext: ByteArray): EncryptedPacket {
        if (isClosed) throw CryptoError.SessionClosed
        if (sendCounter >= 0xFFFFFFFFL) {
            throw CryptoError.CounterExhausted
        }

        val padded = applyPadding(plaintext)
        val currentCounter = sendCounter++
        val aad = buildAad(roomId, directionByte, currentCounter)

        val ciphertext = sendCipher.encrypt(padded, aad)
        return EncryptedPacket(currentCounter, ciphertext)
    }

    @Synchronized
    fun decrypt(packet: EncryptedPacket): DecryptResult {
        if (isClosed) return DecryptResult.SessionClosed

        if (packet.counter <= highestReceivedCounter) {
            return DecryptResult.Replay
        }

        val aad = buildAad(roomId, peerDirectionByte, packet.counter)

        val decryptedPadded = try {
            receiveCipher.decrypt(packet.ciphertext, aad)
        } catch (e: Exception) {
            return DecryptResult.AuthFailed
        }

        val plaintext = removePadding(decryptedPadded) ?: return DecryptResult.AuthFailed

        highestReceivedCounter = packet.counter
        return DecryptResult.Ok(plaintext)
    }

    @Synchronized
    fun close() {
        if (!isClosed) {
            isClosed = true
            sendKey.fill(0)
            receiveKey.fill(0)
        }
    }

    internal fun areKeysZeroized(): Boolean {
        return sendKey.all { it == 0.toByte() } && receiveKey.all { it == 0.toByte() }
    }

    private fun buildAad(roomId: String, direction: Byte, counter: Long): ByteArray {
        val roomIdBytes = roomId.toByteArray(Charsets.UTF_8)
        val counterBytes = ByteArray(8) { i ->
            (counter ushr ((7 - i) * 8)).toByte()
        }
        val aad = ByteArray(1 + roomIdBytes.size + 1 + 8)
        aad[0] = ProtocolVersion.V1.id
        System.arraycopy(roomIdBytes, 0, aad, 1, roomIdBytes.size)
        aad[1 + roomIdBytes.size] = direction
        System.arraycopy(counterBytes, 0, aad, 1 + roomIdBytes.size + 1, 8)
        return aad
    }

    private fun applyPadding(data: ByteArray): ByteArray {
        val lengthHeader = ByteArray(2) { i -> (data.size ushr ((1 - i) * 8)).toByte() }
        val payload = lengthHeader + data
        val blockSize = 256
        val remainder = payload.size % blockSize
        val paddingLength = if (remainder == 0) 0 else blockSize - remainder
        val padded = ByteArray(payload.size + paddingLength)
        System.arraycopy(payload, 0, padded, 0, payload.size)
        return padded
    }

    private fun removePadding(padded: ByteArray): ByteArray? {
        if (padded.size < 2 || padded.size % 256 != 0) return null
        val dataSize = ((padded[0].toInt() and 0xFF) shl 8) or (padded[1].toInt() and 0xFF)
        if (dataSize < 0 || 2 + dataSize > padded.size) return null
        return padded.copyOfRange(2, 2 + dataSize)
    }
}

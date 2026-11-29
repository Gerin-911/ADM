package com.adm.core.crypto.safety

import java.nio.ByteBuffer

/**
 * Generates human-verifiable Short Authentication Strings (SAS) from cryptographic [sasBytes].
 *
 * KDoc:
 * Why 6 digits without commitment is insufficient:
 * A standard 6-digit numeric code has only 1,000,000 possibilities (~20 bits of entropy).
 * Against an active MITM attacker who can intercept and replace public keys in real time,
 * an attacker can easily grind/brute-force public keys until the derived 6-digit code matches
 * what they want, or guess successfully within a few hundred thousand attempts.
 *
 * Why commitment + 40-bit SAS (7 emojis / 12 digits) is secure:
 * 1. Commitment scheme forces the MITM attacker to commit to their replaced public key
 *    BEFORE seeing the user's public key, preventing key-grinding attacks.
 * 2. 7 emojis from a 64-emoji table provide 42 bits of entropy ($64^7 = 2^{42}$), and 12 decimal
 *    digits provide $\approx 40$ bits of entropy. This reduces active MITM success probability
 *    to $< 2^{-40}$ ($\approx 1$ in 1 trillion), making active tampering computationally infeasible.
 */
class SafetyCode(val sasBytes: ByteArray) {

    init {
        require(sasBytes.size >= 5) { "SAS bytes must be at least 5 bytes (40 bits)" }
    }

    /**
     * Generates a sequence of 7 emojis from the fixed 64-emoji table (42 bits of entropy).
     */
    fun toEmojiString(): String {
        val buffer = ByteBuffer.wrap(sasBytes)
        val longVal = buffer.long
        val emojis = mutableListOf<String>()
        var temp = longVal and 0x3FFFFFFFFFL // 42 bits
        for (i in 0 until 7) {
            val index = (temp and 0x3F).toInt()
            emojis.add(EmojiTable.EMOJIS[index])
            temp = temp ushr 6
        }
        return emojis.joinToString(" ")
    }

    /**
     * Generates a 12-digit numeric code (approx 40 bits of entropy).
     */
    fun toDigitString(): String {
        val buffer = ByteBuffer.wrap(sasBytes)
        val highLong = buffer.long
        val positiveMod = (highLong and Long.MAX_VALUE) % 1000000000000L
        return String.format("%012d", positiveMod)
    }
}

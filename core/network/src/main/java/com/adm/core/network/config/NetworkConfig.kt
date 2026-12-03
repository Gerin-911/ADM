package com.adm.core.network.config

import okhttp3.CertificatePinner

data class NetworkConfig(
    val baseUrl: String,
    val wsUrl: String,
    val connectTimeoutMs: Long = 10_000L,
    val readTimeoutMs: Long = 10_000L,
    val writeTimeoutMs: Long = 10_000L,
    val pins: List<PinConfig> = emptyList(),
    val isRelease: Boolean = false,
    val maxPayloadSize: Long = 1024 * 1024L
) {
    init {
        if (isRelease && pins.size < 2) {
            throw IllegalArgumentException("At least 2 certificate pins (current + backup) are required in release mode")
        }
    }

    fun toOkHttpCertificatePinner(): CertificatePinner {
        val builder = CertificatePinner.Builder()
        for (pin in pins) {
            builder.add(pin.pattern, pin.pinHash)
        }
        return builder.build()
    }
}

data class PinConfig(
    val pattern: String,
    val pinHash: String
)

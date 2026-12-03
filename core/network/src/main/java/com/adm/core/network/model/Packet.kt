package com.adm.core.network.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class Packet(
    @SerialName("room_id") val roomId: String,
    @SerialName("type") val type: PacketType = PacketType.UNKNOWN,
    @SerialName("nonce") val nonce: String,
    @SerialName("payload") val payload: String,
    @SerialName("ts") val ts: Long
)

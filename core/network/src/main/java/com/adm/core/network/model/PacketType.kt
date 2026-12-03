package com.adm.core.network.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable(with = PacketTypeSerializer::class)
enum class PacketType(val value: String) {
    CHAT("chat"),
    SIGNAL("signal"),
    PING("ping"),
    PONG("pong"),
    UNKNOWN("unknown")
}

object PacketTypeSerializer : KSerializer<PacketType> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("PacketType", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: PacketType) {
        encoder.encodeString(value.value)
    }
    override fun deserialize(decoder: Decoder): PacketType {
        val str = decoder.decodeString()
        return PacketType.entries.find { it.value.equals(str, ignoreCase = true) } ?: PacketType.UNKNOWN
    }
}

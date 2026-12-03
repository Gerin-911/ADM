package com.adm.core.network.model

sealed interface WsEvent {
    data class PacketReceived(val packet: Packet) : WsEvent
    data class ParseError(val rawMessage: String, val error: Throwable) : WsEvent
    data class Closed(val code: Int, val reason: String) : WsEvent
    object SessionExpired : WsEvent
}

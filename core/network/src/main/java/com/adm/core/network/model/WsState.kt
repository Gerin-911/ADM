package com.adm.core.network.model

sealed interface WsState {
    object Disconnected : WsState
    object Connecting : WsState
    object Connected : WsState
    data class Reconnecting(val attempt: Int, val nextDelayMs: Long) : WsState
    data class Failed(val reason: String) : WsState
}

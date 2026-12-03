package com.adm.core.network.websocket

import com.adm.core.network.model.Packet
import com.adm.core.network.model.SendResult
import com.adm.core.network.model.WsEvent
import com.adm.core.network.model.WsState
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

interface WebSocketClient {
    val state: StateFlow<WsState>
    val events: SharedFlow<WsEvent>

    suspend fun connect(url: String)
    suspend fun disconnect()
    fun send(packet: Packet): SendResult
}

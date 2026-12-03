package com.adm.core.network.websocket

import com.adm.core.network.model.Packet
import com.adm.core.network.model.SendResult
import com.adm.core.network.model.WsEvent
import com.adm.core.network.model.WsState
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.*
import java.util.Base64
import kotlin.math.min
import kotlin.random.Random

class RealWebSocketClient(
    private val okHttpClient: OkHttpClient,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true },
    private val maxPayloadSize: Long = 1024 * 1024L,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
    private val initialDelayMs: Long = 1_000L,
    private val maxDelayMs: Long = 30_000L,
    private val stableThresholdMs: Long = 10_000L,
    private val tokenProvider: (suspend () -> String?)? = null
) : WebSocketClient {

    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    private val _state = MutableStateFlow<WsState>(WsState.Disconnected)
    override val state: StateFlow<WsState> = _state

    private val _events = MutableSharedFlow<WsEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<WsEvent> = _events

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var currentUrl: String? = null
    @Volatile
    private var manualDisconnect = false
    private var reconnectJob: Job? = null
    @Volatile
    private var reconnectAttempt = 0
    @Volatile
    private var connectedAtMs = 0L

    override suspend fun connect(url: String) {
        if (!url.startsWith("wss://", ignoreCase = true)) {
            throw IllegalArgumentException("Only wss:// scheme is permitted. Rejected: $url")
        }
        manualDisconnect = false
        currentUrl = url
        reconnectAttempt = 0
        connectedAtMs = 0L
        reconnectJob?.cancel()
        internalConnect(url)
    }

    private suspend fun internalConnect(url: String) {
        if (manualDisconnect) return

        if (reconnectAttempt == 0) {
            _state.value = WsState.Connecting
        }

        val okHttpUrl = url.replace("wss://", "https://")
        val requestBuilder = Request.Builder().url(okHttpUrl)

        if (tokenProvider != null) {
            val token = try {
                tokenProvider.invoke()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                handleClosure(1006, e.message ?: "Token provider error")
                return
            }

            if (manualDisconnect) return

            if (token == null) {
                handleAuthFailure("Token unavailable")
                return
            }

            requestBuilder.header("Authorization", "Bearer $token")
        }

        if (manualDisconnect) return

        val request = requestBuilder.build()

        val wsClient = okHttpClient.newBuilder()
            .pingInterval(15, java.util.concurrent.TimeUnit.SECONDS)
            .build()

        val newWs = wsClient.newWebSocket(request, createWebSocketListener())
        webSocket = newWs
    }

    override suspend fun disconnect() {
        manualDisconnect = true
        reconnectJob?.cancel()
        webSocket?.close(1000, "Client disconnect")
        webSocket = null
        connectedAtMs = 0L
        _state.value = WsState.Disconnected
    }

    override fun send(packet: Packet): SendResult {
        val ws = webSocket ?: return SendResult.NotConnected
        if (_state.value !is WsState.Connected) return SendResult.NotConnected

        return try {
            val rawJson = json.encodeToString(packet)
            val success = ws.send(rawJson)
            if (success) SendResult.Success else SendResult.QueueFull
        } catch (e: Exception) {
            SendResult.NotConnected
        }
    }

    private fun handleAuthFailure(reason: String) {
        reconnectJob?.cancel()
        webSocket?.close(1000, null)
        webSocket = null
        connectedAtMs = 0L
        _state.value = WsState.Failed(reason)
        scope.launch {
            _events.emit(WsEvent.SessionExpired)
        }
    }

    private fun createWebSocketListener() = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (webSocket !== this@RealWebSocketClient.webSocket) return
            connectedAtMs = clock()
            _state.value = WsState.Connected
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== this@RealWebSocketClient.webSocket) return
            try {
                val packet = json.decodeFromString<Packet>(text)
                if (!isValidBase64(packet.nonce) || !isValidBase64(packet.payload)) {
                    scope.launch {
                        _events.emit(WsEvent.ParseError(text, IllegalArgumentException("Invalid base64 in packet")))
                    }
                    return
                }
                if (packet.payload.length.toLong() > maxPayloadSize) {
                    scope.launch {
                        _events.emit(WsEvent.ParseError(text, IllegalArgumentException("Payload exceeds max size")))
                    }
                    return
                }
                scope.launch {
                    _events.emit(WsEvent.PacketReceived(packet))
                }
            } catch (e: Exception) {
                scope.launch {
                    _events.emit(WsEvent.ParseError(text, e))
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== this@RealWebSocketClient.webSocket) return
            if (code in 4001..4003) {
                handleAuthFailure("Session expired ($code)")
                return
            }
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (webSocket !== this@RealWebSocketClient.webSocket) return
            if (code in 4001..4003) {
                handleAuthFailure("Session expired ($code)")
                return
            }
            handleClosure(code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (webSocket !== this@RealWebSocketClient.webSocket) return
            val httpCode = response?.code ?: 0
            if (httpCode == 401 || httpCode == 403) {
                handleAuthFailure("Auth failed ($httpCode)")
                return
            }
            handleClosure(1006, t.message ?: "Network failure")
        }
    }

    private fun handleClosure(code: Int, reason: String) {
        scope.launch {
            _events.emit(WsEvent.Closed(code, reason))
        }

        if (manualDisconnect) {
            _state.value = WsState.Disconnected
            return
        }

        if (code in 4001..4003) {
            handleAuthFailure("Session expired ($code)")
            return
        }

        if (connectedAtMs > 0L && (clock() - connectedAtMs) >= stableThresholdMs) {
            reconnectAttempt = 0
        }
        connectedAtMs = 0L

        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        if (manualDisconnect) return
        reconnectAttempt++
        val delayMs = calculateDelay(reconnectAttempt)
        _state.value = WsState.Reconnecting(reconnectAttempt, delayMs)

        reconnectJob = scope.launch {
            delay(delayMs)
            currentUrl?.let { internalConnect(it) }
        }
    }

    private fun calculateDelay(attempt: Int): Long {
        val exponential = initialDelayMs * (1L shl min(attempt, 30))
        val capped = min(exponential, maxDelayMs)
        return random.nextLong(0, capped + 1)
    }

    private fun isValidBase64(str: String): Boolean {
        return try {
            Base64.getDecoder().decode(str)
            true
        } catch (e: IllegalArgumentException) {
            false
        }
    }
}

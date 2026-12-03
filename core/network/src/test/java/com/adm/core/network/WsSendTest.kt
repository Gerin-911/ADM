package com.adm.core.network

import com.adm.core.network.model.Packet
import com.adm.core.network.model.PacketType
import com.adm.core.network.model.SendResult
import com.adm.core.network.model.WsState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.WebSocket
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/*
  The production catch branch in RealWebSocketClient.send is NOT TESTED.
*/
@OptIn(ExperimentalCoroutinesApi::class)
class WsSendTest {

    private lateinit var httpsSupport: HttpsServerAndClient
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before
    fun setUp() {
        httpsSupport = createHttpsServerAndClient()
        httpsSupport.server.start()
    }

    @After
    fun tearDown() {
        httpsSupport.client.dispatcher.executorService.shutdown()
        httpsSupport.client.connectionPool.evictAll()
        runCatching { httpsSupport.server.shutdown() }
    }

    private suspend fun awaitStates(
        states: CopyOnWriteArrayList<WsState>,
        timeoutMs: Long = 5_000L,
        errorMessage: String,
        predicate: (List<WsState>) -> Boolean
    ) {
        withContext(Dispatchers.Default) {
            val startTime = System.currentTimeMillis()
            while (!predicate(states)) {
                if (System.currentTimeMillis() - startTime > timeoutMs) {
                    fail("Timeout waiting for state condition ($timeoutMs ms): $errorMessage. Current states: $states")
                }
                delay(10)
            }
        }
    }

    private suspend fun awaitMessages(
        messages: CopyOnWriteArrayList<String>,
        timeoutMs: Long = 5_000L,
        errorMessage: String,
        predicate: (List<String>) -> Boolean
    ) {
        withContext(Dispatchers.Default) {
            val startTime = System.currentTimeMillis()
            while (!predicate(messages)) {
                if (System.currentTimeMillis() - startTime > timeoutMs) {
                    fail("Timeout waiting for message condition ($timeoutMs ms): $errorMessage. Current messages: $messages")
                }
                delay(10)
            }
        }
    }

    private val validNonce = Base64.getEncoder().encodeToString("nonce123".toByteArray())
    private val validPayload = Base64.getEncoder().encodeToString("payload123".toByteArray())
    private val samplePacket = Packet(
        roomId = "room_1",
        type = PacketType.CHAT,
        nonce = validNonce,
        payload = validPayload,
        ts = 123456789L
    )

    @Test
    fun testSend_connected_returnsSuccessAndServerReceivesJson() = runTest {
        val listener = httpsSupport.server.enqueueWebSocketUpgrade()
        val client = createTestWebSocketClient(httpsSupport.client)

        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)
            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            val result = client.send(samplePacket)
            assertEquals("Send result when connected must be Success", SendResult.Success, result)

            awaitMessages(listener.messages, errorMessage = "Server receives sent packet message") { list ->
                list.size == 1
            }

            val expectedJson = json.encodeToString(samplePacket)
            assertEquals("Server received message must match encoded packet JSON", expectedJson, listener.messages[0])

            withContext(Dispatchers.Default) {
                delay(300L)
            }
            assertEquals("Server message count must still be 1 after 300 ms", 1, listener.messages.size)
        } finally {
            collectJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testSend_beforeConnect_returnsNotConnected() = runTest {
        val client = createTestWebSocketClient(httpsSupport.client)
        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        try {
            val result = client.send(samplePacket)
            assertEquals("Send result before connect must be NotConnected", SendResult.NotConnected, result)
            assertEquals("Server request count must be 0 before connect", 0, httpsSupport.server.requestCount)
        } finally {
            collectJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testSend_whileReconnecting_returnsNotConnected() = runTest {
        httpsSupport.server.enqueue(MockResponse().setResponseCode(500))
        val client = createTestWebSocketClient(httpsSupport.client)

        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)
            awaitStates(states, errorMessage = "Reconnecting state") { list ->
                list.any { it is WsState.Reconnecting }
            }

            val result = client.send(samplePacket)
            assertEquals("Send result while reconnecting must be NotConnected", SendResult.NotConnected, result)
            assertTrue(
                "Client state must be Reconnecting, but was ${client.state.value}",
                client.state.value is WsState.Reconnecting
            )
        } finally {
            collectJob.cancel()
            client.disconnect()
        }
    }

    private class CustomWebSocketListener : okhttp3.WebSocketListener() {
        val messages = CopyOnWriteArrayList<String>()
        @Volatile
        var serverWebSocket: WebSocket? = null

        override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
            serverWebSocket = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            messages.add(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    }

    // OkHttp closes the socket when the queue limit is exceeded; QueueFull means the connection is dropped and the client reconnects.
    @Test
    fun testSend_payloadOverQueueLimit_returnsQueueFullAndConnectionIsDropped() = runTest {
        val listenerA = CustomWebSocketListener()
        val listenerB = CustomWebSocketListener()
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listenerA))
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listenerB))

        val client = createTestWebSocketClient(httpsSupport.client)

        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)
            awaitStates(states, errorMessage = "First Connected state") { list ->
                list.filterIsInstance<WsState.Connected>().isNotEmpty()
            }

            val bigPayload = "A".repeat(17 * 1024 * 1024)
            val bigPacket = samplePacket.copy(payload = Base64.getEncoder().encodeToString(bigPayload.toByteArray()))

            val queueFullResult = client.send(bigPacket)
            assertEquals("Send result for payload over queue limit must be QueueFull", SendResult.QueueFull, queueFullResult)

            awaitStates(states, errorMessage = "Reconnecting state after queue limit exceeded. Current states: $states") { list ->
                val snap = list.toList()
                val connectedIndex = snap.indexOfFirst { it is WsState.Connected }
                connectedIndex != -1 && snap.drop(connectedIndex + 1).any { it is WsState.Reconnecting }
            }

            awaitStates(states, errorMessage = "Second Connected state") { list ->
                list.filterIsInstance<WsState.Connected>().size >= 2
            }

            val successResult = client.send(samplePacket)
            assertEquals("Send result for small packet after reconnect must be Success", SendResult.Success, successResult)

            awaitMessages(listenerB.messages, errorMessage = "Server B receives small packet message") { list ->
                list.size == 1
            }

            val expectedJson = json.encodeToString(samplePacket)
            assertEquals("Received message must match small packet JSON", expectedJson, listenerB.messages[0])

            withContext(Dispatchers.Default) {
                delay(300L)
            }
            assertEquals("listenerB messages size must be 1", 1, listenerB.messages.size)
            assertTrue("listenerA messages must be empty", listenerA.messages.isEmpty())
            assertEquals("Server request count must be 2", 2, httpsSupport.server.requestCount)
        } finally {
            collectJob.cancel()
            client.disconnect()
        }
    }
}

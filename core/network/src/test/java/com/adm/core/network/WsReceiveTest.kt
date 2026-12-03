package com.adm.core.network

import com.adm.core.network.model.Packet
import com.adm.core.network.model.PacketType
import com.adm.core.network.model.WsEvent
import com.adm.core.network.model.WsState
import com.adm.core.network.websocket.RealWebSocketClient
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class WsReceiveTest {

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

    private fun TestScope.createClientWithMaxPayload(maxPayloadSize: Long = 1024 * 1024L): RealWebSocketClient {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val fakeRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextLong(from: Long, until: Long): Long = 100L
        }
        return RealWebSocketClient(
            okHttpClient = httpsSupport.client,
            json = json,
            maxPayloadSize = maxPayloadSize,
            dispatcher = testDispatcher,
            clock = { testScheduler.currentTime },
            random = fakeRandom,
            initialDelayMs = 1_000L,
            maxDelayMs = 30_000L,
            stableThresholdMs = 10_000L
        )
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

    private suspend fun awaitEvents(
        events: CopyOnWriteArrayList<WsEvent>,
        timeoutMs: Long = 5_000L,
        errorMessage: String,
        predicate: (List<WsEvent>) -> Boolean
    ) {
        withContext(Dispatchers.Default) {
            val startTime = System.currentTimeMillis()
            while (!predicate(events)) {
                if (System.currentTimeMillis() - startTime > timeoutMs) {
                    fail("Timeout waiting for event condition ($timeoutMs ms): $errorMessage. Current events: $events")
                }
                delay(10)
            }
        }
    }

    @Test
    fun testReceive_validPacket_emitsPacketReceived() = runTest {
        val validNonce = Base64.getEncoder().encodeToString("nonce123".toByteArray())
        val validPayload = Base64.getEncoder().encodeToString("payload123".toByteArray())
        val sentPacket = Packet(
            roomId = "room_1",
            type = PacketType.CHAT,
            nonce = validNonce,
            payload = validPayload,
            ts = 123456789L
        )

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(json.encodeToString(sentPacket))
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val client = createClientWithMaxPayload()

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            awaitEvents(events, errorMessage = "PacketReceived event") { list ->
                list.any { it is WsEvent.PacketReceived }
            }

            val receivedEvent = events.filterIsInstance<WsEvent.PacketReceived>().first()
            assertEquals("Received packet must match sent packet", sentPacket, receivedEvent.packet)

            val sizeBeforeWait = events.size
            withContext(Dispatchers.Default) {
                delay(300L)
            }
            assertEquals("Event list size must remain stable after wait", sizeBeforeWait, events.size)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testReceive_malformedJson_emitsParseErrorThenKeepsReceiving() = runTest {
        val validNonce = Base64.getEncoder().encodeToString("nonce123".toByteArray())
        val validPayload = Base64.getEncoder().encodeToString("payload123".toByteArray())
        val validPacket = Packet(
            roomId = "room_1",
            type = PacketType.CHAT,
            nonce = validNonce,
            payload = validPayload,
            ts = 123456789L
        )

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("{not json")
                webSocket.send(json.encodeToString(validPacket))
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val client = createClientWithMaxPayload()

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            awaitEvents(events, errorMessage = "Both ParseError and PacketReceived events") { list ->
                list.size >= 2
            }

            assertTrue("First event must be ParseError", events[0] is WsEvent.ParseError)
            assertTrue("Second event must be PacketReceived", events[1] is WsEvent.PacketReceived)
            assertEquals("Received packet must match valid packet", validPacket, (events[1] as WsEvent.PacketReceived).packet)
            assertEquals("Client state must remain Connected", WsState.Connected, client.state.value)

            val sizeBeforeWait = events.size
            withContext(Dispatchers.Default) {
                delay(300L)
            }
            assertEquals("Event list size must remain stable after wait", sizeBeforeWait, events.size)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testReceive_invalidBase64Nonce_emitsParseError() = runTest {
        val invalidPacket = Packet(
            roomId = "room_1",
            type = PacketType.CHAT,
            nonce = "not_base64!@#",
            payload = Base64.getEncoder().encodeToString("payload123".toByteArray()),
            ts = 123456789L
        )

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(json.encodeToString(invalidPacket))
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val client = createClientWithMaxPayload()

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            awaitEvents(events, errorMessage = "ParseError event for invalid nonce") { list ->
                list.any { it is WsEvent.ParseError }
            }

            val parseErrorEvent = events.filterIsInstance<WsEvent.ParseError>().first()
            val errorMessage = parseErrorEvent.error.message ?: ""
            assertTrue("ParseError message must contain 'Invalid base64', but was: $errorMessage", errorMessage.contains("Invalid base64"))

            val packetReceivedEvents = events.filterIsInstance<WsEvent.PacketReceived>()
            assertTrue("No PacketReceived event must be emitted for invalid nonce", packetReceivedEvents.isEmpty())

            val sizeBeforeWait = events.size
            withContext(Dispatchers.Default) {
                delay(300L)
            }
            assertEquals("Event list size must remain stable after wait", sizeBeforeWait, events.size)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testReceive_invalidBase64Payload_emitsParseError() = runTest {
        val invalidPacket = Packet(
            roomId = "room_1",
            type = PacketType.CHAT,
            nonce = Base64.getEncoder().encodeToString("nonce123".toByteArray()),
            payload = "not_base64!@#",
            ts = 123456789L
        )

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(json.encodeToString(invalidPacket))
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val client = createClientWithMaxPayload()

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            awaitEvents(events, errorMessage = "ParseError event for invalid payload") { list ->
                list.any { it is WsEvent.ParseError }
            }

            val parseErrorEvent = events.filterIsInstance<WsEvent.ParseError>().first()
            val errorMessage = parseErrorEvent.error.message ?: ""
            assertTrue("ParseError message must contain 'Invalid base64', but was: $errorMessage", errorMessage.contains("Invalid base64"))

            val packetReceivedEvents = events.filterIsInstance<WsEvent.PacketReceived>()
            assertTrue("No PacketReceived event must be emitted for invalid payload", packetReceivedEvents.isEmpty())

            val sizeBeforeWait = events.size
            withContext(Dispatchers.Default) {
                delay(300L)
            }
            assertEquals("Event list size must remain stable after wait", sizeBeforeWait, events.size)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testReceive_payloadOverMax_emitsParseError() = runTest {
        val maxPayloadSize = 16L
        // valid base64 payload whose string length is > 16 (length 28)
        val overMaxPayload = Base64.getEncoder().encodeToString("12345678901234567890".toByteArray())
        val validNonce = Base64.getEncoder().encodeToString("nonce123".toByteArray())
        val overMaxPacket = Packet(
            roomId = "room_1",
            type = PacketType.CHAT,
            nonce = validNonce,
            payload = overMaxPayload,
            ts = 123456789L
        )

        // control packet payload length == 16 and valid base64
        val controlPayload = Base64.getEncoder().encodeToString("12345678901".toByteArray())
        val controlPacket = Packet(
            roomId = "room_1",
            type = PacketType.CHAT,
            nonce = validNonce,
            payload = controlPayload,
            ts = 123456789L
        )

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(json.encodeToString(overMaxPacket))
                webSocket.send(json.encodeToString(controlPacket))
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val client = createClientWithMaxPayload(maxPayloadSize = maxPayloadSize)

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { events.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            awaitEvents(events, errorMessage = "Both ParseError (over max) and PacketReceived (control) events") { list ->
                list.size >= 2
            }

            val parseErrorEvent = events.filterIsInstance<WsEvent.ParseError>().first()
            val errorMessage = parseErrorEvent.error.message ?: ""
            assertTrue("ParseError message must contain 'Payload exceeds max size', but was: $errorMessage", errorMessage.contains("Payload exceeds max size"))

            val packetReceivedEvents = events.filterIsInstance<WsEvent.PacketReceived>()
            assertTrue("Control packet (length equal to maxPayloadSize) must be accepted", packetReceivedEvents.size == 1)
            assertEquals("Received control packet must match controlPacket", controlPacket, packetReceivedEvents[0].packet)

            assertTrue("First event must be ParseError", events[0] is WsEvent.ParseError)
            assertTrue("Second event must be PacketReceived", events[1] is WsEvent.PacketReceived)

            val sizeBeforeWait = events.size
            withContext(Dispatchers.Default) {
                delay(300L)
            }
            assertEquals("Event list size must remain stable after wait", sizeBeforeWait, events.size)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }
}

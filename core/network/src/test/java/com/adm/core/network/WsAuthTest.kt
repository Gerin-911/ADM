package com.adm.core.network

import com.adm.core.network.model.WsEvent
import com.adm.core.network.model.WsState
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
class WsAuthTest {

    private lateinit var httpsSupport: HttpsServerAndClient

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
    fun testAuth_serverClose4001_sessionExpiredNoReconnect() = runTest {
        val serverWsRef = AtomicReference<WebSocket?>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsRef.set(webSocket)
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val client = createTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 300L,
            initialDelayMs = 300L,
            maxDelayMs = 1_000L,
            stableThresholdMs = 10_000L
        )

        // Use UNDISPATCHED start to ensure collection begins immediately before connect() without suspension delay, avoiding lost events on replay-less SharedFlow.
        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { state ->
                states.add(state)
            }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { event ->
                events.add(event)
            }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state before server close") { list ->
                list.any { it is WsState.Connected }
            }

            val serverWs = requireNotNull(serverWsRef.get()) { "Server websocket reference must not be null" }
            serverWs.close(4001, "token expired")

            awaitStates(states, errorMessage = "Failed state with 4001 error") { list ->
                list.any { state -> state is WsState.Failed && state.reason.contains("4001") }
            }

            awaitEvents(events, errorMessage = "SessionExpired event") { list ->
                list.contains(WsEvent.SessionExpired)
            }

            val failedState = states.last { it is WsState.Failed } as WsState.Failed
            assertTrue("Failed reason must contain 4001, but was ${failedState.reason}", failedState.reason.contains("4001"))

            assertEquals("Events must contain single SessionExpired", listOf(WsEvent.SessionExpired), events.toList())

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue("No Reconnecting state must appear for 4001 close", reconnectingStates.isEmpty())

            val statesSizeBeforeWait = states.size

            withContext(Dispatchers.Default) {
                delay(1_000L)
            }

            assertEquals("State must remain Failed after waiting 1000ms", failedState, client.state.value)
            assertEquals("No new states must be added after waiting 1000ms", statesSizeBeforeWait, states.size)
            assertEquals("Server request count must remain 1", 1, httpsSupport.server.requestCount)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testAuth_upgradeHttp401_sessionExpiredNoReconnect() = runTest {
        httpsSupport.server.enqueue(MockResponse().setResponseCode(401))

        val client = createTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 300L,
            initialDelayMs = 300L,
            maxDelayMs = 1_000L,
            stableThresholdMs = 10_000L
        )

        // Use UNDISPATCHED start to ensure collection begins immediately before connect() without suspension delay, avoiding lost events on replay-less SharedFlow.
        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { state ->
                states.add(state)
            }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { event ->
                events.add(event)
            }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Failed state with 401 error") { list ->
                list.any { state -> state is WsState.Failed && state.reason.contains("401") }
            }

            awaitEvents(events, errorMessage = "SessionExpired event for 401") { list ->
                list.contains(WsEvent.SessionExpired)
            }

            val failedState = states.last { it is WsState.Failed } as WsState.Failed
            assertTrue("Failed reason must contain 401, but was ${failedState.reason}", failedState.reason.contains("401"))

            assertEquals("Events must contain single SessionExpired", listOf(WsEvent.SessionExpired), events.toList())

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue("No Reconnecting state must appear for 401 response", reconnectingStates.isEmpty())

            val statesSizeBeforeWait = states.size

            withContext(Dispatchers.Default) {
                delay(1_000L)
            }

            assertEquals("State must remain Failed after waiting 1000ms", failedState, client.state.value)
            assertEquals("No new states must be added after waiting 1000ms", statesSizeBeforeWait, states.size)
            assertEquals("Server request count must remain 1", 1, httpsSupport.server.requestCount)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testAuth_upgradeHttp403_sessionExpiredNoReconnect() = runTest {
        httpsSupport.server.enqueue(MockResponse().setResponseCode(403))

        val client = createTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 300L,
            initialDelayMs = 300L,
            maxDelayMs = 1_000L,
            stableThresholdMs = 10_000L
        )

        // Use UNDISPATCHED start to ensure collection begins immediately before connect() without suspension delay, avoiding lost events on replay-less SharedFlow.
        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { state ->
                states.add(state)
            }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { event ->
                events.add(event)
            }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Failed state with 403 error") { list ->
                list.any { state -> state is WsState.Failed && state.reason.contains("403") }
            }

            awaitEvents(events, errorMessage = "SessionExpired event for 403") { list ->
                list.contains(WsEvent.SessionExpired)
            }

            val failedState = states.last { it is WsState.Failed } as WsState.Failed
            assertTrue("Failed reason must contain 403, but was ${failedState.reason}", failedState.reason.contains("403"))

            assertEquals("Events must contain single SessionExpired", listOf(WsEvent.SessionExpired), events.toList())

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue("No Reconnecting state must appear for 403 response", reconnectingStates.isEmpty())

            val statesSizeBeforeWait = states.size

            withContext(Dispatchers.Default) {
                delay(1_000L)
            }

            assertEquals("State must remain Failed after waiting 1000ms", failedState, client.state.value)
            assertEquals("No new states must be added after waiting 1000ms", statesSizeBeforeWait, states.size)
            assertEquals("Server request count must remain 1", 1, httpsSupport.server.requestCount)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testAuth_serverClose1001_isNotAuthFailure() = runTest {
        val serverWsRef = AtomicReference<WebSocket?>()
        val listener1 = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsRef.set(webSocket)
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener1))

        val listener2 = httpsSupport.server.enqueueWebSocketUpgrade()

        val client = createTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 300L,
            initialDelayMs = 300L,
            maxDelayMs = 1_000L,
            stableThresholdMs = 10_000L
        )

        // Use UNDISPATCHED start to ensure collection begins immediately before connect() without suspension delay, avoiding lost events on replay-less SharedFlow.
        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { state ->
                states.add(state)
            }
        }

        val events = CopyOnWriteArrayList<WsEvent>()
        val eventsJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.events.collect { event ->
                events.add(event)
            }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "First Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            val serverWs = requireNotNull(serverWsRef.get()) { "Server websocket reference must not be null" }
            serverWs.close(1001, "going away")

            awaitStates(states, errorMessage = "Reconnecting state") { list ->
                list.any { it is WsState.Reconnecting }
            }

            awaitStates(states, errorMessage = "Second Connected state") { list ->
                list.count { it is WsState.Connected } >= 2
            }

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue("Reconnecting state must appear for 1001 close", reconnectingStates.isNotEmpty())
            assertEquals("Expected Reconnecting(1, 300L)", WsState.Reconnecting(1, 300L), reconnectingStates.first())

            val sessionExpiredEvents = events.filterIsInstance<WsEvent.SessionExpired>()
            assertTrue("SessionExpired must NOT be emitted for 1001 close", sessionExpiredEvents.isEmpty())

            assertTrue("Server request count must be at least 2", httpsSupport.server.requestCount >= 2)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
            listener2.closeServer(1000, "Server close")
        }
    }
}


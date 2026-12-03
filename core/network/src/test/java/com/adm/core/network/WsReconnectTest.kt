package com.adm.core.network

import com.adm.core.network.model.WsState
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
class WsReconnectTest {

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

    @Test
    fun testReconnect_upgradeRejectedHttp500_reconnectsWithBackoff() = runTest {
        httpsSupport.server.enqueue(MockResponse().setResponseCode(500))

        val listener2 = httpsSupport.server.enqueueWebSocketUpgrade()

        val client = createTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 300L,
            initialDelayMs = 300L,
            maxDelayMs = 1_000L,
            stableThresholdMs = 10_000L
        )

        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default) {
            client.state.collect { state ->
                states.add(state)
            }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Reconnecting state") { list ->
                list.any { it is WsState.Reconnecting }
            }

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            // Virtual time starts at 0 and the only virtual delay in this scenario is the single reconnect delay of 300 ms.
            assertTrue(
                "virtual time must advance by at least the reconnect delay (300 ms), but was ${testScheduler.currentTime}",
                testScheduler.currentTime >= 300L
            )

            // Hand-calculated expected delay for attempt 1:
            // exponential = initialDelayMs * (1L shl min(attempt, 30)) = 300 * 2 = 600
            // capped = min(600, 1000) = 600
            // random.nextLong(0, 601) -> fake returns 300
            // expected Reconnecting(1, 300L)
            val expectedReconnectingState = WsState.Reconnecting(1, 300L)

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue(
                "Reconnecting state must appear during reconnect flow",
                reconnectingStates.isNotEmpty()
            )
            assertEquals(expectedReconnectingState, reconnectingStates.first())

            val connectedIndices = states.mapIndexedNotNull { index, state ->
                if (state is WsState.Connected) index else null
            }
            val reconnectingIndex = states.indexOfFirst { it is WsState.Reconnecting }

            assertTrue(
                "No Connected state must appear before Reconnecting state",
                connectedIndices.isNotEmpty() && reconnectingIndex < connectedIndices[0]
            )

            assertTrue(
                "Expected server request count to be at least 2, but was ${httpsSupport.server.requestCount}",
                httpsSupport.server.requestCount >= 2
            )
        } finally {
            collectJob.cancel()
            client.disconnect()
            listener2.closeServer(1000, "Server close")
        }
    }

    @Test
    fun testReconnect_gracefulServerClose_reconnectsWithBackoff() = runTest {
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

        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default) {
            client.state.collect { state ->
                states.add(state)
            }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "First Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            val serverWs = requireNotNull(serverWsRef.get()) { "server websocket not captured" }
            serverWs.close(1001, "going away")

            awaitStates(states, errorMessage = "Reconnecting state") { list ->
                list.any { it is WsState.Reconnecting }
            }

            awaitStates(states, errorMessage = "Second Connected state") { list ->
                list.count { it is WsState.Connected } >= 2
            }

            // Virtual time starts at 0 and the only virtual delay in this scenario is the single reconnect delay of 300 ms.
            assertTrue(
                "virtual time must advance by at least the reconnect delay (300 ms), but was ${testScheduler.currentTime}",
                testScheduler.currentTime >= 300L
            )

            // Hand-calculated expected delay for attempt 1:
            // exponential = initialDelayMs * (1L shl min(attempt, 30)) = 300 * 2 = 600
            // capped = min(600, 1000) = 600
            // random.nextLong(0, 601) -> fake returns 300
            // expected Reconnecting(1, 300L)
            val expectedReconnectingState = WsState.Reconnecting(1, 300L)

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue(
                "Reconnecting state must appear during reconnect flow",
                reconnectingStates.isNotEmpty()
            )
            assertEquals(expectedReconnectingState, reconnectingStates.first())

            val connectedIndices = states.mapIndexedNotNull { index, state ->
                if (state is WsState.Connected) index else null
            }
            val reconnectingIndex = states.indexOfFirst { it is WsState.Reconnecting }

            assertTrue(
                "First Connected state must appear before Reconnecting state",
                connectedIndices.isNotEmpty() && connectedIndices[0] < reconnectingIndex
            )
            assertTrue(
                "Reconnecting state must appear before second Connected state",
                connectedIndices.size >= 2 && reconnectingIndex < connectedIndices[1]
            )

            assertTrue(
                "Expected server request count to be at least 2, but was ${httpsSupport.server.requestCount}",
                httpsSupport.server.requestCount >= 2
            )
        } finally {
            collectJob.cancel()
            client.disconnect()
            listener2.closeServer(1000, "Server close")
        }
    }
}

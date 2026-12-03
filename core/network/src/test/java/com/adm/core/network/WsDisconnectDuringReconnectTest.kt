package com.adm.core.network

import com.adm.core.network.model.WsState
import com.adm.core.network.websocket.RealWebSocketClient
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
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class WsDisconnectDuringReconnectTest {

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
    fun testDisconnect_duringReconnecting_cancelsPendingReconnect() = runTest {
        val serverWsRef = AtomicReference<WebSocket?>()
        val listener1 = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsRef.set(webSocket)
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener1))

        val listener2 = httpsSupport.server.enqueueWebSocketUpgrade()

        val nextLongCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val fakeRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextLong(from: Long, until: Long): Long {
                nextLongCalls.incrementAndGet()
                return 1_500L
            }
        }

        val client = RealWebSocketClient(
            okHttpClient = httpsSupport.client,
            dispatcher = Dispatchers.Default,
            clock = System::currentTimeMillis,
            random = fakeRandom,
            initialDelayMs = 1_500L,
            maxDelayMs = 5_000L,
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

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            val serverWs = requireNotNull(serverWsRef.get()) { "server websocket not captured" }
            serverWs.close(1001, "going away")

            awaitStates(states, errorMessage = "Reconnecting state") { list ->
                list.any { it is WsState.Reconnecting }
            }

            // Hand-calculated expected delay for attempt 1:
            // exponential = initialDelayMs * (1L shl min(attempt, 30)) = 1500 * 2 = 3000
            // capped = min(3000, 5000) = 3000
            // random.nextLong(0, 3001) -> fake returns 1500
            // expected Reconnecting(1, 1_500L)
            val expectedReconnectingState = WsState.Reconnecting(1, 1_500L)

            val currentReconnecting = states.filterIsInstance<WsState.Reconnecting>().firstOrNull()
            assertEquals(
                "State during reconnect must match expected Reconnecting(1, 1500L)",
                expectedReconnectingState,
                currentReconnecting
            )

            assertEquals(
                "calculateDelay must draw random once per reconnect schedule",
                1,
                nextLongCalls.get()
            )

            client.disconnect()

            awaitStates(states, errorMessage = "Disconnected state") { list ->
                list.lastOrNull() is WsState.Disconnected
            }

            val indexAfterDisconnect = states.size

            withContext(Dispatchers.Default) {
                delay(2_500L)
            }

            assertEquals(
                "Client state must remain Disconnected",
                WsState.Disconnected,
                client.state.value
            )

            val statesAfterDisconnect = states.toList().drop(indexAfterDisconnect)
            val forbiddenStatesAfterDisconnect = statesAfterDisconnect.filter {
                it is WsState.Connecting || it is WsState.Reconnecting || it is WsState.Connected
            }

            assertTrue(
                "No Connecting, Reconnecting or Connected state must appear after disconnect(), but saw: $forbiddenStatesAfterDisconnect",
                forbiddenStatesAfterDisconnect.isEmpty()
            )

            assertEquals(
                "Server request count must remain 1 after cancellation of pending reconnect",
                1,
                httpsSupport.server.requestCount
            )
        } finally {
            collectJob.cancel()
            client.disconnect()
            listener2.closeServer(1000, "Server close")
        }
    }
}

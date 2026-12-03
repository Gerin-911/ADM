package com.adm.core.network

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

/*
  Hand-calculated backoff delay derivation:
  delay(attempt) = min(1000 * 2^attempt, 30000); random.nextLong(0, capped + 1) -> returns capped
  attempt 1: until 2001,  delay 2000
  attempt 2: until 4001,  delay 4000
  attempt 3: until 8001,  delay 8000
  attempt 4: until 16001, delay 16000
  attempt 5: until 30001, delay 30000 (32000 capped)
  attempt 6: until 30001, delay 30000 (64000 capped)
  virtual time when Reconnecting(6, ...) is first emitted: 2000 + 4000 + 8000 + 16000 + 30000 = 60000
*/

@OptIn(ExperimentalCoroutinesApi::class)
class WsBackoffTest {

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

    private data class RandomRecord(
        val untilValues: CopyOnWriteArrayList<Pair<Long, Long>> = CopyOnWriteArrayList()
    ) {
        val random = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextLong(from: Long, until: Long): Long {
                untilValues.add(Pair(from, until))
                return until - 1
            }
        }
    }

    private fun TestScope.createBackoffClient(record: RandomRecord): RealWebSocketClient {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        return RealWebSocketClient(
            okHttpClient = httpsSupport.client,
            dispatcher = testDispatcher,
            clock = { testScheduler.currentTime },
            random = record.random,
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

    @Test
    fun testBackoff_consecutiveFailures_followsHandCalculatedSequenceAndCap() = runTest {
        repeat(6) {
            httpsSupport.server.enqueue(MockResponse().setResponseCode(500))
        }

        val record = RandomRecord()
        val client = createBackoffClient(record)

        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "six Reconnecting states") { list ->
                list.filterIsInstance<WsState.Reconnecting>().size >= 6
            }

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            val firstSixReconnecting = reconnectingStates.take(6)

            val expectedStates = listOf(
                WsState.Reconnecting(1, 2000L),
                WsState.Reconnecting(2, 4000L),
                WsState.Reconnecting(3, 8000L),
                WsState.Reconnecting(4, 16000L),
                WsState.Reconnecting(5, 30000L),
                WsState.Reconnecting(6, 30000L)
            )

            assertEquals("Reconnecting states sequence must match hand-calculated values", expectedStates, firstSixReconnecting)

            val firstSixUntil = record.untilValues.map { it.second }.take(6)
            val expectedUntil = listOf(2001L, 4001L, 8001L, 16001L, 30001L, 30001L)

            assertEquals("Random until values must match hand-calculated limits", expectedUntil, firstSixUntil)

            assertTrue(
                "Virtual time must be at least 60000 ms, but was ${testScheduler.currentTime}",
                testScheduler.currentTime >= 60_000L
            )
        } finally {
            collectJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testBackoff_closeRightAfterOpen_doesNotResetAttempt() = runTest {
        httpsSupport.server.enqueue(MockResponse().setResponseCode(500))

        val serverWsRef = AtomicReference<WebSocket?>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsRef.set(webSocket)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val record = RandomRecord()
        val client = createBackoffClient(record)

        val states = CopyOnWriteArrayList<WsState>()
        val collectJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state after initial failure") { list ->
                list.any { it is WsState.Connected }
            }

            val t0 = testScheduler.currentTime
            assertTrue("Virtual time at connection must be at least 2000 ms, but was $t0", t0 >= 2000L)

            val serverWs = requireNotNull(serverWsRef.get()) { "Server WebSocket must be captured" }
            serverWs.close(1000, "test close")

            awaitStates(states, errorMessage = "Reconnecting state after close") { list ->
                val snap = list.toList()
                val connectedIndex = snap.indexOfFirst { it is WsState.Connected }
                connectedIndex != -1 && snap.drop(connectedIndex + 1).any { it is WsState.Reconnecting }
            }

            val snapAfter = states.toList()
            val connectedIndex = snapAfter.indexOfFirst { it is WsState.Connected }
            val reconnectingAfterConnected = snapAfter.drop(connectedIndex + 1)
                .filterIsInstance<WsState.Reconnecting>()
                .first()

            assertEquals("Reconnecting state after close right after open must be attempt 2 with 4000L delay", WsState.Reconnecting(2, 4000L), reconnectingAfterConnected)
        } finally {
            collectJob.cancel()
            client.disconnect()
            serverWsRef.get()?.close(1000, "tearDown")
        }
    }

    @Test
    fun testBackoff_stableForThreshold_resetsAttempt() = runTest {
        httpsSupport.server.enqueue(MockResponse().setResponseCode(500))

        val serverWsRef = AtomicReference<WebSocket?>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsRef.set(webSocket)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val record = RandomRecord()
        val client = createBackoffClient(record)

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

            val t0 = testScheduler.currentTime
            assertTrue("Virtual time at connection must be at least 2000 ms, but was $t0", t0 >= 2000L)

            delay(10_000L)

            val serverWs = requireNotNull(serverWsRef.get()) { "Server WebSocket must be captured" }
            serverWs.close(1000, "test close after threshold")

            awaitStates(states, errorMessage = "Reconnecting state after stable period") { list ->
                val snap = list.toList()
                val connectedIndex = snap.indexOfFirst { it is WsState.Connected }
                connectedIndex != -1 && snap.drop(connectedIndex + 1).any { it is WsState.Reconnecting }
            }

            val snapAfter = states.toList()
            val connectedIndex = snapAfter.indexOfFirst { it is WsState.Connected }
            val reconnectingAfterConnected = snapAfter.drop(connectedIndex + 1)
                .filterIsInstance<WsState.Reconnecting>()
                .first()

            assertEquals("Reconnecting state after stable threshold must reset attempt to 1 with 2000L delay", WsState.Reconnecting(1, 2000L), reconnectingAfterConnected)
        } finally {
            collectJob.cancel()
            client.disconnect()
            serverWsRef.get()?.close(1000, "tearDown")
        }
    }

    @Test
    fun testBackoff_stableJustBelowThreshold_doesNotResetAttempt() = runTest {
        httpsSupport.server.enqueue(MockResponse().setResponseCode(500))

        val serverWsRef = AtomicReference<WebSocket?>()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsRef.set(webSocket)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val record = RandomRecord()
        val client = createBackoffClient(record)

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

            val t0 = testScheduler.currentTime
            assertTrue("Virtual time at connection must be at least 2000 ms, but was $t0", t0 >= 2000L)

            delay(9_999L)

            val serverWs = requireNotNull(serverWsRef.get()) { "Server WebSocket must be captured" }
            serverWs.close(1000, "test close below threshold")

            awaitStates(states, errorMessage = "Reconnecting state below threshold") { list ->
                val snap = list.toList()
                val connectedIndex = snap.indexOfFirst { it is WsState.Connected }
                connectedIndex != -1 && snap.drop(connectedIndex + 1).any { it is WsState.Reconnecting }
            }

            val snapAfter = states.toList()
            val connectedIndex = snapAfter.indexOfFirst { it is WsState.Connected }
            val reconnectingAfterConnected = snapAfter.drop(connectedIndex + 1)
                .filterIsInstance<WsState.Reconnecting>()
                .first()

            assertEquals("Reconnecting state just below stable threshold must not reset attempt, keeping attempt 2 with 4000L delay", WsState.Reconnecting(2, 4000L), reconnectingAfterConnected)
        } finally {
            collectJob.cancel()
            client.disconnect()
            serverWsRef.get()?.close(1000, "tearDown")
        }
    }
}

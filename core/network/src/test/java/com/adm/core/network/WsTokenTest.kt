package com.adm.core.network

import com.adm.core.network.model.WsEvent
import com.adm.core.network.model.WsState
import com.adm.core.network.websocket.RealWebSocketClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class WsTokenTest {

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

    private suspend fun observeNoReconnectOrRequests(
        states: CopyOnWriteArrayList<WsState>,
        server: okhttp3.mockwebserver.MockWebServer,
        durationMs: Long = 500L
    ) {
        withContext(Dispatchers.Default) {
            val startTime = System.currentTimeMillis()
            while (System.currentTimeMillis() - startTime < durationMs) {
                val reconnecting = states.filterIsInstance<WsState.Reconnecting>()
                assertTrue("No Reconnecting state must appear during observation window", reconnecting.isEmpty())
                assertEquals("Server request count must remain 0 during observation window", 0, server.requestCount)
                delay(20)
            }
        }
    }

    private fun TestScope.createTokenTestWebSocketClient(
        okHttpClient: OkHttpClient,
        fixedRandomValue: Long = 100L,
        initialDelayMs: Long = 1_000L,
        maxDelayMs: Long = 30_000L,
        stableThresholdMs: Long = 10_000L,
        tokenProvider: (suspend () -> String?)? = null
    ): RealWebSocketClient {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val fakeRandom = object : Random() {
            override fun nextBits(bitCount: Int): Int = 0
            override fun nextLong(from: Long, until: Long): Long = fixedRandomValue
        }
        return RealWebSocketClient(
            okHttpClient = okHttpClient,
            dispatcher = testDispatcher,
            clock = { testScheduler.currentTime },
            random = fakeRandom,
            initialDelayMs = initialDelayMs,
            maxDelayMs = maxDelayMs,
            stableThresholdMs = stableThresholdMs,
            tokenProvider = tokenProvider
        )
    }

    @Test
    fun testToken_headerSentOnUpgrade() = runTest {
        httpsSupport.server.enqueueWebSocketUpgrade()

        val client = createTokenTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            tokenProvider = { "tok-1" }
        )

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            val recordedRequest = httpsSupport.server.takeRequest()
            val authHeader = recordedRequest.getHeader("Authorization")
            assertEquals("Authorization header must be Bearer tok-1", "Bearer tok-1", authHeader)
        } finally {
            statesJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testToken_noProvider_noAuthorizationHeader() = runTest {
        httpsSupport.server.enqueueWebSocketUpgrade()

        val client = createTokenTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            tokenProvider = null
        )

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            val recordedRequest = httpsSupport.server.takeRequest()
            val authHeader = recordedRequest.getHeader("Authorization")
            assertNull("Authorization header must be null when tokenProvider is null", authHeader)
        } finally {
            statesJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testToken_reconnectCallsProviderAgain() = runTest {
        val listener1 = httpsSupport.server.enqueueWebSocketUpgrade()
        val listener2 = httpsSupport.server.enqueueWebSocketUpgrade()

        val callCount = AtomicInteger(0)
        val client = createTokenTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 300L,
            initialDelayMs = 300L,
            maxDelayMs = 1_000L,
            stableThresholdMs = 10_000L,
            tokenProvider = {
                val count = callCount.incrementAndGet()
                if (count == 1) "tok-1" else "tok-2"
            }
        )

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "First Connected state") { list ->
                list.any { it is WsState.Connected }
            }

            val req1 = httpsSupport.server.takeRequest()
            assertEquals("First request auth", "Bearer tok-1", req1.getHeader("Authorization"))

            listener1.closeServer(1001, "Server close")

            awaitStates(states, errorMessage = "Second Connected state") { list ->
                list.count { it is WsState.Connected } >= 2
            }

            val req2 = httpsSupport.server.takeRequest()
            assertEquals("Second request auth", "Bearer tok-2", req2.getHeader("Authorization"))
            assertTrue("Provider call count must be at least 2", callCount.get() >= 2)
        } finally {
            statesJob.cancel()
            client.disconnect()
            listener2.closeServer(1000, "Server close")
        }
    }

    @Test
    fun testToken_providerReturnsNull_noSocketOpened() = runTest {
        val client = createTokenTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            tokenProvider = { null }
        )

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

            awaitStates(states, errorMessage = "Failed state when token is null") { list ->
                list.any { it is WsState.Failed }
            }

            awaitEvents(events, errorMessage = "SessionExpired event") { list ->
                list.contains(WsEvent.SessionExpired)
            }

            advanceUntilIdle()
            observeNoReconnectOrRequests(states, httpsSupport.server, 500L)

            val failedState = states.last { it is WsState.Failed } as WsState.Failed
            assertTrue("Failed reason must not contain token values", !failedState.reason.contains("tok-"))

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue("No Reconnecting state must appear", reconnectingStates.isEmpty())

            assertEquals("Server request count must be 0", 0, httpsSupport.server.requestCount)
        } finally {
            statesJob.cancel()
            eventsJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testToken_providerThrows_entersBackoff() = runTest {
        httpsSupport.server.enqueueWebSocketUpgrade()

        val callCount = AtomicInteger(0)
        val client = createTokenTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 300L,
            initialDelayMs = 300L,
            maxDelayMs = 1_000L,
            stableThresholdMs = 10_000L,
            tokenProvider = {
                val count = callCount.incrementAndGet()
                if (count == 1) {
                    throw IOException("boom")
                } else {
                    "tok-1"
                }
            }
        )

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            client.connect(wsUrl)

            awaitStates(states, errorMessage = "Reconnecting state after exception") { list ->
                list.any { it is WsState.Reconnecting }
            }

            awaitStates(states, errorMessage = "Connected state after retry") { list ->
                list.any { it is WsState.Connected }
            }

            val req = httpsSupport.server.takeRequest()
            assertEquals("Request after retry auth", "Bearer tok-1", req.getHeader("Authorization"))
            assertTrue("Provider call count must be >= 2", callCount.get() >= 2)
        } finally {
            statesJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testToken_disconnectWhileProviderWaiting_noSocketOpened() = runTest {
        val deferred = CompletableDeferred<String?>()
        val client = createTokenTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            tokenProvider = { deferred.await() }
        )

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            val connectJob = launch {
                client.connect(wsUrl)
            }

            awaitStates(states, errorMessage = "Connecting state") { list ->
                list.any { it is WsState.Connecting }
            }

            client.disconnect()
            deferred.complete("tok-1")
            connectJob.join()
            advanceUntilIdle()

            observeNoReconnectOrRequests(states, httpsSupport.server, 500L)

            assertEquals("Server request count must be 0", 0, httpsSupport.server.requestCount)
            assertEquals("State must be Disconnected", WsState.Disconnected, client.state.value)
        } finally {
            statesJob.cancel()
            client.disconnect()
        }
    }

    @Test
    fun testToken_cancelWhileProviderWaiting_noReconnect() = runTest {
        val deferred = CompletableDeferred<String?>()
        val client = createTokenTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            tokenProvider = { deferred.await() }
        )

        val states = CopyOnWriteArrayList<WsState>()
        val statesJob = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            client.state.collect { states.add(it) }
        }

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        try {
            val connectJob = launch {
                client.connect(wsUrl)
            }

            awaitStates(states, errorMessage = "Connecting state") { list ->
                list.any { it is WsState.Connecting }
            }

            connectJob.cancel()
            deferred.complete("tok-1")
            connectJob.join()
            advanceUntilIdle()

            observeNoReconnectOrRequests(states, httpsSupport.server, 500L)

            val reconnectingStates = states.filterIsInstance<WsState.Reconnecting>()
            assertTrue("No Reconnecting state must appear when connect is cancelled", reconnectingStates.isEmpty())
            assertEquals("Server request count must be 0", 0, httpsSupport.server.requestCount)
        } finally {
            statesJob.cancel()
            client.disconnect()
        }
    }
}

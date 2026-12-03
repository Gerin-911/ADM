package com.adm.core.network

import com.adm.core.network.model.WsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse

@OptIn(ExperimentalCoroutinesApi::class)
class WsDisconnectTest {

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

    @Test
    fun testDisconnect_afterConnected_noReconnectEvenPastMaxBackoff() = runTest {
        val serverWsRef = AtomicReference<WebSocket?>()
        val closeCodeRef = AtomicInteger(-1)
        val closeLatch = CountDownLatch(1)

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                serverWsRef.set(webSocket)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                closeCodeRef.set(code)
                closeLatch.countDown()
                webSocket.close(1000, null)
            }
        }
        httpsSupport.server.enqueue(MockResponse().withWebSocketUpgrade(listener))

        val maxDelayMs = 200L
        val client = createTestWebSocketClient(
            okHttpClient = httpsSupport.client,
            fixedRandomValue = 10L,
            initialDelayMs = 50L,
            maxDelayMs = maxDelayMs,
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

            val connectedState = withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    client.state.first { it is WsState.Connected }
                }
            }
            assertEquals("State must be Connected after initial connect", WsState.Connected, connectedState)
            assertEquals("Initial server request count must be 1", 1, httpsSupport.server.requestCount)

            client.disconnect()

            withContext(Dispatchers.Default) {
                withTimeout(5_000) {
                    client.state.first { it is WsState.Disconnected }
                }
            }

            assertTrue(
                "server must observe the client close frame",
                closeLatch.await(5, TimeUnit.SECONDS)
            )
            assertEquals("Recorded close code must be 1000", 1000, closeCodeRef.get())

            val indexAfterDisconnect = states.size

            withContext(Dispatchers.Default) {
                delay(600L)
            }

            assertEquals(
                "Final state must be Disconnected after waiting past max backoff",
                WsState.Disconnected,
                client.state.value
            )

            val reconnectingAfterDisconnect = states.toList().drop(indexAfterDisconnect)
                .filterIsInstance<WsState.Reconnecting>()

            assertTrue(
                "No Reconnecting state must appear after disconnect() is called",
                reconnectingAfterDisconnect.isEmpty()
            )

            assertEquals(
                "Server request count must remain 1 after waiting past max backoff",
                1,
                httpsSupport.server.requestCount
            )
        } finally {
            collectJob.cancel()
            client.disconnect()
            serverWsRef.get()?.close(1000, "Server close")
        }
    }
}

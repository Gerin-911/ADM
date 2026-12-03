package com.adm.core.network

import com.adm.core.network.model.WsState
import com.adm.core.network.websocket.RealWebSocketClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

data class HttpsServerAndClient(
    val server: MockWebServer,
    val client: OkHttpClient,
    val heldCertificate: HeldCertificate,
    val handshakeCertificates: HandshakeCertificates
)

fun createHttpsServerAndClient(): HttpsServerAndClient {
    val server = MockWebServer()
    val heldCertificate = HeldCertificate.Builder()
        .addSubjectAlternativeName("127.0.0.1")
        .build()
    val handshakeCertificates = HandshakeCertificates.Builder()
        .heldCertificate(heldCertificate)
        .addTrustedCertificate(heldCertificate.certificate)
        .build()

    server.useHttps(handshakeCertificates.sslSocketFactory(), false)

    val okHttpClient = OkHttpClient.Builder()
        .sslSocketFactory(handshakeCertificates.sslSocketFactory(), handshakeCertificates.trustManager)
        .hostnameVerifier { _, _ -> true }
        .build()

    return HttpsServerAndClient(server, okHttpClient, heldCertificate, handshakeCertificates)
}

class RecordingWebSocketListener : WebSocketListener() {
    val connectionCount = AtomicInteger(0)
    val messages = CopyOnWriteArrayList<String>()
    @Volatile
    var serverWebSocket: WebSocket? = null

    override fun onOpen(webSocket: WebSocket, response: Response) {
        connectionCount.incrementAndGet()
        serverWebSocket = webSocket
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        messages.add(text)
    }

    fun sendText(text: String): Boolean {
        return serverWebSocket?.send(text) ?: false
    }

    fun closeServer(code: Int, reason: String? = null): Boolean {
        return serverWebSocket?.close(code, reason) ?: false
    }
}

fun MockWebServer.enqueueWebSocketUpgrade(listener: WebSocketListener = RecordingWebSocketListener()): RecordingWebSocketListener {
    val recordingListener = (listener as? RecordingWebSocketListener) ?: RecordingWebSocketListener()
    enqueue(MockResponse().withWebSocketUpgrade(recordingListener))
    return recordingListener
}

@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.createTestWebSocketClient(
    okHttpClient: OkHttpClient,
    fixedRandomValue: Long = 100L,
    initialDelayMs: Long = 1_000L,
    maxDelayMs: Long = 30_000L,
    stableThresholdMs: Long = 10_000L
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
        stableThresholdMs = stableThresholdMs
    )
}

@OptIn(ExperimentalCoroutinesApi::class)
class WebSocketSmokeTest {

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
    fun testWebSocketSmoke() = runTest {
        val listener = httpsSupport.server.enqueueWebSocketUpgrade()
        val client = createTestWebSocketClient(httpsSupport.client)

        val wsUrl = httpsSupport.server.url("/ws").toString().replace("https://", "wss://")

        client.connect(wsUrl)

        val connectedState = withContext(Dispatchers.Default) {
            withTimeout(5_000) {
                client.state.first { it is WsState.Connected }
            }
        }

        assertEquals(WsState.Connected, connectedState)
        assertEquals(1, listener.connectionCount.get())

        client.disconnect()
        listener.closeServer(1000, "Server close")
    }
}

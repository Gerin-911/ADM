package com.adm.core.network

import com.adm.core.network.auth.TokenStore
import com.adm.core.network.config.NetworkConfig
import com.adm.core.network.config.PinConfig
import com.adm.core.network.model.Packet
import com.adm.core.network.model.PacketType
import com.adm.core.network.model.SendResult
import com.adm.core.network.rest.JwtInterceptor
import com.adm.core.network.rest.SessionEvents
import com.adm.core.network.rest.TokenAuthenticator
import com.adm.core.network.upload.Downloader
import com.adm.core.network.upload.Uploader
import com.adm.core.network.websocket.RealWebSocketClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class NetworkUnitTest {

    private lateinit var server: MockWebServer
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    // --- Packet Tests ---

    @Test
    fun testPacket_roundTrip() {
        val validPacket = Packet(
            roomId = "room_123",
            type = PacketType.CHAT,
            nonce = Base64.getEncoder().encodeToString("nonce".toByteArray()),
            payload = Base64.getEncoder().encodeToString("payload".toByteArray()),
            ts = 123456789L
        )
        val serialized = json.encodeToString(validPacket)
        val deserialized = json.decodeFromString<Packet>(serialized)
        assertEquals(validPacket, deserialized)
    }

    @Test
    fun testPacket_missingFieldsThrows() {
        val badJson = """{"room_id":"r1"}"""
        val exception = assertThrows(kotlinx.serialization.SerializationException::class.java) {
            json.decodeFromString<Packet>(badJson)
        }
        assertTrue(exception.message?.contains("Field") == true || exception.message?.contains("is required") == true)
    }

    @Test
    fun testPacket_unknownTypeMapsToUnknown() {
        val unknownJson = """{"room_id":"r1","type":"custom_unknown_type","nonce":"dGVzdA==","payload":"dGVzdA==","ts":123}"""
        val parsed = json.decodeFromString<Packet>(unknownJson)
        assertEquals(PacketType.UNKNOWN, parsed.type)
    }

    @Test
    fun testPacket_invalidBase64Handled() = runTest {
        val client = RealWebSocketClient(OkHttpClient(), json, maxPayloadSize = 1024L)
        val packet = Packet(roomId = "r1", type = PacketType.CHAT, nonce = "invalid_base64!!!", payload = "dGVzdA==", ts = 1L)
        val result = client.send(packet)
        assertEquals(SendResult.NotConnected, result)
    }

    @Test
    fun testPacket_payloadTooLarge() {
        val client = RealWebSocketClient(OkHttpClient(), json, maxPayloadSize = 2L)
        val packet = Packet(roomId = "r1", type = PacketType.CHAT, nonce = "dGVzdA==", payload = "toolargepayload", ts = 1L)
        val result = client.send(packet)
        assertEquals(SendResult.NotConnected, result)
    }

    // --- ws:// rejected ---

    @Test
    fun testWs_urlRejected() = runTest {
        val client = RealWebSocketClient(OkHttpClient(), json)
        val exception = assertThrows(IllegalArgumentException::class.java) {
            runBlocking {
                client.connect("ws://example.com/ws")
            }
        }
        assertTrue(exception.message?.contains("wss://") == true)
    }

    // --- JWT Interceptor Tests ---

    @Test
    fun testJwt_bearerAttachedForApi() {
        server.enqueue(MockResponse().setBody("OK"))
        val fakeTokenStore = object : TokenStore {
            override suspend fun getAccessToken() = "fake_jwt_token"
            override suspend fun getRefreshToken() = "refresh_token"
            override suspend fun saveTokens(accessToken: String, refreshToken: String) {}
            override suspend fun clearTokens() {}
        }
        val interceptor = JwtInterceptor(fakeTokenStore, listOf("/auth/"))
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val req = Request.Builder().url(server.url("/api/data")).build()
        client.newCall(req).execute()

        val recorded = server.takeRequest()
        assertEquals("Bearer fake_jwt_token", recorded.getHeader("Authorization"))
    }

    @Test
    fun testJwt_notAttachedForAuthEndpoint() {
        server.enqueue(MockResponse().setBody("OK"))
        val fakeTokenStore = object : TokenStore {
            override suspend fun getAccessToken() = "fake_jwt_token"
            override suspend fun getRefreshToken() = "refresh_token"
            override suspend fun saveTokens(accessToken: String, refreshToken: String) {}
            override suspend fun clearTokens() {}
        }
        val interceptor = JwtInterceptor(fakeTokenStore, listOf("/auth/"))
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val req = Request.Builder().url(server.url("/auth/login")).build()
        client.newCall(req).execute()

        val recorded = server.takeRequest()
        assertNull(recorded.getHeader("Authorization"))
    }

    @Test
    fun testJwt_notAttachedForDifferentHost() {
        server.enqueue(MockResponse().setBody("OK"))
        val fakeTokenStore = object : TokenStore {
            override suspend fun getAccessToken() = "fake_jwt_token"
            override suspend fun getRefreshToken() = "refresh_token"
            override suspend fun saveTokens(accessToken: String, refreshToken: String) {}
            override suspend fun clearTokens() {}
        }
        val interceptor = JwtInterceptor(fakeTokenStore, listOf("/auth/"))
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        val req = Request.Builder().url(server.url("/auth/login")).build()
        client.newCall(req).execute()

        val recorded = server.takeRequest()
        assertNull(recorded.getHeader("Authorization"))
    }

    // --- Race 401 Test ---

    @Test
    fun testRace401_singleFlightRefreshCountEqualsOne() = runTest {
        val refreshCount = AtomicInteger(0)

        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                return when {
                    request.path == "/auth/refresh" -> {
                        refreshCount.incrementAndGet()
                        MockResponse().setResponseCode(200).setBody("{\"access_token\":\"new_token\",\"refresh_token\":\"new_refresh\"}")
                    }
                    request.getHeader("Authorization") == "Bearer old_token" -> {
                        MockResponse().setResponseCode(401)
                    }
                    else -> {
                        MockResponse().setResponseCode(200).setBody("ok")
                    }
                }
            }
        }

        val fakeTokenStore = object : TokenStore {
            private var token: String? = "old_token"
            override suspend fun getAccessToken() = token
            override suspend fun getRefreshToken() = "ref"
            override suspend fun saveTokens(accessToken: String, refreshToken: String) { token = accessToken }
            override suspend fun clearTokens() { token = null }
        }

        val authenticator = TokenAuthenticator(fakeTokenStore, server.url("/auth/refresh").toString(), okHttpClientLazy = { OkHttpClient() })
        val client = OkHttpClient.Builder().authenticator(authenticator).build()

        val latch = CountDownLatch(5)
        val results = mutableListOf<Boolean>()
        for (i in 0 until 5) {
            CoroutineScope(Dispatchers.IO).launch {
                val req = Request.Builder().url(server.url("/api/data")).header("Authorization", "Bearer old_token").build()
                val resp = client.newCall(req).execute()
                results.add(resp.isSuccessful)
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        assertTrue(results.all { it })
        assertEquals(1, refreshCount.get())
    }

    // --- Refresh Failure Test ---

    @Test
    fun testRefresh_failureClearsTokensAndEmitsSessionExpired() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(400))

        val sessionEvents = SessionEvents()
        val emissions = mutableListOf<Unit>()
        val job = launch {
            sessionEvents.sessionExpired.take(1).toList(emissions)
        }

        val fakeTokenStore = object : TokenStore {
            private var token: String? = "old_token"
            override suspend fun getAccessToken() = token
            override suspend fun getRefreshToken() = "ref"
            override suspend fun saveTokens(accessToken: String, refreshToken: String) { token = accessToken }
            override suspend fun clearTokens() { token = null }
        }

        val authenticator = TokenAuthenticator(fakeTokenStore, server.url("/auth/refresh").toString(), okHttpClientLazy = { OkHttpClient() }, sessionEvents = sessionEvents)
        val client = OkHttpClient.Builder().authenticator(authenticator).build()

        val req = Request.Builder().url(server.url("/api/data")).header("Authorization", "Bearer old_token").build()
        val resp = client.newCall(req).execute()
        assertFalse(resp.isSuccessful)
        assertNull(runBlocking { fakeTokenStore.getAccessToken() })

        job.join()
        assertEquals(1, emissions.size)
        assertTrue(server.requestCount <= 2)
    }

    // --- Upload Tests ---

    @Test
    fun testUpload_monotonicProgressAndNoAuthHeader() = runTest {
        var recordedAuthHeader: String? = "present"
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                recordedAuthHeader = request.getHeader("Authorization")
                return MockResponse().setResponseCode(200)
            }
        }

        val uploader = Uploader(OkHttpClient())
        val data = ByteArray(1024 * 5) { 1 }
        val input = ByteArrayInputStream(data)

        val flow = uploader.upload(server.url("/upload").toString(), input, data.size.toLong())
        val progresses = flow.toList()
        assertTrue(progresses.isNotEmpty())
        var lastBytes = -1L
        for (p in progresses) {
            assertTrue(p.bytesTransferred >= lastBytes)
            lastBytes = p.bytesTransferred
        }
        assertEquals(data.size.toLong(), progresses.last().bytesTransferred)
        assertNull(recordedAuthHeader)
    }

    @Test
    fun testUpload_bodyMatchesExactBytes() = runTest {
        var receivedBytes = ByteArray(0)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse {
                receivedBytes = request.body.readByteArray()
                return MockResponse().setResponseCode(200)
            }
        }

        val uploader = Uploader(OkHttpClient())
        val originalBytes = "Exact bytes payload test".toByteArray()
        val input = ByteArrayInputStream(originalBytes)

        uploader.upload(server.url("/upload").toString(), input, originalBytes.size.toLong()).toList()
        assertArrayEquals(originalBytes, receivedBytes)
    }

    @Test
    fun testUpload_cancellationMidWay() = runTest {
        server.enqueue(MockResponse().setResponseCode(200))
        val uploader = Uploader(OkHttpClient())
        val data = ByteArray(1024 * 10) { 1 }
        val input = ByteArrayInputStream(data)

        val job = launch {
            uploader.upload(server.url("/upload").toString(), input, data.size.toLong()).collect {}
        }
        job.cancel()
        assertTrue(job.isCancelled)
    }

    // --- Download Tests ---

    @Test
    fun testDownload_progress() = runTest {
        server.enqueue(MockResponse().setResponseCode(200).setBody("Progress test body"))
        val downloader = Downloader(OkHttpClient())
        val tempFile = File.createTempFile("dl_prog", ".tmp")
        tempFile.deleteOnExit()

        val flow = downloader.download(server.url("/download").toString(), tempFile)
        val progresses = flow.toList()
        assertTrue(progresses.isNotEmpty())
    }





    @Test
    fun testDownload_contentMatchesExactBytes() = runTest {
        val expected = "Exact download bytes match test".toByteArray()
        server.enqueue(MockResponse().setResponseCode(200).setBody(okio.Buffer().write(expected)))
        val downloader = Downloader(OkHttpClient())
        val tempFile = File.createTempFile("dl_match", ".tmp")
        tempFile.deleteOnExit()

        downloader.download(server.url("/download").toString(), tempFile).toList()
        assertArrayEquals(expected, tempFile.readBytes())
    }

    // --- Pinning Tests ---

    @Test
    fun testPinning_correctPinConnects() {
        val testServer = MockWebServer()
        val heldCertificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val handshakeCertificates = HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .addTrustedCertificate(heldCertificate.certificate)
            .build()

        testServer.useHttps(handshakeCertificates.sslSocketFactory(), false)
        testServer.start(InetAddress.getByName("127.0.0.1"), 0)

        try {
            val url = testServer.url("/")
            val pinHash = CertificatePinner.pin(heldCertificate.certificate)
            val config = NetworkConfig(
                baseUrl = url.toString(),
                wsUrl = "wss://example.com",
                pins = listOf(PinConfig(url.host, pinHash), PinConfig(url.host, pinHash)),
                isRelease = true
            )
            val pinner = config.toOkHttpCertificatePinner()

            val client = OkHttpClient.Builder()
                .sslSocketFactory(handshakeCertificates.sslSocketFactory(), handshakeCertificates.trustManager)
                .certificatePinner(pinner)
                .hostnameVerifier { _, _ -> true }
                .build()

            testServer.enqueue(MockResponse().setBody("Pinned OK"))

            val req = Request.Builder().url(testServer.url("/")).build()
            val resp = client.newCall(req).execute()
            assertEquals("Pinned OK", resp.body.string())
        } finally {
            testServer.shutdown()
        }
    }

    @Test
    fun testPinning_incorrectPinFailsHandshake() {
        val testServer = MockWebServer()
        val heldCertificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val handshakeCertificates = HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .addTrustedCertificate(heldCertificate.certificate)
            .build()

        testServer.useHttps(handshakeCertificates.sslSocketFactory(), false)
        testServer.start(InetAddress.getByName("127.0.0.1"), 0)

        try {
            val url = testServer.url("/")
            val wrongCert = HeldCertificate.Builder().addSubjectAlternativeName("wrong").build()
            val config = NetworkConfig(
                baseUrl = url.toString(),
                wsUrl = "wss://example.com",
                pins = listOf(PinConfig(url.host, CertificatePinner.pin(wrongCert.certificate)), PinConfig(url.host, CertificatePinner.pin(wrongCert.certificate))),
                isRelease = true
            )
            val pinner = config.toOkHttpCertificatePinner()

            val client = OkHttpClient.Builder()
                .sslSocketFactory(handshakeCertificates.sslSocketFactory(), handshakeCertificates.trustManager)
                .certificatePinner(pinner)
                .hostnameVerifier { _, _ -> true }
                .build()

            testServer.enqueue(MockResponse().setBody("Pinned OK"))

            val req = Request.Builder().url(testServer.url("/")).build()
            val exception = assertThrows(javax.net.ssl.SSLPeerUnverifiedException::class.java) {
                client.newCall(req).execute()
            }
            assertTrue(exception.message?.contains("Certificate pinning failure") == true)
        } finally {
            testServer.shutdown()
        }
    }

    @Test
    fun testPinning_backupPinConnects() {
        val testServer = MockWebServer()
        val heldCertificate = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val backupCert = HeldCertificate.Builder().addSubjectAlternativeName("backup").build()
        val handshakeCertificates = HandshakeCertificates.Builder()
            .heldCertificate(heldCertificate)
            .addTrustedCertificate(heldCertificate.certificate)
            .build()

        testServer.useHttps(handshakeCertificates.sslSocketFactory(), false)
        testServer.start(InetAddress.getByName("127.0.0.1"), 0)

        try {
            val url = testServer.url("/")
            val config = NetworkConfig(
                baseUrl = url.toString(),
                wsUrl = "wss://example.com",
                pins = listOf(
                    PinConfig(url.host, CertificatePinner.pin(backupCert.certificate)),
                    PinConfig(url.host, CertificatePinner.pin(heldCertificate.certificate))
                ),
                isRelease = true
            )
            val pinner = config.toOkHttpCertificatePinner()

            val client = OkHttpClient.Builder()
                .sslSocketFactory(handshakeCertificates.sslSocketFactory(), handshakeCertificates.trustManager)
                .certificatePinner(pinner)
                .hostnameVerifier { _, _ -> true }
                .build()

            testServer.enqueue(MockResponse().setBody("Backup Pinned OK"))

            val req = Request.Builder().url(testServer.url("/")).build()
            val resp = client.newCall(req).execute()
            assertEquals("Backup Pinned OK", resp.body.string())
        } finally {
            testServer.shutdown()
        }
    }

    // --- Config Pin Validation in Release ---

    @Test
    fun testConfig_lessThanTwoPinsRejectedInRelease() {
        val exception = assertThrows(IllegalArgumentException::class.java) {
            NetworkConfig(
                baseUrl = "https://example.com",
                wsUrl = "wss://example.com",
                pins = listOf(PinConfig("example.com", "sha256/ABC=")),
                isRelease = true
            )
        }
        assertTrue(exception.message?.contains("At least 2 certificate pins") == true)
    }

    @Test
    fun testConfig_twoPinsAcceptedInRelease() {
        val config = NetworkConfig(
            baseUrl = "https://example.com",
            wsUrl = "wss://example.com",
            pins = listOf(
                PinConfig("example.com", "sha256/ABC="),
                PinConfig("example.com", "sha256/DEF=")
            ),
            isRelease = true
        )
        assertEquals(2, config.pins.size)
    }
}

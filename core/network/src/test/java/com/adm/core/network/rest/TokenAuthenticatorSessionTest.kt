package com.adm.core.network.rest

import com.adm.core.network.auth.TokenStore
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class TokenAuthenticatorSessionTest {

    private class FakeTokenStore(
        var accessToken: String? = "old",
        var refreshToken: String? = "r",
        val clearCount: AtomicInteger = AtomicInteger(0),
        var saveCount: Int = 0
    ) : TokenStore {
        override suspend fun getAccessToken(): String? = accessToken
        override suspend fun getRefreshToken(): String? = refreshToken
        override suspend fun saveTokens(accessToken: String, refreshToken: String) {
            this.accessToken = accessToken
            this.refreshToken = refreshToken
            saveCount++
        }
        override suspend fun clearTokens() {
            this.accessToken = null
            this.refreshToken = null
            clearCount.incrementAndGet()
        }
    }

    @Test
    fun testSessionExpired_afterThreeAuthAttempts() {
        val sessionEvents = SessionEvents()
        assertEquals("ReplayCache should start empty", 0, sessionEvents.sessionExpired.replayCache.size)

        val tokenStore = FakeTokenStore(accessToken = "old", refreshToken = "r")
        val authenticator = TokenAuthenticator(
            tokenStore = tokenStore,
            refreshUrl = "http://localhost/auth/refresh",
            okHttpClientLazy = { OkHttpClient() },
            sessionEvents = sessionEvents
        )

        val req = Request.Builder().url("http://localhost/api/data").header("Authorization", "Bearer old").build()
        val resp1 = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").build()
        val resp2 = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").priorResponse(resp1).build()
        val resp3 = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").priorResponse(resp2).build()

        val result = authenticator.authenticate(null, resp3)

        assertNull("Expected null returned after 3 auth attempts", result)
        assertEquals("Expected clearTokens to be called once", 1, tokenStore.clearCount.get())
        assertEquals("Expected replayCache size to be 1", 1, sessionEvents.sessionExpired.replayCache.size)
    }

    @Test
    fun testSessionExpired_whenNoRefreshToken() {
        val sessionEvents = SessionEvents()
        assertEquals("ReplayCache should start empty", 0, sessionEvents.sessionExpired.replayCache.size)

        val tokenStore = FakeTokenStore(accessToken = "old", refreshToken = null)
        val authenticator = TokenAuthenticator(
            tokenStore = tokenStore,
            refreshUrl = "http://localhost/auth/refresh",
            okHttpClientLazy = { OkHttpClient() },
            sessionEvents = sessionEvents
        )

        val req = Request.Builder().url("http://localhost/api/data").header("Authorization", "Bearer old").build()
        val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").build()

        val result = authenticator.authenticate(null, response)

        assertNull("Expected null returned when no refresh token", result)
        assertEquals("Expected clearTokens to be called once", 1, tokenStore.clearCount.get())
        assertEquals("Expected replayCache size to be 1", 1, sessionEvents.sessionExpired.replayCache.size)
    }

    @Test
    fun testSessionExpired_whenRefreshEndpointReturnsError() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(500))

            val sessionEvents = SessionEvents()
            assertEquals("ReplayCache should start empty", 0, sessionEvents.sessionExpired.replayCache.size)

            val tokenStore = FakeTokenStore(accessToken = "old", refreshToken = "r")
            val authenticator = TokenAuthenticator(
                tokenStore = tokenStore,
                refreshUrl = server.url("/auth/refresh").toString(),
                okHttpClientLazy = { OkHttpClient() },
                sessionEvents = sessionEvents
            )

            val req = Request.Builder().url(server.url("/api/data")).header("Authorization", "Bearer old").build()
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").build()

            val result = authenticator.authenticate(null, response)

            assertNull("Expected null returned when refresh returns error status", result)
            assertEquals("Expected clearTokens to be called once", 1, tokenStore.clearCount.get())
            assertEquals("Expected replayCache size to be 1", 1, sessionEvents.sessionExpired.replayCache.size)
            assertEquals("Expected server requestCount to be 1", 1, server.requestCount)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun testSessionExpired_whenRefreshThrowsIoException() {
        val server = MockWebServer()
        server.start()
        val refreshUrl = server.url("/auth/refresh").toString()
        server.shutdown()

        val sessionEvents = SessionEvents()
        assertEquals("ReplayCache should start empty", 0, sessionEvents.sessionExpired.replayCache.size)

        val tokenStore = FakeTokenStore(accessToken = "old", refreshToken = "r")
        val authenticator = TokenAuthenticator(
            tokenStore = tokenStore,
            refreshUrl = refreshUrl,
            okHttpClientLazy = { OkHttpClient() },
            sessionEvents = sessionEvents
        )

        val req = Request.Builder().url("http://localhost/api/data").header("Authorization", "Bearer old").build()
        val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").build()

        val result = authenticator.authenticate(null, response)

        assertNull("Expected null returned when refresh network call throws exception", result)
        assertEquals("Expected clearTokens to be called once", 1, tokenStore.clearCount.get())
        assertEquals("Expected replayCache size to be 1", 1, sessionEvents.sessionExpired.replayCache.size)
    }

    @Test
    fun testNoSessionExpired_whenRefreshSucceeds() {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"new","refresh_token":"newr"}"""))

            val sessionEvents = SessionEvents()
            assertEquals("ReplayCache should start empty", 0, sessionEvents.sessionExpired.replayCache.size)

            val tokenStore = FakeTokenStore(accessToken = "old", refreshToken = "r")
            val authenticator = TokenAuthenticator(
                tokenStore = tokenStore,
                refreshUrl = server.url("/auth/refresh").toString(),
                okHttpClientLazy = { OkHttpClient() },
                sessionEvents = sessionEvents
            )

            val req = Request.Builder().url(server.url("/api/data")).header("Authorization", "Bearer old").build()
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized").build()

            val result = authenticator.authenticate(null, response)

            assertNotNull("Expected non-null request returned on successful refresh", result)
            assertEquals("Expected Authorization header to be Bearer new", "Bearer new", result?.header("Authorization"))
            assertEquals("Expected saveCount to be 1", 1, tokenStore.saveCount)
            assertEquals("Expected clearCount to be 0", 0, tokenStore.clearCount.get())
            assertEquals("Expected replayCache size to be 0", 0, sessionEvents.sessionExpired.replayCache.size)
        } finally {
            server.shutdown()
        }
    }
}

package com.adm.core.network.rest

import com.adm.core.network.auth.TokenStore
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

class TokenAuthenticator(
    private val tokenStore: TokenStore,
    private val refreshUrl: String,
    private val okHttpClientLazy: () -> OkHttpClient,
    private val sessionEvents: SessionEvents = SessionEvents(),
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) : Authenticator {

    private val mutex = Mutex()

    override fun authenticate(route: Route?, response: Response): Request? {
        if (response.countAuthAttempts() >= 3) {
            runBlocking {
                tokenStore.clearTokens()
                sessionEvents.emitSessionExpired() // [TokenAuthenticator.kt:27]
            }
            return null
        }

        val currentToken = runBlocking { tokenStore.getAccessToken() }
        val requestToken = response.request.header("Authorization")?.removePrefix("Bearer ")

        if (currentToken != null && requestToken != null && currentToken != requestToken) {
            return response.request.newBuilder()
                .header("Authorization", "Bearer $currentToken")
                .build()
        }

        return runBlocking {
            mutex.withLock {
                val latestToken = tokenStore.getAccessToken()
                if (latestToken != null && requestToken != null && latestToken != requestToken) {
                    return@runBlocking response.request.newBuilder()
                        .header("Authorization", "Bearer $latestToken")
                        .build()
                }

                val refreshToken = tokenStore.getRefreshToken() ?: run {
                    tokenStore.clearTokens()
                    sessionEvents.emitSessionExpired() // [TokenAuthenticator.kt:49]
                    return@runBlocking null
                }

                val refreshRequestBody = json.encodeToString(RefreshTokenRequest(refreshToken))
                    .toRequestBody("application/json; charset=utf-8".toMediaType())

                val refreshRequest = Request.Builder()
                    .url(refreshUrl)
                    .post(refreshRequestBody)
                    .build()

                try {
                    val refreshResponse = okHttpClientLazy().newCall(refreshRequest).execute()
                    refreshResponse.use { resp ->
                        if (resp.isSuccessful) {
                            val bodyString = resp.body.string()
                            val tokenData = json.decodeFromString<TokenResponse>(bodyString)
                            tokenStore.saveTokens(tokenData.accessToken, tokenData.refreshToken)
                            return@runBlocking response.request.newBuilder()
                                .header("Authorization", "Bearer ${tokenData.accessToken}")
                                .build()
                        } else {
                            tokenStore.clearTokens()
                            sessionEvents.emitSessionExpired() // [TokenAuthenticator.kt:80]
                            return@runBlocking null
                        }
                    }
                } catch (e: Exception) {
                    tokenStore.clearTokens()
                    sessionEvents.emitSessionExpired() // [TokenAuthenticator.kt:85]
                    return@runBlocking null
                }
            }
        }
    }

    private fun Response.countAuthAttempts(): Int {
        var count = 1
        var prior = priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }
}

@Serializable
private data class RefreshTokenRequest(val refreshToken: String)

@Serializable
private data class TokenResponse(
    @SerialName("access_token") val accessToken: String,
    @SerialName("refresh_token") val refreshToken: String
)

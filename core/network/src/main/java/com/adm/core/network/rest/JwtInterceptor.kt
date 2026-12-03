package com.adm.core.network.rest

import com.adm.core.network.auth.TokenStore
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response

class JwtInterceptor(
    private val tokenStore: TokenStore,
    private val authPathPrefixes: List<String> = listOf("/auth/")
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = request.url.encodedPath

        val isAuthEndpoint = authPathPrefixes.any { path.contains(it) }
        if (isAuthEndpoint) {
            return chain.proceed(request)
        }

        val token = runBlocking { tokenStore.getAccessToken() }
        val newRequest = if (!token.isNullOrBlank()) {
            request.newBuilder()
                .header("Authorization", "Bearer $token")
                .build()
        } else {
            request
        }

        return chain.proceed(newRequest)
    }
}

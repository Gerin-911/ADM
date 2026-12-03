package com.adm.core.network.di

import com.adm.core.network.auth.TokenStore
import com.adm.core.network.config.NetworkConfig
import com.adm.core.network.rest.ApiClient
import com.adm.core.network.rest.JwtInterceptor
import com.adm.core.network.rest.TokenAuthenticator
import com.adm.core.network.upload.Downloader
import com.adm.core.network.upload.Uploader
import com.adm.core.network.websocket.RealWebSocketClient
import com.adm.core.network.websocket.WebSocketClient
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton

@Qualifier
annotation class RawClient

@Qualifier
annotation class AuthClient

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    @Provides
    @Singleton
    @RawClient
    fun provideRawOkHttpClient(config: NetworkConfig): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(config.connectTimeoutMs, TimeUnit.MILLISECONDS)
            .readTimeout(config.readTimeoutMs, TimeUnit.MILLISECONDS)
            .writeTimeout(config.writeTimeoutMs, TimeUnit.MILLISECONDS)

        if (config.pins.isNotEmpty()) {
            builder.certificatePinner(config.toOkHttpCertificatePinner())
        }

        return builder.build()
    }

    @Provides
    @Singleton
    @AuthClient
    fun provideAuthenticatedOkHttpClient(
        @RawClient rawClient: OkHttpClient,
        tokenStore: TokenStore,
        config: NetworkConfig
    ): OkHttpClient {
        val authenticator = TokenAuthenticator(
            tokenStore = tokenStore,
            refreshUrl = "${config.baseUrl}/auth/refresh",
            okHttpClientLazy = { rawClient }
        )
        val jwtInterceptor = JwtInterceptor(tokenStore)

        return rawClient.newBuilder()
            .addInterceptor(jwtInterceptor)
            .authenticator(authenticator)
            .build()
    }

    @Provides
    @Singleton
    fun provideApiClient(
        @AuthClient okHttpClient: OkHttpClient,
        config: NetworkConfig
    ): ApiClient {
        return ApiClient(okHttpClient, config.baseUrl)
    }

    @Provides
    @Singleton
    fun provideWebSocketClient(
        @RawClient rawClient: OkHttpClient,
        tokenStore: TokenStore,
        config: NetworkConfig
    ): WebSocketClient {
        return RealWebSocketClient(
            okHttpClient = rawClient,
            maxPayloadSize = config.maxPayloadSize,
            tokenProvider = { tokenStore.getAccessToken() }
        )
    }

    @Provides
    @Singleton
    fun provideUploader(@RawClient rawClient: OkHttpClient): Uploader {
        return Uploader(rawClient)
    }

    @Provides
    @Singleton
    fun provideDownloader(@RawClient rawClient: OkHttpClient): Downloader {
        return Downloader(rawClient)
    }
}

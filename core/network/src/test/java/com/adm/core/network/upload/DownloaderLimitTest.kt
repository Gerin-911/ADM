package com.adm.core.network.upload

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

class DownloaderLimitTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun testDownload_exceedingSizeLimitWithContentLength() = runTest {
        val buffer = Buffer().write(ByteArray(1000) { 1 })
        server.enqueue(MockResponse().setResponseCode(200).setBody(buffer))
        val downloader = Downloader(OkHttpClient(), maxDownloadSize = 100L)
        val tempFile = File.createTempFile("dl_limit1", ".tmp")
        tempFile.deleteOnExit()

        val flow = downloader.download(server.url("/download").toString(), tempFile)
        var exception: IOException? = null
        try {
            flow.toList()
        } catch (e: IOException) {
            exception = e
        }

        assertNotNull(exception)
        assertEquals("Content-Length exceeds max download limit", exception?.message)
        assertFalse(tempFile.exists())
    }

    @Test
    fun testDownload_exceedingSizeLimitWithoutContentLength() = runTest {
        val buffer = Buffer().write(ByteArray(1000) { 1 })
        var responseContentLength: String? = "not null"
        val interceptor = Interceptor { chain ->
            val response = chain.proceed(chain.request())
            responseContentLength = response.header("Content-Length")
            response
        }
        val client = OkHttpClient.Builder().addInterceptor(interceptor).build()

        server.enqueue(MockResponse().setResponseCode(200).setChunkedBody(buffer, 50))
        val downloader = Downloader(client, maxDownloadSize = 100L)
        val tempFile = File.createTempFile("dl_limit2", ".tmp")
        tempFile.deleteOnExit()

        val flow = downloader.download(server.url("/download").toString(), tempFile)
        var exception: IOException? = null
        try {
            flow.toList()
        } catch (e: IOException) {
            exception = e
        }

        assertNull(responseContentLength)
        assertNotNull(exception)
        assertEquals("Downloaded size exceeded limit", exception?.message)
        assertFalse(tempFile.exists())
    }
}

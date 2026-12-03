package com.adm.core.network.upload

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DownloaderAwaitCancelTest {

    private lateinit var server: MockWebServer
    private lateinit var targetFile: File

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        targetFile = File(System.getProperty("java.io.tmpdir"), "downloader_await_cancel_${System.currentTimeMillis()}.bin")
        if (targetFile.exists()) {
            targetFile.delete()
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
        if (targetFile.exists()) {
            targetFile.delete()
        }
    }

    @Test
    fun testDownload_cancelWhileWaitingForResponse_cancelsCall() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("x")
                .setHeadersDelay(5, TimeUnit.SECONDS)
        )

        val callRef = AtomicReference<Call>()
        val downloader = Downloader(
            rawOkHttpClient = OkHttpClient(),
            onCallCreated = { callRef.set(it) }
        )

        val job: Job = launch(Dispatchers.IO) {
            downloader.download(server.url("/download").toString(), targetFile).collect()
        }

        val startWait = System.currentTimeMillis()
        while (callRef.get() == null && System.currentTimeMillis() - startWait < 2000) {
            kotlinx.coroutines.delay(20)
        }
        assertNotNull("Call reference should be set when request starts", callRef.get())

        val recordedRequest = server.takeRequest(2, TimeUnit.SECONDS)
        assertNotNull("Server should receive the request before cancellation", recordedRequest)

        job.cancel()
        val joined = withTimeoutOrNull(3000) {
            job.join()
        }
        assertNotNull("cancel did not stop the download while waiting for response", joined)

        val startCancelWait = System.currentTimeMillis()
        while (callRef.get()?.isCanceled() != true && System.currentTimeMillis() - startCancelWait < 2000) {
            kotlinx.coroutines.delay(20)
        }
        assertTrue(
            "Underlying call should be marked as canceled after job cancellation",
            callRef.get()?.isCanceled() == true
        )

        assertFalse("Target file should not exist after cancellation while waiting for response", targetFile.exists())
    }

    @Test
    fun testDownload_cancelDuringReadStopsWithin() = runBlocking {
        val bodyBytes = ByteArray(1024 * 1024)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(bodyBytes))
                .throttleBody(1024, 50, TimeUnit.MILLISECONDS)
        )

        val downloader = Downloader(rawOkHttpClient = OkHttpClient())
        val startNano = System.nanoTime()
        var downloadJob: Job? = null

        downloadJob = launch(Dispatchers.IO) {
            downloader.download(server.url("/download").toString(), targetFile).collect { progress ->
                if (progress.bytesTransferred > 0) {
                    downloadJob?.cancel()
                }
            }
        }

        val joined = withTimeoutOrNull(3000) {
            downloadJob.join()
        }
        assertNotNull("cancel did not stop the download job within 3 seconds during read", joined)

        val elapsedMs = (System.nanoTime() - startNano) / 1_000_000
        assertTrue(
            "Download cancellation during read took $elapsedMs ms, expected < 3000 ms",
            elapsedMs < 3000
        )
    }
}

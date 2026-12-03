package com.adm.core.network.upload

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class DownloaderCancelTest {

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
    fun testDownload_cancellationDeletesPartialFileAndCancelsCall() = runBlocking {
        // 1 MB body throttled
        val bodyBytes = ByteArray(1024 * 1024) { 1 }
        val buffer = Buffer().write(bodyBytes)
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .throttleBody(1024, 50, TimeUnit.MILLISECONDS)
                .setBody(buffer)
        )

        val activeCallRef = AtomicReference<Call?>()
        val downloader = Downloader(
            rawOkHttpClient = OkHttpClient(),
            onCallCreated = { call -> activeCallRef.set(call) }
        )

        val targetFile = File(System.getProperty("java.io.tmpdir"), "download_cancel_${System.currentTimeMillis()}.bin")
        if (targetFile.exists()) {
            targetFile.delete()
        }
        assertFalse("Target file should not exist initially", targetFile.exists())

        val latch = CountDownLatch(1)
        val job = launch(Dispatchers.IO) {
            downloader.download(server.url("/download").toString(), targetFile)
                .collect { progress ->
                    if (progress.bytesTransferred > 0L) {
                        latch.countDown()
                    }
                }
        }

        assertTrue("Timeout waiting for initial download progress", latch.await(5, TimeUnit.SECONDS))

        job.cancel()
        try {
            withTimeout(5_000) {
                job.join()
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            fail("cancel did not stop the download within 5 s")
        }

        val startTime = System.currentTimeMillis()
        while (targetFile.exists() && System.currentTimeMillis() - startTime < 3000) {
            Thread.sleep(50)
        }
        assertFalse("Target file still exists after cancellation", targetFile.exists())

        val call = activeCallRef.get()
        assertNotNull("Active call should not be null", call)

        val callStart = System.currentTimeMillis()
        while (call?.isCanceled() != true && System.currentTimeMillis() - callStart < 2000) {
            Thread.sleep(50)
        }
        assertTrue("Active call was not cancelled", call?.isCanceled() == true)

        assertNotNull("Server request was not received", server.takeRequest(2, TimeUnit.SECONDS))
    }
}

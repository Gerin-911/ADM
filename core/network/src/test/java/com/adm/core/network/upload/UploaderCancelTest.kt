package com.adm.core.network.upload

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

class UploaderCancelTest {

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

    private class SlowCountingInputStream(
        private val total: Int,
        private val delayMs: Long = 5
    ) : InputStream() {
        private var readCount = 0
        val bytesRead = AtomicLong(0)

        override fun read(): Int {
            val buf = ByteArray(1)
            val n = read(buf, 0, 1)
            if (n <= 0) return -1
            return buf[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (readCount >= total) return -1
            Thread.sleep(delayMs)
            val remaining = total - readCount
            val toRead = min(len, remaining)
            for (i in 0 until toRead) {
                b[off + i] = 1
            }
            readCount += toRead
            bytesRead.addAndGet(toRead.toLong())
            return toRead
        }
    }

    @Test
    fun testUpload_cancellationStopsReadingInput() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200))

        val canceledCount = AtomicInteger(0)
        val client = OkHttpClient.Builder()
            .eventListener(object : EventListener() {
                override fun canceled(call: Call) {
                    canceledCount.incrementAndGet()
                }
            })
            .build()

        val uploader = Uploader(client)
        val totalSize = 5 * 1024 * 1024
        val input = SlowCountingInputStream(totalSize, delayMs = 5)

        val latch = CountDownLatch(1)
        val job = launch(Dispatchers.IO) {
            uploader.upload(server.url("/upload").toString(), input, totalSize.toLong())
                .collect { progress ->
                    if (progress.bytesTransferred > 0L) {
                        latch.countDown()
                    }
                }
        }

        assertTrue("Timeout waiting for initial upload progress", latch.await(5, TimeUnit.SECONDS))

        job.cancel()
        try {
            withTimeout(5_000) {
                job.join()
            }
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            fail("cancel did not stop the upload within 5 s")
        }

        val b1 = input.bytesRead.get()
        Thread.sleep(300)
        assertEquals("input kept being read after cancel", b1, input.bytesRead.get())
        assertTrue("cancel came too late, whole input was read", b1 < totalSize)

        val pollStart = System.currentTimeMillis()
        while (canceledCount.get() < 1 && System.currentTimeMillis() - pollStart < 2000) {
            Thread.sleep(50)
        }
        assertTrue("call was not cancelled", canceledCount.get() >= 1)
    }
}

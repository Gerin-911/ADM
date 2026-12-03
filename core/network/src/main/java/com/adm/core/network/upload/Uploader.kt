package com.adm.core.network.upload

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.flowOn
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.io.InputStream

class Uploader(
    private val rawOkHttpClient: OkHttpClient,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    fun upload(
        presignedUrl: String,
        inputStream: InputStream,
        contentLength: Long,
        contentType: String = "application/octet-stream"
    ): Flow<TransferProgress> = callbackFlow {
        var activeCall: Call? = null
        val coroutineCtx = coroutineContext

        val requestBody = object : RequestBody() {
            override fun contentType(): MediaType = contentType.toMediaType()
            override fun contentLength(): Long = contentLength

            override fun writeTo(sink: BufferedSink) {
                val buffer = ByteArray(8192)
                var read: Int
                var totalWritten = 0L
                while (inputStream.read(buffer).also { read = it } != -1) {
                    sink.write(buffer, 0, read)
                    totalWritten += read
                    trySend(TransferProgress(totalWritten, contentLength))
                    coroutineCtx[Job]?.ensureActive()
                }
            }
        }

        val request = Request.Builder()
            .url(presignedUrl)
            .put(requestBody)
            .build()

        val call = rawOkHttpClient.newCall(request)
        activeCall = call

        try {
            val response = call.execute()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    close(java.io.IOException("Upload failed with status: ${resp.code}"))
                } else {
                    trySend(TransferProgress(contentLength, contentLength))
                    close()
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            activeCall?.cancel()
            throw e
        } catch (e: Exception) {
            close(e)
        }

        awaitClose {
            activeCall?.cancel()
        }
    }.flowOn(dispatcher)
}

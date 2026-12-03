package com.adm.core.network.upload

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException

class Downloader(
    private val rawOkHttpClient: OkHttpClient,
    private val maxDownloadSize: Long = 100 * 1024 * 1024L,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val onCallCreated: ((Call) -> Unit)? = null
) {
    @OptIn(InternalCoroutinesApi::class)
    fun download(
        presignedUrl: String,
        targetFile: File
    ): Flow<TransferProgress> = flow {
        val request = Request.Builder().url(presignedUrl).get().build()
        val call = rawOkHttpClient.newCall(request)
        onCallCreated?.invoke(call)

        try {
            val response = call.awaitResponse()
            response.use { resp ->
                if (!resp.isSuccessful) {
                    if (targetFile.exists()) targetFile.delete()
                    throw IOException("Download failed with status: ${resp.code}")
                }

                val body = resp.body
                val contentLength = body.contentLength()
                if (contentLength > 0 && contentLength > maxDownloadSize) {
                    if (targetFile.exists()) targetFile.delete()
                    throw IOException("Content-Length exceeds max download limit")
                }

                emit(TransferProgress(0, if (contentLength > 0) contentLength else 0L))

                val completionHandle = currentCoroutineContext()[Job]?.invokeOnCompletion(onCancelling = true) {
                    call.cancel()
                }

                try {
                    targetFile.outputStream().use { output ->
                        body.byteStream().use { input ->
                            val buffer = ByteArray(8192)
                            var read: Int
                            var totalRead = 0L
                            while (input.read(buffer).also { read = it } != -1) {
                                currentCoroutineContext().ensureActive()
                                totalRead += read
                                if (totalRead > maxDownloadSize) {
                                    throw IOException("Downloaded size exceeded limit")
                                }
                                output.write(buffer, 0, read)
                                emit(TransferProgress(totalRead, if (contentLength > 0) contentLength else totalRead))
                            }
                        }
                    }
                    emit(TransferProgress(targetFile.length(), targetFile.length()))
                } finally {
                    completionHandle?.dispose()
                }
            }
        } catch (e: Throwable) {
            if (targetFile.exists()) {
                targetFile.delete()
            }
            currentCoroutineContext().ensureActive()
            throw e
        }
    }.flowOn(dispatcher)

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation {
            cancel()
        }
        enqueue(object : okhttp3.Callback {
            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(Result.success(response))
            }

            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    continuation.resumeWith(Result.failure(e))
                }
            }
        })
    }
}

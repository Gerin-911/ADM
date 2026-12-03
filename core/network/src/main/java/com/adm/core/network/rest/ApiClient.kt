package com.adm.core.network.rest

import com.adm.core.network.model.NetworkResult
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.json.Json
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeoutException

class ApiClient(
    private val okHttpClient: OkHttpClient,
    private val baseUrl: String,
    private val json: Json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
) {
    suspend fun <Req, Res> post(
        endpoint: String,
        body: Req,
        reqSerializer: SerializationStrategy<Req>,
        resDeserializer: DeserializationStrategy<Res>
    ): NetworkResult<Res> {
        return try {
            val url = if (baseUrl.endsWith("/")) baseUrl + endpoint.removePrefix("/") else "$baseUrl/$endpoint"
            val requestBody = json.encodeToString(reqSerializer, body).toRequestBody("application/json; charset=utf-8".toMediaType())
            val request = Request.Builder().url(url).post(requestBody).build()

            okHttpClient.newCall(request).execute().use { response ->
                handleResponse(response, resDeserializer)
            }
        } catch (e: TimeoutException) {
            NetworkResult.Timeout
        } catch (e: IOException) {
            NetworkResult.NetworkError
        } catch (e: Exception) {
            NetworkResult.ParseError(e)
        }
    }

    suspend fun <Res> get(
        endpoint: String,
        resDeserializer: DeserializationStrategy<Res>
    ): NetworkResult<Res> {
        return try {
            val url = if (baseUrl.endsWith("/")) baseUrl + endpoint.removePrefix("/") else "$baseUrl/$endpoint"
            val request = Request.Builder().url(url).get().build()

            okHttpClient.newCall(request).execute().use { response ->
                handleResponse(response, resDeserializer)
            }
        } catch (e: TimeoutException) {
            NetworkResult.Timeout
        } catch (e: IOException) {
            NetworkResult.NetworkError
        } catch (e: Exception) {
            NetworkResult.ParseError(e)
        }
    }

    fun <Res> handleResponse(response: Response, deserializer: DeserializationStrategy<Res>): NetworkResult<Res> {
        if (!response.isSuccessful) {
            return NetworkResult.HttpError(response.code, response.message)
        }
        val bodyString = response.body.string()
        return try {
            val data = json.decodeFromString(deserializer, bodyString)
            NetworkResult.Success(data)
        } catch (e: Exception) {
            NetworkResult.ParseError(e)
        }
    }
}

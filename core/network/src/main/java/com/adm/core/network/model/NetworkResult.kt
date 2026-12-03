package com.adm.core.network.model

sealed interface NetworkResult<out T> {
    data class Success<T>(val data: T) : NetworkResult<T>
    data class HttpError(val code: Int, val message: String) : NetworkResult<Nothing>
    object NetworkError : NetworkResult<Nothing>
    object Timeout : NetworkResult<Nothing>
    data class ParseError(val throwable: Throwable) : NetworkResult<Nothing>
}

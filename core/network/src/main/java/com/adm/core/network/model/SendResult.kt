package com.adm.core.network.model

sealed interface SendResult {
    object Success : SendResult
    object NotConnected : SendResult
    object QueueFull : SendResult
}

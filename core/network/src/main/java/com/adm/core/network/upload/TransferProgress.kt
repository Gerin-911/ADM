package com.adm.core.network.upload

data class TransferProgress(
    val bytesTransferred: Long,
    val totalBytes: Long
) {
    val progress: Float
        get() = if (totalBytes > 0) bytesTransferred.toFloat() / totalBytes else 0f
}

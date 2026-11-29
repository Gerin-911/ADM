package com.adm.core.crypto.keyexchange

import com.adm.core.crypto.model.SessionRole

class HandshakeResult(
    val myRole: SessionRole,
    val sendKey: ByteArray,
    val receiveKey: ByteArray,
    val sasBytes: ByteArray
)

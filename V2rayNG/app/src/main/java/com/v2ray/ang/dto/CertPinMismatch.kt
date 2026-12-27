package com.v2ray.ang.dto

import java.io.Serializable

/**
 * Runtime certificate pin mismatch detected for a running profile.
 *
 * The core starts successfully with a valid config, then fails every outbound TLS
 * handshake locally. Surfacing it lets the UI explain why traffic is stalled instead
 * of showing a healthy "connected" state with no diagnostics.
 */
data class CertPinMismatch(
    val guid: String,
    val pinned: String,
    val actual: String,
    val serverName: String? = null,
) : Serializable {
    companion object {
        private const val serialVersionUID: Long = 1L
    }
}

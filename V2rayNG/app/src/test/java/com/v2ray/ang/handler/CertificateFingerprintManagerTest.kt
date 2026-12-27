package com.v2ray.ang.handler

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CertificateFingerprintManagerTest {
    private val pinned = "f10447a9ceaf5278afeaad6ddcbeddd6185b36fee9057809d008e86a88ff34b8"
    private val current = "408a3ee084746bd95ec33d74f2623cc3f0687b7b037f33bd8cb18d3c07c3243"

    @Test
    fun normalizeSha256AcceptsColonsAndWhitespace() {
        assertEquals(
            pinned.uppercase(),
            CertificateFingerprintManager.normalizeSha256(
                "f1:04:47:A9 ce:af:52:78:af:ea:ad:6d:dc:be:dd:d6:18:5b:36:fe:e9:05:78:09:d0:08:e8:6a:88:ff:34:b8"
            )
        )
    }

    @Test
    fun evaluatePinDetectsStalePin() {
        val result = CertificateFingerprintManager.evaluatePin(pinned, current)
        assertEquals(
            CertificateFingerprintManager.CertPinCheck.Mismatch(
                pinned.uppercase(),
                current.uppercase()
            ),
            result
        )
    }

    @Test
    fun evaluatePinAcceptsMatchingPin() {
        assertEquals(
            CertificateFingerprintManager.CertPinCheck.Match,
            CertificateFingerprintManager.evaluatePin(pinned, pinned.uppercase())
        )
    }

    @Test
    fun evaluatePinStaysSilentWithoutPinOrProbe() {
        assertEquals(
            CertificateFingerprintManager.CertPinCheck.NotPinned,
            CertificateFingerprintManager.evaluatePin(null, current)
        )
        assertEquals(
            CertificateFingerprintManager.CertPinCheck.Unavailable,
            CertificateFingerprintManager.evaluatePin(pinned, "")
        )
        assertEquals(
            CertificateFingerprintManager.CertPinCheck.Unavailable,
            CertificateFingerprintManager.evaluatePin(pinned, null)
        )
    }
}

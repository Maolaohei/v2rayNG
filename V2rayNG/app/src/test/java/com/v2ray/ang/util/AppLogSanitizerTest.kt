package com.v2ray.ang.util

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AppLogSanitizerTest {
    @Test
    fun httpQueryUserInfoAndFragmentAreRedactedWhileOriginAndPathRemain() {
        val input = "GET https://alice:plainUserPass42@example.com/api/v1?token=plainQueryValue42"

        val sanitized = AppLogSanitizer.sanitize(input, 400)

        assertEquals("GET https://<redacted>@example.com/api/v1?<redacted>", sanitized)
        listOf("alice", "plainUserPass42", "plainQueryValue42").forEach {
            assertFalse(sanitized.contains(it), "leaked $it")
        }
    }

    @Test
    fun relativeRequestQueriesAreRedactedAsAWhole() {
        val sanitized = AppLogSanitizer.sanitize("GET /api/config?token=plainRelativeValue42 HTTP/1.1", 200)

        assertEquals("GET /api/config?<redacted> HTTP/1.1", sanitized)
        assertFalse(sanitized.contains("plainRelativeValue42"))
    }

    @Test
    fun proxyShareLinksAreReplacedEntirely() {
        val input = "vmess://eyJhZGQiOiJleGFtcGxlLmNvbSIsImlkIjoidXNlci1zZWNyZXQifQ== fallback vless://123e4567-e89b-12d3-a456-426614174000@host:443"

        val sanitized = AppLogSanitizer.sanitize(input, 300)

        assertEquals("vmess://<redacted> fallback vless://<redacted>", sanitized)
        assertFalse(sanitized.contains("eyJ"), "share payload leaked")
        assertFalse(sanitized.contains("123e4567"), "uuid leaked")
    }

    @Test
    fun bearerJsonFormAndKeyValueSecretsAreRedactedWithoutTouchingNormalFields() {
        val input = "Authorization: BearerTokenPlain42 passwd=plainPassword42 accessToken: accessValuePlain42 {\"refresh_token\":\"refreshValuePlain42\",\"remarks\":\"keep me\"} monkey=banana"

        val sanitized = AppLogSanitizer.sanitize(input, 500)

        listOf("abc.def-123", "plainPassword42", "accessValuePlain42", "refreshValuePlain42").forEach {
            assertFalse(sanitized.contains(it), "leaked $it")
        }
        assertTrue(sanitized.contains("<redacted>"))
        assertTrue(sanitized.contains("\"remarks\":\"keep me\""))
        assertTrue(sanitized.contains("monkey=banana"))
    }

    @Test
    fun bareJwtAndUuidTokensAreRedacted() {
        val input = "jwt eyJhbGciOiJIUzI1NiJ9.plainJwtPayload42.plainJwtSignature42 uuid 123e4567-e89b-12d3-a456-426614174000"

        val sanitized = AppLogSanitizer.sanitize(input, 300)

        assertFalse(sanitized.contains("eyJhbG"), "jwt header leaked")
        assertFalse(sanitized.contains("plainJwt"), "jwt payload leaked")
        assertFalse(sanitized.contains("123e4567-e89b-12d3-a456-426614174000"), "uuid leaked")
        assertTrue(sanitized.contains("<redacted>"))
        assertTrue(sanitized.contains("<redacted-uuid>"))
    }

    @Test
    fun controlCharactersAreCollapsedAndLongMessagesAreTruncated() {
        val normal = "Core started successfully for profile Alpha"
        assertEquals(normal, AppLogSanitizer.sanitize(normal, 200))
        assertEquals("a b", AppLogSanitizer.sanitize("a\n\tb", 200))

        val truncated = AppLogSanitizer.sanitize("x".repeat(10_000), 64)
        assertEquals(64, truncated.length)
        assertTrue(truncated.endsWith("…"))
        assertEquals("", AppLogSanitizer.sanitize("anything", 0))
    }
}

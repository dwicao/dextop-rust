package com.dextop.rust

import com.dextop.rust.crash.WebDebugLogger
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WebDebugLoggerTest {

    @Test
    fun sanitizeMessage_redactsSensitiveQueryTokensOnly() {
        val raw = "POST https://aisandbox-pa.googleapis.com/v1?access_token=secret123&k=publicKey&auth=abc999"
        val sanitized = WebDebugLogger.sanitizeMessage(raw)
        assertFalse(sanitized.contains("secret123"))
        assertFalse(sanitized.contains("abc999"))
        assertTrue(sanitized.contains("k=publicKey"))
        assertTrue(sanitized.contains("[REDACTED]"))
    }

    @Test
    fun forceLogAndFormatEntries_includesCategoryAndMessage() {
        WebDebugLogger.clear()
        WebDebugLogger.log("FETCH_ERR", "403 POST https://aisandbox-pa.googleapis.com/v1", force = true)
        val formatted = WebDebugLogger.formatEntries()
        assertTrue(formatted.contains("[FETCH_ERR]"))
        assertTrue(formatted.contains("403 POST https://aisandbox-pa.googleapis.com/v1"))
        WebDebugLogger.clear()
    }
}

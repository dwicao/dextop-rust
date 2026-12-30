package com.dextop.rust

import com.dextop.rust.adblock.AdblockRuleMatcher
import com.dextop.rust.crash.CrashLogger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PrintWriter
import java.io.StringWriter

class CrashReportFormatTest {

    @Test
    fun stacktraceFormatting_includesExceptionAndFrames() {
        val ex = IllegalStateException("GeckoView child process init error")
        val sw = StringWriter()
        ex.printStackTrace(PrintWriter(sw))
        val text = sw.toString()
        assertTrue(text.contains("IllegalStateException"))
        assertTrue(text.contains("GeckoView child process init error"))
        assertTrue(AdblockRuleMatcher.normalizeHost("https://duckduckgo.com/") == "duckduckgo.com")
    }

    @Test
    fun extractReportVersionCode_parsesReportHeaderAndRejectsStaleVersions() {
        val oldReport = """
            === DEXTOP BROWSER REPORT ===
            Type: NON_FATAL (MultiConnectionDownloader)
            Time: 2026-11-28 22:26:53.623 +0700
            App: com.dextop.rust v1.0.20 (21)
            Device: samsung SM-F946B
        """.trimIndent()
        assertEquals(21, CrashLogger.extractReportVersionCode(oldReport))
        assertTrue(CrashLogger.isReportForVersion(oldReport, 21))
        assertFalse(CrashLogger.isReportForVersion(oldReport, 24))
        assertNull(CrashLogger.extractReportVersionCode("Malformed report without app header"))
        assertNull(CrashLogger.extractReportVersionCode(null))
    }

    @Test
    fun nonFatalReport_doesNotOverwriteFatalCrash() {
        val fatal = "=== DEXTOP BROWSER REPORT ===\nType: FATAL_CRASH\nApp: com.dextop.rust v1.24.4 (55)"
        val nonFatal = "=== DEXTOP BROWSER REPORT ===\nType: NON_FATAL (Net)\nApp: com.dextop.rust v1.24.4 (55)"
        assertFalse(CrashLogger.shouldOverwriteInternalReport(fatal, nextIsFatal = false))
        assertTrue(CrashLogger.shouldOverwriteInternalReport(fatal, nextIsFatal = true))
        assertTrue(CrashLogger.shouldOverwriteInternalReport(nonFatal, nextIsFatal = false))
        assertTrue(CrashLogger.shouldOverwriteInternalReport(null, nextIsFatal = false))
    }

    @Test
    fun recordNonFatalDedupe_tracksAlternatingKeysIndependently() {
        val base = 1_000_000L
        assertEquals(0, CrashLogger.recordNonFatalDedupe("errA_test", base))
        assertEquals(0, CrashLogger.recordNonFatalDedupe("errB_test", base + 100L))
        assertNull(CrashLogger.recordNonFatalDedupe("errA_test", base + 200L))
        assertNull(CrashLogger.recordNonFatalDedupe("errA_test", base + 300L))
        // After window expires, errB must report 0 suppressed (not errA's 2).
        assertEquals(0, CrashLogger.recordNonFatalDedupe("errB_test", base + 61_000L))
        assertEquals(2, CrashLogger.recordNonFatalDedupe("errA_test", base + 61_000L))
    }
}

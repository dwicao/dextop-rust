package com.dextop.rust

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustCoreSmokeTest {

    @Test
    fun rustCoreIsLoadedAndCoreMethodsRespond() {
        assertTrue("Expected host libdextop_core.so to load for JVM unit tests", RustCore.available)
        assertTrue(!RustCore.coreVersion().isNullOrBlank())

        val dark = RustCore.callOrNull(
            "darkmode.resolve",
            JSONObject()
                .put("globalPolicy", "AUTO")
                .put("systemIsDark", true)
                .put("siteOverride", "AUTO")
                .put("detectedTheme", "light")
        )
        assertNotNull(dark)
        assertEquals("FORCE_DARK_ACTIVE", dark!!.optString("state"))
        assertTrue(dark.optBoolean("active"))
    }
}

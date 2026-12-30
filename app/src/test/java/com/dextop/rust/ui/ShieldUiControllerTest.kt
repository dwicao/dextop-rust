package com.dextop.rust.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShieldUiControllerTest {

    @Test
    fun redactPrivateDebugUrlSuppressesPrivateTabUrls() {
        assertNull(ShieldUiController.redactPrivateDebugUrl(isPrivate = true, url = "https://secret.example/path"))
        assertNull(ShieldUiController.redactPrivateDebugUrl(isPrivate = true, url = null))
        assertEquals(
            "https://public.example/page",
            ShieldUiController.redactPrivateDebugUrl(isPrivate = false, url = "https://public.example/page")
        )
        assertNull(ShieldUiController.redactPrivateDebugUrl(isPrivate = false, url = null))
    }
}

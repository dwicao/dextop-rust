package com.dextop.rust.data

import com.dextop.rust.adblock.GlobalDarkModePolicy
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class DarkModeAndRepositoryHelpersTest {

    private val norm: (String?) -> String? = { raw ->
        raw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() && !it.contains(" ") }
    }

    @Test
    fun parsesCurrentSchemaAndMigratesLegacyHostsArray() {
        val current = JSONObject(
            """{"overrides":{"Example.com":"ON","Light.org":"OFF","Auto.net":"AUTO","bad host":"ON"}}"""
        )
        val parsed = BrowserRepository.parseDarkModeOverridesDoc(current, norm)
        assertEquals(SiteDarkOverride.ON, parsed["example.com"])
        assertEquals(SiteDarkOverride.OFF, parsed["light.org"])
        assertEquals(null, parsed["auto.net"])
        assertEquals(null, parsed["bad host"])

        val legacy = JSONObject("""{"hosts":["OldSite.com","Second.org"]}""")
        val migrated = BrowserRepository.parseDarkModeOverridesDoc(legacy, norm)
        assertEquals(SiteDarkOverride.ON, migrated["oldsite.com"])
        assertEquals(SiteDarkOverride.ON, migrated["second.org"])
    }

    @Test
    fun resolvesExactAndParentDomainOverrides() {
        val overrides = mapOf(
            "example.com" to SiteDarkOverride.ON,
            "off.example.com" to SiteDarkOverride.OFF
        )
        assertEquals(SiteDarkOverride.ON, BrowserRepository.resolveSiteDarkOverride(overrides, "example.com", norm))
        assertEquals(SiteDarkOverride.ON, BrowserRepository.resolveSiteDarkOverride(overrides, "m.sub.example.com", norm))
        assertEquals(SiteDarkOverride.OFF, BrowserRepository.resolveSiteDarkOverride(overrides, "a.off.example.com", norm))
        assertEquals(SiteDarkOverride.AUTO, BrowserRepository.resolveSiteDarkOverride(overrides, "other.org", norm))
    }

    @Test
    fun globalDarkModePolicyMigratesLegacyForceDarkFlag() {
        assertEquals(GlobalDarkModePolicy.ALWAYS_ON, GlobalDarkModePolicy.fromStored(null, legacyForceDark = true))
        assertEquals(GlobalDarkModePolicy.OFF, GlobalDarkModePolicy.fromStored("OFF", legacyForceDark = true))
        assertEquals(GlobalDarkModePolicy.AUTO, GlobalDarkModePolicy.fromStored("unknown", legacyForceDark = false))
        assertEquals(SiteDarkOverride.ON, SiteDarkOverride.fromStored("force_on"))
        assertEquals(SiteDarkOverride.OFF, SiteDarkOverride.fromStored("false"))
        assertEquals(SiteDarkOverride.AUTO, SiteDarkOverride.fromStored("invalid"))
    }
}

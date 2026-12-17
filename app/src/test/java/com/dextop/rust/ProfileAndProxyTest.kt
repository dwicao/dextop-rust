package com.dextop.rust

import com.dextop.rust.adblock.AdblockManager
import com.dextop.rust.adblock.ColorSchemeOverride
import com.dextop.rust.adblock.FingerprintProfileEngine
import com.dextop.rust.adblock.FingerprintShieldConfig
import com.dextop.rust.adblock.FingerprintingMode
import com.dextop.rust.adblock.GeckoPrefValue
import com.dextop.rust.adblock.IdentityProfilePreset
import com.dextop.rust.adblock.ScreenProfilePreset
import com.dextop.rust.adblock.WebRtcPolicy
import com.dextop.rust.data.BrowserRepository
import com.dextop.rust.profiles.BrowserProfile
import com.dextop.rust.profiles.BrowserProfileGenerator
import com.dextop.rust.profiles.CountryLocaleMapper
import com.dextop.rust.profiles.DesktopGpuCatalog
import com.dextop.rust.profiles.GeolocationSpoof
import com.dextop.rust.profiles.LocalProxyBridge
import com.dextop.rust.profiles.ProfileColorTag
import com.dextop.rust.profiles.ProfileExportBundle
import com.dextop.rust.profiles.ProfileManager
import com.dextop.rust.profiles.ProxyChecker
import com.dextop.rust.profiles.ProxyConfig
import com.dextop.rust.profiles.ProxyParser
import com.dextop.rust.profiles.ProxyType
import com.dextop.rust.profiles.SavedProxyItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

class ProfileAndProxyTest {

    @Test
    fun proxyParser_handlesAllCommonFormats() {
        val socks5 = ProxyParser.parse("socks5://alice:s3cr3t@198.51.100.10:1080")
        assertNotNull(socks5)
        assertEquals(ProxyType.SOCKS5, socks5!!.type)
        assertEquals("198.51.100.10", socks5.host)
        assertEquals(1080, socks5.port)
        assertEquals("alice", socks5.username)
        assertEquals("s3cr3t", socks5.password)
        assertTrue(socks5.isEnabled)

        val socks5h = ProxyParser.parse("socks5h://proxy.example.com:9050")
        assertNotNull(socks5h)
        assertEquals(ProxyType.SOCKS5, socks5h!!.type)
        assertEquals("proxy.example.com", socks5h.host)
        assertEquals(9050, socks5h.port)
        assertFalse(socks5h.hasAuth)

        val residential = ProxyParser.parse("203.0.113.5:8000:user1:pass:with:colon", defaultType = ProxyType.HTTP)
        assertNotNull(residential)
        assertEquals(ProxyType.HTTP, residential!!.type)
        assertEquals("203.0.113.5", residential.host)
        assertEquals(8000, residential.port)
        assertEquals("user1", residential.username)
        assertEquals("pass:with:colon", residential.password)

        val httpsProxy = ProxyParser.parse("https://u:p@secure.proxy.net:443")
        assertNotNull(httpsProxy)
        assertEquals(ProxyType.HTTPS, httpsProxy!!.type)
        assertEquals("secure.proxy.net", httpsProxy.host)
        assertEquals(443, httpsProxy.port)

        val socks4a = ProxyParser.parse("socks4a://10.0.0.2:1080")
        assertNotNull(socks4a)
        assertEquals(ProxyType.SOCKS4A, socks4a!!.type)

        val hostPort = ProxyParser.parse("127.0.0.1:8888", defaultType = ProxyType.SOCKS5)
        assertNotNull(hostPort)
        assertEquals(ProxyType.SOCKS5, hostPort!!.type)
        assertEquals("127.0.0.1", hostPort.host)
        assertEquals(8888, hostPort.port)

        val ipv6 = ProxyParser.parse("socks5://[::1]:1080")
        assertNotNull(ipv6)
        assertEquals("::1", ipv6!!.host)
        assertEquals(1080, ipv6.port)

        assertNull(ProxyParser.parse(""))
        assertNull(ProxyParser.parse("invalid-no-port"))
        assertNull(ProxyParser.parse("1.2.3.4:70000"))
        assertNull(ProxyParser.parse("ftp://1.2.3.4:21"))
    }

    @Test
    fun browserProfile_jsonRoundTripPreservesAllFields() {
        val original = BrowserProfile(
            id = "prof-us-01",
            name = "US Agency #1",
            notes = "Ads manager account",
            colorTag = ProfileColorTag.EMERALD,
            geckoContextId = "dextop_profile_us01",
            createdAt = 1_700_000_000_000L,
            lastUsedAt = 1_700_000_123_000L,
            identityPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11,
            fingerprintingMode = FingerprintingMode.STANDARD,
            stealthModeEnabled = true,
            deterministicNoiseEnabled = true,
            profileSeed = "0123456789abcdef0123456789abcdef",
            screenPreset = ScreenProfilePreset.QHD_1440P,
            colorSchemeOverride = ColorSchemeOverride.DARK,
            webRtcPolicy = WebRtcPolicy.DISABLE_NON_PROXIED_UDP,
            timezoneOverride = "America/New_York",
            localeOverride = "en-US",
            preventLanguageFingerprinting = true,
            spoofWebGlEnabled = true,
            webglRendererOverride = DesktopGpuCatalog.optionsForPreset(IdentityProfilePreset.DESKTOP_WINDOWS_11)[1].renderer,
            spoofDeviceSpecsEnabled = true,
            hardwareConcurrencyOverride = 12,
            blockSensorsAndBattery = true,
            geolocation = GeolocationSpoof(true, 40.7128, -74.0060, 150.0),
            proxy = ProxyConfig(
                type = ProxyType.SOCKS5,
                host = "198.51.100.7",
                port = 1080,
                username = "bob",
                password = "secret",
                lastCheckedIp = "198.51.100.7",
                lastCheckedCountry = "United States",
                lastCheckedCountryCode = "US",
                lastCheckedCity = "New York",
                lastCheckedTimezone = "America/New_York",
                lastCheckedIsp = "Example ISP",
                lastCheckedLat = 40.7128,
                lastCheckedLon = -74.0060,
                lastCheckedLatencyMs = 45L
            )
        )

        val restored = BrowserProfile.fromJson(original.toJson())
        assertEquals(original, restored)
    }

    @Test
    fun generator_createsCoherentOsMatchedStealthProfiles() {
        val win = BrowserProfileGenerator.generateStealthProfile(
            name = "Win Profile",
            preferredOs = IdentityProfilePreset.DESKTOP_WINDOWS_11
        )
        assertNotNull(win.geckoContextId)
        assertTrue(win.geckoContextId!!.startsWith("dextop_profile_"))
        assertTrue(DesktopGpuCatalog.optionsForPreset(IdentityProfilePreset.DESKTOP_WINDOWS_11).any { it.renderer == win.webglRendererOverride })
        assertTrue(win.hardwareConcurrencyOverride in DesktopGpuCatalog.CPU_CORE_OPTIONS)
        assertTrue(FingerprintProfileEngine.isValidSeed(win.profileSeed))

        val mac = BrowserProfileGenerator.generateStealthProfile(
            name = "Mac Profile",
            preferredOs = IdentityProfilePreset.DESKTOP_MACOS
        )
        assertTrue(DesktopGpuCatalog.optionsForPreset(IdentityProfilePreset.DESKTOP_MACOS).any { it.renderer == mac.webglRendererOverride })
        assertTrue(win.geckoContextId != mac.geckoContextId)
    }

    @Test
    fun buildProxyGeckoPrefs_enforcesZeroLeakGuardsWhenProxied() {
        val socksProxy = ProxyConfig(type = ProxyType.SOCKS5, host = "1.2.3.4", port = 1080)
        val socksPrefs = LocalProxyBridge.buildProxyGeckoPrefs(socksProxy, 43210).associate { it.name to it.value }

        assertEquals(GeckoPrefValue.IntVal(1), socksPrefs["network.proxy.type"])
        assertEquals(GeckoPrefValue.Str("127.0.0.1"), socksPrefs["network.proxy.socks"])
        assertEquals(GeckoPrefValue.IntVal(43210), socksPrefs["network.proxy.socks_port"])
        assertEquals(GeckoPrefValue.IntVal(5), socksPrefs["network.proxy.socks_version"])
        assertEquals(GeckoPrefValue.Bool(true), socksPrefs["network.proxy.socks_remote_dns"])
        assertEquals(GeckoPrefValue.Bool(false), socksPrefs["network.http.http3.enable"])
        assertEquals(GeckoPrefValue.Bool(false), socksPrefs["network.http.http3.enabled"])
        assertEquals(GeckoPrefValue.IntVal(0), socksPrefs["network.trr.mode"])
        assertEquals(GeckoPrefValue.Bool(false), socksPrefs["network.trr.use_ohttp"])
        assertEquals(GeckoPrefValue.Bool(true), socksPrefs["network.dns.disablePrefetch"])

        val httpProxy = ProxyConfig(type = ProxyType.HTTPS, host = "proxy.net", port = 8443)
        val httpPrefs = LocalProxyBridge.buildProxyGeckoPrefs(httpProxy, 54321).associate { it.name to it.value }
        assertEquals(GeckoPrefValue.IntVal(1), httpPrefs["network.proxy.type"])
        assertEquals(GeckoPrefValue.Str("127.0.0.1"), httpPrefs["network.proxy.http"])
        assertEquals(GeckoPrefValue.IntVal(54321), httpPrefs["network.proxy.http_port"])
        assertEquals(GeckoPrefValue.Str("127.0.0.1"), httpPrefs["network.proxy.ssl"])
        assertEquals(GeckoPrefValue.IntVal(54321), httpPrefs["network.proxy.ssl_port"])

        val directPrefs = LocalProxyBridge.buildProxyGeckoPrefs(ProxyConfig(), 0).associate { it.name to it.value }
        assertEquals(GeckoPrefValue.IntVal(0), directPrefs["network.proxy.type"])
        assertNull(directPrefs["network.http.http3.enable"])
        assertNull(directPrefs["network.proxy.socks"])
    }

    @Test
    fun fingerprintPrefs_applyCustomGpuCoresGeoAndProxyWebRtcLock() {
        val cfg = FingerprintShieldConfig(
            desktopMode = true,
            stealthModeEnabled = true,
            fingerprintingMode = FingerprintingMode.STANDARD,
            identityPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11,
            webRtcPolicy = WebRtcPolicy.DEFAULT_OBFUSCATED,
            spoofWebGlEnabled = true,
            webglRendererOverride = DesktopGpuCatalog.optionsForPreset(IdentityProfilePreset.DESKTOP_WINDOWS_11)[1].renderer,
            spoofDeviceSpecsEnabled = true,
            hardwareConcurrencyOverride = 16,
            geolocationEnabled = true,
            geolocationLat = 35.6762,
            geolocationLon = 139.6503,
            geolocationAccuracyMeters = 120.0,
            proxyActive = true
        )
        val prefs = FingerprintProfileEngine.buildNativeGeckoPrefs(
            config = cfg,
            firefoxVersion = "161.0",
            primaryAbi = "arm64-v8a",
            systemLocaleTag = "en-US"
        ).associate { it.name to it.value }

        assertEquals(
            GeckoPrefValue.Str(DesktopGpuCatalog.optionsForPreset(IdentityProfilePreset.DESKTOP_WINDOWS_11)[1].renderer),
            prefs["webgl.override-unmasked-renderer"]
        )
        assertEquals(GeckoPrefValue.IntVal(16), prefs["dom.maxHardwareConcurrency"])
        // Even though webRtcPolicy was DEFAULT_OBFUSCATED, proxyActive must lock WebRTC to proxy_only=true!
        assertEquals(GeckoPrefValue.Bool(true), prefs["media.peerconnection.ice.proxy_only"])
        assertEquals(GeckoPrefValue.Bool(true), prefs["media.peerconnection.ice.no_host"])
        assertEquals(GeckoPrefValue.Bool(true), prefs["geo.enabled"])
        assertEquals(GeckoPrefValue.Bool(true), prefs["geo.provider.testing"])
        val geoUrl = (prefs["geo.provider.network.url"] as GeckoPrefValue.Str).value
        assertTrue(geoUrl.startsWith("data:application/json,"))
        assertTrue(geoUrl.contains("35.676200"))
        assertTrue(geoUrl.contains("139.650300"))
    }

    @Test
    fun proxyChecker_parsesIpWhoIsAndIpApiAndMapsLocale() {
        val ipWhoRaw = """
            {
              "ip": "185.22.10.4",
              "success": true,
              "country": "Germany",
              "country_code": "DE",
              "city": "Frankfurt",
              "latitude": 50.1109,
              "longitude": 8.6821,
              "connection": { "isp": "Hetzner Online GmbH" },
              "timezone": { "id": "Europe/Berlin" }
            }
        """.trimIndent()
        val r1 = ProxyChecker.parseGeoJson(ipWhoRaw, "ipwho.is", 37L)
        assertTrue(r1.ok)
        assertEquals("185.22.10.4", r1.exitIp)
        assertEquals("DE", r1.countryCode)
        assertEquals("Europe/Berlin", r1.timezone)
        assertEquals("de-DE", r1.suggestedLocale)
        assertEquals(37L, r1.latencyMs)

        val ipApiRaw = """
            {
              "ip": "45.33.12.9",
              "country_name": "Japan",
              "country_code": "JP",
              "city": "Tokyo",
              "timezone": "Asia/Tokyo",
              "org": "NTT Communications",
              "latitude": 35.6895,
              "longitude": 139.6917
            }
        """.trimIndent()
        val r2 = ProxyChecker.parseGeoJson(ipApiRaw, "ipapi.co", 52L)
        assertTrue(r2.ok)
        assertEquals("Asia/Tokyo", r2.timezone)
        assertEquals("ja-JP", r2.suggestedLocale)
        assertEquals("id-ID", CountryLocaleMapper.localeForCountryCode("id"))
    }

    @Test
    fun repositoryScopedKeys_keepDefaultLegacyAndIsolateOtherProfiles() {
        assertEquals("bookmarks_json", BrowserRepository.scopedKey(BrowserProfile.DEFAULT_PROFILE_ID, "bookmarks_json"))
        assertEquals("saved_open_tabs_json", BrowserRepository.scopedKey("", "saved_open_tabs_json"))
        assertEquals("p_abc123_bookmarks_json", BrowserRepository.scopedKey("abc123", "bookmarks_json"))
    }

    @Test
    fun localProxyBridge_relaysSocks5WithRfc1929AuthAndRemoteDomain() {
        val capturedAuth = AtomicReference<String>()
        val capturedDomain = AtomicReference<String>()

        // Mock upstream SOCKS5 server requiring RFC 1929 user/pass auth
        val mockUpstream = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val upstreamThread = Thread {
            val s = mockUpstream.accept()
            s.use { sock ->
                val inp = sock.getInputStream()
                val out = sock.getOutputStream()
                assertEquals(0x05, inp.read())
                val nMethods = inp.read()
                val methods = ByteArray(nMethods)
                inp.read(methods)
                // Require username/password auth (0x02)
                out.write(byteArrayOf(0x05, 0x02))
                out.flush()

                assertEquals(0x01, inp.read())
                val uLen = inp.read()
                val user = String(inp.readNBytes(uLen), Charsets.UTF_8)
                val pLen = inp.read()
                val pass = String(inp.readNBytes(pLen), Charsets.UTF_8)
                capturedAuth.set("$user:$pass")
                out.write(byteArrayOf(0x01, 0x00)) // Auth OK
                out.flush()

                // Read CONNECT request (ATYP=0x03 domain)
                val hdr = inp.readNBytes(4)
                assertEquals(0x03, hdr[3].toInt() and 0xFF)
                val dLen = inp.read()
                val domain = String(inp.readNBytes(dLen), Charsets.US_ASCII)
                val portBytes = inp.readNBytes(2)
                val port = ((portBytes[0].toInt() and 0xFF) shl 8) or (portBytes[1].toInt() and 0xFF)
                capturedDomain.set("$domain:$port")

                out.write(byteArrayOf(0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 80))
                out.flush()

                val msg = ByteArray(5)
                val read = inp.read(msg)
                if (read > 0) {
                    out.write("PONG!".toByteArray(Charsets.US_ASCII))
                    out.flush()
                }
            }
        }
        upstreamThread.isDaemon = true
        upstreamThread.start()

        val bridge = LocalProxyBridge()
        try {
            val port = bridge.configure(
                ProxyConfig(
                    type = ProxyType.SOCKS5,
                    host = "127.0.0.1",
                    port = mockUpstream.localPort,
                    username = "stealthUser",
                    password = "stealthPass"
                )
            )
            assertTrue(port in 1..65535)

            // Connect as GeckoView does: unauthenticated loopback SOCKS5 with ATYP=0x03 domain
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 5_000
                val out = client.getOutputStream()
                val inp = client.getInputStream()
                out.write(byteArrayOf(0x05, 0x01, 0x00))
                out.flush()
                assertEquals(0x05, inp.read())
                assertEquals(0x00, inp.read())

                val host = "check.iphey.com".toByteArray(Charsets.US_ASCII)
                val req = ByteArray(7 + host.size)
                req[0] = 0x05; req[1] = 0x01; req[2] = 0x00; req[3] = 0x03; req[4] = host.size.toByte()
                System.arraycopy(host, 0, req, 5, host.size)
                req[5 + host.size] = 0x01; req[6 + host.size] = 0xBB.toByte() // 443
                out.write(req)
                out.flush()

                val rep = inp.readNBytes(10)
                assertEquals(0x00, rep[1].toInt() and 0xFF)

                out.write("PING!".toByteArray(Charsets.US_ASCII))
                out.flush()
                val echo = String(inp.readNBytes(5), Charsets.US_ASCII)
                assertEquals("PONG!", echo)
            }
            upstreamThread.join(3_000)
            assertEquals("stealthUser:stealthPass", capturedAuth.get())
            assertEquals("check.iphey.com:443", capturedDomain.get())
        } finally {
            bridge.stop()
            mockUpstream.close()
        }
    }

    @Test
    fun localProxyBridge_relaysHttpConnectWithBasicAuthHeader() {
        val capturedProxyAuth = AtomicReference<String>()
        val capturedConnectLine = AtomicReference<String>()

        val mockHttpProxy = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val proxyThread = Thread {
            val s = mockHttpProxy.accept()
            s.use { sock ->
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.US_ASCII))
                capturedConnectLine.set(reader.readLine())
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    if (line.startsWith("Proxy-Authorization:", ignoreCase = true)) {
                        capturedProxyAuth.set(line.substringAfter(':').trim())
                    }
                }
                val out = sock.getOutputStream()
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                val payload = reader.readLine()
                out.write("ECHO:$payload\n".toByteArray(Charsets.US_ASCII))
                out.flush()
            }
        }
        proxyThread.isDaemon = true
        proxyThread.start()

        val bridge = LocalProxyBridge()
        try {
            val port = bridge.configure(
                ProxyConfig(
                    type = ProxyType.HTTP,
                    host = "127.0.0.1",
                    port = mockHttpProxy.localPort,
                    username = "u1",
                    password = "p1"
                )
            )
            Socket("127.0.0.1", port).use { client ->
                client.soTimeout = 5_000
                val out = client.getOutputStream()
                val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.US_ASCII))
                out.write("CONNECT pixelscan.net:443 HTTP/1.1\r\nHost: pixelscan.net:443\r\n\r\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                val status = reader.readLine()
                assertTrue(status.contains("200"))
                assertEquals("", reader.readLine())

                out.write("HELLO\n".toByteArray(Charsets.US_ASCII))
                out.flush()
                assertEquals("ECHO:HELLO", reader.readLine())
            }
            proxyThread.join(3_000)
            assertEquals("CONNECT pixelscan.net:443 HTTP/1.1", capturedConnectLine.get())
            assertEquals(LocalProxyBridge.buildBasicProxyAuthHeader("u1", "p1"), capturedProxyAuth.get())
        } finally {
            bridge.stop()
            mockHttpProxy.close()
        }
    }

    @Test
    fun bulkProxyParser_savedProxyPool_andProfileExportBundle_workEndToEnd() {
        val bulk = """
            # US proxies
            socks5://userA:passA@198.51.100.11:1080
            // comment line
            203.0.113.44:8080:userB:passB
            invalid-line
            http://10.0.0.5:3128
        """.trimIndent()
        val parsed = ProxyParser.parseBulk(bulk, defaultType = ProxyType.HTTP)
        assertEquals(3, parsed.size)
        assertEquals(ProxyType.SOCKS5, parsed[0].type)
        assertEquals("userA", parsed[0].username)
        assertEquals(ProxyType.HTTP, parsed[1].type)
        assertEquals("203.0.113.44", parsed[1].host)
        assertEquals("userB", parsed[1].username)
        assertEquals("passB", parsed[1].password)
        assertEquals("10.0.0.5", parsed[2].host)

        val savedItem = SavedProxyItem(
            id = "px-1",
            label = "Primary Residential",
            proxy = parsed[0].copy(lastCheckedCountryCode = "US")
        )
        val restoredProxyItem = SavedProxyItem.fromJson(savedItem.toJson())
        assertNotNull(restoredProxyItem)
        assertEquals("Primary Residential [US]", restoredProxyItem!!.displayTitle())
        assertEquals(parsed[0].host, restoredProxyItem.proxy.host)

        val profile = BrowserProfileGenerator.generateStealthProfile(
            name = "Exported Acc",
            preferredOs = IdentityProfilePreset.DESKTOP_WINDOWS_11,
            proxy = parsed[0]
        ).copy(customUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:161.0) Gecko/20100101 Firefox/161.0")
        val bundleJson = ProfileExportBundle(
            profile = profile,
            cookiesJson = """[{"domain":".example.com","name":"sid","value":"xyz"}]"""
        ).toJsonString()
        val imported = ProfileExportBundle.fromJsonString(bundleJson)
        assertNotNull(imported)
        assertEquals("Exported Acc", imported!!.profile.name)
        assertNotEquals(profile.id, imported.profile.id)
        assertNotEquals(profile.geckoContextId, imported.profile.geckoContextId)
        assertEquals(profile.customUserAgent, imported.profile.customUserAgent)
        assertTrue(imported.cookiesJson.contains("sid"))
    }

    @Test
    fun profileFilter_adblockPrefDeferral_andCustomUaOverride_behaveCorrectly() {
        val p1 = BrowserProfile(
            id = "p1",
            name = "US Ads",
            identityPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11,
            proxy = ProxyConfig(type = ProxyType.SOCKS5, host = "198.51.100.1", port = 1080, lastCheckedCountryCode = "US")
        )
        val p2 = BrowserProfile(
            id = "p2",
            name = "Tokyo Shop",
            identityPreset = IdentityProfilePreset.DESKTOP_MACOS,
            timezoneOverride = "Asia/Tokyo"
        )
        assertEquals(listOf(p1), ProfileManager.filterProfiles(listOf(p1, p2), "us"))
        assertEquals(listOf(p2), ProfileManager.filterProfiles(listOf(p1, p2), "tokyo"))
        assertEquals(2, ProfileManager.filterProfiles(listOf(p1, p2), "").size)

        // Startup deferral: never skip native pref sync before GeckoRuntime is attached!
        assertFalse(AdblockManager.shouldSkipPrefSync(hasAttachedRuntime = false, specsUnchanged = true))
        assertFalse(AdblockManager.shouldSkipPrefSync(hasAttachedRuntime = true, specsUnchanged = false))
        assertTrue(AdblockManager.shouldSkipPrefSync(hasAttachedRuntime = true, specsUnchanged = true))

        assertEquals("allowlisted_hosts", AdblockManager.scopedPrefKey(BrowserProfile.DEFAULT_PROFILE_ID, "allowlisted_hosts"))
        assertEquals("p_p2_allowlisted_hosts", AdblockManager.scopedPrefKey("p2", "allowlisted_hosts"))

        val customIdentity = FingerprintProfileEngine.resolveDesktopIdentity(
            desktopMode = true,
            stealthModeEnabled = true,
            requestedPreset = IdentityProfilePreset.DESKTOP_WINDOWS_11,
            customUserAgent = "Mozilla/5.0 Custom/1.0"
        )!!
        assertEquals("Mozilla/5.0 Custom/1.0", customIdentity.userAgent)
    }
}

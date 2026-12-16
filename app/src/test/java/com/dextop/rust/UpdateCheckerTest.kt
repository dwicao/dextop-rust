package com.dextop.rust

import com.dextop.rust.update.GeckoEngineUpdater
import com.dextop.rust.update.UpdateChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {

    @Test
    fun parseVersionJson_andCompareVersions() {
        val json = """
            {
              "versionName": "1.0.3",
              "versionCode": 4,
              "tag": "v1.0.3",
              "apkUrl": "https://github.com/dwicao/dextop/releases/download/v1.0.3/Dextop-v1.0.3-release.apk",
              "sha256Url": "https://github.com/dwicao/dextop/releases/download/v1.0.3/Dextop-v1.0.3-release.apk.sha256",
              "releaseNotes": "SponsorBlock + Indonesian filters + Desktop + Multi-connection DL",
              "geckoviewVersion": "161.0.20261118180411"
            }
        """.trimIndent()

        val remote = UpdateChecker.parseVersionJson(json)
        assertNotNull(remote)
        assertEquals("1.0.3", remote?.versionName)
        assertEquals(4, remote?.versionCode)
        assertEquals("161.0.20261118180411", remote?.geckoviewVersion)

        assertTrue(UpdateChecker.isUpdateAvailable(3, "1.0.2", remote!!))
        assertFalse(UpdateChecker.isUpdateAvailable(4, "1.0.3", remote))
        assertFalse(UpdateChecker.isUpdateAvailable(5, "1.0.4", remote))

        assertEquals(
            "a40da80a59d170caa950cf15c18c6454d47a39b26989d8b640ecd745ba71bf5d",
            UpdateChecker.parseExpectedSha256("A40DA80A59D170CAA950CF15C18C6454D47A39B26989D8B640ECD745BA71BF5D  Dextop-v1.0.3-release.apk")
        )
    }

    @Test
    fun geckoEngineUpdater_parsesMavenXmlAndComparesVersions() {
        val xml = """
            <metadata>
              <groupId>org.mozilla.geckoview</groupId>
              <artifactId>geckoview-omni</artifactId>
              <versioning>
                <latest>162.0.20261201120000</latest>
                <release>162.0.20261201120000</release>
                <versions>
                  <version>161.0.20261118180411</version>
                  <version>162.0.20261201120000</version>
                </versions>
              </versioning>
            </metadata>
        """.trimIndent()

        val latest = GeckoEngineUpdater.parseMavenLatestVersion(xml)
        assertEquals("162.0.20261201120000", latest)
        assertTrue(GeckoEngineUpdater.compareGeckoViewVersions(latest, "161.0.20261118180411") > 0)
        assertEquals(0, GeckoEngineUpdater.compareGeckoViewVersions("161.0.20261118180411", "161.0.20261118180411"))
        assertTrue(GeckoEngineUpdater.compareGeckoViewVersions("160.0.20261104181552", "161.0.20261118180411") < 0)
    }

    @Test
    fun parseGitHubReleaseApiJson_detectsNewerAppReleaseWithoutVersionJson() {
        val releaseApiJson = """
            {
              "tag_name": "v1.0.15",
              "draft": false,
              "published_at": "2026-11-28T09:45:00Z",
              "body": "Updater fix release",
              "assets": [
                {
                  "name": "Dextop-v1.0.15-release.apk",
                  "browser_download_url": "https://github.com/dwicao/dextop/releases/download/v1.0.15/Dextop-v1.0.15-release.apk"
                },
                {
                  "name": "Dextop-v1.0.15-release.apk.sha256",
                  "browser_download_url": "https://github.com/dwicao/dextop/releases/download/v1.0.15/Dextop-v1.0.15-release.apk.sha256"
                }
              ]
            }
        """.trimIndent()

        val parsed = UpdateChecker.parseGitHubReleaseApiJson(releaseApiJson)
        assertNotNull(parsed)
        assertEquals("1.0.15", parsed!!.versionName)
        assertEquals(0, parsed.versionCode)
        assertTrue(UpdateChecker.isUpdateAvailable(14, "1.0.13", parsed))
        assertTrue(UpdateChecker.isUpdateAvailable(15, "1.0.14", parsed))
        assertFalse(UpdateChecker.isUpdateAvailable(16, "1.0.15", parsed))

        val staleVersionJson = UpdateChecker.parseVersionJson(
            """
            {
              "versionName": "1.0.13",
              "versionCode": 14,
              "tag": "v1.0.13",
              "apkUrl": "https://github.com/dwicao/dextop/releases/download/v1.0.13/Dextop-v1.0.13-release.apk"
            }
            """.trimIndent()
        )!!
        val newest = UpdateChecker.pickNewestRemoteVersion(listOf(staleVersionJson, parsed))
        assertEquals("1.0.15", newest?.versionName)
    }

    @Test
    fun parseVersionJson_rejectsUntrustedOrCleartextUrls() {
        val untrusted = UpdateChecker.parseVersionJson(
            """
            {
              "versionName": "1.0.99",
              "versionCode": 99,
              "apkUrl": "https://evil.example.com/fake.apk"
            }
            """.trimIndent()
        )
        assertEquals(null, untrusted)

        val cleartext = UpdateChecker.parseVersionJson(
            """
            {
              "versionName": "1.0.99",
              "versionCode": 99,
              "apkUrl": "http://github.com/dwicao/dextop/releases/download/v1.0.99/Dextop.apk"
            }
            """.trimIndent()
        )
        assertEquals(null, cleartext)
    }
}

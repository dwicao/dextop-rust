package com.dextop.rust.adblock

import com.dextop.rust.RustCore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure domain/host normalization and rule-matching helpers for Dextop AdShield.
 *
 * Implementation lives in Rust (`dextop-core::adblock`). The Kotlin original
 * fronted host normalization with an LruCache; the Rust matcher is pure and
 * cheap, and callers keep their own caching where needed.
 */
object AdblockRuleMatcher {

    fun normalizeHost(rawInput: String?): String? {
        if (!RustCore.available) return null
        return RustCore.callNullableString(
            "adblock.normalizeHost",
            JSONObject().put("input", rawInput ?: JSONObject.NULL),
            "result"
        )
    }

    fun matchesDomainSet(host: String?, domainSet: Set<String>): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "adblock.matchesDomainSet",
            JSONObject()
                .put("host", host ?: JSONObject.NULL)
                .put("domains", JSONArray(domainSet.toList()))
        )
    }

    fun isSiteProtected(
        url: String?,
        globalEnabled: Boolean,
        allowlistedHosts: Set<String>
    ): Boolean {
        if (!RustCore.available) return globalEnabled
        return RustCore.callBool(
            "adblock.isSiteProtected",
            JSONObject()
                .put("url", url ?: JSONObject.NULL)
                .put("globalEnabled", globalEnabled)
                .put("allowlisted", JSONArray(allowlistedHosts.toList()))
        )
    }

    fun isYoutubeHost(host: String?): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "adblock.isYoutubeHost",
            JSONObject().put("host", host ?: JSONObject.NULL)
        )
    }

    /**
     * True only for Google's sign-in endpoints: `accounts.google.<tld>`
     * (including `accounts.google.co.uk`) and `apis.google.com`. Lookalikes
     * such as `accounts.google.com.evil.com` are deliberately excluded.
     */
    fun isGoogleSignInHost(host: String?): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "adblock.isGoogleSignInHost",
            JSONObject().put("host", host ?: JSONObject.NULL)
        )
    }

    fun extractYoutubeShortsVideoId(rawUrl: String?): String? {
        if (!RustCore.available) return null
        return RustCore.callNullableString(
            "adblock.extractYoutubeShortsVideoId",
            JSONObject().put("url", rawUrl ?: JSONObject.NULL),
            "result"
        )
    }

    fun isYoutubeShortsFeedUrl(rawUrl: String?): Boolean {
        if (!RustCore.available) return false
        return RustCore.callBool(
            "adblock.isYoutubeShortsFeedUrl",
            JSONObject().put("url", rawUrl ?: JSONObject.NULL)
        )
    }

    fun estimateBytesSaved(resourceType: String?): Long {
        if (!RustCore.available) return 20_000L
        return RustCore.callLong(
            "adblock.estimateBytesSaved",
            JSONObject().put("resourceType", resourceType ?: JSONObject.NULL)
        )
    }

    fun estimateTimeSavedMs(resourceType: String?): Long {
        if (!RustCore.available) return 45L
        return RustCore.callLong(
            "adblock.estimateTimeSavedMs",
            JSONObject().put("resourceType", resourceType ?: JSONObject.NULL)
        )
    }

    fun formatDataSaved(bytes: Long): String {
        if (!RustCore.available) return "$bytes B"
        return RustCore.callString(
            "adblock.formatDataSaved",
            JSONObject().put("bytes", bytes),
            "result"
        )
    }

    fun formatTimeSaved(ms: Long): String {
        if (!RustCore.available) return "0 sec"
        return RustCore.callString(
            "adblock.formatTimeSaved",
            JSONObject().put("ms", ms),
            "result"
        )
    }

    /**
     * Reduces a multi-locale Accept-Language header to a single primary
     * language (Brave "Prevent fingerprinting via language settings").
     */
    fun buildReducedAcceptLanguage(rawHeaderOrTag: String?, strictEnglishOnly: Boolean = false): String {
        if (!RustCore.available) return "en-US,en;q=0.9"
        return RustCore.callString(
            "adblock.buildReducedAcceptLanguage",
            JSONObject()
                .put("raw", rawHeaderOrTag ?: JSONObject.NULL)
                .put("strictEnglishOnly", strictEnglishOnly),
            "result"
        )
    }

    /**
     * Produces a valid Gecko `intl.accept_languages` preference value
     * (comma-separated BCP-47 tags WITHOUT `;q=` weights).
     */
    fun buildIntlAcceptLanguagesPref(rawHeaderOrTag: String?, strictEnglishOnly: Boolean = false): String {
        if (!RustCore.available) return "en-US, en"
        return RustCore.callString(
            "adblock.buildIntlAcceptLanguagesPref",
            JSONObject()
                .put("raw", rawHeaderOrTag ?: JSONObject.NULL)
                .put("strictEnglishOnly", strictEnglishOnly),
            "result"
        )
    }
}

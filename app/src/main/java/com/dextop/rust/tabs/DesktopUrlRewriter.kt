package com.dextop.rust.tabs

import com.dextop.rust.RustCore
import org.json.JSONObject

/**
 * Rewrites known mobile-only hosts and query flags (e.g. m.youtube.com,
 * m.facebook.com, id.m.wikipedia.org, m.detik.com, ?m=1) to their canonical
 * desktop URLs when Desktop Mode is ON.
 *
 * Implementation lives in Rust (`dextop-core::url_rewriter`); this object
 * is the Kotlin-facing facade kept so existing call sites are unchanged.
 */
object DesktopUrlRewriter {

    fun rewriteToDesktopIfNeeded(rawUrl: String): String {
        if (!RustCore.available) return rawUrl
        return RustCore.callString(
            "url.rewriteDesktop",
            JSONObject().put("url", rawUrl),
            "url"
        )
    }
}

package com.dextop.rust.tabs

import android.graphics.Bitmap
import org.mozilla.geckoview.GeckoSession
import java.util.UUID

data class ClosedTabRecord(
    val url: String,
    val title: String,
    val isPrivate: Boolean,
    val isDesktopMode: Boolean
)

data class BrowserTab(
    val id: String = UUID.randomUUID().toString(),
    val session: GeckoSession,
    val isPrivate: Boolean = false,
    val isDesktopMode: Boolean = true,
    val hasManualDesktopOverride: Boolean = false,
    val isPinned: Boolean = false,
    val title: String = if (isPrivate) "Private Tab" else "New Tab",
    val url: String = "",
    val favicon: Bitmap? = null,
    val isLoading: Boolean = false,
    val progress: Int = 0,
    val canGoBack: Boolean = false,
    val canGoForward: Boolean = false,
    val isSecure: Boolean = false,
    val securityHost: String = "",
    val securityOrigin: String = "",
    val securityMode: Int = 0,
    val nativeBlockedCount: Int = 0,
    val isHibernated: Boolean = false,
    val hasCrashed: Boolean = false,
    val crashCount: Int = 0,
    val lastCrashAtMs: Long = 0L,
    val lastActiveAtMs: Long = 0L,
    val isMediaPlaying: Boolean = false,
    val mediaTitle: String = "",
    val isMuted: Boolean = false,
    val groupId: String? = null,
    val openerTabId: String? = null,
    val sessionState: GeckoSession.SessionState? = null
)

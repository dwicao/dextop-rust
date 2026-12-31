package com.dextop.rust.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Lightweight visual style presets applied live via BrowserActivity.applyLiveThemeColors().
 * Avoids continuous RenderEffect blur shaders over GeckoView's SurfaceView.
 */
enum class ThemeStylePreset(val label: String) {
    CLASSIC("Classic"),
    OLED_BLACK("OLED Pure Black"),
    SOFT_GLASSY("Soft Glassy");

    companion object {
        fun fromStored(raw: String?): ThemeStylePreset =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: CLASSIC
    }
}

enum class SwipeGestureAction(val label: String) {
    DISABLED("Disabled"),
    TAB_HUB("Open Tab Hub"),
    COMMAND_PALETTE("Command Palette"),
    RELOAD("Reload Page"),
    FOCUS_OMNIBOX("Focus Address Bar");

    companion object {
        fun fromStored(raw: String?, fallback: SwipeGestureAction): SwipeGestureAction =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: fallback
    }
}

enum class BoostTintPreset(val label: String) {
    DEFAULT("Default"),
    SEPIA("Sepia"),
    HIGH_CONTRAST("High Contrast"),
    OLED("OLED Black");

    companion object {
        fun fromStored(raw: String?): BoostTintPreset =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: DEFAULT
    }
}

data class SiteBoostConfig(
    val fontZoomPct: Int = 100,
    val tintPreset: BoostTintPreset = BoostTintPreset.DEFAULT,
    val hideBanners: Boolean = false,
    val customCss: String = ""
) {
    val isDefault: Boolean
        get() = fontZoomPct == 100 &&
            tintPreset == BoostTintPreset.DEFAULT &&
            !hideBanners &&
            customCss.isBlank()

    fun normalized(): SiteBoostConfig = copy(
        fontZoomPct = fontZoomPct.coerceIn(75, 150),
        customCss = customCss.take(MAX_CUSTOM_CSS_LEN)
    )

    fun toJson(): JSONObject = JSONObject()
        .put("fontZoomPct", fontZoomPct.coerceIn(75, 150))
        .put("tintPreset", tintPreset.name)
        .put("hideBanners", hideBanners)
        .put("customCss", customCss.take(MAX_CUSTOM_CSS_LEN))

    companion object {
        const val MAX_CUSTOM_CSS_LEN = 8192

        fun fromJson(obj: JSONObject?): SiteBoostConfig {
            if (obj == null) return SiteBoostConfig()
            return SiteBoostConfig(
                fontZoomPct = obj.optInt("fontZoomPct", 100).coerceIn(75, 150),
                tintPreset = BoostTintPreset.fromStored(obj.optString("tintPreset", "DEFAULT")),
                hideBanners = obj.optBoolean("hideBanners", false),
                customCss = obj.optString("customCss", "").take(MAX_CUSTOM_CSS_LEN)
            )
        }
    }
}

data class QuickNote(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val url: String = "",
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("text", text)
        .put("url", url)
        .put("createdAtMs", createdAtMs)

    companion object {
        fun fromJson(obj: JSONObject?): QuickNote? {
            if (obj == null) return null
            val text = obj.optString("text", "").trim()
            if (text.isEmpty()) return null
            return QuickNote(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                text = text,
                url = obj.optString("url", ""),
                createdAtMs = obj.optLong("createdAtMs", 0L)
            )
        }
    }
}

data class CollectionItem(
    val id: String = UUID.randomUUID().toString(),
    val title: String,
    val url: String,
    val note: String = ""
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("url", url)
        .put("note", note)

    companion object {
        fun fromJson(obj: JSONObject?): CollectionItem? {
            if (obj == null) return null
            val url = obj.optString("url", "").trim()
            if (url.isEmpty()) return null
            return CollectionItem(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                title = obj.optString("title", "").ifBlank { url },
                url = url,
                note = obj.optString("note", "")
            )
        }
    }
}

data class ResearchCollection(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val items: List<CollectionItem> = emptyList()
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("items", JSONArray().apply { items.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(obj: JSONObject?): ResearchCollection? {
            if (obj == null) return null
            val name = obj.optString("name", "").trim()
            if (name.isEmpty()) return null
            val itemsArr = obj.optJSONArray("items")
            val parsed = buildList {
                if (itemsArr != null) {
                    for (i in 0 until itemsArr.length()) {
                        CollectionItem.fromJson(itemsArr.optJSONObject(i))?.let(::add)
                    }
                }
            }
            return ResearchCollection(
                id = obj.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = name,
                items = parsed
            )
        }
    }
}

/**
 * Persisted toggle set for optional quick-action toolbar buttons.
 * Defaults match v1.24.10 exactly.
 */
object ToolbarSlots {
    val DEFAULT_DEX_SLOTS = setOf("sidebar", "dark_mode", "desktop", "extensions", "downloads")
    val DEFAULT_MOBILE_SLOTS = setOf("home", "share", "new_tab")

    val ALL_DEX_OPTIONS = listOf(
        "sidebar" to "Sidebar Tabs toggle",
        "dark_mode" to "Smart Dark Mode toggle",
        "desktop" to "Desktop / Mobile site toggle",
        "extensions" to "Extensions",
        "downloads" to "Downloads",
        "command_palette" to "Command Palette",
        "fire" to "Fire Burn button",
        "split_view" to "Split View toggle"
    )

    val ALL_MOBILE_OPTIONS = listOf(
        "home" to "Home button",
        "share" to "Share button",
        "new_tab" to "New Tab (+) button"
    )
}

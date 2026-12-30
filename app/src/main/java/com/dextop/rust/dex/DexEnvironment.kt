package com.dextop.rust.dex

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.InputDevice
import com.dextop.rust.RustCore
import org.json.JSONObject

enum class DesktopModePreference {
    AUTO_DEX,
    ALWAYS_DESKTOP,
    MOBILE
}

data class DexState(
    val isSamsungDex: Boolean,
    val isDeskUiMode: Boolean,
    val hasExternalDisplay: Boolean,
    val hasHardwareKeyboardOrMouse: Boolean,
    val isWideViewport: Boolean,
    val effectiveDesktopLayout: Boolean,
    val effectiveDesktopUserAgent: Boolean
)

/**
 * Detects Samsung DeX and desktop-class environments (external monitor, freeform/wide screen,
 * hardware mouse/keyboard) without requiring proprietary Samsung SDK AARs.
 */
object DexEnvironment {

    internal const val WIDE_VIEWPORT_DP = 600
    private const val SEM_DESKTOP_MODE_ENABLED_VALUE = 1

    /**
     * Pure DeX/desktop-environment decision. Implementation in Rust core
     * (`dextop-core::dex::compute_dex_state`); [inspect] below stays in
     * Kotlin because it queries Android services.
     */
    internal fun computeState(
        samsungDex: Boolean,
        deskUiMode: Boolean,
        hasExternalDisplay: Boolean,
        hasHardwareInput: Boolean,
        inDesktopWindow: Boolean,
        screenWidthDp: Int,
        preference: DesktopModePreference
    ): DexState {
        if (!RustCore.available) {
            val forced = preference == DesktopModePreference.ALWAYS_DESKTOP
            return DexState(
                isSamsungDex = samsungDex,
                isDeskUiMode = deskUiMode || inDesktopWindow,
                hasExternalDisplay = hasExternalDisplay,
                hasHardwareKeyboardOrMouse = hasHardwareInput,
                isWideViewport = screenWidthDp >= WIDE_VIEWPORT_DP,
                effectiveDesktopLayout = forced,
                effectiveDesktopUserAgent = forced
            )
        }
        val state = RustCore.callOrNull(
            "dex.computeState",
            JSONObject()
                .put("samsungDex", samsungDex)
                .put("deskUiMode", deskUiMode)
                .put("hasExternalDisplay", hasExternalDisplay)
                .put("hasHardwareInput", hasHardwareInput)
                .put("inDesktopWindow", inDesktopWindow)
                .put("screenWidthDp", screenWidthDp)
                .put("preference", preference.name)
        )?.optJSONObject("state") ?: return DexState(
            isSamsungDex = samsungDex,
            isDeskUiMode = deskUiMode || inDesktopWindow,
            hasExternalDisplay = hasExternalDisplay,
            hasHardwareKeyboardOrMouse = hasHardwareInput,
            isWideViewport = screenWidthDp >= WIDE_VIEWPORT_DP,
            effectiveDesktopLayout = preference == DesktopModePreference.ALWAYS_DESKTOP ||
                (preference == DesktopModePreference.AUTO_DEX && (samsungDex || deskUiMode || inDesktopWindow)),
            effectiveDesktopUserAgent = preference == DesktopModePreference.ALWAYS_DESKTOP ||
                (preference == DesktopModePreference.AUTO_DEX && (samsungDex || deskUiMode || inDesktopWindow))
        )
        return DexState(
            isSamsungDex = state.optBoolean("isSamsungDex"),
            isDeskUiMode = state.optBoolean("isDeskUiMode"),
            hasExternalDisplay = state.optBoolean("hasExternalDisplay"),
            hasHardwareKeyboardOrMouse = state.optBoolean("hasHardwareKeyboardOrMouse"),
            isWideViewport = state.optBoolean("isWideViewport"),
            effectiveDesktopLayout = state.optBoolean("effectiveDesktopLayout"),
            effectiveDesktopUserAgent = state.optBoolean("effectiveDesktopUserAgent")
        )
    }

    /**
     * Bottom-anchored omnibox decision (backed by Rust `dextop-core::dex`).
     * The manual Bottom Navigation toggle wins over the automatic
     * portrait+compact rule, but never over fullscreen/PiP (hideAllChrome)
     * or DeX caption-bar windows.
     */
    internal fun shouldUseBottomOmnibox(
        forced: Boolean,
        hideAllChrome: Boolean,
        isInCaptionBarMode: Boolean,
        effectiveDesktopLayout: Boolean,
        isPortrait: Boolean,
    ): Boolean {
        if (RustCore.available) {
            val res = RustCore.callOrNull(
                "dex.shouldUseBottomOmnibox",
                JSONObject()
                    .put("forced", forced)
                    .put("hideAllChrome", hideAllChrome)
                    .put("isInCaptionBarMode", isInCaptionBarMode)
                    .put("effectiveDesktopLayout", effectiveDesktopLayout)
                    .put("isPortrait", isPortrait)
            )
            if (res != null) return res.optBoolean("result")
        }
        if (hideAllChrome || isInCaptionBarMode) return false
        return forced || (!effectiveDesktopLayout && isPortrait)
    }

    fun inspect(
        context: Context,
        config: Configuration = context.resources.configuration,
        preference: DesktopModePreference = DesktopModePreference.ALWAYS_DESKTOP,
        inDesktopWindow: Boolean = false
    ): DexState {
        val samsungDex = isSamsungDesktopModeEnabled(config)
        val uiModeManager = context.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val deskUiMode =
            (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_DESK ||
                uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_DESK

        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val hasExternalDisplay = runCatching {
            displayManager?.displays?.any { display ->
                display.displayId != Display.DEFAULT_DISPLAY &&
                    display.state != Display.STATE_OFF &&
                    (display.flags and Display.FLAG_PRIVATE) == 0
            } == true
        }.getOrDefault(false)

        val hasHardwareInput = hasMouseOrKeyboardAttached()
        return computeState(
            samsungDex = samsungDex,
            deskUiMode = deskUiMode,
            hasExternalDisplay = hasExternalDisplay,
            hasHardwareInput = hasHardwareInput,
            inDesktopWindow = inDesktopWindow,
            screenWidthDp = config.screenWidthDp,
            preference = preference
        )
    }

    private fun isSamsungDesktopModeEnabled(config: Configuration): Boolean {
        return runCatching {
            val field = config.javaClass.getField("semDesktopModeEnabled")
            val enabledVal = runCatching {
                config.javaClass.getField("SEM_DESKTOP_MODE_ENABLED").getInt(null)
            }.getOrDefault(SEM_DESKTOP_MODE_ENABLED_VALUE)
            field.getInt(config) == enabledVal
        }.getOrDefault(false)
    }

    private fun hasMouseOrKeyboardAttached(): Boolean {
        return runCatching {
            InputDevice.getDeviceIds().any { id ->
                val device = InputDevice.getDevice(id) ?: return@any false
                if (device.isVirtual) return@any false
                val sources = device.sources
                val hasMouse = (sources and InputDevice.SOURCE_MOUSE) == InputDevice.SOURCE_MOUSE
                val hasTrackpad = (sources and InputDevice.SOURCE_TOUCHPAD) == InputDevice.SOURCE_TOUCHPAD
                val hasAlphaKeyboard =
                    (sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD &&
                        device.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                hasMouse || hasTrackpad || hasAlphaKeyboard
            }
        }.getOrDefault(false)
    }
}

// SPDX-FileCopyrightText: Copyright 2026 Eden Emulator Project
// SPDX-License-Identifier: GPL-3.0-or-later

package org.yuzu.yuzu_emu.xr

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import org.json.JSONObject
import org.yuzu.yuzu_emu.YuzuApplication
import org.yuzu.yuzu_emu.utils.Log

data class StereoPreset(
    val separation: Float = 0.03f,
    val convergence: Float = 1.0f,
    val hudPopout: Float = 0.0f,
    val autoConvergence: Boolean = false,
    val depthInverted: Boolean = false,
    val isBuiltInProfile: Boolean = false
)

object XrPreferences {
    private const val PREF_XR_SPATIAL_MODE = "XrSpatialMode"
    private const val PREF_XR_LAYOUT_PRESET = "XrLayoutPreset"
    private const val PREF_XR_PASSTHROUGH_MODE = "XrPassthroughMode"
    private const val PREF_XR_HAS_CUSTOM_SCREEN = "XrHasCustomScreenLayout"
    private const val PREF_XR_HAS_CUSTOM_DOCK = "XrHasCustomDockLayout"
    private const val PREF_XR_DEFAULTS_APPLIED = "XrInitialDefaultsApplied"

    private const val PREF_XR_STEREO_ENABLED = "XrStereo3dEnabled"
    private const val PREF_XR_STEREO_SEPARATION = "XrStereoSeparation"
    private const val PREF_XR_STEREO_CONVERGENCE = "XrStereoConvergence"
    private const val PREF_XR_STEREO_HUD_POPOUT = "XrStereoHudPopout"
    private const val PREF_XR_STEREO_SWAP_EYES = "XrStereoSwapEyes"

    const val PREF_SCREEN_POSE = "XrScreenPose"
    const val PREF_DOCK_POSE = "XrDockPose"

    const val LAYOUT_THEATER = 0
    const val LAYOUT_CINEMA = 1
    const val LAYOUT_COMPACT = 2

    const val PASSTHROUGH_FULL = 0
    const val PASSTHROUGH_DIM = 1
    const val PASSTHROUGH_DARK = 2

    private val prefs: SharedPreferences
        get() = PreferenceManager.getDefaultSharedPreferences(YuzuApplication.appContext)

    @Volatile
    private var cachedBuiltInPresets: Map<String, StereoPreset>? = null

    var xrSpatialMode: Boolean
        get() = prefs.getBoolean(PREF_XR_SPATIAL_MODE, true)
        set(value) {
            prefs.edit().putBoolean(PREF_XR_SPATIAL_MODE, value).apply()
        }

    var xrLayoutPreset: Int
        get() = prefs.getInt(PREF_XR_LAYOUT_PRESET, LAYOUT_THEATER)
        set(value) {
            prefs.edit().putInt(PREF_XR_LAYOUT_PRESET, value).apply()
        }

    var xrPassthroughMode: Int
        get() = prefs.getInt(PREF_XR_PASSTHROUGH_MODE, PASSTHROUGH_FULL)
        set(value) {
            prefs.edit().putInt(PREF_XR_PASSTHROUGH_MODE, value).apply()
        }

    var xrHasCustomScreenLayout: Boolean
        get() = prefs.getBoolean(PREF_XR_HAS_CUSTOM_SCREEN, false)
        set(value) {
            prefs.edit().putBoolean(PREF_XR_HAS_CUSTOM_SCREEN, value).apply()
        }

    var xrHasCustomDockLayout: Boolean
        get() = prefs.getBoolean(PREF_XR_HAS_CUSTOM_DOCK, false)
        set(value) {
            prefs.edit().putBoolean(PREF_XR_HAS_CUSTOM_DOCK, value).apply()
        }

    var xrInitialDefaultsApplied: Boolean
        get() = prefs.getBoolean(PREF_XR_DEFAULTS_APPLIED, false)
        set(value) {
            prefs.edit().putBoolean(PREF_XR_DEFAULTS_APPLIED, value).apply()
        }

    var xrStereoEnabled: Boolean
        get() = prefs.getBoolean(PREF_XR_STEREO_ENABLED, false)
        set(value) {
            prefs.edit().putBoolean(PREF_XR_STEREO_ENABLED, value).apply()
        }

    var xrStereoSeparation: Float
        get() = prefs.getFloat(PREF_XR_STEREO_SEPARATION, 0.03f)
        set(value) {
            prefs.edit().putFloat(PREF_XR_STEREO_SEPARATION, value).apply()
        }

    var xrStereoConvergence: Float
        get() = prefs.getFloat(PREF_XR_STEREO_CONVERGENCE, 1.0f)
        set(value) {
            prefs.edit().putFloat(PREF_XR_STEREO_CONVERGENCE, value).apply()
        }

    var xrStereoHudPopout: Float
        get() = prefs.getFloat(PREF_XR_STEREO_HUD_POPOUT, 0.0f)
        set(value) {
            prefs.edit().putFloat(PREF_XR_STEREO_HUD_POPOUT, value).apply()
        }

    var xrStereoSwapEyes: Boolean
        get() = prefs.getBoolean(PREF_XR_STEREO_SWAP_EYES, false)
        set(value) {
            prefs.edit().putBoolean(PREF_XR_STEREO_SWAP_EYES, value).apply()
        }

    fun saveXrPose(
        prefix: String,
        tx: Float,
        ty: Float,
        tz: Float,
        rx: Float,
        ry: Float,
        rz: Float,
        rw: Float,
        width: Float
    ) {
        prefs.edit()
            .putFloat("${prefix}_tx", tx)
            .putFloat("${prefix}_ty", ty)
            .putFloat("${prefix}_tz", tz)
            .putFloat("${prefix}_rx", rx)
            .putFloat("${prefix}_ry", ry)
            .putFloat("${prefix}_rz", rz)
            .putFloat("${prefix}_rw", rw)
            .putFloat("${prefix}_w", width)
            .apply()
    }

    fun loadXrPose(prefix: String): FloatArray? {
        if (!prefs.contains("${prefix}_w")) return null
        return floatArrayOf(
            prefs.getFloat("${prefix}_tx", 0f),
            prefs.getFloat("${prefix}_ty", 0f),
            prefs.getFloat("${prefix}_tz", 0f),
            prefs.getFloat("${prefix}_rx", 0f),
            prefs.getFloat("${prefix}_ry", 0f),
            prefs.getFloat("${prefix}_rz", 0f),
            prefs.getFloat("${prefix}_rw", 1f),
            prefs.getFloat("${prefix}_w", 0f)
        )
    }

    fun clearXrCustomLayouts() {
        prefs.edit()
            .putBoolean(PREF_XR_HAS_CUSTOM_SCREEN, false)
            .putBoolean(PREF_XR_HAS_CUSTOM_DOCK, false)
            .apply()
    }

    fun getGameStereoEnabled(titleIdHex: String): Boolean? {
        val key = "XrGameStereoEnabled_${titleIdHex.uppercase()}"
        return if (prefs.contains(key)) prefs.getBoolean(key, false) else null
    }

    fun setGameStereoEnabled(titleIdHex: String, enabled: Boolean) {
        prefs.edit().putBoolean("XrGameStereoEnabled_${titleIdHex.uppercase()}", enabled).apply()
    }

    fun getGameStereoSeparation(titleIdHex: String): Float? {
        val key = "XrGameStereoSep_${titleIdHex.uppercase()}"
        return if (prefs.contains(key)) prefs.getFloat(key, 0.03f) else null
    }

    fun setGameStereoSeparation(titleIdHex: String, separation: Float) {
        prefs.edit().putFloat("XrGameStereoSep_${titleIdHex.uppercase()}", separation).apply()
    }

    fun getGameStereoConvergence(titleIdHex: String): Float? {
        val key = "XrGameStereoConv_${titleIdHex.uppercase()}"
        return if (prefs.contains(key)) prefs.getFloat(key, 1.0f) else null
    }

    fun setGameStereoConvergence(titleIdHex: String, convergence: Float) {
        prefs.edit().putFloat("XrGameStereoConv_${titleIdHex.uppercase()}", convergence).apply()
    }

    fun clearGameStereoOverride(titleIdHex: String) {
        val id = titleIdHex.uppercase()
        prefs.edit()
            .remove("XrGameStereoSep_$id")
            .remove("XrGameStereoConv_$id")
            .apply()
    }

    fun getBuiltInStereoPreset(context: Context, titleIdHex: String): StereoPreset? {
        val map = loadBuiltInPresets(context)
        return map[titleIdHex.uppercase()]
    }

    private fun loadBuiltInPresets(context: Context): Map<String, StereoPreset> {
        cachedBuiltInPresets?.let { return it }
        val loaded = mutableMapOf<String, StereoPreset>()
        runCatching {
            val jsonText = context.assets.open("xr_stereo_presets.json")
                .bufferedReader()
                .use { it.readText() }
            val root = JSONObject(jsonText)
            val keys = root.keys()
            while (keys.hasNext()) {
                val tid = keys.next().uppercase()
                val obj = root.optJSONObject(tid) ?: continue
                loaded[tid] = StereoPreset(
                    separation = obj.optDouble("separation", 0.03).toFloat(),
                    convergence = obj.optDouble("convergence", 1.0).toFloat(),
                    hudPopout = obj.optDouble("hud_popout", 0.0).toFloat(),
                    autoConvergence = obj.optBoolean("auto_convergence", false),
                    depthInverted = obj.optBoolean("depth_inverted", false),
                    isBuiltInProfile = true
                )
            }
            Log.info("[XrPreferences] Loaded ${loaded.size} built-in Eden-Stereo game profiles")
        }.onFailure {
            Log.warning("[XrPreferences] Failed to load built-in stereo presets: ${it.message}")
        }
        cachedBuiltInPresets = loaded
        return loaded
    }
}

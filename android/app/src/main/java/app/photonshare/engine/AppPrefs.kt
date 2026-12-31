package app.photonshare.engine

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate
import app.photonshare.protocol.OpticalPreset

object AppPrefs {
    private const val PREFS = "photonshare_prefs"
    private const val PRESET_SCHEMA_VERSION = 4

    private fun ensurePresetSchema(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt("preset_schema_v", 0) >= PRESET_SCHEMA_VERSION) return
        val raw = prefs.getString("preset", "BALANCED")
        val preset = OpticalPreset.entries.firstOrNull { it.name == raw } ?: OpticalPreset.BALANCED
        prefs.edit()
            .putInt("preset_schema_v", PRESET_SCHEMA_VERSION)
            .putString("preset", preset.name)
            .putInt("opt_fps", preset.fps)
            .putInt("opt_payload", preset.payloadBytes)
            .putString("opt_ecc", preset.ecc)
            .putInt("opt_grid", preset.gridCount)
            .apply()
    }

    fun getThemeMode(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("theme", "dark") ?: "dark"

    fun setThemeMode(context: Context, mode: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("theme", mode).apply()
        applyTheme(mode)
    }

    fun applyTheme(mode: String) {
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                "system" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                else -> AppCompatDelegate.MODE_NIGHT_YES
            }
        )
    }

    fun getOpticalPreset(context: Context): OpticalPreset {
        ensurePresetSchema(context)
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("preset", "BALANCED")
        return OpticalPreset.entries.firstOrNull { it.name == raw } ?: OpticalPreset.BALANCED
    }

    fun setOpticalPreset(context: Context, preset: OpticalPreset) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt("preset_schema_v", PRESET_SCHEMA_VERSION)
            .putString("preset", preset.name)
            .putInt("opt_fps", preset.fps)
            .putInt("opt_payload", preset.payloadBytes)
            .putString("opt_ecc", preset.ecc)
            .putInt("opt_grid", preset.gridCount)
            .apply()
    }

    fun getOpticalFps(context: Context): Int {
        ensurePresetSchema(context)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("opt_fps", OpticalPreset.BALANCED.fps).coerceIn(4, 30)
    }

    fun setOpticalFps(context: Context, fps: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("opt_fps", fps.coerceIn(4, 30)).apply()
    }

    fun getOpticalPayload(context: Context): Int {
        ensurePresetSchema(context)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("opt_payload", OpticalPreset.BALANCED.payloadBytes).coerceIn(128, app.photonshare.protocol.ProtocolConstants.MAX_OPTICAL_PACKET_BYTES)
    }

    fun setOpticalPayload(context: Context, bytes: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("opt_payload", bytes.coerceIn(128, app.photonshare.protocol.ProtocolConstants.MAX_OPTICAL_PACKET_BYTES)).apply()
    }

    fun getOpticalEcc(context: Context): String {
        ensurePresetSchema(context)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("opt_ecc", OpticalPreset.BALANCED.ecc) ?: OpticalPreset.BALANCED.ecc
    }

    fun setOpticalEcc(context: Context, ecc: String) {
        val clean = if (ecc in listOf("L", "M", "Q", "H")) ecc else "L"
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("opt_ecc", clean).apply()
    }

    fun getOpticalGrid(context: Context): Int {
        ensurePresetSchema(context)
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("opt_grid", OpticalPreset.BALANCED.gridCount).let { if (it == 2 || it == 4) it else 1 }
    }

    fun setOpticalGrid(context: Context, grid: Int) {
        val clean = if (grid == 2 || grid == 4) grid else 1
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("opt_grid", clean).apply()
    }

    fun getRetentionDays(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("retention_days", 7).coerceIn(1, 30)

    fun setRetentionDays(context: Context, days: Int) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("retention_days", days.coerceIn(1, 30)).apply()
    }

    fun isPowerSaving(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("power_saving", false)

    fun setPowerSaving(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("power_saving", enabled).apply()
    }

    fun isKeepScreenAwake(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("keep_awake", true)

    fun setKeepScreenAwake(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("keep_awake", enabled).apply()
    }

    fun isBleRadarEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("ble_radar_enabled", true)

    fun setBleRadarEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("ble_radar_enabled", enabled).apply()
    }
}

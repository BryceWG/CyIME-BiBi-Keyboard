/* Settings shared by the BiBi integration and CyIME's settings screens. */
package com.kingzcheung.xime.bibi

import android.content.Context
import com.kingzcheung.xime.BuildConfig
import com.kingzcheung.xime.settings.SettingsPreferences

internal object BiBiLinkPreferences {
    val available: Boolean get() = BuildConfig.BUILD_TYPE != "offline"

    private const val VOICE_KEY = "bibi_space_voice"
    const val CLIPBOARD_KEY = "asrkb_clipboard_sync_enabled"

    fun usesBiBiVoice(context: Context): Boolean = available && SettingsPreferences.getPrefsPublic(context).getBoolean(VOICE_KEY, false)

    fun setUsesBiBiVoice(context: Context, enabled: Boolean) {
        SettingsPreferences.getPrefsPublic(context).edit().putBoolean(VOICE_KEY, enabled).apply()
    }
}

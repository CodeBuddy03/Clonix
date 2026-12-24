package dev.cloneforge.app

import android.content.Context
import android.content.SharedPreferences
import androidx.appcompat.app.AppCompatDelegate
import dev.cloneforge.patcher.installer.RootHelper
import java.security.SecureRandom

class PreferencesManager(context: Context) {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)

    var themeMode: Int
        get() = prefs.getInt(KEY_THEME_MODE, AppCompatDelegate.MODE_NIGHT_YES)
        set(value) {
            prefs.edit().putInt(KEY_THEME_MODE, value).apply()
            applyTheme()
        }

    var isAutoHueEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_HUE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_HUE, value).apply()

    var isBadgeIconsEnabled: Boolean
        get() = prefs.getBoolean(KEY_BADGE_ICONS, true)
        set(value) = prefs.edit().putBoolean(KEY_BADGE_ICONS, value).apply()

    var isShizukuInstallEnabled: Boolean
        get() = prefs.getBoolean(KEY_SHIZUKU_INSTALL, dev.cloneforge.patcher.installer.ShizukuInstaller.isShizukuPermissionGranted())
        set(value) = prefs.edit().putBoolean(KEY_SHIZUKU_INSTALL, value).apply()

    var isRootInstallEnabled: Boolean
        get() = prefs.getBoolean(KEY_ROOT_INSTALL, RootHelper.isRootAvailable())
        set(value) = prefs.edit().putBoolean(KEY_ROOT_INSTALL, value).apply()

    /** Proxy for new clones. Empty host or port 0 = direct connection. */
    var proxyHost: String
        get() = prefs.getString(KEY_PROXY_HOST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PROXY_HOST, value.trim()).apply()

    var proxyPort: Int
        get() = prefs.getInt(KEY_PROXY_PORT, 0)
        set(value) = prefs.edit().putInt(KEY_PROXY_PORT, value).apply()

    var proxyUser: String
        get() = prefs.getString(KEY_PROXY_USER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PROXY_USER, value.trim()).apply()

    var proxyPassword: String
        get() = prefs.getString(KEY_PROXY_PASS, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PROXY_PASS, value).apply()

    /** Custom 16-char hex Android ID for new clones. Empty = a different random ID per clone. */
    var customAndroidId: String
        get() = prefs.getString(KEY_CUSTOM_ANDROID_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_CUSTOM_ANDROID_ID, value.trim().lowercase()).apply()

    /** A local, stable CloniX label for this app installation. */
    val deviceUsername: String
        get() {
            val existing = prefs.getString(KEY_DEVICE_USERNAME, null)
            if (!existing.isNullOrBlank() && Regex("@[A-Za-z]+\\d{6}").matches(existing)) return existing
            return rollDeviceUsername()
        }

    fun rollDeviceUsername(): String {
        val name = "@${USER_WORDS[random.nextInt(USER_WORDS.size)]}${random.nextInt(900_000) + 100_000}"
        prefs.edit().putString(KEY_DEVICE_USERNAME, name).apply()
        return name
    }

    /** A persistent avatar selection so each installation keeps its own emblem. */
    var deviceAvatar: Int
        get() {
            if (!prefs.contains(KEY_DEVICE_AVATAR)) {
                val next = random.nextInt(AVATAR_COUNT)
                prefs.edit().putInt(KEY_DEVICE_AVATAR, next).apply()
                return next
            }
            return prefs.getInt(KEY_DEVICE_AVATAR, 0)
        }
        set(value) = prefs.edit().putInt(KEY_DEVICE_AVATAR, value.mod(AVATAR_COUNT)).apply()

    fun applyTheme() {
        AppCompatDelegate.setDefaultNightMode(themeMode)
    }

    companion object {
        private const val PREF_FILE = "clonix_settings"
        private const val KEY_THEME_MODE = "pref_theme_mode"
        private const val KEY_AUTO_HUE = "pref_auto_hue"
        private const val KEY_BADGE_ICONS = "pref_badge_icons"
        private const val KEY_SHIZUKU_INSTALL = "pref_shizuku_install"
        private const val KEY_ROOT_INSTALL = "pref_root_install"
        private const val KEY_PROXY_HOST = "pref_proxy_host"
        private const val KEY_PROXY_PORT = "pref_proxy_port"
        private const val KEY_PROXY_USER = "pref_proxy_user"
        private const val KEY_PROXY_PASS = "pref_proxy_pass"
        private const val KEY_CUSTOM_ANDROID_ID = "pref_custom_android_id"
        private const val KEY_DEVICE_USERNAME = "pref_device_username"
        private const val KEY_DEVICE_AVATAR = "pref_device_avatar"
        private const val AVATAR_COUNT = 4
        private val random = SecureRandom()
        private val USER_WORDS = listOf("Ghost", "Silver", "Nova", "Orbit", "Shadow", "Pixel", "Comet", "Echo", "Frost", "Cobalt", "Neon", "Raven")
    }
}

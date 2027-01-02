package com.pttstock.danmaku.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.pttstock.danmaku.overlay.DanmakuConfig
import com.pttstock.danmaku.overlay.OverlayMode
import com.pttstock.danmaku.overlay.ScrollDirection
import com.pttstock.danmaku.ptt.PttSourceMode

/**
 * Persists non-sensitive UI settings in private SharedPreferences and stores PTT credentials
 * exclusively in Android Keystore-backed [EncryptedSharedPreferences].
 *
 * Security policy: never falls back to plaintext storage if Keystore is unavailable.
 */
class AppPreferences(context: Context) {

    private val appContext = context.applicationContext

    private val settingsPrefs: SharedPreferences =
        appContext.getSharedPreferences(SETTINGS_PREFS_NAME, Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences? by lazy {
        createEncryptedPrefs() ?: run {
            appContext.deleteSharedPreferences(SECURE_PREFS_NAME)
            createEncryptedPrefs()
        }
    }

    private fun createEncryptedPrefs(): SharedPreferences? = try {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            appContext,
            SECURE_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (_: Throwable) {
        null
    }

    var rememberCredentials: Boolean
        get() = settingsPrefs.getBoolean("remember_creds", true)
        set(value) = settingsPrefs.edit().putBoolean("remember_creds", value).apply()

    fun loadUsername(): String = securePrefs?.getString("ptt_user", "").orEmpty()

    fun loadPassword(): String = securePrefs?.getString("ptt_pass", "").orEmpty()

    fun saveCredentials(username: String, password: String) {
        val prefs = securePrefs ?: return
        if (rememberCredentials) {
            prefs.edit()
                .putString("ptt_user", username)
                .putString("ptt_pass", password)
                .apply()
        } else {
            clearCredentials()
        }
    }

    fun clearCredentials() {
        securePrefs?.edit()?.clear()?.apply()
    }

    var lastBoard: String
        get() = settingsPrefs.getString("last_board", "Baseball").orEmpty().ifBlank { "Baseball" }
        set(value) = settingsPrefs.edit().putString("last_board", value).apply()

    var lastKeyword: String
        get() = settingsPrefs.getString("last_keyword", "LIVE").orEmpty()
        set(value) = settingsPrefs.edit().putString("last_keyword", value).apply()

    var lastArticleUrl: String
        get() = settingsPrefs.getString("last_article_url", "").orEmpty()
        set(value) = settingsPrefs.edit().putString("last_article_url", value).apply()

    var lastArticleTitle: String
        get() = settingsPrefs.getString("last_article_title", "").orEmpty()
        set(value) = settingsPrefs.edit().putString("last_article_title", value).apply()

    fun loadFavoriteBoards(): List<String> {
        val raw = settingsPrefs.getString("favorite_boards", null) ?: return DEFAULT_BOARDS
        val parsed = raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return if (parsed.isEmpty()) DEFAULT_BOARDS else parsed
    }

    fun saveFavoriteBoards(boards: List<String>) {
        val cleaned = boards.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        settingsPrefs.edit().putString("favorite_boards", cleaned.joinToString(",")).apply()
    }

    fun loadDanmakuConfig(): DanmakuConfig = DanmakuConfig(
        sourceMode = enumOrDefault(
            settingsPrefs.getString("cfg_source_mode", null),
            PttSourceMode.WEB_NO_LOGIN
        ),
        overlayMode = enumOrDefault(
            settingsPrefs.getString("cfg_overlay_mode", null),
            OverlayMode.SCROLL_DANMAKU
        ),
        scrollDirection = enumOrDefault(
            settingsPrefs.getString("cfg_scroll_dir", null),
            ScrollDirection.RIGHT_TO_LEFT
        ),
        textSizeSp = settingsPrefs.getFloat("cfg_text_size", 17f),
        scrollDurationSec = settingsPrefs.getFloat("cfg_duration", 8.0f),
        messageLifetimeSec = settingsPrefs.getFloat("cfg_msg_lifetime", 12.0f),
        opacity = settingsPrefs.getFloat("cfg_opacity", 0.92f),
        backgroundAlpha = settingsPrefs.getFloat("cfg_bg_alpha", 0.50f),
        areaFraction = settingsPrefs.getFloat("cfg_area", 0.40f),
        sidebarWidthFraction = settingsPrefs.getFloat("cfg_sidebar_width", 0.34f),
        topOffsetDp = settingsPrefs.getFloat("cfg_top_offset", 32f),
        bottomOffsetDp = settingsPrefs.getFloat("cfg_bottom_offset", 16f),
        maxVisibleMessages = settingsPrefs.getInt("cfg_max_visible", 8),
        bottomAreaFraction = settingsPrefs.getFloat("cfg_bottom_area", 0.25f),
        bottomMaxMessages = settingsPrefs.getInt("cfg_bottom_max", 3),
        showAuthor = settingsPrefs.getBoolean("cfg_show_author", true),
        showImages = settingsPrefs.getBoolean("cfg_show_images", true),
        refreshIntervalSec = settingsPrefs.getFloat("cfg_refresh_sec", 2.0f),
        showLatestOnStart = settingsPrefs.getBoolean("cfg_show_latest", true),
        kickDuplicateLogin = settingsPrefs.getBoolean("cfg_kick_dup", false)
    )

    fun saveDanmakuConfig(cfg: DanmakuConfig) {
        settingsPrefs.edit()
            .putString("cfg_source_mode", cfg.sourceMode.name)
            .putString("cfg_overlay_mode", cfg.overlayMode.name)
            .putString("cfg_scroll_dir", cfg.scrollDirection.name)
            .putFloat("cfg_text_size", cfg.textSizeSp)
            .putFloat("cfg_duration", cfg.scrollDurationSec)
            .putFloat("cfg_msg_lifetime", cfg.messageLifetimeSec)
            .putFloat("cfg_opacity", cfg.opacity)
            .putFloat("cfg_bg_alpha", cfg.backgroundAlpha)
            .putFloat("cfg_area", cfg.areaFraction)
            .putFloat("cfg_sidebar_width", cfg.sidebarWidthFraction)
            .putFloat("cfg_top_offset", cfg.topOffsetDp)
            .putFloat("cfg_bottom_offset", cfg.bottomOffsetDp)
            .putInt("cfg_max_visible", cfg.maxVisibleMessages)
            .putFloat("cfg_bottom_area", cfg.bottomAreaFraction)
            .putInt("cfg_bottom_max", cfg.bottomMaxMessages)
            .putBoolean("cfg_show_author", cfg.showAuthor)
            .putBoolean("cfg_show_images", cfg.showImages)
            .putFloat("cfg_refresh_sec", cfg.refreshIntervalSec)
            .putBoolean("cfg_show_latest", cfg.showLatestOnStart)
            .putBoolean("cfg_kick_dup", cfg.kickDuplicateLogin)
            .apply()
    }

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String?, default: T): T {
        if (name.isNullOrBlank()) return default
        return try {
            enumValueOf<T>(name)
        } catch (_: IllegalArgumentException) {
            default
        }
    }

    companion object {
        private const val SETTINGS_PREFS_NAME = "danmaku_settings"
        private const val SECURE_PREFS_NAME = "ptt_credentials_secure"
        val DEFAULT_BOARDS = listOf(
            "Baseball",
            "Gossiping",
            "movie",
            "Kaohsiung",
            "C_Chat",
            "Stock",
            "NBA",
            "LoL"
        )
    }
}

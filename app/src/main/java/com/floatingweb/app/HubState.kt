package com.floatingweb.app

import android.content.Context
import android.content.Intent
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

data class ShortcutItem(
    val title: String,
    val url: String,
    val desktopMode: Boolean = false,
    val custom: Boolean = false
)

data class InstalledApp(
    val label: String,
    val packageName: String,
    val activityName: String,
    val icon: Drawable?
)

data class WindowSummary(
    val id: Int,
    val title: String,
    val url: String,
    val desktopMode: Boolean,
    val zoomPercent: Int,
    val isMinimized: Boolean,
    val isFullscreen: Boolean
)

object HubBridge {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: ((List<WindowSummary>) -> Unit)? = null

    @Volatile
    var activeWindows: List<WindowSummary> = emptyList()
        private set

    fun setListener(callback: ((List<WindowSummary>) -> Unit)?) {
        listener = callback
        callback?.let { cb ->
            mainHandler.post { cb(activeWindows) }
        }
    }

    fun publishWindows(windows: List<WindowSummary>) {
        activeWindows = windows
        val cb = listener ?: return
        mainHandler.post { cb(windows) }
    }
}

object AppCatalog {
    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var cachedApps: List<InstalledApp>? = null

    fun getCachedApps(): List<InstalledApp> = cachedApps.orEmpty()

    fun loadAppsAsync(
        context: Context,
        forceRefresh: Boolean = false,
        onLoaded: (List<InstalledApp>) -> Unit
    ) {
        val current = cachedApps
        if (!forceRefresh && current != null) {
            mainHandler.post { onLoaded(current) }
            return
        }

        val appContext = context.applicationContext
        executor.execute {
            val pm = appContext.packageManager
            val queryIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val resolveInfos = pm.queryIntentActivities(queryIntent, 0)
            val seen = HashSet<String>()
            val result = ArrayList<InstalledApp>(resolveInfos.size)

            for (info in resolveInfos) {
                val ai = info.activityInfo ?: continue
                if (ai.packageName == appContext.packageName) continue
                val key = "${ai.packageName}/${ai.name}"
                if (!seen.add(key)) continue
                val label = info.loadLabel(pm)?.toString()?.trim().orEmpty()
                    .ifEmpty { ai.packageName }
                val icon = try {
                    info.loadIcon(pm)
                } catch (_: Exception) {
                    null
                }
                result.add(InstalledApp(label, ai.packageName, ai.name, icon))
            }

            result.sortWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
            cachedApps = result
            mainHandler.post { onLoaded(result) }
        }
    }
}

object HubPrefs {
    private const val PREFS_NAME = "floating_web_hub_prefs"
    private const val KEY_CUSTOM_SHORTCUTS = "custom_shortcuts"
    private const val KEY_DEFAULT_DESKTOP = "default_desktop"
    private const val KEY_DEFAULT_ZOOM = "default_zoom"
    private const val KEY_BUBBLE_SIZE_DP = "bubble_size_dp"
    private const val KEY_ANIMATIONS_ENABLED = "animations_enabled"
    private const val KEY_MINIMIZE_TASKBAR_ONLY = "minimize_taskbar_only"
    private const val KEY_DARK_WEBSITES = "dark_websites_enabled"
    private const val KEY_AD_BLOCKER = "ad_blocker_enabled"

    const val MIN_BUBBLE_DP = 24
    const val MAX_BUBBLE_DP = 56
    const val DEFAULT_BUBBLE_DP = 32

    val ZOOM_STEPS = intArrayOf(40, 55, 70, 85, 100, 115, 130, 150)

    val DEFAULT_SHORTCUTS = listOf(
        ShortcutItem("Insta", "https://www.instagram.com", desktopMode = false),
        ShortcutItem("WA", "https://web.whatsapp.com", desktopMode = true),
        ShortcutItem("Discord", "https://discord.com/app", desktopMode = false),
        ShortcutItem("Web", "https://duckduckgo.com", desktopMode = false)
    )

    fun resolveUrlInput(rawInput: String): String {
        val raw = rawInput.trim()
        return when {
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) -> raw

            !raw.contains(' ') && (raw.contains('.') || raw.startsWith("localhost")) -> {
                val scheme = if (raw.startsWith("localhost")) "http://" else "https://"
                "$scheme$raw"
            }

            else -> "https://duckduckgo.com/?q=${Uri.encode(raw)}"
        }
    }

    fun deriveTitleFromUrl(url: String): String {
        if (url.isBlank() || url == "about:blank") return "Web"
        val host = Uri.parse(url).host?.removePrefix("www.")?.trim()
        return if (!host.isNullOrBlank()) host else "Web"
    }

    fun stepZoom(current: Int, delta: Int): Int {
        val idx = ZOOM_STEPS.indexOfFirst { it >= current }.let { if (it == -1) ZOOM_STEPS.lastIndex else it }
        val nextIdx = (idx + delta).coerceIn(0, ZOOM_STEPS.lastIndex)
        return ZOOM_STEPS[nextIdx]
    }

    fun getDefaultDesktop(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DEFAULT_DESKTOP, false)

    fun setDefaultDesktop(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DEFAULT_DESKTOP, enabled)
            .apply()
    }

    fun getDefaultZoom(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_DEFAULT_ZOOM, 100)
            .coerceIn(ZOOM_STEPS.first(), ZOOM_STEPS.last())

    fun setDefaultZoom(context: Context, zoomPercent: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_DEFAULT_ZOOM, zoomPercent)
            .apply()
    }

    fun getBubbleSizeDp(context: Context): Int =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getInt(KEY_BUBBLE_SIZE_DP, DEFAULT_BUBBLE_DP)
            .coerceIn(MIN_BUBBLE_DP, MAX_BUBBLE_DP)

    fun setBubbleSizeDp(context: Context, sizeDp: Int) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BUBBLE_SIZE_DP, sizeDp.coerceIn(MIN_BUBBLE_DP, MAX_BUBBLE_DP))
            .apply()
    }

    fun getAnimationsEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_ANIMATIONS_ENABLED, true)

    fun setAnimationsEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ANIMATIONS_ENABLED, enabled)
            .apply()
    }

    fun getMinimizeToTaskbarOnly(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MINIMIZE_TASKBAR_ONLY, false)

    fun setMinimizeToTaskbarOnly(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MINIMIZE_TASKBAR_ONLY, enabled)
            .apply()
    }

    fun getDarkWebsitesEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_DARK_WEBSITES, true)

    fun setDarkWebsitesEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DARK_WEBSITES, enabled)
            .apply()
    }

    fun getAdBlockerEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AD_BLOCKER, true)

    fun setAdBlockerEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AD_BLOCKER, enabled)
            .apply()
    }

    fun loadAllShortcuts(context: Context): List<ShortcutItem> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_CUSTOM_SHORTCUTS, null)
            ?: return DEFAULT_SHORTCUTS

        val result = ArrayList<ShortcutItem>(DEFAULT_SHORTCUTS)
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("title")
                val url = obj.optString("url")
                val desktop = obj.optBoolean("desktop", false)
                if (title.isNotBlank() && url.isNotBlank()) {
                    result.add(ShortcutItem(title, url, desktopMode = desktop, custom = true))
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    fun addCustomShortcut(context: Context, item: ShortcutItem) {
        val current = loadAllShortcuts(context).filter { it.custom }.toMutableList()
        current.removeAll { it.url == item.url }
        current.add(item.copy(custom = true))
        saveCustomShortcuts(context, current)
    }

    fun removeCustomShortcut(context: Context, url: String) {
        val current = loadAllShortcuts(context).filter { it.custom && it.url != url }
        saveCustomShortcuts(context, current)
    }

    private fun saveCustomShortcuts(context: Context, items: List<ShortcutItem>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("title", item.title)
                    put("url", item.url)
                    put("desktop", item.desktopMode)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_SHORTCUTS, arr.toString())
            .apply()
    }
}

package dev.cinder.browser

import android.content.Context

/**
 * App-level browser preferences, kept apart from userscript storage.
 *
 * Manages:
 * - User-Agent override (applied to [android.webkit.WebSettings.userAgentString]
 *   so servers receive it on the HTTP request header).
 * - Desktop mode (desktop Linux/X11 Chrome UA when no manual override is active,
 *   paired with a 1024px desktop layout viewport).
 * - Page zoom percentage (50%..300%, default 100%).
 */
class BrowserSettings(context: Context) {

  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  var userAgentOverrideEnabled: Boolean
    get() = prefs.getBoolean(KEY_UA_ENABLED, false)
    set(value) = prefs.edit().putBoolean(KEY_UA_ENABLED, value).apply()

  var userAgentOverride: String
    get() = prefs.getString(KEY_UA, "") ?: ""
    set(value) = prefs.edit().putString(KEY_UA, value).apply()

  var desktopModeEnabled: Boolean
    get() = prefs.getBoolean(KEY_DESKTOP_MODE, false)
    set(value) = prefs.edit().putBoolean(KEY_DESKTOP_MODE, value).apply()

  var pageZoomPercent: Int
    get() = clampZoom(prefs.getInt(KEY_PAGE_ZOOM_PERCENT, DEFAULT_ZOOM_PERCENT))
    set(value) = prefs.edit().putInt(KEY_PAGE_ZOOM_PERCENT, clampZoom(value)).apply()

  /** The manual UA override, or null when disabled/blank. */
  fun effectiveUserAgent(): String? =
    userAgentOverride.takeIf { userAgentOverrideEnabled && it.isNotBlank() }

  /**
   * Resolves the User-Agent string to install on the WebView:
   * 1. Explicit manual User-Agent override (if enabled and non-blank)
   * 2. Desktop Chrome User-Agent derived from [defaultUserAgent] (if desktop mode is on)
   * 3. [defaultUserAgent]
   */
  fun resolveUserAgent(defaultUserAgent: String): String =
    effectiveUserAgent()
      ?: if (desktopModeEnabled) buildDesktopUserAgent(defaultUserAgent) else defaultUserAgent

  companion object {
    private const val PREFS_NAME = "cinder_browser_settings_v1"
    private const val KEY_UA_ENABLED = "user_agent_override_enabled"
    private const val KEY_UA = "user_agent_override"
    private const val KEY_DESKTOP_MODE = "desktop_mode_enabled"
    private const val KEY_PAGE_ZOOM_PERCENT = "page_zoom_percent"

    const val MIN_ZOOM_PERCENT = 50
    const val MAX_ZOOM_PERCENT = 300
    const val DEFAULT_ZOOM_PERCENT = 100

    val ZOOM_STEPS = intArrayOf(50, 67, 75, 80, 90, 100, 110, 125, 150, 175, 200, 250, 300)

    private val CHROME_TOKEN_REGEX = Regex("""Chrome/\d+(?:\.\d+)*""")
    private const val FALLBACK_CHROME_TOKEN = "Chrome/131.0.0.0"

    fun clampZoom(percent: Int): Int = percent.coerceIn(MIN_ZOOM_PERCENT, MAX_ZOOM_PERCENT)

    fun nextZoomIn(current: Int): Int {
      val clamped = clampZoom(current)
      for (step in ZOOM_STEPS) {
        if (step > clamped) return step
      }
      return MAX_ZOOM_PERCENT
    }

    fun nextZoomOut(current: Int): Int {
      val clamped = clampZoom(current)
      for (i in ZOOM_STEPS.lastIndex downTo 0) {
        if (ZOOM_STEPS[i] < clamped) return ZOOM_STEPS[i]
      }
      return MIN_ZOOM_PERCENT
    }

    /**
     * Derives a standard Linux desktop Chrome User-Agent preserving the device
     * WebView's real Chromium version token.
     */
    fun buildDesktopUserAgent(defaultUserAgent: String): String {
      val chromeToken = CHROME_TOKEN_REGEX.find(defaultUserAgent)?.value ?: FALLBACK_CHROME_TOKEN
      return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "$chromeToken Safari/537.36"
    }
  }
}

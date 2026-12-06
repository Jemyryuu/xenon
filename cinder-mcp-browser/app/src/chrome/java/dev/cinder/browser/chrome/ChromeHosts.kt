package dev.cinder.browser.chrome

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import dev.cinder.browser.CinderHosts
import java.io.ByteArrayInputStream

/**
 * Chrome-skin extension of [CinderHosts].
 *
 * The stock app starts on its internal test page and has no new tab page. The
 * skin adds one without forking the virtual-host layer: everything that is not
 * the new tab page — manager, DevTools, test host, echo API — is still served
 * by [CinderHosts] exactly as before.
 */
object ChromeHosts {

  const val NEWTAB_DISPLAY_URL = "cinder://newtab"
  const val NEWTAB_INTERNAL_URL = "https://cinder.internal/newtab"

  const val MANAGER_INTERNAL_URL = CinderHosts.MANAGER_INTERNAL_URL
  const val DEVTOOLS_INTERNAL_URL = CinderHosts.DEVTOOLS_INTERNAL_URL
  const val TEST_PAGE_URL = CinderHosts.TEST_PAGE_URL

  private const val INTERNAL_HOST = "cinder.internal"
  private const val NEWTAB_PATH = "/newtab"

  fun displayUrl(url: String?): String {
    if (url.isNullOrEmpty()) return ""
    if (url.startsWith(NEWTAB_INTERNAL_URL)) {
      return NEWTAB_DISPLAY_URL + url.substring(NEWTAB_INTERNAL_URL.length)
    }
    return CinderHosts.displayUrl(url)
  }

  /**
   * Chrome starts on the new tab page, so an empty submission opens it instead
   * of the stock test page. `cinder://newtab` and its `chrome://` alias resolve
   * to the internal URL the WebView can actually load.
   */
  fun resolveOmniboxInput(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return NEWTAB_INTERNAL_URL

    val lower = trimmed.lowercase()
    if (lower == NEWTAB_DISPLAY_URL || lower.startsWith("$NEWTAB_DISPLAY_URL/") ||
      lower.startsWith("$NEWTAB_DISPLAY_URL?") || lower.startsWith("$NEWTAB_DISPLAY_URL#") ||
      lower == "chrome://newtab" || lower.startsWith("chrome://newtab/")
    ) {
      return NEWTAB_INTERNAL_URL + trimmed.substringAfter("newtab", "")
    }

    return CinderHosts.resolveOmniboxInput(trimmed)
  }

  fun interceptWebViewRequest(context: Context, request: WebResourceRequest): WebResourceResponse? {
    val uri = request.url ?: return null
    if (uri.host?.lowercase() == INTERNAL_HOST && uri.path?.startsWith(NEWTAB_PATH) == true) {
      val bytes = context.assets.open("newtab.html").use { it.readBytes() }
      return WebResourceResponse(
        "text/html",
        "utf-8",
        200,
        "OK",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream(bytes),
      )
    }
    return CinderHosts.interceptWebViewRequest(context, request)
  }
}
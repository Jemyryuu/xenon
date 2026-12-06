package dev.cinder.browser

import android.content.Context
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

/**
 * Virtual hosts served directly by the app so tests and the manager UI require
 * no external network:
 *   - `https://cinder.internal/userscripts` -> `assets/manager.html` (shown as `cinder://userscripts`)
 *   - `http://cinder.test/`                 -> `assets/test-page.html`
 *   - `http://api.cinder.test/echo`         -> synthetic JSON echo response
 */
object CinderHosts {

  const val NEWTAB_DISPLAY_URL = "cinder://newtab"
  const val NEWTAB_INTERNAL_URL = "https://cinder.internal/newtab"
  const val MANAGER_DISPLAY_URL = "cinder://userscripts"
  const val MANAGER_ALIAS_URL = "chrome://userscripts"
  const val MANAGER_INTERNAL_URL = "https://cinder.internal/userscripts"
  const val BOOKMARKS_DISPLAY_URL = "cinder://bookmarks"
  const val BOOKMARKS_INTERNAL_URL = "https://cinder.internal/newtab#bookmarks"
  const val HISTORY_DISPLAY_URL = "cinder://history"
  const val HISTORY_INTERNAL_URL = "https://cinder.internal/newtab#history"
  const val DEVTOOLS_DISPLAY_URL = "cinder://devtools"
  const val DEVTOOLS_INTERNAL_URL = "https://cinder.internal/devtools"
  const val INTERNAL_TEST_URL = "https://cinder.internal/test"
  const val INTERNAL_TEST_FORM_URL = "https://cinder.internal/test-form"
  const val INTERNAL_TEST_MOODLE_URL = "https://cinder.internal/test-moodle"
  const val TEST_PAGE_URL = "http://cinder.test/"
  const val TEST_API_ECHO_URL = "http://api.cinder.test/echo"

  private const val INTERNAL_HOST = "cinder.internal"
  private const val TEST_HOST = "cinder.test"
  private const val API_TEST_HOST = "api.cinder.test"

  /** Display alias -> the real, WebView-loadable URL behind it. */
  private val INTERNAL_ROUTES = listOf(
    NEWTAB_DISPLAY_URL to NEWTAB_INTERNAL_URL,
    "chrome://newtab" to NEWTAB_INTERNAL_URL,
    "cinder://home" to NEWTAB_INTERNAL_URL,
    MANAGER_DISPLAY_URL to MANAGER_INTERNAL_URL,
    MANAGER_ALIAS_URL to MANAGER_INTERNAL_URL,
    BOOKMARKS_DISPLAY_URL to BOOKMARKS_INTERNAL_URL,
    "chrome://bookmarks" to BOOKMARKS_INTERNAL_URL,
    HISTORY_DISPLAY_URL to HISTORY_INTERNAL_URL,
    "chrome://history" to HISTORY_INTERNAL_URL,
    DEVTOOLS_DISPLAY_URL to DEVTOOLS_INTERNAL_URL,
    "chrome://devtools" to DEVTOOLS_INTERNAL_URL,
    "cinder://test" to INTERNAL_TEST_URL,
    "cinder://test-form" to INTERNAL_TEST_FORM_URL,
    "cinder://test-moodle" to INTERNAL_TEST_MOODLE_URL,
  )

  /** Ordered longest-first so `cinder://` wins over `cinder:`. */
  private val DISPLAY_SCHEMES = listOf("cinder://", "chrome://", "cinder:", "chrome:")

  private val IPV4_RE = Regex("""^\d{1,3}(?:\.\d{1,3}){3}$""")

  data class SyntheticResponse(
    val statusCode: Int,
    val reasonPhrase: String,
    val mimeType: String,
    val headers: Map<String, String>,
    val body: ByteArray,
  ) {
    fun toWebResourceResponse(): WebResourceResponse = WebResourceResponse(
      mimeType,
      "utf-8",
      statusCode,
      reasonPhrase,
      headers,
      ByteArrayInputStream(body),
    )
  }

  fun isSyntheticHost(host: String?): Boolean {
    val h = host?.lowercase() ?: return false
    return h == INTERNAL_HOST || h == TEST_HOST || h == API_TEST_HOST
  }

  fun displayUrl(url: String?): String {
    if (url.isNullOrEmpty()) return ""
    if (url.startsWith(BOOKMARKS_INTERNAL_URL)) {
      return BOOKMARKS_DISPLAY_URL
    }
    if (url.startsWith(HISTORY_INTERNAL_URL)) {
      return HISTORY_DISPLAY_URL
    }
    if (url == "https://cinder.internal/" || url.startsWith(NEWTAB_INTERNAL_URL)) {
      val suffix = if (url.startsWith(NEWTAB_INTERNAL_URL)) url.substring(NEWTAB_INTERNAL_URL.length) else ""
      return NEWTAB_DISPLAY_URL + suffix
    }
    if (url.startsWith(MANAGER_INTERNAL_URL)) {
      return MANAGER_DISPLAY_URL + url.substring(MANAGER_INTERNAL_URL.length)
    }
    if (url.startsWith(DEVTOOLS_INTERNAL_URL)) {
      return DEVTOOLS_DISPLAY_URL + url.substring(DEVTOOLS_INTERNAL_URL.length)
    }
    return url
  }

  /**
   * Turns whatever was typed into the omnibox (or delivered by an intent) into
   * a URL the WebView can actually load.
   *
   * `cinder://` and `chrome://` are the labels this app shows for pages it
   * serves over `https://cinder.internal/…`; they are not schemes Chromium
   * knows. A known internal page maps to its real URL, and anything else
   * written with one of those schemes is re-read as a host — so
   * `cinder://192.168.23.1` opens the exam server instead of dying with
   * `net::ERR_UNKNOWN_URL_SCHEME`.
   *
   * Bare IP literals resolve to `http://`, not `https://`. The LAN servers this
   * browser is pointed at rarely present a certificate, and WebView will not
   * fall back from https to http on its own.
   */
  fun resolveOmniboxInput(
    raw: String,
    searchUrlBuilder: (String) -> String = ::defaultSearchUrl,
  ): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return NEWTAB_INTERNAL_URL

    resolveInternalPage(trimmed)?.let { return it }

    stripDisplayScheme(trimmed)?.let { return normalizeBareInput(it, searchUrlBuilder) }

    if (trimmed.contains("://")) return trimmed
    return normalizeBareInput(trimmed, searchUrlBuilder)
  }

  private fun resolveInternalPage(input: String): String? {
    val lower = input.lowercase()
    for ((alias, target) in INTERNAL_ROUTES) {
      if (lower == alias) return target
      if (lower.startsWith("$alias/") || lower.startsWith("$alias?") ||
        lower.startsWith("$alias#")
      ) {
        return target + input.substring(alias.length)
      }
    }
    return null
  }

  /** `cinder://x`, `chrome://x`, `cinder:x` and `chrome:x` all yield `x`. */
  private fun stripDisplayScheme(input: String): String? {
    val lower = input.lowercase()
    for (prefix in DISPLAY_SCHEMES) {
      if (lower.startsWith(prefix)) return input.substring(prefix.length)
    }
    return null
  }

  private fun normalizeBareInput(
    input: String,
    searchUrlBuilder: (String) -> String,
  ): String {
    val candidate = input.trim()
    if (candidate.isEmpty()) return NEWTAB_INTERNAL_URL
    if (candidate.any { it.isWhitespace() }) return searchUrlBuilder(candidate)

    val authority = candidate.substringBefore('/')
      .substringBefore('?')
      .substringBefore('#')
    val host = hostOfAuthority(authority)
    if (!looksLikeHost(host)) return searchUrlBuilder(candidate)
    return "${schemeForHost(host)}://$candidate"
  }

  private fun hostOfAuthority(authority: String): String {
    if (authority.startsWith("[")) {
      val end = authority.indexOf(']')
      return if (end > 0) authority.substring(0, end + 1) else authority
    }
    return authority.substringBefore(':')
  }

  private fun looksLikeHost(host: String): Boolean {
    if (host.isEmpty()) return false
    val h = host.lowercase()
    if (h == "localhost") return true
    if (h.startsWith("[") && h.endsWith("]")) return true
    if (IPV4_RE.matches(h)) return true
    return h.contains('.') && !h.startsWith('.') && !h.endsWith('.')
  }

  private fun schemeForHost(host: String): String {
    val h = host.lowercase()
    if (h == TEST_HOST || h == API_TEST_HOST) return "http"
    if (IPV4_RE.matches(h) || (h.startsWith("[") && h.endsWith("]"))) return "http"
    return "https"
  }

  private fun defaultSearchUrl(query: String): String =
    "https://www.google.com/search?q=${Uri.encode(query)}"

  fun interceptWebViewRequest(context: Context, request: WebResourceRequest): WebResourceResponse? {
    val uri = request.url ?: return null
    val host = uri.host?.lowercase() ?: return null
    if (!isSyntheticHost(host)) return null

    val headers = request.requestHeaders ?: emptyMap()
    return buildSyntheticResponse(context, uri, request.method ?: "GET", headers, null)
      ?.toWebResourceResponse()
  }

  fun handleSyntheticHttp(
    context: Context,
    url: String,
    method: String,
    headers: Map<String, String>,
    body: String?,
  ): SyntheticResponse? {
    val uri = try {
      Uri.parse(url)
    } catch (_: Exception) {
      return null
    }
    val host = uri.host?.lowercase() ?: return null
    if (!isSyntheticHost(host)) return null
    return buildSyntheticResponse(context, uri, method, headers, body)
  }

  private fun buildSyntheticResponse(
    context: Context,
    uri: Uri,
    method: String,
    headers: Map<String, String>,
    body: String?,
  ): SyntheticResponse? {
    return when (uri.host?.lowercase()) {
      INTERNAL_HOST -> {
        val asset = when (uri.path) {
          "/", "/newtab" -> "newtab.html"
          "/devtools" -> "devtools.html"
          "/test" -> "test-page.html"
          "/test-form" -> "test-form.html"
          "/test-moodle" -> "test-moodle.html"
          else -> "manager.html"
        }
        val bytes = readAssetBytes(context, asset)
        SyntheticResponse(
          statusCode = 200,
          reasonPhrase = "OK",
          mimeType = "text/html",
          headers = mapOf("Cache-Control" to "no-store"),
          body = bytes,
        )
      }

      TEST_HOST -> {
        val asset = if (uri.path == "/form") "test-form.html" else "test-page.html"
        val bytes = readAssetBytes(context, asset)
        SyntheticResponse(
          statusCode = 200,
          reasonPhrase = "OK",
          mimeType = "text/html",
          headers = mapOf("Cache-Control" to "no-store"),
          body = bytes,
        )
      }

      API_TEST_HOST -> {
        val headerJson = JSONObject()
        for ((k, v) in headers) {
          headerJson.put(k, v)
        }
        val payload = JSONObject().apply {
          put("ok", true)
          put("host", API_TEST_HOST)
          put("method", method)
          put("url", uri.toString())
          put("path", uri.path ?: "/")
          put("query", uri.query ?: "")
          put("headers", headerJson)
          put("body", body ?: JSONObject.NULL)
          put("timestamp", System.currentTimeMillis())
        }
        SyntheticResponse(
          statusCode = 200,
          reasonPhrase = "OK",
          mimeType = "application/json",
          headers = mapOf(
            "Content-Type" to "application/json; charset=utf-8",
            "Cache-Control" to "no-store",
            "X-Cinder-Synthetic" to "api.cinder.test",
          ),
          body = payload.toString().toByteArray(StandardCharsets.UTF_8),
        )
      }

      else -> null
    }
  }

  private fun readAssetBytes(context: Context, assetName: String): ByteArray =
    context.assets.open(assetName).use { it.readBytes() }
}

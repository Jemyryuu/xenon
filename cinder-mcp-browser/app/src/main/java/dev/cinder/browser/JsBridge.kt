package dev.cinder.browser

import android.content.Context
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Native `GM_*` bridge and origin-restricted manager message listener.
 *
 * `GM_getValue` / `GM_setValue` / `GM_deleteValue` / `GM_listValues` are
 * synchronous `@JavascriptInterface` methods backed by per-script
 * `SharedPreferences`. `GM_xmlhttpRequest` executes asynchronously on a thread
 * pool, enforces `@connect`, and dispatches completion via `evaluateJavascript`.
 */
class JsBridge(
  private val context: Context,
  private val webView: WebView,
  private val store: UserscriptStore,
  private val settings: BrowserSettings,
  private val onScriptsChanged: () -> Unit,
  private val onSettingsChanged: () -> Unit,
) {

  private val executor = Executors.newCachedThreadPool()

  @JavascriptInterface
  fun gmGetValue(uuid: String, key: String): String? {
    val script = authorizedScript(uuid, "GM_getValue") ?: return null
    val prefs = context.getSharedPreferences(
      UserscriptStore.valuePrefsName(script.uuid ?: return null),
      Context.MODE_PRIVATE,
    )
    return if (prefs.contains(key)) prefs.getString(key, null) else null
  }

  @JavascriptInterface
  fun gmSetValue(uuid: String, key: String, jsonValue: String): Boolean {
    val script = authorizedScript(uuid, "GM_setValue") ?: return false
    val prefs = context.getSharedPreferences(
      UserscriptStore.valuePrefsName(script.uuid ?: return false),
      Context.MODE_PRIVATE,
    )
    prefs.edit().putString(key, jsonValue).apply()
    return true
  }

  @JavascriptInterface
  fun gmDeleteValue(uuid: String, key: String): Boolean {
    val script = authorizedScript(uuid, "GM_deleteValue") ?: return false
    val prefs = context.getSharedPreferences(
      UserscriptStore.valuePrefsName(script.uuid ?: return false),
      Context.MODE_PRIVATE,
    )
    prefs.edit().remove(key).apply()
    return true
  }

  @JavascriptInterface
  fun gmListValues(uuid: String): String {
    val script = authorizedScript(uuid, "GM_listValues") ?: return "[]"
    val prefs = context.getSharedPreferences(
      UserscriptStore.valuePrefsName(script.uuid ?: return "[]"),
      Context.MODE_PRIVATE,
    )
    return JSONArray(prefs.all.keys.toList()).toString()
  }

  @JavascriptInterface
  fun gmLog(uuid: String, level: String, message: String) {
    val script = store.get(uuid)
    if (script == null || !script.enabled || script.grantNone) return
    Log.i(TAG, "[${script.displayName}] [$level] $message")
  }

  @JavascriptInterface
  fun gmXmlHttpRequest(
    uuid: String,
    requestId: String,
    pageUrl: String,
    detailsJson: String,
  ): String {
    executor.execute {
      executeXmlHttpRequest(uuid, requestId, pageUrl, detailsJson)
    }
    return requestId
  }

  /**
   * Returns a `WebViewCompat.WebMessageListener` scoped to
   * `https://cinder.internal` so arbitrary web pages cannot manage scripts.
   */
  fun createManagerListener(): WebViewCompat.WebMessageListener =
    WebViewCompat.WebMessageListener { _, message, sourceOrigin, isMainFrame, replyProxy ->
      if (!isMainFrame || sourceOrigin.toString() != "https://cinder.internal") {
        return@WebMessageListener
      }

      val text = message.data ?: return@WebMessageListener
      val req = try {
        JSONObject(text)
      } catch (_: Exception) {
        return@WebMessageListener
      }

      val id = req.optString("id", "")
      val action = req.optString("action", "")

      when (action) {
        "list" -> {
          val reply = JSONObject().apply {
            put("id", id)
            put("ok", true)
            put("scripts", store.serializeForManager())
          }
          replyProxy.postMessage(reply.toString())
        }

        "install" -> {
          val source = req.optString("source", "")
          executor.execute {
            val result = store.install(source)
            val reply = JSONObject().apply { put("id", id) }
            when (result) {
              is UserscriptStore.InstallResult.Ok -> {
                webView.post { onScriptsChanged() }
                reply.put("ok", true)
                reply.put("script", store.serializeScriptForManager(result.script))
                reply.put("requireWarnings", JSONArray(result.requireWarnings))
              }

              is UserscriptStore.InstallResult.Error -> {
                reply.put("ok", false)
                reply.put("code", result.code)
                reply.put("error", result.message)
              }
            }
            webView.post { replyProxy.postMessage(reply.toString()) }
          }
        }

        "setEnabled" -> {
          val uuid = req.optString("uuid", "")
          val enabled = req.optBoolean("enabled", true)
          val ok = store.setEnabled(uuid, enabled)
          if (ok) webView.post { onScriptsChanged() }
          replyProxy.postMessage(
            JSONObject().apply {
              put("id", id)
              put("ok", ok)
            }.toString(),
          )
        }

        "remove" -> {
          val uuid = req.optString("uuid", "")
          val ok = store.remove(uuid)
          if (ok) webView.post { onScriptsChanged() }
          replyProxy.postMessage(
            JSONObject().apply {
              put("id", id)
              put("ok", ok)
            }.toString(),
          )
        }

        "getSettings" -> {
          val reply = JSONObject().apply {
            put("id", id)
            put("ok", true)
            put(
              "settings",
              JSONObject().apply {
                put("uaEnabled", settings.userAgentOverrideEnabled)
                put("uaValue", settings.userAgentOverride)
                put("defaultUa", WebSettings.getDefaultUserAgent(context))
              },
            )
          }
          replyProxy.postMessage(reply.toString())
        }

        "setSettings" -> {
          val uaEnabled = req.optBoolean("uaEnabled", settings.userAgentOverrideEnabled)
          val uaValue = req.optString("uaValue", settings.userAgentOverride)
          settings.userAgentOverrideEnabled = uaEnabled
          settings.userAgentOverride = uaValue
          webView.post { onSettingsChanged() }
          replyProxy.postMessage(
            JSONObject().apply {
              put("id", id)
              put("ok", true)
            }.toString(),
          )
        }

        else -> {
          replyProxy.postMessage(
            JSONObject().apply {
              put("id", id)
              put("ok", false)
              put("error", "Unknown action: $action")
            }.toString(),
          )
        }
      }
    }

  private fun authorizedScript(uuid: String, grantName: String) =
    store.get(uuid)?.takeIf { it.enabled && !it.grantNone && it.hasGrant(grantName) }

  private fun executeXmlHttpRequest(
    uuid: String,
    requestId: String,
    pageUrl: String,
    detailsJson: String,
  ) {
    val script = authorizedScript(uuid, "GM_xmlhttpRequest")
    if (script == null) {
      postXhrError(requestId, "GM_xmlhttpRequest is not granted for this script")
      return
    }

    val details = try {
      JSONObject(detailsJson)
    } catch (e: Exception) {
      postXhrError(requestId, "Invalid request payload: ${e.message}")
      return
    }

    val method = details.optString("method", "GET").uppercase(Locale.ROOT)
    val targetUrl = details.optString("url", "")
    val timeoutMs = details.optInt("timeout", DEFAULT_TIMEOUT_MS).coerceIn(1_000, 60_000)
    val body = if (details.isNull("data")) null else details.optString("data", "")

    val headersMap = LinkedHashMap<String, String>()
    val headersObj = details.optJSONObject("headers")
    if (headersObj != null) {
      val keys = headersObj.keys()
      while (keys.hasNext()) {
        val k = keys.next()
        headersMap[k] = headersObj.optString(k, "")
      }
    }

    if (!isAllowedScheme(targetUrl)) {
      postXhrError(requestId, "Unsupported URL scheme")
      return
    }

    if (!isConnectAllowed(script.connects, pageUrl, targetUrl)) {
      val host = hostOf(targetUrl)
      Log.w(TAG, "Blocked GM_xmlhttpRequest from ${script.displayName} to $host (@connect denied)")
      postXhrError(requestId, "Blocked by @connect policy for host: $host")
      return
    }

    // Serve synthetic test hosts without hitting DNS/network.
    val synthetic = CinderHosts.handleSyntheticHttp(context, targetUrl, method, headersMap, body)
    if (synthetic != null) {
      val headersText = synthetic.headers.entries.joinToString("\r\n") { "${it.key}: ${it.value}" }
      val respObj = JSONObject().apply {
        put("readyState", 4)
        put("status", synthetic.statusCode)
        put("statusText", synthetic.reasonPhrase)
        put("finalUrl", targetUrl)
        put("responseHeaders", headersText)
        put("responseText", String(synthetic.body, StandardCharsets.UTF_8))
      }
      postXhrCallback(requestId, "load", respObj)
      return
    }

    performHttpRequest(script.connects, pageUrl, requestId, method, targetUrl, headersMap, body, timeoutMs)
  }

  private fun performHttpRequest(
    connects: List<String>,
    pageUrl: String,
    requestId: String,
    initialMethod: String,
    initialUrl: String,
    initialHeaders: Map<String, String>,
    initialBody: String?,
    timeoutMs: Int,
  ) {
    var currentUrl = initialUrl
    var currentMethod = initialMethod
    var currentBody = initialBody
    val headers = LinkedHashMap(initialHeaders)

    for (hop in 0..MAX_REDIRECTS) {
      var conn: HttpURLConnection? = null
      try {
        conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
          requestMethod = currentMethod
          connectTimeout = timeoutMs
          readTimeout = timeoutMs
          instanceFollowRedirects = false
          for ((k, v) in headers) {
            setRequestProperty(k, v)
          }
          if (currentBody != null && currentMethod != "GET" && currentMethod != "HEAD") {
            doOutput = true
            outputStream.use { it.write(currentBody.toByteArray(StandardCharsets.UTF_8)) }
          }
        }

        val status = conn.responseCode
        if (status in 300..399) {
          val location = conn.getHeaderField("Location")
          if (!location.isNullOrEmpty() && hop < MAX_REDIRECTS) {
            val nextUrl = URI(currentUrl).resolve(location).toString()
            if (!isAllowedScheme(nextUrl) || !isConnectAllowed(connects, pageUrl, nextUrl)) {
              postXhrError(requestId, "Redirect blocked by @connect policy: ${hostOf(nextUrl)}")
              return
            }
            if (!hostOf(nextUrl).equals(hostOf(currentUrl), ignoreCase = true)) {
              headers.keys.removeAll {
                it.equals("Authorization", ignoreCase = true) || it.equals("Cookie", ignoreCase = true)
              }
            }
            if (status == 301 || status == 302 || status == 303) {
              currentMethod = "GET"
              currentBody = null
            }
            currentUrl = nextUrl
            continue
          }
        }

        val stream = if (status >= 400) conn.errorStream ?: conn.inputStream else conn.inputStream
        val text = if (stream != null) readBoundedText(stream) else ""
        val headerLines = mutableListOf<String>()
        for ((k, values) in conn.headerFields) {
          if (k == null) continue
          for (v in values) {
            headerLines.add("$k: $v")
          }
        }

        val respObj = JSONObject().apply {
          put("readyState", 4)
          put("status", status)
          put("statusText", conn.responseMessage ?: "")
          put("finalUrl", currentUrl)
          put("responseHeaders", headerLines.joinToString("\r\n"))
          put("responseText", text)
        }
        postXhrCallback(requestId, "load", respObj)
        return
      } catch (_: SocketTimeoutException) {
        postXhrCallback(
          requestId,
          "timeout",
          JSONObject().apply {
            put("readyState", 4)
            put("status", 0)
            put("statusText", "Timeout")
            put("finalUrl", currentUrl)
            put("responseHeaders", "")
            put("responseText", "")
            put("error", "Request timed out")
          },
        )
        return
      } catch (e: Exception) {
        postXhrError(requestId, e.message ?: e.javaClass.simpleName)
        return
      } finally {
        conn?.disconnect()
      }
    }

    postXhrError(requestId, "Too many redirects")
  }

  private fun readBoundedText(input: java.io.InputStream): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0
    input.use { stream ->
      while (true) {
        val n = stream.read(buf)
        if (n <= 0) break
        total += n
        if (total > MAX_RESPONSE_BYTES) break
        out.write(buf, 0, n)
      }
    }
    return String(out.toByteArray(), StandardCharsets.UTF_8)
  }

  private fun postXhrError(requestId: String, message: String) {
    postXhrCallback(
      requestId,
      "error",
      JSONObject().apply {
        put("readyState", 4)
        put("status", 0)
        put("statusText", "")
        put("responseHeaders", "")
        put("responseText", "")
        put("error", message)
      },
    )
  }

  private fun postXhrCallback(requestId: String, eventType: String, payload: JSONObject) {
    val jsonLiteral = payload.toString()
      .replace("\u2028", "\\u2028")
      .replace("\u2029", "\\u2029")
    val js = "window.__cinderXhrCallback && window.__cinderXhrCallback(" +
      "${JSONObject.quote(requestId)}, ${JSONObject.quote(eventType)}, $jsonLiteral);"
    webView.post { webView.evaluateJavascript(js, null) }
  }

  companion object {
    private const val TAG = "Cinder"
    private const val DEFAULT_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECTS = 5
    private const val MAX_RESPONSE_BYTES = 16 * 1024 * 1024

    fun isAllowedScheme(url: String): Boolean {
      val scheme = try {
        URI(url).scheme?.lowercase(Locale.ROOT)
      } catch (_: Exception) {
        null
      }
      return scheme == "http" || scheme == "https"
    }

    fun hostOf(url: String): String = try {
      URI(url).host?.lowercase(Locale.ROOT) ?: ""
    } catch (_: Exception) {
      ""
    }

    fun isConnectAllowed(connects: List<String>, pageUrl: String, targetUrl: String): Boolean {
      val targetHost = hostOf(targetUrl)
      if (targetHost.isEmpty()) return false

      val pageHost = hostOf(pageUrl)
      if (pageHost.isNotEmpty() && targetHost == pageHost) return true

      for (rawRule in connects) {
        val rule = rawRule.trim().lowercase(Locale.ROOT)
        if (rule.isEmpty()) continue
        if (rule == "*") return true
        if (rule == "self" && pageHost.isNotEmpty() && targetHost == pageHost) return true

        val domain = if (rule.startsWith("*.")) rule.substring(2) else rule
        if (domain.isNotEmpty() && (targetHost == domain || targetHost.endsWith(".$domain"))) {
          return true
        }
      }
      return false
    }
  }
}

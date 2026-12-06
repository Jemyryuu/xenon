package dev.cinder.browser

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

/**
 * Intercepts virtual Cinder hosts, routes external app intents (`intent:`,
 * `mailto:`, `tel:`), intercepts `.user.js` install links, and reports loading
 * & subresource events for the browser shell and DevTools Network tab.
 */
class CinderWebViewClient(
  private val context: Context,
  private val searchUrlBuilder: (String) -> String = { q ->
    "https://www.google.com/search?q=${Uri.encode(q)}"
  },
  private val onUrlStateChanged: (url: String?, isLoading: Boolean) -> Unit,
  private val onSubresourceRequest: ((method: String, url: String, type: String, status: Int) -> Unit)? = null,
  private val onUserscriptLink: ((url: String) -> Unit)? = null,
  private val onPolicyCheck: ((url: String, isMainFrame: Boolean) -> Boolean)? = null,
) : WebViewClient() {

  override fun shouldInterceptRequest(
    view: WebView?,
    request: WebResourceRequest?,
  ): WebResourceResponse? {
    if (request == null) return null
    val url = request.url?.toString() ?: ""
    if (onPolicyCheck != null && !onPolicyCheck.invoke(url, request.isForMainFrame)) {
      return WebResourceResponse(
        "text/plain",
        "utf-8",
        403,
        "Blocked by Automation Policy",
        mapOf("Cache-Control" to "no-store"),
        ByteArrayInputStream("Blocked by Cinder Automation Policy".toByteArray(StandardCharsets.UTF_8)),
      )
    }
    val response = CinderHosts.interceptWebViewRequest(context, request)
    if (!url.startsWith("https://cinder.internal/")) {
      val type = when {
        request.isForMainFrame -> "document"
        url.endsWith(".css") -> "stylesheet"
        url.endsWith(".js") -> "script"
        else -> "resource"
      }
      onSubresourceRequest?.invoke(
        request.method ?: "GET",
        url,
        type,
        response?.statusCode ?: 0,
      )
    }
    return response
  }

  override fun shouldOverrideUrlLoading(
    view: WebView?,
    request: WebResourceRequest?,
  ): Boolean {
    val uri = request?.url ?: return false
    val url = uri.toString()
    if (onPolicyCheck != null && !onPolicyCheck.invoke(url, request.isForMainFrame)) {
      return true
    }
    val scheme = uri.scheme?.lowercase() ?: return false

    if (scheme == "cinder" || scheme == "chrome") {
      val resolved = CinderHosts.resolveOmniboxInput(url, searchUrlBuilder)
      view?.loadUrl(resolved)
      return true
    }

    if (scheme == "http" || scheme == "https") {
      val path = uri.path?.lowercase() ?: ""
      if (request.isForMainFrame && path.endsWith(".user.js") && onUserscriptLink != null) {
        onUserscriptLink.invoke(url)
        return true
      }
      return false
    }

    if (scheme == "about" || scheme == "data" || scheme == "blob") {
      return false
    }

    return handleExternalScheme(view, url, scheme)
  }

  private fun handleExternalScheme(view: WebView?, url: String, scheme: String): Boolean {
    try {
      if (scheme == "intent") {
        val intent = Intent.parseUri(url, Intent.URI_INTENT_SCHEME).apply {
          addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val fallback = intent.getStringExtra("browser_fallback_url")
        return try {
          context.startActivity(intent)
          true
        } catch (_: ActivityNotFoundException) {
          if (!fallback.isNullOrEmpty()) {
            view?.loadUrl(fallback)
          }
          true
        }
      }
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
      return true
    } catch (_: Exception) {
      return true
    }
  }

  override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
    super.onPageStarted(view, url, favicon)
    onUrlStateChanged(url, true)
  }

  override fun onPageFinished(view: WebView?, url: String?) {
    super.onPageFinished(view, url)
    onUrlStateChanged(url, false)
  }

  override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
    super.doUpdateVisitedHistory(view, url, isReload)
    onUrlStateChanged(url, false)
  }
}

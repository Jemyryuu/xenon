package dev.cinder.browser.chrome

import android.content.Context
import android.graphics.Bitmap
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * The stock [dev.cinder.browser.CinderWebViewClient] plus the new tab page.
 *
 * A separate class rather than a subclass because the stock client is final and
 * the skin is not allowed to edit it. Interception is delegated to
 * [ChromeHosts], which in turn delegates everything but `/newtab` to
 * [dev.cinder.browser.CinderHosts].
 */
class ChromeWebViewClient(
  private val context: Context,
  private val onUrlStateChanged: (url: String?, isLoading: Boolean) -> Unit,
  private val onSubresourceRequest: ((method: String, url: String, type: String, status: Int) -> Unit)? = null,
) : WebViewClient() {

  override fun shouldInterceptRequest(
    view: WebView?,
    request: WebResourceRequest?,
  ): WebResourceResponse? {
    if (request == null) return null
    val url = request.url?.toString() ?: ""
    val response = ChromeHosts.interceptWebViewRequest(context, request)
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
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme == "cinder" || scheme == "chrome") {
      val resolved = ChromeHosts.resolveOmniboxInput(uri.toString())
      view?.loadUrl(resolved)
      return true
    }
    return false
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
package dev.cinder.browser

import android.content.Context
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Coordinates WebView display behavior shared by both browser flavors:
 * - Pinch-to-zoom and wide viewport / overview scaling
 * - Desktop mode (desktop User-Agent + 1024px layout viewport on web pages)
 * - Persistent page zoom (50%..300%) applied both immediately and at document-start
 */
class WebViewDisplayController(
  private val context: Context,
  private val webView: WebView,
  private val settings: BrowserSettings,
) {

  private var displayScriptHandler: ScriptHandler? = null

  /** Enables pinch-to-zoom and responsive/overview viewport handling. */
  fun configureWebViewSettings() {
    webView.settings.apply {
      setSupportZoom(true)
      builtInZoomControls = true
      displayZoomControls = false
      useWideViewPort = true
      loadWithOverviewMode = true
    }
  }

  /**
   * Installs the resolved User-Agent and document-start display script
   * (desktop viewport + page zoom), optionally reloading the current page.
   */
  fun applySettings(reload: Boolean, skipInternalReload: Boolean = false) {
    val defaultUa = WebSettings.getDefaultUserAgent(context)
    webView.settings.userAgentString = settings.resolveUserAgent(defaultUa)
    registerDisplayBootstrap()

    val currentUrl = webView.url
    if (reload && !currentUrl.isNullOrEmpty() && (!skipInternalReload || !isInternalPage(currentUrl))) {
      webView.reload()
    } else if (!currentUrl.isNullOrEmpty()) {
      webView.evaluateJavascript(buildLiveZoomJs(settings.pageZoomPercent), null)
    }
  }

  fun isDesktopMode(): Boolean = settings.desktopModeEnabled

  fun setDesktopMode(enabled: Boolean) {
    if (settings.desktopModeEnabled == enabled) return
    settings.desktopModeEnabled = enabled
    applySettings(reload = true, skipInternalReload = true)
  }

  fun toggleDesktopMode(): Boolean {
    val next = !settings.desktopModeEnabled
    setDesktopMode(next)
    return next
  }

  fun zoomPercent(): Int = settings.pageZoomPercent

  fun canZoomIn(): Boolean = settings.pageZoomPercent < BrowserSettings.MAX_ZOOM_PERCENT

  fun canZoomOut(): Boolean = settings.pageZoomPercent > BrowserSettings.MIN_ZOOM_PERCENT

  fun zoomIn(): Int = setZoomPercent(BrowserSettings.nextZoomIn(settings.pageZoomPercent))

  fun zoomOut(): Int = setZoomPercent(BrowserSettings.nextZoomOut(settings.pageZoomPercent))

  fun resetZoom(): Int = setZoomPercent(BrowserSettings.DEFAULT_ZOOM_PERCENT)

  fun setZoomPercent(percent: Int): Int {
    val clamped = BrowserSettings.clampZoom(percent)
    settings.pageZoomPercent = clamped
    registerDisplayBootstrap()
    if (!webView.url.isNullOrEmpty()) {
      webView.evaluateJavascript(buildLiveZoomJs(clamped), null)
    }
    return clamped
  }

  fun detach() {
    displayScriptHandler?.remove()
    displayScriptHandler = null
  }

  private fun registerDisplayBootstrap() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    displayScriptHandler?.remove()
    displayScriptHandler = null

    val js = buildDisplayBootstrapJs(
      desktopMode = settings.desktopModeEnabled,
      zoomPercent = settings.pageZoomPercent,
    ) ?: return

    displayScriptHandler = WebViewCompat.addDocumentStartJavaScript(
      webView,
      js,
      setOf("*"),
    )
  }

  companion object {
    private const val INTERNAL_ORIGIN = "https://cinder.internal"
    private const val DESKTOP_VIEWPORT_CONTENT = "width=1024"
    private const val ZOOM_STYLE_ID = "__cinder_page_zoom"

    fun isInternalPage(url: String): Boolean = url.startsWith(INTERNAL_ORIGIN)

    /**
     * Builds the document-start script for desktop viewport and/or non-100%
     * page zoom. Returns null when both are at their defaults so no script is
     * registered.
     */
    fun buildDisplayBootstrapJs(desktopMode: Boolean, zoomPercent: Int): String? {
      val clampedZoom = BrowserSettings.clampZoom(zoomPercent)
      val hasZoom = clampedZoom != BrowserSettings.DEFAULT_ZOOM_PERCENT
      if (!desktopMode && !hasZoom) return null

      val sb = StringBuilder()
      sb.append("(function(){")
      sb.append("if(window!==window.top)return;")

      if (desktopMode) {
        sb.append("if(location.origin!=='").append(INTERNAL_ORIGIN).append("'){")
        sb.append("try{Object.defineProperty(navigator,'platform',{get:function(){return 'Linux x86_64';},configurable:true});}catch(e){}")
        sb.append("var dv='").append(DESKTOP_VIEWPORT_CONTENT).append("';")
        sb.append("function applyVp(){")
        sb.append("var metas=document.querySelectorAll('meta[name=\"viewport\" i]');")
        sb.append("if(metas.length>0){")
        sb.append("for(var i=0;i<metas.length;i++){if(metas[i].getAttribute('content')!==dv){metas[i].setAttribute('content',dv);}}")
        sb.append("}else if(document.head){")
        sb.append("var m=document.createElement('meta');m.name='viewport';m.content=dv;document.head.appendChild(m);")
        sb.append("}}")
        sb.append("applyVp();")
        sb.append("if(typeof MutationObserver==='function'){")
        sb.append("var vpObs=new MutationObserver(function(muts){")
        sb.append("for(var i=0;i<muts.length;i++){")
        sb.append("var t=muts[i].target;if(t&&t.nodeName==='META'){applyVp();return;}")
        sb.append("var added=muts[i].addedNodes;")
        sb.append("for(var j=0;j<added.length;j++){var n=added[j].nodeName;if(n==='HEAD'||n==='META'){applyVp();return;}}")
        sb.append("}});")
        sb.append("try{vpObs.observe(document,{childList:true,subtree:true,attributes:true,attributeFilter:['content']});}catch(e){}")
        sb.append("}")
        sb.append("document.addEventListener('DOMContentLoaded',applyVp,{once:true});")
        sb.append("}")
      }

      if (hasZoom) {
        val factor = formatZoomFactor(clampedZoom)
        sb.append("function applyZoom(){")
        sb.append("var host=document.head||document.documentElement;if(!host)return false;")
        sb.append("var st=document.getElementById('").append(ZOOM_STYLE_ID).append("');")
        sb.append("if(!st){st=document.createElement('style');st.id='").append(ZOOM_STYLE_ID).append("';host.appendChild(st);}")
        sb.append("st.textContent=':root{zoom:").append(factor).append(" !important;}';")
        sb.append("return true;}")
        sb.append("if(!applyZoom()&&typeof MutationObserver==='function'){")
        sb.append("var zObs=new MutationObserver(function(){if(applyZoom()){zObs.disconnect();}});")
        sb.append("try{zObs.observe(document,{childList:true,subtree:true});}catch(e){}")
        sb.append("}")
        sb.append("document.addEventListener('DOMContentLoaded',applyZoom,{once:true});")
      }

      sb.append("})();")
      return sb.toString()
    }

    /**
     * Builds an inline snippet evaluated on the currently loaded page so zoom
     * updates take effect immediately without reloading.
     */
    fun buildLiveZoomJs(zoomPercent: Int): String {
      val clamped = BrowserSettings.clampZoom(zoomPercent)
      if (clamped == BrowserSettings.DEFAULT_ZOOM_PERCENT) {
        return "(function(){var st=document.getElementById('$ZOOM_STYLE_ID');if(st)st.remove();})();"
      }
      val factor = formatZoomFactor(clamped)
      return "(function(){" +
        "var host=document.head||document.documentElement;if(!host)return;" +
        "var st=document.getElementById('$ZOOM_STYLE_ID');" +
        "if(!st){st=document.createElement('style');st.id='$ZOOM_STYLE_ID';host.appendChild(st);}" +
        "st.textContent=':root{zoom:$factor !important;}';" +
        "})();"
    }

    private fun formatZoomFactor(percent: Int): String =
      String.format(java.util.Locale.US, "%.2f", percent / 100.0)
  }
}

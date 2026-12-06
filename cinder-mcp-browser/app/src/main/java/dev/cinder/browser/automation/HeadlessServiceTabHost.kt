package dev.cinder.browser.automation

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.os.Message
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.cinder.browser.BrowserSettings
import dev.cinder.browser.BuildConfig
import dev.cinder.browser.CinderWebViewClient
import dev.cinder.browser.JsBridge
import dev.cinder.browser.UserscriptStore
import dev.cinder.browser.mcp.McpHost
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Headless [AutomationTabHost] owned by [AutomationService].
 *
 * Constructs offscreen [WebView] instances using the service context on the main
 * thread (sharing the app's Chromium profile and [CookieManager]) so automation
 * continues even when [dev.cinder.browser.MainActivity] is backgrounded or closed.
 */
class HeadlessServiceTabHost(
  private val serviceContext: Context,
) : AutomationTabHost {

  private class HeadlessTab(
    override val id: Long,
    override val webView: WebView,
    val isPrivate: Boolean,
    override var url: String = "",
    override var title: String = "",
    override var isLoading: Boolean = false,
    var agentHandler: ScriptHandler? = null,
    var userscriptHandler: ScriptHandler? = null,
  ) : AutomationTabHandle {
    override val isAutomation: Boolean = true
  }

  private val appContext = serviceContext.applicationContext
  private val tabs = CopyOnWriteArrayList<HeadlessTab>()

  private val agentJs: String by lazy {
    appContext.assets.open("devtools-agent.js")
      .bufferedReader(StandardCharsets.UTF_8)
      .use { it.readText() }
  }

  @SuppressLint("SetJavaScriptEnabled")
  override fun createAutomationTab(url: String, isPrivate: Boolean): AutomationTabHandle {
    if (BuildConfig.DEBUG) {
      WebView.setWebContentsDebuggingEnabled(true)
    }

    val wv = WebView(serviceContext)
    val tab = HeadlessTab(
      id = tabSeq.getAndIncrement(),
      webView = wv,
      isPrivate = isPrivate,
    )

    configureWebSettings(wv, isPrivate)
    attachClients(tab)
    registerAgentScript(tab)
    layoutOffscreen(wv)
    wv.onResume()

    tabs.add(tab)

    if (url.isNotEmpty()) {
      tab.url = url
      wv.loadUrl(url)
    }

    return tab
  }

  override fun tabById(id: Long): AutomationTabHandle? = tabs.firstOrNull { it.id == id }

  override fun allTabs(): List<AutomationTabSummary> = tabs.map {
    AutomationTabSummary(
      id = it.id,
      url = it.url,
      title = it.title,
      isAutomation = it.isAutomation,
    )
  }

  override fun automationTabCount(): Int = tabs.size

  override fun closeAutomationTabById(id: Long): Boolean {
    val closing = tabs.firstOrNull { it.id == id } ?: return false
    if (!tabs.remove(closing)) return false
    destroyTab(closing)
    McpHost.mcpServer.onTabClosed(closing)
    return true
  }

  override fun closeAllAutomationTabs() {
    val toClose = tabs.toList()
    if (toClose.isEmpty()) return
    tabs.clear()
    for (tab in toClose) {
      destroyTab(tab)
      McpHost.mcpServer.onTabClosed(tab)
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun configureWebSettings(wv: WebView, isPrivate: Boolean) {
    wv.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      useWideViewPort = true
      loadWithOverviewMode = true
      mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
      setSupportZoom(true)
      builtInZoomControls = false
      displayZoomControls = false
      setSupportMultipleWindows(false)
      javaScriptCanOpenWindowsAutomatically = false
      if (isPrivate) {
        cacheMode = WebSettings.LOAD_NO_CACHE
      }
      BrowserSettings(appContext).effectiveUserAgent()?.let { userAgentString = it }
    }
    val cm = CookieManager.getInstance()
    cm.setAcceptCookie(true)
    cm.setAcceptThirdPartyCookies(wv, !isPrivate)
  }

  private fun layoutOffscreen(wv: WebView) {
    val dm = serviceContext.resources.displayMetrics
    val width = dm.widthPixels.coerceIn(MIN_WIDTH_PX, MAX_WIDTH_PX)
    val height = dm.heightPixels.coerceIn(MIN_HEIGHT_PX, MAX_HEIGHT_PX)
    val wSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
    val hSpec = View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
    wv.measure(wSpec, hSpec)
    wv.layout(0, 0, width, height)
  }

  private fun registerAgentScript(tab: HeadlessTab) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    tab.agentHandler?.remove()
    tab.agentHandler = WebViewCompat.addDocumentStartJavaScript(
      tab.webView,
      agentJs,
      setOf("*"),
    )

    val userscriptStore = UserscriptStore(appContext)
    val browserSettings = BrowserSettings(appContext)
    val jsBridge = JsBridge(
      context = appContext,
      webView = tab.webView,
      store = userscriptStore,
      settings = browserSettings,
      onScriptsChanged = {},
      onSettingsChanged = {},
    )
    tab.webView.addJavascriptInterface(jsBridge, "__cinderBridge")
    tab.userscriptHandler?.remove()
    tab.userscriptHandler = WebViewCompat.addDocumentStartJavaScript(
      tab.webView,
      userscriptStore.buildBootstrapJs(),
      setOf("*"),
    )
  }

  private fun attachClients(tab: HeadlessTab) {
    tab.webView.webViewClient = CinderWebViewClient(
      context = appContext,
      onUrlStateChanged = { changedUrl, isLoading ->
        if (!changedUrl.isNullOrEmpty()) tab.url = changedUrl
        tab.isLoading = isLoading
        if (!isLoading) {
          flushCookiesSafe()
        }
        if (!changedUrl.isNullOrEmpty()) {
          if (isLoading) {
            McpHost.mcpServer.onTabNavigated(tab)
          } else {
            McpHost.mcpServer.onTabLoaded(tab)
          }
        }
      },
      onPolicyCheck = { targetUrl, isMainFrame ->
        McpHost.mcpServer.checkNavigationAllowed(tab.id, targetUrl, isMainFrame)
      },
    )

    tab.webView.webChromeClient = object : WebChromeClient() {
      override fun onReceivedTitle(view: WebView?, title: String?) {
        if (!title.isNullOrBlank()) {
          tab.title = title
        }
      }

      override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?,
      ): Boolean = false

      override fun onCloseWindow(window: WebView?) {
        val target = tabs.firstOrNull { it.webView === window }
        if (target != null) closeAutomationTabById(target.id)
      }

      override fun onJsAlert(
        view: WebView?,
        url: String?,
        message: String?,
        result: JsResult?,
      ): Boolean {
        result?.cancel()
        return true
      }

      override fun onJsConfirm(
        view: WebView?,
        url: String?,
        message: String?,
        result: JsResult?,
      ): Boolean {
        result?.cancel()
        return true
      }

      override fun onJsPrompt(
        view: WebView?,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: JsPromptResult?,
      ): Boolean {
        result?.cancel()
        return true
      }

      override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
      ): Boolean = false

      override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        callback?.onCustomViewHidden()
      }

      override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
        if (consoleMessage != null) {
          Log.d(
            TAG,
            "[headless:${tab.id}:${consoleMessage.messageLevel()}] ${consoleMessage.message()} " +
              "(${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})",
          )
        }
        return super.onConsoleMessage(consoleMessage)
      }
    }
  }

  private fun destroyTab(tab: HeadlessTab) {
    tab.agentHandler?.remove()
    tab.agentHandler = null
    tab.userscriptHandler?.remove()
    tab.userscriptHandler = null
    tab.webView.stopLoading()
    tab.webView.webViewClient = WebViewClient()
    tab.webView.webChromeClient = null
    tab.webView.onPause()
    tab.webView.destroy()
  }

  private fun flushCookiesSafe() {
    try {
      CookieManager.getInstance().flush()
    } catch (_: Exception) {
    }
  }

  companion object {
    private const val TAG = "CinderHeadless"
    private const val MIN_WIDTH_PX = 360
    private const val MAX_WIDTH_PX = 1080
    private const val MIN_HEIGHT_PX = 640
    private const val MAX_HEIGHT_PX = 1920
    private val tabSeq = AtomicLong(10_000L)
  }
}

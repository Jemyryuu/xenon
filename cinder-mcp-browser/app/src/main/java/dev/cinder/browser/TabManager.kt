package dev.cinder.browser

import android.annotation.SuppressLint
import android.app.Activity
import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Message
import android.util.Log
import android.view.View
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.cinder.browser.mcp.McpHost
import dev.cinder.browser.automation.AutomationTabHandle
import dev.cinder.browser.automation.AutomationTabHost
import dev.cinder.browser.automation.AutomationTabSummary
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns open browser tabs, per-tab WebView configuration, userscript/DevTools
 * script injection, desktop-mode toggling, and tab switching.
 */
class TabManager(
  private val activity: Activity,
  private val container: FrameLayout,
  private val store: UserscriptStore,
  private val settings: BrowserSettings,
  private val browserData: BrowserDataStore,
  private val devtoolsBridge: DevToolsBridge,
  private val agentJs: String,
  private val callbacks: Callbacks,
) : AutomationTabHost {

  interface Callbacks {
    fun onActiveTabChanged(tab: BrowserTab)
    fun onTabListChanged(count: Int)
    fun onUrlOrLoadStateChanged(tab: BrowserTab)
    fun onProgressChanged(tab: BrowserTab, progress: Int)
    fun onShowFileChooser(
      callback: ValueCallback<Array<Uri>>,
      params: WebChromeClient.FileChooserParams,
    ): Boolean
    fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback)
    fun onHideCustomView()
    fun onUserscriptUrlRequested(url: String)
    fun onOpenDevToolsRequested()
  }

  class BrowserTab(
    override val id: Long,
    override val webView: WebView,
    val bridge: JsBridge,
    val isPrivate: Boolean,
    val defaultUserAgent: String,
    override val isAutomation: Boolean = false,
    var desktopMode: Boolean = false,
    override var url: String = "",
    override var title: String = "",
    override var isLoading: Boolean = false,
    var progress: Int = 0,
    var agentHandler: ScriptHandler? = null,
    var userscriptHandler: ScriptHandler? = null,
    var displayHandler: ScriptHandler? = null,
  ) : AutomationTabHandle

  private val tabSeq = AtomicLong(1L)
  private val subresourceSeq = AtomicLong(1L)
  private val tabs = mutableListOf<BrowserTab>()
  var activeIndex: Int = -1
    private set

  fun allBrowserTabs(): List<BrowserTab> = tabs.toList()

  override fun allTabs(): List<AutomationTabSummary> = tabs.map {
    AutomationTabSummary(
      id = it.id,
      url = it.url,
      title = it.title,
      isAutomation = it.isAutomation,
    )
  }

  override fun automationTabCount(): Int = tabs.count { it.isAutomation }

  fun userTabs(): List<BrowserTab> = tabs.filter { !it.isAutomation }

  override fun tabById(id: Long): BrowserTab? = tabs.firstOrNull { it.id == id }

  fun activeTab(): BrowserTab? = tabs.getOrNull(activeIndex)

  fun count(): Int = userTabs().size

  @SuppressLint("SetJavaScriptEnabled")
  fun createTab(
    initialUrl: String? = CinderHosts.NEWTAB_INTERNAL_URL,
    isPrivate: Boolean = false,
    select: Boolean = true,
    windowTransport: Message? = null,
  ): BrowserTab {
    val wv = WebView(activity)
    val defaultUa = wv.settings.userAgentString
    lateinit var tab: BrowserTab

    val jsBridge = JsBridge(
      context = activity.applicationContext,
      webView = wv,
      store = store,
      settings = settings,
      onScriptsChanged = { refreshUserscriptsAllTabs() },
      onSettingsChanged = { applyUserAgentAllTabs() },
    )
    tab = BrowserTab(
      id = tabSeq.getAndIncrement(),
      webView = wv,
      bridge = jsBridge,
      isPrivate = isPrivate,
      defaultUserAgent = defaultUa,
      desktopMode = settings.desktopModeEnabled,
    )

    configureWebSettings(wv, isPrivate)
    applyDisplayForTab(tab)
    attachBridges(tab)
    attachClients(tab)
    attachLongClickAndDownload(tab)
    registerScriptsForTab(tab, store.buildBootstrapJs())

    wv.visibility = View.GONE
    container.addView(
      wv,
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
      ),
    )

    tabs.add(tab)
    val newIdx = tabs.lastIndex
    if (select || activeIndex == -1) {
      switchTo(newIdx)
    } else {
      callbacks.onTabListChanged(userTabs().size)
    }

    if (windowTransport != null) {
      val transport = windowTransport.obj as? WebView.WebViewTransport
      transport?.webView = wv
      windowTransport.sendToTarget()
    } else if (!initialUrl.isNullOrEmpty()) {
      tab.url = initialUrl
      wv.loadUrl(initialUrl)
    }

    return tab
  }

  /**
   * Creates an offscreen, non-focusable automation tab laid out behind user tabs
   * (`View.INVISIBLE` so viewport/CSS layout works without drawing or stealing focus).
   */
  @SuppressLint("SetJavaScriptEnabled")
  override fun createAutomationTab(url: String, isPrivate: Boolean): BrowserTab {
    val wv = WebView(activity)
    val defaultUa = wv.settings.userAgentString
    val jsBridge = JsBridge(
      context = activity.applicationContext,
      webView = wv,
      store = store,
      settings = settings,
      onScriptsChanged = { refreshUserscriptsAllTabs() },
      onSettingsChanged = { applyUserAgentAllTabs() },
    )
    val tab = BrowserTab(
      id = tabSeq.getAndIncrement(),
      webView = wv,
      bridge = jsBridge,
      isPrivate = isPrivate,
      defaultUserAgent = defaultUa,
      isAutomation = true,
      desktopMode = false,
    )

    configureWebSettings(wv, isPrivate)
    attachBridges(tab)
    attachClients(tab)
    registerScriptsForTab(tab, store.buildBootstrapJs())

    wv.visibility = View.INVISIBLE
    wv.isFocusable = false
    wv.isFocusableInTouchMode = false
    wv.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

    container.addView(
      wv,
      0,
      FrameLayout.LayoutParams(
        FrameLayout.LayoutParams.MATCH_PARENT,
        FrameLayout.LayoutParams.MATCH_PARENT,
      ),
    )

    // Ensure non-zero layout even when container is unmeasured or activity is backgrounded.
    val dm = activity.resources.displayMetrics
    val targetW = if (container.width > 0) container.width else dm.widthPixels.coerceAtLeast(360)
    val targetH = if (container.height > 0) container.height else dm.heightPixels.coerceAtLeast(640)
    if (wv.width == 0 || wv.height == 0) {
      val wSpec = View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY)
      val hSpec = View.MeasureSpec.makeMeasureSpec(targetH, View.MeasureSpec.EXACTLY)
      wv.measure(wSpec, hSpec)
      wv.layout(0, 0, targetW, targetH)
    }

    tabs.add(tab)

    if (url.isNotEmpty()) {
      tab.url = url
      wv.loadUrl(url)
    }

    return tab
  }

  override fun closeAutomationTabById(id: Long): Boolean {
    val idx = tabs.indexOfFirst { it.id == id && it.isAutomation }
    if (idx < 0) return false
    val prevActive = activeTab()
    val closing = tabs.removeAt(idx)
    activeIndex = if (prevActive != null) tabs.indexOf(prevActive) else -1
    destroyTab(closing)
    McpHost.mcpServer.onTabClosed(closing)
    return true
  }

  override fun closeAllAutomationTabs() {
    val toClose = tabs.filter { it.isAutomation }
    if (toClose.isEmpty()) return
    val prevActive = activeTab()
    tabs.removeAll { it.isAutomation }
    activeIndex = if (prevActive != null) tabs.indexOf(prevActive) else -1
    for (tab in toClose) {
      destroyTab(tab)
      McpHost.mcpServer.onTabClosed(tab)
    }
  }

  fun switchTo(index: Int) {
    if (index !in tabs.indices || tabs[index].isAutomation) return
    val prev = tabs.getOrNull(activeIndex)
    if (prev != null && !prev.isAutomation) {
      prev.webView.visibility = View.GONE
    }
    activeIndex = index
    val active = tabs[index]
    active.webView.visibility = View.VISIBLE
    devtoolsBridge.setActivePageWebView(active.webView)
    callbacks.onTabListChanged(userTabs().size)
    callbacks.onActiveTabChanged(active)
  }

  fun closeTab(index: Int) {
    if (index !in tabs.indices) return
    val target = tabs[index]
    if (target.isAutomation) {
      closeAutomationTabById(target.id)
      return
    }
    val prevActive = activeTab()
    val wasActive = index == activeIndex
    val closing = tabs.removeAt(index)
    destroyTab(closing)

    val remainingUserIndices = tabs.indices.filter { !tabs[it].isAutomation }
    if (remainingUserIndices.isEmpty()) {
      activeIndex = -1
      createTab(CinderHosts.NEWTAB_INTERNAL_URL, isPrivate = false, select = true)
      return
    }

    if (!wasActive && prevActive != null) {
      activeIndex = tabs.indexOf(prevActive)
      callbacks.onTabListChanged(remainingUserIndices.size)
      return
    }

    val nextIndex = remainingUserIndices.firstOrNull { it >= index } ?: remainingUserIndices.last()
    activeIndex = -1
    switchTo(nextIndex)
  }

  fun toggleDesktopMode(tab: BrowserTab) {
    tab.desktopMode = !tab.desktopMode
    settings.desktopModeEnabled = tab.desktopMode
    applyDisplayForTab(tab)
    if (tab.url.isNotEmpty() && !WebViewDisplayController.isInternalPage(tab.url)) {
      tab.webView.reload()
    }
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
    val liveJs = WebViewDisplayController.buildLiveZoomJs(clamped)
    for (tab in tabs) {
      if (tab.isAutomation) continue
      registerDisplayBootstrap(tab)
      if (!tab.webView.url.isNullOrEmpty()) {
        tab.webView.evaluateJavascript(liveJs, null)
      }
    }
    return clamped
  }

  fun applyUserAgentAllTabs() {
    for (tab in tabs) {
      if (tab.isAutomation) continue
      applyDisplayForTab(tab)
    }
    activeTab()?.webView?.reload()
  }

  private fun applyDisplayForTab(tab: BrowserTab) {
    tab.webView.settings.userAgentString =
      settings.effectiveUserAgent()
        ?: if (tab.desktopMode) BrowserSettings.buildDesktopUserAgent(tab.defaultUserAgent) else tab.defaultUserAgent
    registerDisplayBootstrap(tab)
  }

  private fun registerDisplayBootstrap(tab: BrowserTab) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    tab.displayHandler?.remove()
    tab.displayHandler = null
    val js = WebViewDisplayController.buildDisplayBootstrapJs(
      desktopMode = tab.desktopMode,
      zoomPercent = settings.pageZoomPercent,
    ) ?: return
    tab.displayHandler = WebViewCompat.addDocumentStartJavaScript(
      tab.webView,
      js,
      setOf("*"),
    )
  }

  fun refreshUserscriptsAllTabs() {
    val bootstrap = store.buildBootstrapJs()
    for (tab in tabs) {
      registerUserscriptBootstrap(tab, bootstrap)
    }
  }

  fun destroyAll() {
    for (tab in tabs) {
      destroyTab(tab)
    }
    tabs.clear()
    activeIndex = -1
  }

  private fun destroyTab(tab: BrowserTab) {
    tab.agentHandler?.remove()
    tab.agentHandler = null
    tab.userscriptHandler?.remove()
    tab.userscriptHandler = null
    tab.displayHandler?.remove()
    tab.displayHandler = null
    container.removeView(tab.webView)
    tab.webView.destroy()
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun configureWebSettings(wv: WebView, isPrivate: Boolean) {
    wv.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
      setSupportZoom(true)
      builtInZoomControls = true
      displayZoomControls = false
      useWideViewPort = true
      loadWithOverviewMode = true
      setSupportMultipleWindows(true)
      javaScriptCanOpenWindowsAutomatically = true
      mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
      if (isPrivate) {
        cacheMode = WebSettings.LOAD_NO_CACHE
      }
      settings.effectiveUserAgent()?.let { userAgentString = it }
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(wv, !isPrivate)
  }

  private fun attachBridges(tab: BrowserTab) {
    val wv = tab.webView
    wv.addJavascriptInterface(tab.bridge, "__cinderBridge")
    if (tab.isAutomation) return
    wv.addJavascriptInterface(devtoolsBridge.createPageReceiver(wv), "__cinderDevToolsPage")

    if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return

    WebViewCompat.addWebMessageListener(
      wv,
      "cinderManager",
      setOf("https://cinder.internal"),
      tab.bridge.createManagerListener(),
    )

    val homeListener = browserData.createHomeMessageListener(
      onOpenUrl = { raw, newTab ->
        wv.post {
          val resolved = CinderHosts.resolveOmniboxInput(raw, browserData::buildSearchUrl)
          if (newTab) {
            createTab(resolved, isPrivate = tab.isPrivate, select = true)
          } else {
            wv.loadUrl(resolved)
          }
        }
      },
      onOpenDevTools = {
        wv.post { callbacks.onOpenDevToolsRequested() }
      },
    )
    WebViewCompat.addWebMessageListener(
      wv,
      "cinderBrowser",
      setOf("https://cinder.internal"),
      homeListener,
    )
  }

  private fun attachClients(tab: BrowserTab) {
    tab.webView.webViewClient = CinderWebViewClient(
      context = activity.applicationContext,
      searchUrlBuilder = browserData::buildSearchUrl,
      onUrlStateChanged = { url, isLoading ->
        if (!url.isNullOrEmpty()) tab.url = url
        tab.isLoading = isLoading
        if (!isLoading) {
          try {
            CookieManager.getInstance().flush()
          } catch (_: Exception) {
          }
        }
        if (tab.isAutomation) {
          if (!url.isNullOrEmpty()) {
            if (isLoading) {
              McpHost.mcpServer.onTabNavigated(tab)
            } else {
              McpHost.mcpServer.onTabLoaded(tab)
            }
          }
        } else {
          if (!isLoading && !url.isNullOrEmpty()) {
            browserData.recordVisit(url, tab.title, tab.isPrivate)
            if (tab === activeTab()) devtoolsBridge.clearPageBuffersOnNavigation()
          }
          if (tab === activeTab()) {
            callbacks.onUrlOrLoadStateChanged(tab)
          }
        }
      },
      onSubresourceRequest = { method, url, type, status ->
        if (!tab.isAutomation && tab === activeTab()) {
          devtoolsBridge.recordNetworkFromClient(
            id = "wv_${subresourceSeq.getAndIncrement()}",
            method = method,
            url = url,
            type = type,
            status = status,
          )
        }
      },
      onUserscriptLink = if (tab.isAutomation) {
        null
      } else {
        { url -> callbacks.onUserscriptUrlRequested(url) }
      },
      onPolicyCheck = if (tab.isAutomation) {
        { url, isMainFrame ->
          McpHost.mcpServer.checkNavigationAllowed(tab.id, url, isMainFrame)
        }
      } else {
        null
      },
    )

    tab.webView.webChromeClient = object : WebChromeClient() {
      override fun onProgressChanged(view: WebView?, newProgress: Int) {
        tab.progress = newProgress
        if (!tab.isAutomation && tab === activeTab()) {
          callbacks.onProgressChanged(tab, newProgress)
        }
      }

      override fun onReceivedTitle(view: WebView?, title: String?) {
        if (!title.isNullOrBlank()) {
          tab.title = title
          if (!tab.isAutomation && !tab.isLoading && tab.url.isNotEmpty()) {
            browserData.recordVisit(tab.url, title, tab.isPrivate)
          }
        }
      }

      override fun onCreateWindow(
        view: WebView?,
        isDialog: Boolean,
        isUserGesture: Boolean,
        resultMsg: Message?,
      ): Boolean {
        if (tab.isAutomation) return false
        if (resultMsg == null) return false
        createTab(initialUrl = null, isPrivate = tab.isPrivate, select = true, windowTransport = resultMsg)
        return true
      }

      override fun onCloseWindow(window: WebView?) {
        val idx = tabs.indexOfFirst { it.webView === window }
        if (idx >= 0) closeTab(idx)
      }

      override fun onJsAlert(
        view: WebView?,
        url: String?,
        message: String?,
        result: JsResult?,
      ): Boolean {
        if (tab.isAutomation) {
          result?.cancel()
          return true
        }
        if (result == null) return false
        BrowserDialogs.showJsAlert(activity, message ?: "", result)
        return true
      }

      override fun onJsConfirm(
        view: WebView?,
        url: String?,
        message: String?,
        result: JsResult?,
      ): Boolean {
        if (tab.isAutomation) {
          result?.cancel()
          return true
        }
        if (result == null) return false
        BrowserDialogs.showJsConfirm(activity, message ?: "", result)
        return true
      }

      override fun onJsPrompt(
        view: WebView?,
        url: String?,
        message: String?,
        defaultValue: String?,
        result: JsPromptResult?,
      ): Boolean {
        if (tab.isAutomation) {
          result?.cancel()
          return true
        }
        if (result == null) return false
        BrowserDialogs.showJsPrompt(activity, message ?: "", defaultValue ?: "", result)
        return true
      }

      override fun onShowFileChooser(
        webView: WebView?,
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: FileChooserParams?,
      ): Boolean {
        if (tab.isAutomation) return false
        if (filePathCallback == null || fileChooserParams == null) return false
        return callbacks.onShowFileChooser(filePathCallback, fileChooserParams)
      }

      override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
        if (tab.isAutomation) {
          callback?.onCustomViewHidden()
          return
        }
        if (view != null && callback != null) {
          callbacks.onShowCustomView(view, callback)
        }
      }

      override fun onHideCustomView() {
        if (tab.isAutomation) return
        callbacks.onHideCustomView()
      }

      override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
        if (consoleMessage != null) {
          Log.d(
            TAG,
            "[console:${consoleMessage.messageLevel()}] ${consoleMessage.message()} " +
              "(${consoleMessage.sourceId()}:${consoleMessage.lineNumber()})",
          )
        }
        return super.onConsoleMessage(consoleMessage)
      }
    }
  }

  private fun attachLongClickAndDownload(tab: BrowserTab) {
    tab.webView.setOnLongClickListener {
      val hit = tab.webView.hitTestResult
      val type = hit.type
      val extra = hit.extra
      if ((type == WebView.HitTestResult.SRC_ANCHOR_TYPE ||
          type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE) && !extra.isNullOrEmpty()
      ) {
        BrowserDialogs.showLinkContextMenu(
          activity = activity,
          url = extra,
          onOpenNewTab = { url -> createTab(url, isPrivate = tab.isPrivate, select = true) },
          onOpenPrivateTab = { url -> createTab(url, isPrivate = true, select = true) },
        )
        true
      } else {
        false
      }
    }

    tab.webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
      val path = Uri.parse(url).path?.lowercase() ?: ""
      if (path.endsWith(".user.js")) {
        callbacks.onUserscriptUrlRequested(url)
        return@setDownloadListener
      }
      enqueueDownload(url, userAgent, contentDisposition, mimeType)
    }
  }

  private fun enqueueDownload(
    url: String,
    userAgent: String,
    contentDisposition: String?,
    mimeType: String?,
  ) {
    if (!url.startsWith("http://") && !url.startsWith("https://")) {
      Toast.makeText(activity, "Cannot download unsupported scheme", Toast.LENGTH_SHORT).show()
      return
    }
    try {
      val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
      val req = DownloadManager.Request(Uri.parse(url)).apply {
        setMimeType(mimeType)
        addRequestHeader("User-Agent", userAgent)
        CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
        setTitle(fileName)
        setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        try {
          setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
        } catch (_: Exception) {
          setDestinationInExternalFilesDir(activity, Environment.DIRECTORY_DOWNLOADS, fileName)
        }
      }
      val dm = activity.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
      dm?.enqueue(req)
      Toast.makeText(activity, "Downloading $fileName", Toast.LENGTH_SHORT).show()
    } catch (e: Exception) {
      Toast.makeText(activity, "Download failed: ${e.message}", Toast.LENGTH_SHORT).show()
    }
  }

  private fun registerScriptsForTab(tab: BrowserTab, bootstrapJs: String) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    tab.agentHandler?.remove()
    tab.agentHandler = WebViewCompat.addDocumentStartJavaScript(
      tab.webView,
      agentJs,
      setOf("*"),
    )
    registerUserscriptBootstrap(tab, bootstrapJs)
  }

  private fun registerUserscriptBootstrap(tab: BrowserTab, bootstrapJs: String) {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    tab.userscriptHandler?.remove()
    tab.userscriptHandler = WebViewCompat.addDocumentStartJavaScript(
      tab.webView,
      bootstrapJs,
      setOf("*"),
    )
  }

  companion object {
    private const val TAG = "Cinder"
  }
}

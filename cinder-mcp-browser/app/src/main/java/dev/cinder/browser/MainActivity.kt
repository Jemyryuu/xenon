package dev.cinder.browser

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.KeyEvent
import android.view.Menu
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.cinder.browser.mcp.McpHost
import dev.cinder.browser.mcp.McpServerDialog
import dev.cinder.browser.engine.Userscript
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

/**
 * Normal Chrome-shaped mobile browser shell with multi-tab browsing, bookmarks,
 * history, find-in-page, desktop-site toggle, file uploads, downloads, and
 * Cinder's first-party userscript engine + live docked DevTools.
 */
class MainActivity : Activity(), TabManager.Callbacks {

  private lateinit var btnBack: ImageButton
  private lateinit var ivSecurity: ImageView
  private lateinit var omnibox: EditText
  private lateinit var btnReload: ImageButton
  private lateinit var btnTabs: View
  private lateinit var tvTabCount: TextView
  private lateinit var btnMenu: ImageButton
  private lateinit var findBar: View
  private lateinit var etFind: EditText
  private lateinit var tvFindCount: TextView
  private lateinit var zoomBar: View
  private lateinit var btnZoomOut: ImageButton
  private lateinit var btnZoomReset: TextView
  private lateinit var btnZoomIn: ImageButton
  private lateinit var btnZoomClose: ImageButton
  private lateinit var progressBar: ProgressBar
  private lateinit var workspaceContainer: LinearLayout
  private lateinit var tabContainer: FrameLayout
  private lateinit var devtoolsSplitter: View
  private lateinit var devtoolsWebView: WebView
  private lateinit var fullscreenContainer: FrameLayout

  private lateinit var store: UserscriptStore
  private lateinit var settings: BrowserSettings
  private lateinit var browserData: BrowserDataStore
  private lateinit var devtoolsBridge: DevToolsBridge
  private lateinit var tabManager: TabManager

  private val ioExecutor = Executors.newSingleThreadExecutor()
  private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
  private var customView: View? = null
  private var customViewCallback: WebChromeClient.CustomViewCallback? = null
  private var devtoolsLoaded = false
  private var devtoolsFraction = 0.52f
  private var backCallbackRegistered = false

  private val onBackInvokedCallback: OnBackInvokedCallback? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      OnBackInvokedCallback { handleBackNavigation() }
    } else {
      null
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_main)
    applySystemBarInsets(findViewById(R.id.root_layout))
    bindViews()

    if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

    store = UserscriptStore(applicationContext)
    settings = BrowserSettings(applicationContext)
    browserData = BrowserDataStore(applicationContext)

    val placeholderWebView = WebView(this)
    devtoolsBridge = DevToolsBridge(
      pageWebView = placeholderWebView,
      devtoolsWebView = devtoolsWebView,
      store = store,
      onScriptsChanged = { tabManager.refreshUserscriptsAllTabs() },
      onToggleSize = { toggleDevToolsSize() },
      onClose = { setDevToolsOpen(false) },
    )
    placeholderWebView.destroy()

    val agentJs = applicationContext.assets.open("devtools-agent.js")
      .bufferedReader(StandardCharsets.UTF_8)
      .use { it.readText() }

    tabManager = TabManager(
      this,
      tabContainer,
      store,
      settings,
      browserData,
      devtoolsBridge,
      agentJs,
      this,
    )
    McpHost.attachTabManager(this, tabManager)

    configureDevTools()
    configureToolbar()
    configureFindBar()
    configureZoomBar()

    val initialUrl = resolveIntentUrl(intent) ?: CinderHosts.NEWTAB_INTERNAL_URL
    tabManager.createTab(initialUrl, isPrivate = false, select = true)
  }

  override fun onNewIntent(intent: Intent?) {
    super.onNewIntent(intent)
    val url = resolveIntentUrl(intent) ?: return
    tabManager.createTab(url, isPrivate = false, select = true)
  }

  @Deprecated("Fallback for API < 33")
  override fun onBackPressed() {
    if (!handleBackNavigation()) {
      @Suppress("DEPRECATION")
      super.onBackPressed()
    }
  }

  @Deprecated("Uses startActivityForResult for minSdk 26 compatibility")
  override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
    super.onActivityResult(requestCode, resultCode, data)
    if (requestCode == REQ_FILE_CHOOSER) {
      val result = WebChromeClient.FileChooserParams.parseResult(resultCode, data)
      fileChooserCallback?.onReceiveValue(result)
      fileChooserCallback = null
    }
  }

  override fun onStop() {
    if (::store.isInitialized) store.flush()
    try {
      CookieManager.getInstance().flush()
    } catch (_: Exception) {
    }
    super.onStop()
  }

  override fun onDestroy() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
      onBackInvokedCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
      backCallbackRegistered = false
    }
    ioExecutor.shutdownNow()
    McpHost.detachTabManager(tabManager)
    tabManager.destroyAll()
    devtoolsWebView.destroy()
    super.onDestroy()
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.action == KeyEvent.ACTION_DOWN) {
      if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && zoomBar.visibility == View.VISIBLE) {
        setZoomBarVisible(false)
        return true
      }
      if (event.isCtrlPressed) {
        when (event.keyCode) {
          KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD -> {
            tabManager.zoomIn()
            updateZoomBarUi()
            return true
          }

          KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
            tabManager.zoomOut()
            updateZoomBarUi()
            return true
          }

          KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> {
            tabManager.resetZoom()
            updateZoomBarUi()
            return true
          }
        }
      }
    }
    return super.dispatchKeyEvent(event)
  }

  // -- TabManager.Callbacks ------------------------------------------------

  override fun onActiveTabChanged(tab: TabManager.BrowserTab) {
    refreshToolbarForTab(tab)
    if (findBar.visibility == View.VISIBLE) closeFindBar()
  }

  override fun onTabListChanged(count: Int) {
    val visibleCount = if (::tabManager.isInitialized) tabManager.userTabs().size else count
    tvTabCount.text = if (visibleCount > 99) "99+" else visibleCount.toString()
  }

  override fun onUrlOrLoadStateChanged(tab: TabManager.BrowserTab) {
    refreshToolbarForTab(tab)
  }

  override fun onProgressChanged(tab: TabManager.BrowserTab, progress: Int) {
    if (progress in 1..99) {
      progressBar.visibility = View.VISIBLE
      progressBar.progress = progress
    } else {
      progressBar.visibility = View.GONE
    }
  }

  override fun onShowFileChooser(
    callback: ValueCallback<Array<Uri>>,
    params: WebChromeClient.FileChooserParams,
  ): Boolean {
    fileChooserCallback?.onReceiveValue(null)
    fileChooserCallback = callback
    return try {
      @Suppress("DEPRECATION")
      startActivityForResult(params.createIntent(), REQ_FILE_CHOOSER)
      true
    } catch (_: Exception) {
      fileChooserCallback = null
      false
    }
  }

  override fun onShowCustomView(view: View, callback: WebChromeClient.CustomViewCallback) {
    if (customView != null) {
      callback.onCustomViewHidden()
      return
    }
    customView = view
    customViewCallback = callback
    fullscreenContainer.addView(view)
    fullscreenContainer.visibility = View.VISIBLE
    syncBackCallback()
  }

  override fun onHideCustomView() {
    val view = customView ?: return
    fullscreenContainer.removeView(view)
    fullscreenContainer.visibility = View.GONE
    customViewCallback?.onCustomViewHidden()
    customView = null
    customViewCallback = null
    syncBackCallback()
  }

  override fun onUserscriptUrlRequested(url: String) {
    Toast.makeText(this, "Fetching userscript...", Toast.LENGTH_SHORT).show()
    ioExecutor.execute {
      val source = fetchRemoteText(url)
      runOnUiThread {
        if (source == null) {
          Toast.makeText(this, "Failed to download $url", Toast.LENGTH_SHORT).show()
          return@runOnUiThread
        }
        val preview = Userscript.tryFromSource(source, url = url)
        if (preview == null) {
          Toast.makeText(this, "No ==UserScript== header found", Toast.LENGTH_SHORT).show()
          return@runOnUiThread
        }
        BrowserDialogs.showUserscriptInstallConfirm(this, preview, url) {
          ioExecutor.execute {
            val res = store.install(source, url)
            runOnUiThread {
              when (res) {
                is UserscriptStore.InstallResult.Ok -> {
                  tabManager.refreshUserscriptsAllTabs()
                  Toast.makeText(this, "Installed ${res.script.displayName}", Toast.LENGTH_SHORT).show()
                }
                is UserscriptStore.InstallResult.Error -> {
                  Toast.makeText(this, res.message, Toast.LENGTH_LONG).show()
                }
              }
            }
          }
        }
      }
    }
  }

  override fun onOpenDevToolsRequested() {
    setDevToolsOpen(true)
  }

  // -- Setup ---------------------------------------------------------------

  private fun bindViews() {
    btnBack = findViewById(R.id.btn_back)
    ivSecurity = findViewById(R.id.iv_security)
    omnibox = findViewById(R.id.omnibox)
    btnReload = findViewById(R.id.btn_reload)
    btnTabs = findViewById(R.id.btn_tabs)
    tvTabCount = findViewById(R.id.tv_tab_count)
    btnMenu = findViewById(R.id.btn_menu)
    findBar = findViewById(R.id.find_bar)
    etFind = findViewById(R.id.et_find)
    tvFindCount = findViewById(R.id.tv_find_count)
    zoomBar = findViewById(R.id.zoom_bar)
    btnZoomOut = findViewById(R.id.btn_zoom_out)
    btnZoomReset = findViewById(R.id.btn_zoom_reset)
    btnZoomIn = findViewById(R.id.btn_zoom_in)
    btnZoomClose = findViewById(R.id.btn_zoom_close)
    progressBar = findViewById(R.id.progress_bar)
    workspaceContainer = findViewById(R.id.workspace_container)
    tabContainer = findViewById(R.id.tab_container)
    devtoolsSplitter = findViewById(R.id.devtools_splitter)
    devtoolsWebView = findViewById(R.id.devtools_webview)
    fullscreenContainer = findViewById(R.id.fullscreen_container)
  }

  private fun configureToolbar() {
    btnBack.setOnClickListener {
      val wv = tabManager.activeTab()?.webView ?: return@setOnClickListener
      if (wv.canGoBack()) wv.goBack()
    }
    btnReload.setOnClickListener {
      val tab = tabManager.activeTab() ?: return@setOnClickListener
      if (tab.isLoading) tab.webView.stopLoading() else tab.webView.reload()
    }
    btnTabs.setOnClickListener {
      val visibleTabs = tabManager.userTabs()
      val activeTab = tabManager.activeTab()
      val activeUserIndex = visibleTabs.indexOfFirst { it === activeTab }
      BrowserDialogs.showTabSwitcher(
        activity = this,
        tabs = visibleTabs,
        activeIndex = activeUserIndex,
        onSelect = { idx ->
          val chosen = visibleTabs.getOrNull(idx) ?: return@showTabSwitcher
          val realIdx = tabManager.allBrowserTabs().indexOf(chosen)
          if (realIdx >= 0) tabManager.switchTo(realIdx)
        },
        onClose = { idx ->
          val chosen = visibleTabs.getOrNull(idx) ?: return@showTabSwitcher
          val realIdx = tabManager.allBrowserTabs().indexOf(chosen)
          if (realIdx >= 0) tabManager.closeTab(realIdx)
        },
        onNewTab = { isPriv -> tabManager.createTab(isPrivate = isPriv, select = true) },
      )
    }
    btnMenu.setOnClickListener { showOverflowMenu(it) }

    omnibox.setOnEditorActionListener { _, actionId, event ->
      val isGo = actionId == EditorInfo.IME_ACTION_GO ||
        actionId == EditorInfo.IME_ACTION_DONE ||
        (event != null && event.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN)
      if (isGo) {
        submitOmnibox()
        true
      } else {
        false
      }
    }
  }

  private fun configureFindBar() {
    etFind.addTextChangedListener(object : TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
      override fun afterTextChanged(s: Editable?) {
        val wv = tabManager.activeTab()?.webView ?: return
        val q = s?.toString() ?: ""
        if (q.isEmpty()) {
          wv.clearMatches()
          tvFindCount.text = "0/0"
        } else {
          wv.setFindListener { active, total, _ ->
            val current = if (total > 0) active + 1 else 0
            tvFindCount.text = "$current/$total"
          }
          wv.findAllAsync(q)
        }
      }
    })
    findViewById<Button>(R.id.btn_find_prev).setOnClickListener {
      tabManager.activeTab()?.webView?.findNext(false)
    }
    findViewById<Button>(R.id.btn_find_next).setOnClickListener {
      tabManager.activeTab()?.webView?.findNext(true)
    }
    findViewById<ImageButton>(R.id.btn_find_close).setOnClickListener { closeFindBar() }
  }

  private fun closeFindBar() {
    tabManager.activeTab()?.webView?.clearMatches()
    etFind.setText("")
    findBar.visibility = View.GONE
    hideKeyboard(etFind)
    syncBackCallback()
  }

  private fun configureZoomBar() {
    btnZoomOut.setOnClickListener {
      tabManager.zoomOut()
      updateZoomBarUi()
    }
    btnZoomReset.setOnClickListener {
      tabManager.resetZoom()
      updateZoomBarUi()
    }
    btnZoomIn.setOnClickListener {
      tabManager.zoomIn()
      updateZoomBarUi()
    }
    btnZoomClose.setOnClickListener { setZoomBarVisible(false) }
    updateZoomBarUi()
  }

  private fun setZoomBarVisible(visible: Boolean) {
    if (visible && findBar.visibility == View.VISIBLE) closeFindBar()
    zoomBar.visibility = if (visible) View.VISIBLE else View.GONE
    if (visible) updateZoomBarUi()
    syncBackCallback()
  }

  private fun updateZoomBarUi() {
    btnZoomReset.text = "${tabManager.zoomPercent()}%"
    val canOut = tabManager.canZoomOut()
    val canIn = tabManager.canZoomIn()
    btnZoomOut.isEnabled = canOut
    btnZoomOut.alpha = if (canOut) 1.0f else 0.35f
    btnZoomIn.isEnabled = canIn
    btnZoomIn.alpha = if (canIn) 1.0f else 0.35f
  }

  private fun submitOmnibox() {
    val tab = tabManager.activeTab() ?: return
    val target = CinderHosts.resolveOmniboxInput(omnibox.text.toString(), browserData::buildSearchUrl)
    omnibox.clearFocus()
    hideKeyboard(omnibox)
    omnibox.setText(CinderHosts.displayUrl(target))
    tab.webView.loadUrl(target)
  }

  private fun showOverflowMenu(anchor: View) {
    val tab = tabManager.activeTab() ?: return
    val wv = tab.webView
    val popup = PopupMenu(this, anchor)

    popup.menu.add(0, MENU_NEW_TAB, 0, R.string.menu_new_tab)
    popup.menu.add(0, MENU_PRIVATE_TAB, 1, R.string.menu_private_tab)
    if (wv.canGoForward()) popup.menu.add(0, MENU_FORWARD, 2, R.string.menu_forward)
    popup.menu.add(0, MENU_HOME, 3, R.string.menu_home)

    val bookmarked = browserData.isBookmarked(tab.url)
    popup.menu.add(0, MENU_BOOKMARK, 4, if (bookmarked) R.string.menu_unbookmark else R.string.menu_bookmark)
    popup.menu.add(0, MENU_FIND, 5, R.string.menu_find)
    popup.menu.add(0, MENU_DESKTOP, 6, R.string.menu_desktop_site).apply {
      isCheckable = true
      isChecked = tab.desktopMode
    }
    popup.menu.add(0, MENU_ZOOM, 7, "${getString(R.string.menu_zoom)} (${tabManager.zoomPercent()}%)")
    popup.menu.add(0, MENU_SHARE, 8, R.string.menu_share)
    popup.menu.add(0, MENU_HISTORY, 9, R.string.menu_history)
    popup.menu.add(0, MENU_USERSCRIPTS, 10, R.string.menu_userscripts)
    popup.menu.add(0, MENU_DEVTOOLS, 11, if (devtoolsBridge.isOpen) "Close DevTools" else "DevTools")
    popup.menu.add(0, MENU_MCP_SERVER, 12, R.string.menu_mcp_server)

    val contextScripts = if (tab.url.isNotEmpty() && !tab.url.startsWith("https://cinder.internal")) {
      store.registry.forUrl(tab.url, includeContextMenu = true).filter { it.contextMenu }
    } else {
      emptyList()
    }
    contextScripts.forEachIndexed { idx, script ->
      popup.menu.add(Menu.NONE, MENU_CONTEXT_SCRIPT_BASE + idx, 50 + idx, "Run: ${script.displayName}")
    }

    popup.setOnMenuItemClickListener { item ->
      handleMenuSelection(item.itemId, tab, contextScripts)
    }
    popup.show()
  }

  private fun handleMenuSelection(
    itemId: Int,
    tab: TabManager.BrowserTab,
    contextScripts: List<Userscript>,
  ): Boolean {
    when (itemId) {
      MENU_NEW_TAB -> tabManager.createTab(isPrivate = false, select = true)
      MENU_PRIVATE_TAB -> tabManager.createTab(isPrivate = true, select = true)
      MENU_FORWARD -> if (tab.webView.canGoForward()) tab.webView.goForward()
      MENU_HOME -> tab.webView.loadUrl(CinderHosts.NEWTAB_INTERNAL_URL)
      MENU_BOOKMARK -> {
        val added = browserData.toggleBookmark(tab.url, tab.title)
        Toast.makeText(this, if (added) "Bookmarked" else "Bookmark removed", Toast.LENGTH_SHORT).show()
      }
      MENU_FIND -> {
        if (zoomBar.visibility == View.VISIBLE) setZoomBarVisible(false)
        findBar.visibility = View.VISIBLE
        etFind.requestFocus()
        syncBackCallback()
      }
      MENU_DESKTOP -> tabManager.toggleDesktopMode(tab)
      MENU_ZOOM -> setZoomBarVisible(zoomBar.visibility != View.VISIBLE)
      MENU_SHARE -> BrowserDialogs.shareUrl(this, tab.title, CinderHosts.displayUrl(tab.url))
      MENU_HISTORY -> tab.webView.loadUrl(CinderHosts.HISTORY_INTERNAL_URL)
      MENU_USERSCRIPTS -> tab.webView.loadUrl(CinderHosts.MANAGER_INTERNAL_URL)
      MENU_DEVTOOLS -> setDevToolsOpen(!devtoolsBridge.isOpen)
      MENU_MCP_SERVER -> McpServerDialog.show(this) {
        requestNotificationPermissionIfNeeded()
      }
      else -> {
        val script = contextScripts.getOrNull(itemId - MENU_CONTEXT_SCRIPT_BASE)
        if (script?.uuid != null) {
          store.buildContextMenuRunnerJs(script.uuid)?.let { js ->
            tab.webView.evaluateJavascript(js, null)
          }
        } else {
          return false
        }
      }
    }
    return true
  }

  // -- DevTools Split Pane -------------------------------------------------

  @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
  private fun configureDevTools() {
    devtoolsWebView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
    }
    devtoolsWebView.webViewClient = CinderWebViewClient(
      context = applicationContext,
      onUrlStateChanged = { _, _ -> },
    )
    devtoolsWebView.webChromeClient = object : WebChromeClient() {
      override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
        if (consoleMessage != null) {
          Log.d(TAG, "[devtools:${consoleMessage.messageLevel()}] ${consoleMessage.message()}")
        }
        return super.onConsoleMessage(consoleMessage)
      }
    }
    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
      WebViewCompat.addWebMessageListener(
        devtoolsWebView,
        "cinderDevTools",
        setOf("https://cinder.internal"),
        devtoolsBridge.createDevToolsListener(),
      )
    }

    devtoolsSplitter.setOnTouchListener { _, event ->
      val totalHeight = workspaceContainer.height.toFloat()
      if (totalHeight <= 0f) return@setOnTouchListener false
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
          val loc = IntArray(2)
          workspaceContainer.getLocationOnScreen(loc)
          devtoolsFraction = (1f - ((event.rawY - loc[1]) / totalHeight)).coerceIn(0.22f, 0.80f)
          applySplitWeights()
          true
        }
        else -> false
      }
    }
  }

  private fun setDevToolsOpen(open: Boolean) {
    devtoolsBridge.isOpen = open
    if (open) {
      devtoolsSplitter.visibility = View.VISIBLE
      devtoolsWebView.visibility = View.VISIBLE
      applySplitWeights()
      if (!devtoolsLoaded) {
        devtoolsLoaded = true
        devtoolsWebView.loadUrl(CinderHosts.DEVTOOLS_INTERNAL_URL)
      }
    } else {
      devtoolsSplitter.visibility = View.GONE
      devtoolsWebView.visibility = View.GONE
      applySplitWeights()
    }
    syncBackCallback()
  }

  private fun toggleDevToolsSize() {
    devtoolsFraction = if (devtoolsFraction < 0.62f) 0.72f else 0.48f
    applySplitWeights()
  }

  private fun applySplitWeights() {
    val pageLp = tabContainer.layoutParams as LinearLayout.LayoutParams
    val dtLp = devtoolsWebView.layoutParams as LinearLayout.LayoutParams
    if (devtoolsBridge.isOpen) {
      pageLp.weight = (1f - devtoolsFraction).coerceAtLeast(0.18f)
      dtLp.weight = devtoolsFraction
    } else {
      pageLp.weight = 1f
      dtLp.weight = 0f
    }
    tabContainer.layoutParams = pageLp
    devtoolsWebView.layoutParams = dtLp
  }

  // -- Toolbar & Back State ------------------------------------------------

  private fun refreshToolbarForTab(tab: TabManager.BrowserTab) {
    val display = CinderHosts.displayUrl(tab.url)
    if (!omnibox.hasFocus()) {
      omnibox.setText(if (display == CinderHosts.NEWTAB_DISPLAY_URL) "" else display)
    }

    val isHttps = tab.url.startsWith("https://") && !tab.url.startsWith("https://cinder.internal")
    ivSecurity.setImageResource(if (isHttps) R.drawable.ic_lock else R.drawable.ic_globe)
    val tintColor = when {
      tab.isPrivate -> getColor(R.color.warn)
      isHttps -> getColor(R.color.accent)
      else -> getColor(R.color.text_dim)
    }
    ivSecurity.setColorFilter(tintColor)

    btnReload.setImageResource(if (tab.isLoading) R.drawable.ic_stop else R.drawable.ic_reload)

    val canBack = tab.webView.canGoBack()
    btnBack.isEnabled = canBack
    btnBack.alpha = if (canBack) 1.0f else 0.35f
    syncBackCallback()
  }

  private fun handleBackNavigation(): Boolean {
    if (customView != null) {
      onHideCustomView()
      return true
    }
    if (findBar.visibility == View.VISIBLE) {
      closeFindBar()
      return true
    }
    if (zoomBar.visibility == View.VISIBLE) {
      setZoomBarVisible(false)
      return true
    }
    val wv = tabManager.activeTab()?.webView
    if (wv != null && wv.canGoBack()) {
      wv.goBack()
      return true
    }
    if (devtoolsBridge.isOpen) {
      setDevToolsOpen(false)
      return true
    }
    return false
  }

  private fun syncBackCallback() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val callback = onBackInvokedCallback ?: return
    val wv = tabManager.activeTab()?.webView
    val shouldIntercept = customView != null ||
      findBar.visibility == View.VISIBLE ||
      zoomBar.visibility == View.VISIBLE ||
      (wv != null && wv.canGoBack()) ||
      devtoolsBridge.isOpen
    if (shouldIntercept && !backCallbackRegistered) {
      onBackInvokedDispatcher.registerOnBackInvokedCallback(
        OnBackInvokedDispatcher.PRIORITY_DEFAULT,
        callback,
      )
      backCallbackRegistered = true
    } else if (!shouldIntercept && backCallbackRegistered) {
      onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
      backCallbackRegistered = false
    }
  }

  private fun applySystemBarInsets(root: View) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      root.setOnApplyWindowInsetsListener { v, insets ->
        val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
        v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
        insets
      }
      root.requestApplyInsets()
    } else {
      @Suppress("DEPRECATION")
      root.setOnApplyWindowInsetsListener { v, insets ->
        v.setPadding(
          insets.systemWindowInsetLeft,
          insets.systemWindowInsetTop,
          insets.systemWindowInsetRight,
          insets.systemWindowInsetBottom,
        )
        insets
      }
    }
  }

  private fun hideKeyboard(view: View) {
    val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(view.windowToken, 0)
  }

  private fun resolveIntentUrl(intent: Intent?): String? {
    if (intent?.action != Intent.ACTION_VIEW) return null
    val data = intent.dataString ?: return null
    return CinderHosts.resolveOmniboxInput(data, browserData::buildSearchUrl)
  }

  private fun fetchRemoteText(urlString: String): String? {
    var conn: HttpURLConnection? = null
    return try {
      conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 10_000
        instanceFollowRedirects = true
      }
      if (conn.responseCode !in 200..299) return null
      val buf = ByteArrayOutputStream()
      val tmp = ByteArray(8192)
      var total = 0
      conn.inputStream.use { input ->
        while (true) {
          val n = input.read(tmp)
          if (n <= 0) break
          total += n
          if (total > 2 * 1024 * 1024) return null
          buf.write(tmp, 0, n)
        }
      }
      String(buf.toByteArray(), StandardCharsets.UTF_8)
    } catch (_: Exception) {
      null
    } finally {
      conn?.disconnect()
    }
  }

  private fun requestNotificationPermissionIfNeeded() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_POST_NOTIFICATIONS)
      }
    }
  }

  companion object {
    private const val TAG = "Cinder"
    private const val REQ_FILE_CHOOSER = 1001
    private const val REQ_POST_NOTIFICATIONS = 1002
    private const val MENU_NEW_TAB = 1
    private const val MENU_PRIVATE_TAB = 2
    private const val MENU_FORWARD = 3
    private const val MENU_HOME = 4
    private const val MENU_BOOKMARK = 5
    private const val MENU_FIND = 6
    private const val MENU_DESKTOP = 7
    private const val MENU_ZOOM = 8
    private const val MENU_SHARE = 9
    private const val MENU_HISTORY = 10
    private const val MENU_USERSCRIPTS = 11
    private const val MENU_DEVTOOLS = 12
    private const val MENU_MCP_SERVER = 13
    private const val MENU_CONTEXT_SCRIPT_BASE = 100
  }
}

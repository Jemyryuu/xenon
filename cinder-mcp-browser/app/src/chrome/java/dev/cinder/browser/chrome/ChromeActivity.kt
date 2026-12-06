package dev.cinder.browser.chrome

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import dev.cinder.browser.BrowserSettings
import dev.cinder.browser.BuildConfig
import dev.cinder.browser.DevToolsBridge
import dev.cinder.browser.JsBridge
import dev.cinder.browser.R
import dev.cinder.browser.UserscriptStore
import dev.cinder.browser.WebViewDisplayController
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicLong

/**
 * Chrome-shaped single-activity browser shell hosting a WebView, omnibox,
 * tab counter, userscript dispatcher registration, and overflow sheet.
 *
 * The toolbar and overflow sheet are Chrome's, deliberately: the tab counter,
 * mic/Lens buttons, History, Downloads, Bookmarks, Settings and Help are
 * decoration and do nothing. Back/forward/reload are real and live in the
 * sheet, because Chrome does not put them in the toolbar either.
 *
 * This activity exists only in the `chrome` product flavor. The `original`
 * flavor keeps [dev.cinder.browser.MainActivity] and its own toolbar, so the
 * skin never alters the stock app's code, resources or assets.
 */
class ChromeActivity : Activity() {

  private lateinit var omnibox: EditText
  private lateinit var omniboxSecurity: ImageView
  private lateinit var btnMenu: ImageButton
  private lateinit var progressBar: ProgressBar
  private lateinit var workspaceContainer: LinearLayout
  private lateinit var webView: WebView
  private lateinit var devtoolsSplitter: View
  private lateinit var devtoolsWebView: WebView

  private lateinit var store: UserscriptStore
  private lateinit var settings: BrowserSettings
  private lateinit var displayController: WebViewDisplayController
  private lateinit var bridge: JsBridge
  private lateinit var devtoolsBridge: DevToolsBridge
  private var scriptHandler: ScriptHandler? = null
  private var devtoolsAgentHandler: ScriptHandler? = null
  private var devtoolsLoaded = false
  private var devtoolsFraction = 0.52f
  private var backCallbackRegistered = false
  private val subresourceSeq = AtomicLong(1L)

  private val onBackInvokedCallback: OnBackInvokedCallback? =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
      OnBackInvokedCallback {
        if (webView.canGoBack()) {
          webView.goBack()
        } else {
          finish()
        }
      }
    } else {
      null
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.activity_chrome)

    applySystemBarInsets(findViewById(R.id.root_layout))

    omnibox = findViewById(R.id.omnibox)
    btnMenu = findViewById(R.id.btn_menu)
    omniboxSecurity = findViewById(R.id.omnibox_security)
    progressBar = findViewById(R.id.progress_bar)
    workspaceContainer = findViewById(R.id.workspace_container)
    webView = findViewById(R.id.webview)
    devtoolsSplitter = findViewById(R.id.devtools_splitter)
    devtoolsWebView = findViewById(R.id.devtools_webview)

    store = UserscriptStore(applicationContext)
    settings = BrowserSettings(applicationContext)
    displayController = WebViewDisplayController(applicationContext, webView, settings)
    bridge = JsBridge(
      context = applicationContext,
      webView = webView,
      store = store,
      settings = settings,
      onScriptsChanged = { registerDispatcherBootstrap() },
      onSettingsChanged = { displayController.applySettings(reload = true) },
    )
    devtoolsBridge = DevToolsBridge(
      pageWebView = webView,
      devtoolsWebView = devtoolsWebView,
      store = store,
      onScriptsChanged = { registerDispatcherBootstrap() },
      onToggleSize = { toggleDevToolsSize() },
      onClose = { setDevToolsOpen(false) },
    )

    configureWebView()
    configureDevTools()
    configureToolbar()
    registerDevToolsAgent()
    registerDispatcherBootstrap()

    val initialUrl = resolveIntentUrl(intent) ?: ChromeHosts.NEWTAB_INTERNAL_URL
    navigateTo(initialUrl)
  }

  override fun onNewIntent(intent: Intent?) {
    super.onNewIntent(intent)
    val url = resolveIntentUrl(intent) ?: return
    navigateTo(url)
  }

  @Deprecated("Fallback for API < 33")
  override fun onBackPressed() {
    if (webView.canGoBack()) {
      webView.goBack()
    } else {
      @Suppress("DEPRECATION")
      super.onBackPressed()
    }
  }

  override fun onStop() {
    // The store writes synchronously on every mutation, so this is only a
    // belt-and-braces flush for the last in-memory state before the process can
    // be reclaimed.
    if (::store.isInitialized) store.flush()
    super.onStop()
  }

  override fun onDestroy() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && backCallbackRegistered) {
      onBackInvokedCallback?.let { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) }
      backCallbackRegistered = false
    }
    scriptHandler?.remove()
    scriptHandler = null
    devtoolsAgentHandler?.remove()
    devtoolsAgentHandler = null
    displayController.detach()
    devtoolsWebView.destroy()
    webView.destroy()
    super.onDestroy()
  }

  override fun dispatchKeyEvent(event: KeyEvent): Boolean {
    if (event.action == KeyEvent.ACTION_DOWN && event.isCtrlPressed) {
      when (event.keyCode) {
        KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_NUMPAD_ADD -> {
          displayController.zoomIn()
          return true
        }

        KeyEvent.KEYCODE_MINUS, KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> {
          displayController.zoomOut()
          return true
        }

        KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_NUMPAD_0 -> {
          displayController.resetZoom()
          return true
        }
      }
    }
    return super.dispatchKeyEvent(event)
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun configureWebView() {
    if (BuildConfig.DEBUG) {
      WebView.setWebContentsDebuggingEnabled(true)
    }

    webView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
    }

    displayController.configureWebViewSettings()
    displayController.applySettings(reload = false)

    webView.addJavascriptInterface(bridge, "__cinderBridge")
    webView.addJavascriptInterface(devtoolsBridge.createPageReceiver(), "__cinderDevToolsPage")

    if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
      WebViewCompat.addWebMessageListener(
        webView,
        "cinderManager",
        setOf("https://cinder.internal"),
        bridge.createManagerListener(),
      )
    } else {
      Log.e(TAG, "WEB_MESSAGE_LISTENER is not supported by this WebView")
    }

    webView.webViewClient = ChromeWebViewClient(
      context = applicationContext,
      onUrlStateChanged = { url, isLoading ->
        updateUrlUi(url, isLoading)
        if (!isLoading) devtoolsBridge.clearPageBuffersOnNavigation()
      },
      onSubresourceRequest = { method, url, type, status ->
        devtoolsBridge.recordNetworkFromClient(
          id = "wv_${subresourceSeq.getAndIncrement()}",
          method = method,
          url = url,
          type = type,
          status = status,
        )
      },
    )

    webView.webChromeClient = object : WebChromeClient() {
      override fun onProgressChanged(view: WebView?, newProgress: Int) {
        if (newProgress in 1..99) {
          progressBar.visibility = View.VISIBLE
          progressBar.progress = newProgress
        } else {
          progressBar.visibility = View.GONE
        }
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

  private fun configureToolbar() {
    btnMenu.setOnClickListener { showOverflowMenu() }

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

    updateOmniboxDecoration(null)
  }

  private fun submitOmnibox() {
    val target = ChromeHosts.resolveOmniboxInput(omnibox.text.toString())
    omnibox.clearFocus()
    val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(omnibox.windowToken, 0)
    navigateTo(target)
  }

  private fun navigateTo(url: String) {
    omnibox.setText(displayForOmnibox(url))
    webView.loadUrl(url)
  }

  /**
   * Chrome leaves the omnibox empty on the new tab page so the placeholder
   * shows, and prints the address everywhere else.
   */
  private fun displayForOmnibox(url: String): String =
    if (url.startsWith(ChromeHosts.NEWTAB_INTERNAL_URL)) "" else ChromeHosts.displayUrl(url)

  private fun registerDevToolsAgent() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
    val agentJs = applicationContext.assets.open("devtools-agent.js")
      .bufferedReader(StandardCharsets.UTF_8)
      .use { it.readText() }
    devtoolsAgentHandler?.remove()
    devtoolsAgentHandler = WebViewCompat.addDocumentStartJavaScript(
      webView,
      agentJs,
      setOf("*"),
    )
  }

  @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
  private fun configureDevTools() {
    devtoolsWebView.settings.apply {
      javaScriptEnabled = true
      domStorageEnabled = true
    }
    devtoolsWebView.webViewClient = ChromeWebViewClient(applicationContext, { _, _ -> })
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
          val relY = event.rawY - loc[1]
          val nextFraction = (1f - (relY / totalHeight)).coerceIn(0.22f, 0.80f)
          devtoolsFraction = nextFraction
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
        devtoolsWebView.loadUrl(ChromeHosts.DEVTOOLS_INTERNAL_URL)
      }
    } else {
      devtoolsSplitter.visibility = View.GONE
      devtoolsWebView.visibility = View.GONE
      applySplitWeights()
    }
  }

  private fun toggleDevToolsSize() {
    devtoolsFraction = if (devtoolsFraction < 0.62f) 0.72f else 0.48f
    applySplitWeights()
  }

  private fun applySplitWeights() {
    val pageLp = webView.layoutParams as LinearLayout.LayoutParams
    val dtLp = devtoolsWebView.layoutParams as LinearLayout.LayoutParams
    if (devtoolsBridge.isOpen) {
      pageLp.weight = (1f - devtoolsFraction).coerceAtLeast(0.18f)
      dtLp.weight = devtoolsFraction
    } else {
      pageLp.weight = 1f
      dtLp.weight = 0f
    }
    webView.layoutParams = pageLp
    devtoolsWebView.layoutParams = dtLp
  }

  private fun registerDispatcherBootstrap() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
      Log.e(TAG, "DOCUMENT_START_SCRIPT is not supported by this WebView")
      return
    }
    scriptHandler?.remove()
    scriptHandler = WebViewCompat.addDocumentStartJavaScript(
      webView,
      store.buildBootstrapJs(),
      setOf("*"),
    )
    Log.i(TAG, "Registered document-start dispatcher (${store.registry.enabled().size} enabled scripts)")
  }

  private sealed interface SheetEntry
  private class SheetAction(val icon: Int, val label: String, val run: () -> Unit) : SheetEntry
  private class SheetToggle(
    val icon: Int,
    val label: String,
    val checked: Boolean,
    val run: () -> Unit,
  ) : SheetEntry
  private object SheetZoom : SheetEntry
  private object SheetDivider : SheetEntry

  private fun showOverflowMenu() {
    val currentUrl = webView.url ?: ""
    val contextScripts = if (currentUrl.isNotEmpty() && !currentUrl.startsWith("https://cinder.internal")) {
      store.registry.forUrl(currentUrl, includeContextMenu = true).filter { it.contextMenu }
    } else {
      emptyList()
    }

    val entries = mutableListOf<SheetEntry>()

    entries += SheetAction(R.drawable.ic_new_tab, getString(R.string.menu_new_tab)) {
      navigateTo(ChromeHosts.NEWTAB_INTERNAL_URL)
    }

    // Chrome's own entries. There is no tab model, history store, download
    // manager, bookmark store, settings screen or help centre behind them, so
    // they close the sheet and nothing else. Decoration, on purpose.
    entries += SheetAction(R.drawable.ic_incognito, getString(R.string.menu_new_incognito)) {}
    entries += SheetDivider
    entries += SheetAction(R.drawable.ic_history, getString(R.string.menu_history)) {}
    entries += SheetAction(R.drawable.ic_download, getString(R.string.menu_downloads)) {}
    entries += SheetAction(R.drawable.ic_star, getString(R.string.menu_bookmarks)) {}
    entries += SheetDivider
    entries += SheetAction(R.drawable.ic_settings, getString(R.string.menu_settings)) {}
    entries += SheetAction(R.drawable.ic_help, getString(R.string.menu_help)) {}
    entries += SheetDivider

    // Real entries.
    entries += SheetToggle(
      icon = R.drawable.ic_desktop,
      label = getString(R.string.menu_desktop_site),
      checked = displayController.isDesktopMode(),
    ) {
      displayController.toggleDesktopMode()
    }
    entries += SheetZoom
    entries += SheetDivider
    entries += SheetAction(
      R.drawable.ic_terminal,
      getString(if (devtoolsBridge.isOpen) R.string.menu_devtools_close else R.string.menu_devtools),
    ) {
      setDevToolsOpen(!devtoolsBridge.isOpen)
    }
    entries += SheetAction(R.drawable.ic_extension, getString(R.string.menu_userscripts)) {
      navigateTo(ChromeHosts.MANAGER_INTERNAL_URL)
    }
    entries += SheetAction(R.drawable.ic_bug, getString(R.string.menu_test_page)) {
      navigateTo(ChromeHosts.TEST_PAGE_URL)
    }
    entries += SheetDivider
    entries += SheetAction(R.drawable.ic_reload, getString(R.string.ui_reload)) {
      webView.reload()
    }
    entries += SheetAction(R.drawable.ic_forward, getString(R.string.ui_forward)) {
      if (webView.canGoForward()) webView.goForward()
    }

    for (script in contextScripts) {
      entries += SheetAction(0, "Run: ${script.displayName}") {
        script.uuid?.let { uuid ->
          store.buildContextMenuRunnerJs(uuid)?.let { js -> webView.evaluateJavascript(js, null) }
        }
      }
    }

    showMenuSheet(entries)
  }

  private fun showMenuSheet(entries: List<SheetEntry>) {
    val dialog = Dialog(this)
    dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

    val content = layoutInflater.inflate(R.layout.menu_sheet, null)
    val container = content.findViewById<LinearLayout>(R.id.menu_items)
    for (entry in entries) {
      when (entry) {
        is SheetDivider -> {
          container.addView(layoutInflater.inflate(R.layout.menu_divider, container, false))
        }

        is SheetAction -> {
          val row = layoutInflater.inflate(R.layout.menu_row, container, false)
          val icon = row.findViewById<ImageView>(R.id.menu_row_icon)
          if (entry.icon == 0) icon.visibility = View.INVISIBLE else icon.setImageResource(entry.icon)
          row.findViewById<TextView>(R.id.menu_row_label).text = entry.label
          row.setOnClickListener {
            dialog.dismiss()
            entry.run()
          }
          container.addView(row)
        }

        is SheetToggle -> {
          val row = layoutInflater.inflate(R.layout.menu_row_toggle, container, false)
          val icon = row.findViewById<ImageView>(R.id.menu_row_icon)
          icon.setImageResource(entry.icon)
          row.findViewById<TextView>(R.id.menu_row_label).text = entry.label
          val checkbox = row.findViewById<CheckBox>(R.id.menu_row_checkbox)
          checkbox.isChecked = entry.checked
          row.setOnClickListener {
            dialog.dismiss()
            entry.run()
          }
          container.addView(row)
        }

        is SheetZoom -> {
          val row = layoutInflater.inflate(R.layout.menu_row_zoom, container, false)
          val btnOut = row.findViewById<ImageButton>(R.id.menu_zoom_out)
          val btnReset = row.findViewById<TextView>(R.id.menu_zoom_reset)
          val btnIn = row.findViewById<ImageButton>(R.id.menu_zoom_in)

          fun syncZoomRow() {
            btnReset.text = "${displayController.zoomPercent()}%"
            val canOut = displayController.canZoomOut()
            val canIn = displayController.canZoomIn()
            btnOut.isEnabled = canOut
            btnOut.alpha = if (canOut) 1.0f else 0.35f
            btnIn.isEnabled = canIn
            btnIn.alpha = if (canIn) 1.0f else 0.35f
          }

          btnOut.setOnClickListener {
            displayController.zoomOut()
            syncZoomRow()
          }
          btnReset.setOnClickListener {
            displayController.resetZoom()
            syncZoomRow()
          }
          btnIn.setOnClickListener {
            displayController.zoomIn()
            syncZoomRow()
          }
          syncZoomRow()
          container.addView(row)
        }
      }
    }
    dialog.setContentView(content)

    val window = dialog.window ?: return
    window.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
    window.setGravity(Gravity.BOTTOM)
    window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
    window.attributes = window.attributes.apply { dimAmount = 0.42f }
    dialog.show()
    window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.WRAP_CONTENT)
  }

  private fun updateUrlUi(url: String?, @Suppress("UNUSED_PARAMETER") isLoading: Boolean) {
    if (!url.isNullOrEmpty() && !omnibox.hasFocus()) {
      omnibox.setText(displayForOmnibox(url))
    }
    updateOmniboxDecoration(url)
    syncBackCallback()
  }

  /**
   * Chrome shows a padlock on https and an information mark on anything else,
   * and drops the mark entirely on its own internal pages.
   */
  private fun updateOmniboxDecoration(url: String?) {
    val target = url ?: return
    val internal = target.startsWith("https://cinder.internal")
    omniboxSecurity.visibility = if (internal) View.INVISIBLE else View.VISIBLE
    if (!internal) {
      omniboxSecurity.setImageResource(
        if (target.startsWith("https://")) R.drawable.ic_lock else R.drawable.ic_info,
      )
    }
    val start = dp(if (internal) 18 else 38)
    omnibox.setPaddingRelative(start, omnibox.paddingTop, omnibox.paddingEnd, omnibox.paddingBottom)
  }

  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

  private fun syncBackCallback() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val callback = onBackInvokedCallback ?: return
    val shouldIntercept = webView.canGoBack()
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

  private fun resolveIntentUrl(intent: Intent?): String? {
    if (intent?.action != Intent.ACTION_VIEW) return null
    val data = intent.dataString ?: return null
    return ChromeHosts.resolveOmniboxInput(data)
  }

  companion object {
    private const val TAG = "Cinder"
  }
}

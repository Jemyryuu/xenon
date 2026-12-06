package dev.cinder.browser.mcp

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.cinder.browser.TabManager
import dev.cinder.browser.automation.AutomationAuditLog
import dev.cinder.browser.automation.AutomationHostMode
import dev.cinder.browser.automation.AutomationTabHost
import dev.cinder.browser.automation.HeadlessServiceTabHost
import dev.cinder.browser.automation.WifiNetworkPinner
import java.lang.ref.WeakReference

/**
 * Process-wide coordinator wiring [McpSettingsStore], [McpServer],
 * [McpBrowserService], [WifiNetworkPinner], and [TabManager].
 */
object McpHost {

  private val initLock = Any()
  private val fallbackHostLock = Any()
  @Volatile private var initialized = false
  @Volatile private var appContext: Context? = null
  @Volatile private var tabManagerRef: WeakReference<TabManager>? = null
  @Volatile private var serviceRef: WeakReference<McpBrowserService>? = null
  @Volatile private var fallbackHeadlessHost: HeadlessServiceTabHost? = null

  lateinit var settings: McpSettingsStore
    private set

  lateinit var auditLog: AutomationAuditLog
    private set

  lateinit var wifiPinner: WifiNetworkPinner
    private set

  lateinit var mcpServer: McpServer
    private set

  fun ensureInitialized(context: Context) {
    if (initialized) return
    synchronized(initLock) {
      if (initialized) return
      val appCtx = context.applicationContext
      appContext = appCtx
      settings = McpSettingsStore(appCtx)
      auditLog = AutomationAuditLog(appCtx)
      wifiPinner = WifiNetworkPinner(appCtx)
      mcpServer = McpServer(
        settings = settings,
        auditLog = auditLog,
        tabHostProvider = { resolveActiveTabHost() },
        isHostAttachedProvider = { isActiveHostAttached() },
        onStatusChanged = { label ->
          serviceRef?.get()?.updateNotification(label)
        },
      )
      initialized = true
    }
  }

  fun resolveActiveTabHost(): AutomationTabHost? {
    if (!initialized) return null
    return when (settings.hostMode) {
      AutomationHostMode.ACTIVITY -> tabManagerRef?.get()
      AutomationHostMode.SERVICE -> {
        serviceRef?.get()?.let { return it.getOrCreateHeadlessHost() }
        val ctx = appContext ?: return null
        try {
          McpBrowserService.start(ctx)
        } catch (_: Exception) {
        }
        synchronized(fallbackHostLock) {
          fallbackHeadlessHost ?: HeadlessServiceTabHost(ctx).also { fallbackHeadlessHost = it }
        }
      }
    }
  }

  fun isActiveHostAttached(): Boolean {
    if (!initialized) return false
    return when (settings.hostMode) {
      AutomationHostMode.ACTIVITY -> tabManagerRef?.get() != null
      AutomationHostMode.SERVICE -> serviceRef?.get() != null || fallbackHeadlessHost != null || appContext != null
    }
  }

  fun setHostMode(mode: AutomationHostMode) {
    if (!initialized) return
    val previous = settings.hostMode
    if (previous == mode) return
    closeTabsOnHost(previous)
    settings.hostMode = mode
    serviceRef?.get()?.updateNotification(null)
    auditLog.append("mcp", null, "hostMode.set", result = mode.wireValue)
  }

  private fun closeTabsOnHost(mode: AutomationHostMode) {
    val hostToClose: AutomationTabHost? = when (mode) {
      AutomationHostMode.ACTIVITY -> tabManagerRef?.get()
      AutomationHostMode.SERVICE -> serviceRef?.get()?.peekHeadlessHost() ?: fallbackHeadlessHost
    }
    if (hostToClose != null) {
      val closeAction = { hostToClose.closeAllAutomationTabs() }
      if (Looper.myLooper() == Looper.getMainLooper()) {
        closeAction()
      } else {
        Handler(Looper.getMainLooper()).post(closeAction)
      }
    }
  }

  fun attachTabManager(context: Context, tabManager: TabManager) {
    ensureInitialized(context)
    tabManagerRef = WeakReference(tabManager)
    if (settings.enabled && !mcpServer.isRunning()) {
      try {
        McpBrowserService.start(context.applicationContext)
      } catch (_: Exception) {
        mcpServer.start()
      }
    }
    if (settings.pinWifiEnabled) {
      wifiPinner.setPinned(true)
    }
  }

  fun detachTabManager(tabManager: TabManager) {
    if (tabManagerRef?.get() === tabManager) {
      tabManagerRef = null
    }
  }

  fun attachService(service: McpBrowserService) {
    serviceRef = WeakReference(service)
    val leftover = synchronized(fallbackHostLock) {
      val cur = fallbackHeadlessHost
      fallbackHeadlessHost = null
      cur
    }
    if (leftover != null) {
      Handler(Looper.getMainLooper()).post { leftover.closeAllAutomationTabs() }
    }
  }

  fun detachService(service: McpBrowserService) {
    if (serviceRef?.get() === service) {
      serviceRef = null
    }
  }
}

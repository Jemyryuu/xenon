package dev.cinder.browser.automation

import android.webkit.WebView

/**
 * Selects where automation [WebView] instances live:
 * - [SERVICE]: Headless inside [AutomationService], surviving [dev.cinder.browser.MainActivity] destruction.
 * - [ACTIVITY]: Hosted inside [dev.cinder.browser.MainActivity] via [dev.cinder.browser.TabManager].
 */
enum class AutomationHostMode(val wireValue: String) {
  SERVICE("service"),
  ACTIVITY("activity");

  companion object {
    val DEFAULT: AutomationHostMode = SERVICE

    fun fromWireValue(raw: String?): AutomationHostMode {
      val normalized = raw?.trim()?.lowercase() ?: return DEFAULT
      return entries.firstOrNull { it.wireValue == normalized } ?: DEFAULT
    }
  }
}

data class AutomationTabSummary(
  val id: Long,
  val url: String,
  val title: String,
  val isAutomation: Boolean,
)

interface AutomationTabHandle {
  val id: Long
  val webView: WebView
  val url: String
  val title: String
  val isLoading: Boolean
  val isAutomation: Boolean
}

interface AutomationTabHost {
  fun createAutomationTab(url: String, isPrivate: Boolean = false): AutomationTabHandle
  fun tabById(id: Long): AutomationTabHandle?
  fun allTabs(): List<AutomationTabSummary>
  fun automationTabCount(): Int
  fun closeAutomationTabById(id: Long): Boolean
  fun closeAllAutomationTabs()
}

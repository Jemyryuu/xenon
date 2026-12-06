package dev.cinder.browser.mcp

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import dev.cinder.browser.automation.AutomationHostMode
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Native dialog opened from Cinder MCP's overflow menu ("MCP Server") to
 * start/stop the built-in MCP server, pick loopback vs LAN bind, configure
 * optional Bearer auth, choose Service vs Activity host mode, and copy
 * ready-to-use MCP client URL / JSON config.
 */
object McpServerDialog {

  fun show(activity: Activity, onRequestNotificationPermission: () -> Unit) {
    McpHost.ensureInitialized(activity)
    val settings = McpHost.settings
    val server = McpHost.mcpServer

    val pad = (16 * activity.resources.displayMetrics.density).toInt()
    val root = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad, pad / 2, pad, pad / 2)
    }

    val statusText = TextView(activity).apply {
      textSize = 12f
      typeface = Typeface.MONOSPACE
      setTextIsSelectable(true)
    }

    val enableSwitch = Switch(activity).apply {
      text = "Enable MCP Server (port ${settings.port})"
      isChecked = settings.enabled
    }

    val lanSwitch = Switch(activity).apply {
      text = "Allow LAN access (0.0.0.0)"
      isChecked = settings.allowLan
    }

    val authSwitch = Switch(activity).apply {
      text = "Require Bearer Auth Token"
      isChecked = settings.requireAuth
    }

    val wifiPinSwitch = Switch(activity).apply {
      text = "Pin Browser to Wi-Fi LAN"
      isChecked = settings.pinWifiEnabled
    }

    val modeLabel = TextView(activity).apply {
      text = "Automation Tab Host Mode"
      textSize = 12f
      setPadding(0, pad / 2, 0, pad / 4)
    }
    val rbService = RadioButton(activity).apply {
      id = android.view.View.generateViewId()
      text = "Service (Headless background)"
    }
    val rbActivity = RadioButton(activity).apply {
      id = android.view.View.generateViewId()
      text = "Activity (MainActivity tab)"
    }
    val modeGroup = RadioGroup(activity).apply {
      orientation = RadioGroup.VERTICAL
      addView(rbService)
      addView(rbActivity)
      check(if (settings.hostMode == AutomationHostMode.SERVICE) rbService.id else rbActivity.id)
    }

    fun displayHost(): String =
      if (settings.allowLan) findDeviceIpv4() ?: "127.0.0.1" else "127.0.0.1"

    var updatingControls = false
    fun refresh() {
      updatingControls = true
      val running = server.isRunning()
      val host = displayHost()
      val mode = settings.hostMode
      val attached = McpHost.isActiveHostAttached()
      statusText.text = buildString {
        appendLine("Status: ${if (running) "RUNNING" else "STOPPED"}")
        appendLine("Streamable HTTP: ${settings.endpointUrl(host)}")
        appendLine("Legacy SSE:      ${settings.legacySseUrl(host)}")
        appendLine("Bind: ${settings.bindAddress}:${settings.port} | Sessions: ${server.activeSessionCount()}")
        appendLine("Host Mode: ${mode.wireValue} (${if (attached) "attached" else "detached"})")
        appendLine("Wi-Fi LAN pin: ${McpHost.wifiPinner.currentStatus()}")
        if (settings.requireAuth) {
          append("Bearer Token: ${settings.getOrCreateAuthToken()}")
        } else {
          append("Auth: Off (loopback open)")
        }
      }
      enableSwitch.isChecked = settings.enabled
      lanSwitch.isChecked = settings.allowLan
      authSwitch.isChecked = settings.requireAuth
      wifiPinSwitch.isChecked = settings.pinWifiEnabled
      modeGroup.check(if (mode == AutomationHostMode.SERVICE) rbService.id else rbActivity.id)
      updatingControls = false
    }

    fun scheduleRefresh() {
      root.postDelayed({ if (root.isAttachedToWindow) refresh() }, 250L)
      root.postDelayed({ if (root.isAttachedToWindow) refresh() }, 700L)
    }

    enableSwitch.setOnCheckedChangeListener { _, checked ->
      if (updatingControls) return@setOnCheckedChangeListener
      settings.enabled = checked
      if (checked) {
        onRequestNotificationPermission()
        McpBrowserService.start(activity.applicationContext)
      } else {
        McpBrowserService.stop(activity.applicationContext)
      }
      refresh()
      scheduleRefresh()
    }

    lanSwitch.setOnCheckedChangeListener { _, checked ->
      if (updatingControls) return@setOnCheckedChangeListener
      settings.allowLan = checked
      server.restartIfRunning()
      refresh()
      scheduleRefresh()
    }

    authSwitch.setOnCheckedChangeListener { _, checked ->
      if (updatingControls) return@setOnCheckedChangeListener
      settings.requireAuth = checked
      if (checked) settings.getOrCreateAuthToken()
      refresh()
    }

    wifiPinSwitch.setOnCheckedChangeListener { _, checked ->
      if (updatingControls) return@setOnCheckedChangeListener
      settings.pinWifiEnabled = checked
      McpHost.wifiPinner.setPinned(checked)
      refresh()
      scheduleRefresh()
    }

    modeGroup.setOnCheckedChangeListener { _, checkedId ->
      if (updatingControls) return@setOnCheckedChangeListener
      val mode = if (checkedId == rbActivity.id) AutomationHostMode.ACTIVITY else AutomationHostMode.SERVICE
      McpHost.setHostMode(mode)
      refresh()
    }

    val btnRow = LinearLayout(activity).apply {
      orientation = LinearLayout.HORIZONTAL
      setPadding(0, pad / 2, 0, 0)
    }
    val copyUrlBtn = Button(activity).apply {
      text = "Copy URL"
      setOnClickListener {
        val url = settings.endpointUrl(displayHost())
        copyToClipboard(activity, "Cinder MCP URL", url)
        Toast.makeText(activity, "Copied $url", Toast.LENGTH_SHORT).show()
      }
    }
    val copyCfgBtn = Button(activity).apply {
      text = "Copy Config"
      setOnClickListener {
        val cfg = settings.buildClientConfigJson(displayHost())
        copyToClipboard(activity, "Cinder MCP Config", cfg)
        Toast.makeText(activity, "MCP client config JSON copied", Toast.LENGTH_SHORT).show()
      }
    }
    val regenBtn = Button(activity).apply {
      text = "New Token"
      setOnClickListener {
        settings.requireAuth = true
        val tok = settings.regenerateAuthToken()
        copyToClipboard(activity, "Cinder MCP Token", tok)
        Toast.makeText(activity, "New bearer token generated & copied", Toast.LENGTH_SHORT).show()
        refresh()
      }
    }
    btnRow.addView(copyUrlBtn)
    btnRow.addView(copyCfgBtn)
    btnRow.addView(regenBtn)

    root.addView(enableSwitch)
    root.addView(lanSwitch)
    root.addView(authSwitch)
    root.addView(wifiPinSwitch)
    root.addView(modeLabel)
    root.addView(modeGroup)
    root.addView(statusText)
    root.addView(btnRow)
    refresh()

    val scroll = ScrollView(activity).apply {
      addView(
        root,
        ViewGroup.LayoutParams(
          ViewGroup.LayoutParams.MATCH_PARENT,
          ViewGroup.LayoutParams.WRAP_CONTENT,
        ),
      )
    }

    val wifiListener: (String) -> Unit = {
      root.post { if (root.isAttachedToWindow) refresh() }
    }
    McpHost.wifiPinner.addStatusListener(wifiListener)

    AlertDialog.Builder(activity)
      .setTitle("MCP Server")
      .setView(scroll)
      .setNeutralButton("Audit Log") { _, _ -> showAuditLog(activity) }
      .setPositiveButton("Done", null)
      .setOnDismissListener { McpHost.wifiPinner.removeStatusListener(wifiListener) }
      .show()
  }

  private fun showAuditLog(activity: Activity) {
    val lines = McpHost.auditLog.readTail(80)
    val content = if (lines.isEmpty()) {
      "No MCP audit events recorded yet.\nFile: ${McpHost.auditLog.filePath()}"
    } else {
      lines.joinToString("\n")
    }
    val pad = (14 * activity.resources.displayMetrics.density).toInt()
    val tv = TextView(activity).apply {
      text = content
      textSize = 11f
      typeface = Typeface.MONOSPACE
      setPadding(pad, pad, pad, pad)
      setTextIsSelectable(true)
    }
    val scroll = ScrollView(activity).apply { addView(tv) }
    AlertDialog.Builder(activity)
      .setTitle("MCP Audit Log")
      .setView(scroll)
      .setPositiveButton("Close", null)
      .show()
  }

  private fun findDeviceIpv4(): String? = try {
    val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
    ifaces
      .filter { it.isUp && !it.isLoopback }
      .flatMap { it.inetAddresses.toList() }
      .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
      ?.hostAddress
  } catch (_: Exception) {
    null
  }

  private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
  }
}

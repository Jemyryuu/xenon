package dev.cinder.browser

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.cinder.browser.engine.Userscript

/**
 * Native Android dialogs for standard browser interactions: JS alert/confirm/prompt,
 * link long-press actions, `.user.js` install confirmation, and Tab Switcher.
 */
object BrowserDialogs {

  fun showJsAlert(activity: Activity, message: String, result: JsResult) {
    AlertDialog.Builder(activity)
      .setMessage(message)
      .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
      .setOnCancelListener { result.cancel() }
      .show()
  }

  fun showJsConfirm(activity: Activity, message: String, result: JsResult) {
    AlertDialog.Builder(activity)
      .setMessage(message)
      .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
      .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
      .setOnCancelListener { result.cancel() }
      .show()
  }

  fun showJsPrompt(
    activity: Activity,
    message: String,
    defaultValue: String,
    result: JsPromptResult,
  ) {
    val input = EditText(activity).apply { setText(defaultValue) }
    AlertDialog.Builder(activity)
      .setMessage(message)
      .setView(input)
      .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
      .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
      .setOnCancelListener { result.cancel() }
      .show()
  }

  fun showLinkContextMenu(
    activity: Activity,
    url: String,
    onOpenNewTab: (String) -> Unit,
    onOpenPrivateTab: (String) -> Unit,
  ) {
    val options = arrayOf(
      "Open in new tab",
      "Open in private tab",
      "Copy link address",
      "Share link",
    )
    AlertDialog.Builder(activity)
      .setTitle(url)
      .setItems(options) { _, which ->
        when (which) {
          0 -> onOpenNewTab(url)
          1 -> onOpenPrivateTab(url)
          2 -> {
            val cb = activity.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cb?.setPrimaryClip(ClipData.newPlainText("URL", url))
            Toast.makeText(activity, "Link copied", Toast.LENGTH_SHORT).show()
          }
          3 -> shareUrl(activity, url, url)
        }
      }
      .show()
  }

  fun showUserscriptInstallConfirm(
    activity: Activity,
    preview: Userscript,
    sourceUrl: String,
    onConfirm: () -> Unit,
  ) {
    val targets = (preview.metadata.matches + preview.metadata.includes)
      .ifEmpty { listOf("* (all websites)") }
      .joinToString("\n")
    val grants = preview.grants.ifEmpty { listOf("none") }.joinToString(", ")
    val body = buildString {
      if (preview.version.isNotEmpty()) append("Version: ${preview.version}\n")
      if (preview.metadata.description.isNotEmpty()) append("${preview.metadata.description}\n\n")
      append("Runs on:\n$targets\n\n")
      append("Grants: $grants\n")
      append("Source: $sourceUrl")
    }
    AlertDialog.Builder(activity)
      .setTitle("Install ${preview.displayName}?")
      .setMessage(body)
      .setPositiveButton("Install") { _, _ -> onConfirm() }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
  }

  fun showTabSwitcher(
    activity: Activity,
    tabs: List<TabManager.BrowserTab>,
    activeIndex: Int,
    onSelect: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onNewTab: (isPrivate: Boolean) -> Unit,
  ) {
    val labels = tabs.mapIndexed { idx, tab ->
      val prefix = buildString {
        if (idx == activeIndex) append("● ")
        if (tab.isPrivate) append("[Private] ")
      }
      val title = tab.title.ifBlank { CinderHosts.displayUrl(tab.url).ifBlank { "New Tab" } }
      "$prefix$title"
    }.toTypedArray()

    val container = LinearLayout(activity).apply {
      orientation = LinearLayout.VERTICAL
      val pad = (16 * activity.resources.displayMetrics.density).toInt()
      setPadding(pad, pad / 2, pad, 0)
    }
    if (tabs.isNotEmpty()) {
      tabs.forEachIndexed { idx, tab ->
        val row = LinearLayout(activity).apply {
          orientation = LinearLayout.HORIZONTAL
          val rowPad = (10 * activity.resources.displayMetrics.density).toInt()
          setPadding(rowPad, rowPad, rowPad, rowPad)
        }
        val titleView = TextView(activity).apply {
          text = labels[idx]
          textSize = 14f
          setSingleLine(true)
          layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeView = TextView(activity).apply {
          text = "  ✕  "
          textSize = 15f
        }
        row.addView(titleView)
        row.addView(closeView)
        container.addView(row)
      }
    }

    lateinit var dialog: AlertDialog
    dialog = AlertDialog.Builder(activity)
      .setTitle("Tabs (${tabs.size})")
      .setView(container)
      .setPositiveButton("+ New Tab") { _, _ -> onNewTab(false) }
      .setNeutralButton("+ Private Tab") { _, _ -> onNewTab(true) }
      .setNegativeButton("Close", null)
      .create()

    for (i in 0 until container.childCount) {
      val row = container.getChildAt(i) as LinearLayout
      row.getChildAt(0).setOnClickListener {
        dialog.dismiss()
        onSelect(i)
      }
      row.getChildAt(1).setOnClickListener {
        dialog.dismiss()
        onClose(i)
      }
    }
    dialog.show()
  }

  fun shareUrl(activity: Activity, title: String, url: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
      type = "text/plain"
      putExtra(Intent.EXTRA_SUBJECT, title)
      putExtra(Intent.EXTRA_TEXT, url)
    }
    activity.startActivity(Intent.createChooser(intent, "Share link"))
  }
}

package dev.cinder.browser

import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque

/**
 * Live bidirectional DevTools broker connecting the inspected `pageWebView`
 * and the docked `devtoolsWebView` (`https://cinder.internal/devtools`).
 *
 * Keeps bounded ring buffers for console messages and network requests so
 * events captured before opening DevTools appear immediately on open.
 */
class DevToolsBridge(
  pageWebView: WebView,
  private val devtoolsWebView: WebView,
  private val store: UserscriptStore,
  private val onScriptsChanged: () -> Unit,
  private val onToggleSize: () -> Unit,
  private val onClose: () -> Unit,
) {

  @Volatile
  private var activePageWebView: WebView = pageWebView

  private val consoleBuffer = ArrayDeque<JSONObject>(MAX_ENTRIES)
  private val networkBuffer = ArrayDeque<JSONObject>(MAX_ENTRIES)
  private val lock = Any()

  @Volatile
  var isOpen: Boolean = false

  fun setActivePageWebView(webView: WebView) {
    activePageWebView = webView
    clearPageBuffersOnNavigation()
  }

  /** Page-side `@JavascriptInterface` (`__cinderDevToolsPage`) receiving live events. */
  inner class PageReceiver(private val sourceWebView: WebView) {
    @JavascriptInterface
    fun postEvent(type: String, payloadJson: String) {
      if (sourceWebView !== activePageWebView) return
      val payload = try {
        JSONObject(payloadJson)
      } catch (_: Exception) {
        return
      }
      when (type) {
        "console" -> recordConsole(payload)
        "network" -> recordNetwork(payload)
        "domChanged", "nodePicked" -> emitToDevTools(type, payload)
      }
    }
  }

  fun createPageReceiver(sourceWebView: WebView = activePageWebView): PageReceiver =
    PageReceiver(sourceWebView)

  fun recordNetworkFromClient(
    id: String,
    method: String,
    url: String,
    type: String,
    status: Int,
  ) {
    val obj = JSONObject().apply {
      put("id", id)
      put("method", method)
      put("url", url)
      put("type", type)
      put("status", status)
      put("durationMs", 0)
      put("source", "webview")
      put("timestamp", System.currentTimeMillis())
    }
    recordNetwork(obj)
  }

  fun clearPageBuffersOnNavigation() {
    emitToDevTools("navigated", JSONObject().apply {
      put("timestamp", System.currentTimeMillis())
    })
  }

  fun createDevToolsListener(): WebViewCompat.WebMessageListener =
    WebViewCompat.WebMessageListener { _, message, sourceOrigin, isMainFrame, replyProxy ->
      if (!isMainFrame || sourceOrigin.toString() != "https://cinder.internal") {
        return@WebMessageListener
      }
      val text = message.data ?: return@WebMessageListener
      val req = try {
        JSONObject(text)
      } catch (_: Exception) {
        return@WebMessageListener
      }

      val id = req.optString("id", "")
      val action = req.optString("action", "")

      when (action) {
        "init" -> {
          val reply = JSONObject().apply {
            put("id", id)
            put("ok", true)
            synchronized(lock) {
              put("console", JSONArray(consoleBuffer.toList()))
              put("network", JSONArray(networkBuffer.toList()))
            }
          }
          replyProxy.postMessage(reply.toString())
        }

        "clearConsole" -> {
          synchronized(lock) { consoleBuffer.clear() }
          replyProxy.postMessage(JSONObject().apply { put("id", id); put("ok", true) }.toString())
        }

        "clearNetwork" -> {
          synchronized(lock) { networkBuffer.clear() }
          replyProxy.postMessage(JSONObject().apply { put("id", id); put("ok", true) }.toString())
        }

        "toggleSize" -> {
          devtoolsWebView.post { onToggleSize() }
          replyProxy.postMessage(JSONObject().apply { put("id", id); put("ok", true) }.toString())
        }

        "close" -> {
          devtoolsWebView.post { onClose() }
          replyProxy.postMessage(JSONObject().apply { put("id", id); put("ok", true) }.toString())
        }

        "getUserscripts" -> {
          val list = JSONArray()
          for (s in store.listSorted()) {
            list.put(
              JSONObject().apply {
                put("uuid", s.uuid ?: "")
                put("name", s.displayName)
                put("runAt", s.runAt)
                put("enabled", s.enabled)
                put("source", s.source)
              },
            )
          }
          replyProxy.postMessage(
            JSONObject().apply {
              put("id", id)
              put("ok", true)
              put("scripts", list)
            }.toString(),
          )
        }

        "saveUserscript" -> {
          val source = req.optString("source", "")
          val res = store.install(source)
          val reply = JSONObject().apply { put("id", id) }
          when (res) {
            is UserscriptStore.InstallResult.Ok -> {
              activePageWebView.post { onScriptsChanged() }
              reply.put("ok", true)
              reply.put("uuid", res.script.uuid ?: "")
            }

            is UserscriptStore.InstallResult.Error -> {
              reply.put("ok", false)
              reply.put("error", res.message)
            }
          }
          replyProxy.postMessage(reply.toString())
        }

        "eval" -> {
          val expr = req.optString("expr", "")
          callPageAgent("evalExpr", JSONObject().apply { put("expr", expr) }, id, replyProxy)
        }

        "getDom" -> callPageAgent("getDom", JSONObject(), id, replyProxy)

        "inspectNode" -> {
          val nodeId = req.optInt("nodeId", -1)
          callPageAgent("inspectNode", JSONObject().apply { put("nodeId", nodeId) }, id, replyProxy)
        }

        "highlightNode" -> {
          val nodeId = req.optInt("nodeId", -1)
          callPageAgent("highlightNode", JSONObject().apply { put("nodeId", nodeId) }, id, replyProxy)
        }

        "clearHighlight" -> callPageAgent("clearHighlight", JSONObject(), id, replyProxy)

        "setPicker" -> {
          val active = req.optBoolean("active", false)
          callPageAgent("setPicker", JSONObject().apply { put("active", active) }, id, replyProxy)
        }

        "setStyle" -> {
          callPageAgent(
            "setStyle",
            JSONObject().apply {
              put("nodeId", req.optInt("nodeId", -1))
              put("prop", req.optString("prop", ""))
              put("value", req.optString("value", ""))
            },
            id,
            replyProxy,
          )
        }

        "setAttr" -> {
          callPageAgent(
            "setAttr",
            JSONObject().apply {
              put("nodeId", req.optInt("nodeId", -1))
              put("name", req.optString("name", ""))
              put("value", req.optString("value", ""))
            },
            id,
            replyProxy,
          )
        }

        "setText" -> {
          callPageAgent(
            "setText",
            JSONObject().apply {
              put("nodeId", req.optInt("nodeId", -1))
              put("text", req.optString("text", ""))
            },
            id,
            replyProxy,
          )
        }

        "deleteNode" -> {
          callPageAgent(
            "deleteNode",
            JSONObject().apply { put("nodeId", req.optInt("nodeId", -1)) },
            id,
            replyProxy,
          )
        }

        "getSources" -> callPageAgent("getSources", JSONObject(), id, replyProxy)

        "applyCss" -> {
          callPageAgent(
            "applyCss",
            JSONObject().apply {
              put("key", req.optString("key", ""))
              put("css", req.optString("css", ""))
            },
            id,
            replyProxy,
          )
        }

        "runSnippet" -> {
          callPageAgent(
            "runSnippet",
            JSONObject().apply { put("code", req.optString("code", "")) },
            id,
            replyProxy,
          )
        }

        else -> {
          replyProxy.postMessage(
            JSONObject().apply {
              put("id", id)
              put("ok", false)
              put("error", "Unknown DevTools action: $action")
            }.toString(),
          )
        }
      }
    }

  private fun callPageAgent(
    method: String,
    args: JSONObject,
    reqId: String,
    replyProxy: androidx.webkit.JavaScriptReplyProxy,
  ) {
    val argsLiteral = args.toString()
      .replace("\u2028", "\\u2028")
      .replace("\u2029", "\\u2029")
    val js = "(function(){return window.__cinderDtAgent && window.__cinderDtAgent.invoke(" +
      "${JSONObject.quote(method)}, $argsLiteral);})();"
    activePageWebView.post {
      activePageWebView.evaluateJavascript(js) { rawResult ->
        val reply = JSONObject().apply { put("id", reqId) }
        try {
          val unquoted = if (rawResult == null || rawResult == "null") {
            null
          } else {
            org.json.JSONTokener(rawResult).nextValue() as? String ?: rawResult
          }
          if (unquoted == null) {
            reply.put("ok", false)
            reply.put("error", "Page DevTools agent unavailable")
          } else {
            val parsed = JSONObject(unquoted)
            reply.put("ok", parsed.optBoolean("ok", true))
            reply.put("data", parsed.opt("data") ?: JSONObject.NULL)
            if (parsed.has("error")) reply.put("error", parsed.optString("error"))
          }
        } catch (e: Exception) {
          reply.put("ok", false)
          reply.put("error", e.message ?: "Evaluation error")
        }
        replyProxy.postMessage(reply.toString())
      }
    }
  }

  private fun recordConsole(entry: JSONObject) {
    synchronized(lock) {
      if (consoleBuffer.size >= MAX_ENTRIES) consoleBuffer.removeFirst()
      consoleBuffer.addLast(entry)
    }
    emitToDevTools("console", entry)
  }

  private fun recordNetwork(entry: JSONObject) {
    synchronized(lock) {
      val existingId = entry.optString("id", "")
      if (existingId.isNotEmpty()) {
        val iter = networkBuffer.iterator()
        while (iter.hasNext()) {
          if (iter.next().optString("id", "") == existingId) {
            iter.remove()
            break
          }
        }
      }
      if (networkBuffer.size >= MAX_ENTRIES) networkBuffer.removeFirst()
      networkBuffer.addLast(entry)
    }
    emitToDevTools("network", entry)
  }

  private fun emitToDevTools(type: String, payload: JSONObject) {
    if (!isOpen) return
    val json = payload.toString()
      .replace("\u2028", "\\u2028")
      .replace("\u2029", "\\u2029")
    val js = "window.__dtOnEvent && window.__dtOnEvent(${JSONObject.quote(type)}, $json);"
    devtoolsWebView.post {
      devtoolsWebView.evaluateJavascript(js, null)
    }
  }

  companion object {
    private const val MAX_ENTRIES = 300
  }
}

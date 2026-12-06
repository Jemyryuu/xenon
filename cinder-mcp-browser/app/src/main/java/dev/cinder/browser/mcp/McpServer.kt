package dev.cinder.browser.mcp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.util.Base64
import dev.cinder.browser.automation.AutomationAuditLog
import dev.cinder.browser.automation.AutomationHostMode
import dev.cinder.browser.automation.AutomationTabHandle
import dev.cinder.browser.automation.AutomationTabHost
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Standard Model Context Protocol (MCP 2025-03-26) JSON-RPC 2.0 server backed
 * by Cinder's dual-mode [AutomationTabHost] and `devtools-agent.js`.
 */
class McpServer(
  private val settings: McpSettingsStore,
  private val auditLog: AutomationAuditLog,
  private val tabHostProvider: () -> AutomationTabHost?,
  private val isHostAttachedProvider: () -> Boolean,
  private val onStatusChanged: (actionLabel: String?) -> Unit,
) : McpHttpServer.RequestHandler {

  private val mainHandler = Handler(Looper.getMainLooper())
  private val http = McpHttpServer(this)
  private val sessions = ConcurrentHashMap<String, Long>()
  @Volatile private var lastTabId: Long? = null

  fun start() {
    http.start(settings.bindAddress, settings.port)
  }

  fun restartIfRunning() {
    if (http.isRunning()) {
      http.start(settings.bindAddress, settings.port)
    }
  }

  fun stop() {
    closeAllAutomationTabsOnUi()
    sessions.clear()
    http.stop()
  }

  fun isRunning(): Boolean = http.isRunning()

  fun currentBindHost(): String = http.currentBindHost()

  fun currentPort(): Int = http.currentPort()

  fun activeSessionCount(): Int = sessions.size

  fun checkNavigationAllowed(tabId: Long, url: String, isMainFrame: Boolean): Boolean {
    return when (val d = McpPolicy.checkUrl(url)) {
      is McpPolicy.Decision.Allow -> true
      is McpPolicy.Decision.Deny -> {
        auditLog.append(
          taskId = "mcp",
          tabId = tabId,
          method = if (isMainFrame) "policy.nav" else "policy.subresource",
          origin = McpPolicy.normalizeOrigin(url) ?: url,
          result = "DENY: ${d.reason}",
        )
        false
      }
    }
  }

  fun onTabLoaded(tab: AutomationTabHandle) {
    if (!tab.isAutomation) return
    http.broadcastSse(
      "tab.loaded",
      JSONObject().put("tabId", tab.id).put("url", tab.url).put("title", tab.title).toString(),
    )
  }

  fun onTabNavigated(tab: AutomationTabHandle) {
    if (!tab.isAutomation) return
    http.broadcastSse(
      "tab.navigated",
      JSONObject().put("tabId", tab.id).put("url", tab.url).toString(),
    )
  }

  fun onTabClosed(tab: AutomationTabHandle) {
    if (!tab.isAutomation) return
    if (lastTabId == tab.id) lastTabId = null
    http.broadcastSse("tab.closed", JSONObject().put("tabId", tab.id).toString())
  }

  override fun authorize(req: McpHttpServer.HttpRequest): Boolean {
    if (!settings.requireAuth) return true
    val auth = req.headers["authorization"] ?: return false
    if (!auth.startsWith("Bearer ", ignoreCase = true)) return false
    return settings.verifyBearer(auth.substring(7))
  }

  override fun handleLegacyMessage(sessionId: String, req: McpHttpServer.HttpRequest): String? {
    val sid = sessionId.ifBlank { UUID.randomUUID().toString() }
    sessions[sid] = System.currentTimeMillis()
    val res = processJsonRpc(req.body, sid)
    return res.responseBody
  }

  override fun handleHttp(req: McpHttpServer.HttpRequest): McpHttpServer.HttpResponse {
    if (req.method == "GET" && req.path == "/health") {
      val openTabs = try {
        tabHostProvider()?.allTabs()?.size ?: 0
      } catch (_: Exception) {
        0
      }
      val body = JSONObject()
        .put("ok", true)
        .put("server", McpToolDefinitions.SERVER_NAME)
        .put("version", McpToolDefinitions.SERVER_VERSION)
        .put("protocolVersion", McpToolDefinitions.PROTOCOL_VERSION)
        .put("port", http.currentPort())
        .put("bindHost", http.currentBindHost())
        .put("requireAuth", settings.requireAuth)
        .put("hostMode", settings.hostMode.wireValue)
        .put("hostAttached", isHostAttachedProvider())
        .put("sessions", sessions.size)
        .put("openTabs", openTabs)
        .toString()
      return McpHttpServer.HttpResponse(200, "OK", body = body)
    }

    if (req.path == "/mcp") {
      if (!authorize(req)) {
        return McpHttpServer.HttpResponse(
          status = 401,
          statusText = "Unauthorized",
          body = rpcError(JSONObject.NULL, -32001, "Invalid or missing Bearer token"),
        )
      }

      if (req.method == "DELETE") {
        val sid = req.headers["mcp-session-id"]
        if (!sid.isNullOrBlank()) sessions.remove(sid)
        return McpHttpServer.HttpResponse(200, "OK", body = """{"ok":true}""")
      }

      if (req.method == "POST") {
        val incomingSid = req.headers["mcp-session-id"]?.takeIf { it.isNotBlank() }
        val result = processJsonRpc(req.body, incomingSid)
        val extra = mutableMapOf("MCP-Protocol-Version" to McpToolDefinitions.PROTOCOL_VERSION)
        result.sessionId?.let { extra["Mcp-Session-Id"] = it }

        return if (result.responseBody == null) {
          McpHttpServer.HttpResponse(202, "Accepted", body = "", extraHeaders = extra)
        } else {
          McpHttpServer.HttpResponse(200, "OK", body = result.responseBody, extraHeaders = extra)
        }
      }
    }

    return McpHttpServer.HttpResponse(404, "Not Found", body = """{"error":"Not Found"}""")
  }

  private data class RpcDispatchResult(
    val responseBody: String?,
    val sessionId: String?,
  )

  private fun processJsonRpc(rawBody: String, incomingSessionId: String?): RpcDispatchResult {
    val req = try {
      JSONObject(rawBody)
    } catch (_: Exception) {
      return RpcDispatchResult(rpcError(JSONObject.NULL, -32700, "Parse error"), incomingSessionId)
    }

    val hasId = req.has("id") && !req.isNull("id")
    val id: Any = if (hasId) req.get("id") else JSONObject.NULL
    val method = req.optString("method", "")
    val params = req.optJSONObject("params") ?: JSONObject()

    // JSON-RPC notifications have no id and expect HTTP 202 Accepted.
    if (!hasId || method.startsWith("notifications/")) {
      return RpcDispatchResult(null, incomingSessionId)
    }

    if (method == "initialize") {
      val sid = incomingSessionId ?: UUID.randomUUID().toString()
      sessions[sid] = System.currentTimeMillis()
      val requestedProtocol = params.optString("protocolVersion", McpToolDefinitions.PROTOCOL_VERSION)
      val negotiated = if (requestedProtocol.startsWith("202")) requestedProtocol else McpToolDefinitions.PROTOCOL_VERSION
      val result = JSONObject()
        .put("protocolVersion", negotiated)
        .put(
          "capabilities",
          JSONObject()
            .put("tools", JSONObject().put("listChanged", false))
            .put("resources", JSONObject().put("subscribe", false).put("listChanged", false)),
        )
        .put(
          "serverInfo",
          JSONObject()
            .put("name", McpToolDefinitions.SERVER_NAME)
            .put("version", McpToolDefinitions.SERVER_VERSION),
        )
      auditLog.append("mcp", null, "initialize", result = "session=$sid")
      return RpcDispatchResult(rpcSuccess(id, result), sid)
    }

    val activeSid = incomingSessionId ?: UUID.randomUUID().toString().also {
      sessions[it] = System.currentTimeMillis()
    }

    return try {
      val result = when (method) {
        "ping" -> JSONObject()
        "tools/list" -> JSONObject().put("tools", McpToolDefinitions.buildToolsArray())
        "tools/call" -> handleToolsCall(params)
        "resources/list" -> JSONObject().put("resources", McpToolDefinitions.buildResourcesArray())
        "resources/read" -> handleResourcesRead(params)
        else -> return RpcDispatchResult(rpcError(id, -32601, "Method not found: $method"), activeSid)
      }
      RpcDispatchResult(rpcSuccess(id, result), activeSid)
    } catch (e: McpRpcException) {
      RpcDispatchResult(rpcError(id, e.code, e.message ?: "MCP error"), activeSid)
    } catch (e: Exception) {
      RpcDispatchResult(rpcError(id, -32000, e.message ?: "Internal error"), activeSid)
    }
  }

  private fun handleToolsCall(params: JSONObject): JSONObject {
    val name = params.optString("name", "").trim()
    val args = params.optJSONObject("arguments") ?: JSONObject()
    if (name.isEmpty()) throw McpRpcException(-32602, "Tool name is required")

    return try {
      when (name) {
        "browser_tabs_list" -> toolTabsList()
        "browser_open" -> toolOpen(args)
        "browser_navigate" -> toolNavigate(args)
        "browser_close_tab" -> toolCloseTab(args)
        "browser_snapshot" -> toolSnapshot(args)
        "browser_click" -> toolClick(args)
        "browser_type" -> toolType(args)
        "browser_select" -> toolSelect(args)
        "browser_scroll" -> toolScroll(args)
        "browser_wait_for" -> toolWaitFor(args)
        "browser_eval" -> toolEval(args)
        "browser_screenshot" -> toolScreenshot(args)
        else -> mcpToolError("Unknown tool: $name")
      }
    } catch (e: McpRpcException) {
      auditLog.append("mcp", args.optLong("tabId", -1L).takeIf { it > 0 }, name, result = "ERROR: ${e.message}")
      mcpToolError(e.message ?: "Tool execution failed")
    } catch (e: Exception) {
      auditLog.append("mcp", args.optLong("tabId", -1L).takeIf { it > 0 }, name, result = "ERROR: ${e.message}")
      mcpToolError(e.message ?: "Tool execution failed")
    }
  }

  private fun handleResourcesRead(params: JSONObject): JSONObject {
    val uri = params.optString("uri", "")
    val contents = JSONArray()
    when (uri) {
      "cinder://tabs" -> {
        val tabsArr = buildTabsJsonArray()
        contents.put(
          JSONObject()
            .put("uri", uri)
            .put("mimeType", "application/json")
            .put("text", JSONObject().put("tabs", tabsArr).toString(2)),
        )
      }

      "cinder://audit" -> {
        val text = auditLog.readTail(100).joinToString("\n")
        contents.put(
          JSONObject()
            .put("uri", uri)
            .put("mimeType", "text/plain")
            .put("text", text),
        )
      }

      else -> throw McpRpcException(-32602, "Unknown resource URI: $uri")
    }
    return JSONObject().put("contents", contents)
  }

  private fun toolTabsList(): JSONObject {
    val out = JSONObject().put("tabs", buildTabsJsonArray())
    return mcpToolText(out.toString(2))
  }

  private fun toolOpen(args: JSONObject): JSONObject {
    val url = args.optString("url", "").trim()
    if (url.isEmpty()) return mcpToolError("url is required")
    enforceUrlPolicy(url)
    val isPrivate = args.optBoolean("private", false)
    val maxText = args.optInt("maxText", 6000)

    val host = requireTabHost()
    val tab = runOnUiSync {
      if (host.automationTabCount() >= McpPolicy.MAX_AUTOMATION_TABS) {
        throw McpRpcException(-32012, "Max automation tabs (${McpPolicy.MAX_AUTOMATION_TABS}) reached; close one first")
      }
      host.createAutomationTab(url, isPrivate = isPrivate)
    }
    lastTabId = tab.id
    onStatusChanged("MCP open #${tab.id}: ${url.take(48)}")
    val snap = snapshotWhenReady(tab, targetUrl = url, maxNodes = 400, maxText = maxText)
    snap.put("tabId", tab.id)
    auditLog.append("mcp", tab.id, "browser_open", origin = McpPolicy.normalizeOrigin(url), result = "ok(nodes=${snap.optJSONArray("nodes")?.length() ?: 0})")
    return mcpToolText(snap.toString())
  }

  private fun toolNavigate(args: JSONObject): JSONObject {
    val url = args.optString("url", "").trim()
    if (url.isEmpty()) return mcpToolError("url is required")
    enforceUrlPolicy(url)
    val tab = resolveTab(args)
    val maxText = args.optInt("maxText", 6000)

    runOnUiSync { tab.webView.loadUrl(url) }
    onStatusChanged("MCP navigate #${tab.id}: ${url.take(48)}")
    val snap = snapshotWhenReady(tab, targetUrl = url, maxNodes = 400, maxText = maxText)
    snap.put("tabId", tab.id)
    auditLog.append("mcp", tab.id, "browser_navigate", origin = McpPolicy.normalizeOrigin(url), result = "ok")
    return mcpToolText(snap.toString())
  }

  private fun toolCloseTab(args: JSONObject): JSONObject {
    val tabId = args.optLong("tabId", -1L)
    if (tabId <= 0L) return mcpToolError("tabId is required")
    val host = requireTabHost()
    val closed = runOnUiSync { host.closeAutomationTabById(tabId) }
    if (lastTabId == tabId) lastTabId = null
    auditLog.append("mcp", tabId, "browser_close_tab", result = if (closed) "ok" else "not-found")
    return mcpToolText(JSONObject().put("ok", closed).put("tabId", tabId).toString())
  }

  private fun toolSnapshot(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val max = args.optInt("max", 400)
    val maxText = args.optInt("maxText", 6000)
    val snap = snapshotWhenReady(tab, targetUrl = null, maxNodes = max, maxText = maxText)
    snap.put("tabId", tab.id)
    auditLog.append("mcp", tab.id, "browser_snapshot", origin = McpPolicy.normalizeOrigin(tab.url), result = "nodes=${snap.optJSONArray("nodes")?.length() ?: 0}")
    return mcpToolText(snap.toString())
  }

  private fun toolClick(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val ref = args.optString("ref", "").trim()
    if (ref.isEmpty()) return mcpToolError("ref is required")
    val data = invokeAgentSync(tab, "click", JSONObject().put("ref", ref))
    onStatusChanged("MCP click #$ref on tab ${tab.id}")
    auditLog.append("mcp", tab.id, "browser_click", ref = ref, origin = McpPolicy.normalizeOrigin(tab.url), result = "ok")
    return mcpToolText(JSONObject().put("ok", true).put("tabId", tab.id).put("data", data).toString())
  }

  private fun toolType(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val ref = args.optString("ref", "").trim()
    if (ref.isEmpty()) return mcpToolError("ref is required")
    val text = args.optString("text", "")
    val submit = args.optBoolean("submit", false)
    val data = invokeAgentSync(tab, "type", JSONObject().put("ref", ref).put("text", text).put("submit", submit))
    onStatusChanged("MCP type #$ref on tab ${tab.id}")
    auditLog.append("mcp", tab.id, "browser_type", ref = ref, origin = McpPolicy.normalizeOrigin(tab.url), result = "ok(len=${text.length})")
    return mcpToolText(JSONObject().put("ok", true).put("tabId", tab.id).put("data", data).toString())
  }

  private fun toolSelect(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val ref = args.optString("ref", "").trim()
    val value = args.optString("value", "")
    if (ref.isEmpty()) return mcpToolError("ref is required")
    val data = invokeAgentSync(tab, "selectOption", JSONObject().put("ref", ref).put("value", value))
    auditLog.append("mcp", tab.id, "browser_select", ref = ref, origin = McpPolicy.normalizeOrigin(tab.url), result = "ok")
    return mcpToolText(JSONObject().put("ok", true).put("tabId", tab.id).put("data", data).toString())
  }

  private fun toolScroll(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val dy = args.optInt("dy", 0)
    val ref = args.optString("ref", "").takeIf { it.isNotEmpty() }
    val payload = JSONObject().put("dy", dy)
    if (ref != null) payload.put("ref", ref)
    val data = invokeAgentSync(tab, "scroll", payload)
    auditLog.append("mcp", tab.id, "browser_scroll", ref = ref, origin = McpPolicy.normalizeOrigin(tab.url), result = "dy=$dy")
    return mcpToolText(JSONObject().put("ok", true).put("tabId", tab.id).put("data", data).toString())
  }

  private fun toolWaitFor(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val cond = JSONObject()
    args.optString("textIncludes", "").takeIf { it.isNotEmpty() }?.let { cond.put("textIncludes", it) }
    args.optString("selectorExists", "").takeIf { it.isNotEmpty() }?.let { cond.put("selectorExists", it) }
    args.optString("urlIncludes", "").takeIf { it.isNotEmpty() }?.let { cond.put("urlIncludes", it) }
    val valueRef = args.optString("valueRef", "")
    if (valueRef.isNotEmpty()) {
      cond.put("valueOf", JSONObject().put("ref", valueRef).put("equals", args.optString("valueEquals", "")))
    }
    if (cond.length() == 0) return mcpToolError("At least one condition (textIncludes, selectorExists, urlIncludes, or valueRef) is required")

    val timeoutMs = args.optLong("timeoutMs", 5000L).coerceIn(200L, 30_000L)
    val deadline = System.currentTimeMillis() + timeoutMs
    var matched = false
    while (System.currentTimeMillis() <= deadline) {
      val data = try {
        invokeAgentSync(tab, "checkCond", JSONObject().put("cond", cond))
      } catch (_: Exception) {
        null
      }
      if (data?.optBoolean("matched", false) == true) {
        matched = true
        break
      }
      Thread.sleep(200L)
    }
    auditLog.append("mcp", tab.id, "browser_wait_for", origin = McpPolicy.normalizeOrigin(tab.url), result = "matched=$matched")
    return mcpToolText(JSONObject().put("matched", matched).put("tabId", tab.id).toString())
  }

  private fun toolEval(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val expr = args.optString("expr", "").trim()
    if (expr.isEmpty()) return mcpToolError("expr is required")
    val data = invokeAgentSync(tab, "evalExpr", JSONObject().put("expr", expr))
    auditLog.append("mcp", tab.id, "browser_eval", origin = McpPolicy.normalizeOrigin(tab.url), result = "ok")
    return mcpToolText(JSONObject().put("tabId", tab.id).put("result", data.optString("formatted", "")).toString())
  }

  private fun toolScreenshot(args: JSONObject): JSONObject {
    val tab = resolveTab(args)
    val captured = runOnUiSync {
      val wv = tab.webView
      val w = (if (wv.width > 0) wv.width else 1080).coerceIn(320, 1080)
      val h = (if (wv.height > 0) wv.height else 1920).coerceIn(320, 1920)
      if (wv.width == 0 || wv.height == 0) {
        val wSpec = android.view.View.MeasureSpec.makeMeasureSpec(w, android.view.View.MeasureSpec.EXACTLY)
        val hSpec = android.view.View.MeasureSpec.makeMeasureSpec(h, android.view.View.MeasureSpec.EXACTLY)
        wv.measure(wSpec, hSpec)
        wv.layout(0, 0, w, h)
      }
      val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
      val canvas = Canvas(bmp)
      wv.draw(canvas)
      val baos = ByteArrayOutputStream()
      bmp.compress(Bitmap.CompressFormat.PNG, 90, baos)
      bmp.recycle()
      Triple(baos.toByteArray(), w, h)
    }
    val (pngBytes, width, height) = captured
    val hash = AutomationAuditLog.sha256Hex(pngBytes)
    val b64 = Base64.encodeToString(pngBytes, Base64.NO_WRAP)
    auditLog.append(
      taskId = "mcp",
      tabId = tab.id,
      method = "browser_screenshot",
      origin = McpPolicy.normalizeOrigin(tab.url),
      result = "ok(${pngBytes.size}B)",
      screenshotHash = hash,
    )
    val content = JSONArray()
      .put(
        JSONObject()
          .put("type", "image")
          .put("data", b64)
          .put("mimeType", "image/png"),
      )
      .put(
        JSONObject()
          .put("type", "text")
          .put("text", "Screenshot captured from tab ${tab.id} (${width}x${height}, ${pngBytes.size} bytes, sha256=$hash)"),
      )
    return JSONObject().put("content", content).put("isError", false)
  }

  private fun snapshotWhenReady(
    tab: AutomationTabHandle,
    targetUrl: String?,
    maxNodes: Int,
    maxText: Int,
    timeoutMs: Long = 8_000L,
  ): JSONObject {
    val deadline = System.currentTimeMillis() + timeoutMs
    var lastSnap: JSONObject? = null
    var lastError: McpRpcException? = null
    while (System.currentTimeMillis() <= deadline) {
      try {
        val snap = invokeAgentSync(
          tab,
          "snapshot",
          JSONObject().put("max", maxNodes).put("maxText", maxText),
        )
        val meta = runOnUiSync { Pair(tab.isLoading, tab.title) }
        snap.put("loading", meta.first)
        if (snap.optString("title", "").isEmpty()) snap.put("title", meta.second)
        lastSnap = snap
        val snapUrl = snap.optString("url", "")
        val nodesLen = snap.optJSONArray("nodes")?.length() ?: 0
        val excerpt = snap.optString("textExcerpt", "")
        val waitingOnBlank = targetUrl != null && targetUrl != "about:blank" && snapUrl == "about:blank"
        val emptyLoading = meta.first && nodesLen == 0 && excerpt.isBlank()
        if (!waitingOnBlank && !emptyLoading) return snap
      } catch (e: McpRpcException) {
        lastError = e
      }
      Thread.sleep(200L)
    }
    return lastSnap ?: throw (lastError ?: McpRpcException(-32021, "__cinderDtAgent unavailable"))
  }

  private fun enforceUrlPolicy(url: String) {
    when (val d = McpPolicy.checkUrl(url)) {
      is McpPolicy.Decision.Allow -> Unit
      is McpPolicy.Decision.Deny -> throw McpRpcException(-32010, d.reason)
    }
  }

  private fun requireTabHost(): AutomationTabHost = tabHostProvider()
    ?: throw McpRpcException(
      -32004,
      if (settings.hostMode == AutomationHostMode.ACTIVITY) {
        "MainActivity not attached (open Cinder MCP or switch Host Mode to Service)"
      } else {
        "Headless tab host unavailable"
      },
    )

  private fun resolveTab(args: JSONObject): AutomationTabHandle {
    val host = requireTabHost()
    val requestedId = args.optLong("tabId", -1L).takeIf { it > 0L } ?: lastTabId
      ?: throw McpRpcException(-32602, "tabId is required (call browser_open first)")
    val tab = runOnUiSync { host.tabById(requestedId) }
      ?: throw McpRpcException(-32005, "Tab $requestedId not found")
    if (!tab.isAutomation) throw McpRpcException(-32006, "Tab $requestedId is a user tab, not an MCP tab")
    return tab
  }

  private fun buildTabsJsonArray(): JSONArray {
    val host = tabHostProvider() ?: return JSONArray()
    return runOnUiSync {
      JSONArray().apply {
        for (t in host.allTabs()) {
          put(
            JSONObject()
              .put("id", t.id)
              .put("url", t.url)
              .put("title", t.title)
              .put("isAutomation", t.isAutomation),
          )
        }
      }
    }
  }

  private fun invokeAgentSync(tab: AutomationTabHandle, method: String, args: JSONObject): JSONObject {
    val argsLiteral = args.toString()
      .replace("\u2028", "\\u2028")
      .replace("\u2029", "\\u2029")
    val js = "(function(){return window.__cinderDtAgent && window.__cinderDtAgent.invoke(" +
      "${JSONObject.quote(method)}, $argsLiteral);})();"
    val latch = CountDownLatch(1)
    var rawOut: String? = null
    mainHandler.post {
      tab.webView.evaluateJavascript(js) { raw ->
        rawOut = raw
        latch.countDown()
      }
    }
    if (!latch.await(12, TimeUnit.SECONDS)) {
      throw McpRpcException(-32020, "Agent call timed out: $method")
    }
    val unquoted = unquoteJsString(rawOut)
      ?: throw McpRpcException(-32021, "__cinderDtAgent unavailable on current page")
    val parsed = JSONObject(unquoted)
    if (!parsed.optBoolean("ok", false)) {
      throw McpRpcException(-32022, parsed.optString("error", "Agent call failed"))
    }
    return parsed.optJSONObject("data") ?: JSONObject()
  }

  private fun <T> runOnUiSync(block: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val latch = CountDownLatch(1)
    var result: T? = null
    var error: Throwable? = null
    mainHandler.post {
      try {
        result = block()
      } catch (t: Throwable) {
        error = t
      } finally {
        latch.countDown()
      }
    }
    if (!latch.await(10, TimeUnit.SECONDS)) {
      throw McpRpcException(-32020, "UI thread operation timed out")
    }
    error?.let { throw it }
    @Suppress("UNCHECKED_CAST")
    return result as T
  }

  private fun closeAllAutomationTabsOnUi() {
    val host = tabHostProvider() ?: return
    mainHandler.post { host.closeAllAutomationTabs() }
  }

  private fun mcpToolText(text: String): JSONObject =
    JSONObject()
      .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
      .put("isError", false)

  private fun mcpToolError(message: String): JSONObject =
    JSONObject()
      .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))
      .put("isError", true)

  private fun rpcSuccess(id: Any, result: JSONObject): String =
    JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", result).toString()

  private fun rpcError(id: Any, code: Int, message: String): String =
    JSONObject()
      .put("jsonrpc", "2.0")
      .put("id", id)
      .put("error", JSONObject().put("code", code).put("message", message))
      .toString()

  private fun unquoteJsString(raw: String?): String? {
    if (raw == null || raw == "null") return null
    return try {
      JSONTokener(raw).nextValue() as? String ?: raw
    } catch (_: Exception) {
      raw
    }
  }

  private class McpRpcException(val code: Int, message: String) : RuntimeException(message)
}

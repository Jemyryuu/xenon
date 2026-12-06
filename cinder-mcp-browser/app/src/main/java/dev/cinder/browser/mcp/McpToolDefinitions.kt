package dev.cinder.browser.mcp

import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure JVM-safe MCP tool & resource schema definitions exposed via `tools/list`
 * and `resources/list` to any standard MCP client (Python MCP SDK, Claude,
 * Cursor, OpenCode, etc.).
 */
object McpToolDefinitions {

  const val PROTOCOL_VERSION = "2025-03-26"
  const val SERVER_NAME = "cinder-mcp-browser"
  const val SERVER_VERSION = "0.9.0"

  fun buildToolsArray(): JSONArray = JSONArray().apply {
    put(
      tool(
        name = "browser_tabs_list",
        description = "List open tabs in Cinder (both user tabs and background MCP tabs).",
        properties = emptyMap(),
        required = emptyList(),
      ),
    )
    put(
      tool(
        name = "browser_open",
        description = "Open an http(s) URL in a background tab, wait for page readiness, and return tabId + initial DOM snapshot.",
        properties = mapOf(
          "url" to prop("string", "Target http(s) URL to open"),
          "private" to prop("boolean", "Open in a private (non-persistent cookie) tab; default false"),
          "maxText" to prop("integer", "Maximum textExcerpt length (default 6000, max 12000)"),
        ),
        required = listOf("url"),
      ),
    )
    put(
      tool(
        name = "browser_navigate",
        description = "Navigate an existing background tab to a new http(s) URL and return an updated DOM snapshot.",
        properties = mapOf(
          "tabId" to prop("integer", "Target automation tab ID"),
          "url" to prop("string", "Destination http(s) URL"),
          "maxText" to prop("integer", "Maximum textExcerpt length (default 6000, max 12000)"),
        ),
        required = listOf("tabId", "url"),
      ),
    )
    put(
      tool(
        name = "browser_close_tab",
        description = "Close a background automation tab by tabId.",
        properties = mapOf("tabId" to prop("integer", "Tab ID to close")),
        required = listOf("tabId"),
      ),
    )
    put(
      tool(
        name = "browser_snapshot",
        description = "Capture visible interactable DOM elements with stable refs, prioritized main-content textExcerpt, extracted math expressions, and visible image summaries.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID (defaults to most recently opened automation tab if omitted)"),
          "max" to prop("integer", "Maximum interactable nodes to return (default 400, max 1000)"),
          "maxText" to prop("integer", "Maximum textExcerpt characters (default 6000, max 12000)"),
        ),
        required = emptyList(),
      ),
    )
    put(
      tool(
        name = "browser_click",
        description = "Click a visible element by ref from the latest browser_snapshot.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID"),
          "ref" to prop("string", "Element ref from the latest snapshot"),
        ),
        required = listOf("tabId", "ref"),
      ),
    )
    put(
      tool(
        name = "browser_type",
        description = "Type text into a non-sensitive input or textarea by ref. Password/card/OTP fields are blocked.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID"),
          "ref" to prop("string", "Element ref from the latest snapshot"),
          "text" to prop("string", "Text to enter"),
          "submit" to prop("boolean", "Submit the enclosing form after typing (default false)"),
        ),
        required = listOf("tabId", "ref", "text"),
      ),
    )
    put(
      tool(
        name = "browser_select",
        description = "Select an option by value or visible label on a <select> element.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID"),
          "ref" to prop("string", "Select element ref"),
          "value" to prop("string", "Option value or visible text"),
        ),
        required = listOf("tabId", "ref", "value"),
      ),
    )
    put(
      tool(
        name = "browser_scroll",
        description = "Scroll the page or a specific scrollable element vertically by dy pixels.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID"),
          "ref" to prop("string", "Optional scrollable element ref"),
          "dy" to prop("integer", "Vertical scroll delta in pixels"),
        ),
        required = listOf("tabId", "dy"),
      ),
    )
    put(
      tool(
        name = "browser_wait_for",
        description = "Poll until textIncludes, selectorExists, urlIncludes, or valueOf matches on the tab.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID"),
          "textIncludes" to prop("string", "Substring to wait for in document.body.innerText"),
          "selectorExists" to prop("string", "CSS selector to wait for"),
          "urlIncludes" to prop("string", "Substring to wait for in window.location.href"),
          "valueRef" to prop("string", "Element ref for value equality check"),
          "valueEquals" to prop("string", "Expected value when valueRef is set"),
          "timeoutMs" to prop("integer", "Timeout in milliseconds (default 5000, max 30000)"),
        ),
        required = listOf("tabId"),
      ),
    )
    put(
      tool(
        name = "browser_eval",
        description = "Evaluate a JavaScript expression inside the tab and return the formatted result.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID"),
          "expr" to prop("string", "JavaScript expression to evaluate"),
        ),
        required = listOf("tabId", "expr"),
      ),
    )
    put(
      tool(
        name = "browser_screenshot",
        description = "Capture a PNG screenshot of the tab and return it as an MCP image content block.",
        properties = mapOf(
          "tabId" to prop("integer", "Tab ID (defaults to most recently opened automation tab if omitted)"),
        ),
        required = emptyList(),
      ),
    )
  }

  fun buildResourcesArray(): JSONArray = JSONArray().apply {
    put(
      JSONObject()
        .put("uri", "cinder://tabs")
        .put("name", "Open Browser Tabs")
        .put("description", "Live list of tabs open in Cinder MCP Browser.")
        .put("mimeType", "application/json"),
    )
    put(
      JSONObject()
        .put("uri", "cinder://audit")
        .put("name", "Browser MCP Audit Log")
        .put("description", "Recent append-only JSONL audit trail of browser tool executions.")
        .put("mimeType", "text/plain"),
    )
  }

  private fun tool(
    name: String,
    description: String,
    properties: Map<String, JSONObject>,
    required: List<String>,
  ): JSONObject {
    val propsJson = JSONObject()
    for ((k, v) in properties) propsJson.put(k, v)
    val schema = JSONObject()
      .put("type", "object")
      .put("properties", propsJson)
    if (required.isNotEmpty()) {
      schema.put("required", JSONArray(required))
    }
    return JSONObject()
      .put("name", name)
      .put("description", description)
      .put("inputSchema", schema)
  }

  private fun prop(type: String, description: String): JSONObject =
    JSONObject().put("type", type).put("description", description)
}

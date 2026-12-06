package dev.cinder.browser.mcp

import android.content.Context
import dev.cinder.browser.automation.AutomationHostMode
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Persisted configuration for Cinder's built-in MCP server.
 */
class McpSettingsStore(context: Context) {

  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val rng = SecureRandom()
  private val lock = Any()

  var enabled: Boolean
    get() = prefs.getBoolean(KEY_ENABLED, true)
    set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

  var port: Int
    get() = prefs.getInt(KEY_PORT, DEFAULT_PORT).coerceIn(1024, 65535)
    set(value) = prefs.edit().putInt(KEY_PORT, value.coerceIn(1024, 65535)).apply()

  var allowLan: Boolean
    get() = prefs.getBoolean(KEY_ALLOW_LAN, false)
    set(value) = prefs.edit().putBoolean(KEY_ALLOW_LAN, value).apply()

  var requireAuth: Boolean
    get() = prefs.getBoolean(KEY_REQUIRE_AUTH, false)
    set(value) = prefs.edit().putBoolean(KEY_REQUIRE_AUTH, value).apply()

  var hostMode: AutomationHostMode
    get() = AutomationHostMode.fromWireValue(prefs.getString(KEY_HOST_MODE, null))
    set(value) = prefs.edit().putString(KEY_HOST_MODE, value.wireValue).apply()

  var pinWifiEnabled: Boolean
    get() = prefs.getBoolean(KEY_PIN_WIFI, false)
    set(value) = prefs.edit().putBoolean(KEY_PIN_WIFI, value).apply()

  val bindAddress: String
    get() = if (allowLan) "0.0.0.0" else "127.0.0.1"

  fun getOrCreateAuthToken(): String = synchronized(lock) {
    val existing = prefs.getString(KEY_AUTH_TOKEN, "") ?: ""
    if (existing.isNotEmpty()) return existing
    val created = randomHex(24)
    prefs.edit().putString(KEY_AUTH_TOKEN, created).apply()
    created
  }

  fun regenerateAuthToken(): String = synchronized(lock) {
    val next = randomHex(24)
    prefs.edit().putString(KEY_AUTH_TOKEN, next).apply()
    next
  }

  fun verifyBearer(bearerToken: String?): Boolean {
    if (!requireAuth) return true
    if (bearerToken.isNullOrBlank()) return false
    return constantTimeEquals(bearerToken.trim(), getOrCreateAuthToken())
  }

  fun endpointUrl(displayHost: String = "127.0.0.1"): String =
    "http://$displayHost:$port/mcp"

  fun legacySseUrl(displayHost: String = "127.0.0.1"): String =
    "http://$displayHost:$port/sse"

  fun buildClientConfigJson(displayHost: String = "127.0.0.1"): String {
    val serverObj = JSONObject().apply {
      put("url", endpointUrl(displayHost))
      if (requireAuth) {
        put(
          "headers",
          JSONObject().put("Authorization", "Bearer ${getOrCreateAuthToken()}"),
        )
      }
    }
    return JSONObject()
      .put("mcpServers", JSONObject().put("cinder-browser", serverObj))
      .toString(2)
  }

  private fun randomHex(numBytes: Int): String {
    val buf = ByteArray(numBytes)
    rng.nextBytes(buf)
    return buf.joinToString("") { "%02x".format(it) }
  }

  private fun constantTimeEquals(a: String, b: String): Boolean {
    if (a.length != b.length) return false
    var diff = 0
    for (i in a.indices) {
      diff = diff or (a[i].code xor b[i].code)
    }
    return diff == 0
  }

  companion object {
    const val DEFAULT_PORT = 8789
    private const val PREFS_NAME = "cinder_mcp_settings_v1"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PORT = "port"
    private const val KEY_ALLOW_LAN = "allow_lan"
    private const val KEY_REQUIRE_AUTH = "require_auth"
    private const val KEY_AUTH_TOKEN = "auth_token"
    private const val KEY_HOST_MODE = "host_mode"
    private const val KEY_PIN_WIFI = "pin_wifi_enabled"
  }
}

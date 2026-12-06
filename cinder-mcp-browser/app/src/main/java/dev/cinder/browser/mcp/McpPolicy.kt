package dev.cinder.browser.mcp

import java.net.URI

/**
 * Pure JVM-safe URL & resource guardrails for the built-in MCP browser server.
 * Allows normal http/https browsing for any external MCP agent while blocking
 * unsafe schemes and private internal browser pages.
 */
object McpPolicy {

  const val MAX_AUTOMATION_TABS = 5

  private val BLOCKED_SCHEMES = setOf(
    "javascript",
    "cinder",
    "chrome",
    "file",
    "content",
    "intent",
    "blob",
    "data",
  )

  private const val INTERNAL_HOST = "cinder.internal"
  private val ALLOWED_INTERNAL_PATHS = setOf("/test", "/test-form", "/test-moodle")

  sealed class Decision {
    data object Allow : Decision()
    data class Deny(val reason: String) : Decision()
  }

  fun normalizeOrigin(rawUrl: String): String? {
    val trimmed = rawUrl.trim()
    if (trimmed.isEmpty()) return null
    val uri = try {
      URI(trimmed)
    } catch (_: Exception) {
      return null
    }
    val scheme = uri.scheme?.lowercase() ?: return null
    val host = uri.host?.lowercase() ?: return null
    val port = uri.port
    val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
    return if (port == -1 || defaultPort) "$scheme://$host" else "$scheme://$host:$port"
  }

  fun checkUrl(url: String): Decision {
    val trimmed = url.trim()
    if (trimmed == "about:blank") return Decision.Allow

    val uri = try {
      URI(trimmed)
    } catch (_: Exception) {
      return Decision.Deny("Malformed URL")
    }
    val scheme = uri.scheme?.lowercase() ?: return Decision.Deny("Missing scheme")
    if (scheme in BLOCKED_SCHEMES) {
      return Decision.Deny("Blocked scheme: $scheme")
    }
    if (scheme != "http" && scheme != "https") {
      return Decision.Deny("Unsupported scheme: $scheme")
    }

    val host = uri.host?.lowercase() ?: return Decision.Deny("Missing host")
    if (host == INTERNAL_HOST) {
      val path = (uri.path ?: "/").trimEnd('/').ifEmpty { "/" }
      if (path !in ALLOWED_INTERNAL_PATHS) {
        return Decision.Deny("Blocked internal page: $path")
      }
    }
    return Decision.Allow
  }
}

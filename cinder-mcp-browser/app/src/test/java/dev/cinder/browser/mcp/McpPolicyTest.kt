package dev.cinder.browser.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class McpPolicyTest {

  @Test
  fun allowsPublicHttpAndHttpsUrls() {
    assertTrue(McpPolicy.checkUrl("https://example.com/path?q=1") is McpPolicy.Decision.Allow)
    assertTrue(McpPolicy.checkUrl("http://192.168.1.10:8080/") is McpPolicy.Decision.Allow)
    assertTrue(McpPolicy.checkUrl("about:blank") is McpPolicy.Decision.Allow)
  }

  @Test
  fun blocksUnsafeSchemes() {
    for (bad in listOf(
      "javascript:alert(1)",
      "file:///etc/hosts",
      "content://contacts/people",
      "cinder://userscripts",
      "chrome://settings",
      "intent://scan/#Intent;end",
      "data:text/html,<h1>x</h1>",
    )) {
      assertTrue("Expected deny for $bad", McpPolicy.checkUrl(bad) is McpPolicy.Decision.Deny)
    }
  }

  @Test
  fun restrictsInternalHostToTestFixturesOnly() {
    assertTrue(McpPolicy.checkUrl("https://cinder.internal/test") is McpPolicy.Decision.Allow)
    assertTrue(McpPolicy.checkUrl("https://cinder.internal/test-form") is McpPolicy.Decision.Allow)
    assertTrue(McpPolicy.checkUrl("https://cinder.internal/test-moodle") is McpPolicy.Decision.Allow)

    assertTrue(McpPolicy.checkUrl("https://cinder.internal/userscripts") is McpPolicy.Decision.Deny)
    assertTrue(McpPolicy.checkUrl("https://cinder.internal/devtools") is McpPolicy.Decision.Deny)
    assertTrue(McpPolicy.checkUrl("https://cinder.internal/newtab") is McpPolicy.Decision.Deny)
  }

  @Test
  fun normalizesOriginProperly() {
    assertEquals("https://example.com", McpPolicy.normalizeOrigin("HTTPS://EXAMPLE.COM:443/a"))
    assertEquals("http://example.com", McpPolicy.normalizeOrigin("http://example.com:80/b"))
    assertEquals("http://127.0.0.1:8789", McpPolicy.normalizeOrigin("http://127.0.0.1:8789/mcp"))
  }
}

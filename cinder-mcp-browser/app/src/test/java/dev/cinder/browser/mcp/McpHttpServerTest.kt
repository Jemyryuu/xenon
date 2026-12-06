package dev.cinder.browser.mcp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.charset.StandardCharsets

class McpHttpServerTest {

  private fun freePort(): Int = ServerSocket(0).use { it.localPort }

  @Test
  fun handlesStreamableHttpAuthCorsAndLegacySse() {
    val port = freePort()
    val server = McpHttpServer(
      object : McpHttpServer.RequestHandler {
        override fun authorize(req: McpHttpServer.HttpRequest): Boolean =
          req.headers["authorization"] == "Bearer secret-token"

        override fun handleHttp(req: McpHttpServer.HttpRequest): McpHttpServer.HttpResponse {
          if (req.path == "/health") {
            return McpHttpServer.HttpResponse(200, "OK", body = """{"ok":true}""")
          }
          if (!authorize(req)) {
            return McpHttpServer.HttpResponse(401, "Unauthorized", body = """{"error":"Unauthorized"}""")
          }
          return McpHttpServer.HttpResponse(
            status = 200,
            statusText = "OK",
            body = """{"jsonrpc":"2.0","id":1,"result":{"echo":true}}""",
            extraHeaders = mapOf("Mcp-Session-Id" to "sess-1"),
          )
        }

        override fun handleLegacyMessage(sessionId: String, req: McpHttpServer.HttpRequest): String =
          """{"jsonrpc":"2.0","id":2,"result":{"session":"$sessionId"}}"""
      },
    )

    server.start("127.0.0.1", port)
    try {
      // 1. /health
      val healthConn = (URL("http://127.0.0.1:$port/health").openConnection() as HttpURLConnection)
      assertEquals(200, healthConn.responseCode)
      assertTrue(healthConn.inputStream.bufferedReader().readText().contains("\"ok\":true"))

      // 2. Unauthorized POST /mcp -> 401
      val unauth = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"ping"}""".toByteArray(StandardCharsets.UTF_8)) }
      }
      assertEquals(401, unauth.responseCode)

      // 3. Authorized POST /mcp -> 200 + Mcp-Session-Id
      val auth = (URL("http://127.0.0.1:$port/mcp").openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        setRequestProperty("Authorization", "Bearer secret-token")
        outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"ping"}""".toByteArray(StandardCharsets.UTF_8)) }
      }
      assertEquals(200, auth.responseCode)
      assertEquals("sess-1", auth.getHeaderField("Mcp-Session-Id"))
      assertTrue(auth.inputStream.bufferedReader().readText().contains("\"echo\":true"))

      // 4. Legacy SSE GET /sse -> endpoint event -> POST /messages -> message event on SSE
      val sseConn = (URL("http://127.0.0.1:$port/sse").openConnection() as HttpURLConnection).apply {
        setRequestProperty("Authorization", "Bearer secret-token")
        readTimeout = 5_000
      }
      assertEquals(200, sseConn.responseCode)
      val reader = BufferedReader(InputStreamReader(sseConn.inputStream, StandardCharsets.UTF_8))
      val evLine = reader.readLine()
      val dataLine = reader.readLine()
      reader.readLine() // blank line
      assertEquals("event: endpoint", evLine)
      assertTrue(dataLine.startsWith("data: /messages?sessionId="))
      val endpointPath = dataLine.removePrefix("data: ").trim()

      val msgConn = (URL("http://127.0.0.1:$port$endpointPath").openConnection() as HttpURLConnection).apply {
        requestMethod = "POST"
        doOutput = true
        setRequestProperty("Content-Type", "application/json")
        setRequestProperty("Authorization", "Bearer secret-token")
        outputStream.use { it.write("""{"jsonrpc":"2.0","id":2,"method":"ping"}""".toByteArray(StandardCharsets.UTF_8)) }
      }
      assertEquals(202, msgConn.responseCode)

      val msgEvent = reader.readLine()
      val msgData = reader.readLine()
      assertEquals("event: message", msgEvent)
      assertTrue(msgData.contains("\"session\":"))
      sseConn.disconnect()
    } finally {
      server.stop()
    }
  }
}

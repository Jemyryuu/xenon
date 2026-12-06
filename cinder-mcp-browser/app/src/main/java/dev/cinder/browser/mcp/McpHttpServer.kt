package dev.cinder.browser.mcp

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lightweight stdlib HTTP/1.1 + SSE transport for the Model Context Protocol:
 *   - Streamable HTTP (`POST /mcp`, `GET /mcp`, `DELETE /mcp`, `OPTIONS /mcp`)
 *   - Legacy SSE (`GET /sse`, `POST /messages?sessionId=...`)
 *   - Health check (`GET /health`)
 *
 * All SSE socket writes run on a dedicated daemon executor so UI-thread events
 * never hit `NetworkOnMainThreadException`.
 */
class McpHttpServer(
  private val handler: RequestHandler,
) {

  data class HttpRequest(
    val method: String,
    val path: String,
    val queryParams: Map<String, String>,
    val headers: Map<String, String>,
    val body: String,
    val isLoopbackPeer: Boolean,
  )

  data class HttpResponse(
    val status: Int,
    val statusText: String,
    val contentType: String = "application/json; charset=utf-8",
    val body: String = "",
    val extraHeaders: Map<String, String> = emptyMap(),
  )

  interface RequestHandler {
    fun authorize(req: HttpRequest): Boolean
    fun handleHttp(req: HttpRequest): HttpResponse
    fun handleLegacyMessage(sessionId: String, req: HttpRequest): String?
  }

  private class SseClient(val id: String, val socket: Socket, val out: OutputStream) {
    val writeLock = Any()
  }

  private val running = AtomicBoolean(false)
  @Volatile private var boundHost: String = "127.0.0.1"
  @Volatile private var boundPort: Int = McpSettingsStore.DEFAULT_PORT
  private var serverSocket: ServerSocket? = null
  private var acceptThread: Thread? = null
  private var workers: ExecutorService? = null
  @Volatile private var sseWriter: ExecutorService? = null
  private val sseClients = ConcurrentHashMap<String, SseClient>()

  fun start(bindAddress: String, port: Int) {
    if (running.get() && boundHost == bindAddress && boundPort == port) return
    stop()
    val addr = InetAddress.getByName(bindAddress)
    val ss = ServerSocket(port, 32, addr)
    serverSocket = ss
    boundHost = bindAddress
    boundPort = port
    running.set(true)
    workers = Executors.newCachedThreadPool()
    sseWriter = Executors.newSingleThreadExecutor { r ->
      Thread(r, "cinder-mcp-sse").apply { isDaemon = true }
    }
    acceptThread = Thread({ acceptLoop(ss) }, "cinder-mcp-accept").apply {
      isDaemon = true
      start()
    }
    Log.i(TAG, "McpHttpServer listening on $bindAddress:$port")
  }

  fun stop() {
    if (!running.compareAndSet(true, false)) return
    try {
      serverSocket?.close()
    } catch (_: Exception) {
    }
    serverSocket = null
    for (client in sseClients.values) {
      try {
        client.socket.close()
      } catch (_: Exception) {
      }
    }
    sseClients.clear()
    sseWriter?.shutdownNow()
    sseWriter = null
    workers?.shutdownNow()
    workers = null
    Log.i(TAG, "McpHttpServer stopped")
  }

  fun isRunning(): Boolean = running.get()

  fun currentBindHost(): String = boundHost

  fun currentPort(): Int = boundPort

  fun sendSseToSession(sessionId: String, event: String, dataJson: String) {
    val client = sseClients[sessionId] ?: return
    val writer = sseWriter ?: return
    val frame = "event: $event\ndata: $dataJson\n\n".toByteArray(StandardCharsets.UTF_8)
    try {
      writer.execute { writeFrame(client, frame) }
    } catch (_: Exception) {
    }
  }

  fun broadcastSse(event: String, dataJson: String) {
    val writer = sseWriter ?: return
    if (sseClients.isEmpty()) return
    val frame = "event: $event\ndata: $dataJson\n\n".toByteArray(StandardCharsets.UTF_8)
    try {
      writer.execute {
        for (client in sseClients.values) {
          writeFrame(client, frame)
        }
      }
    } catch (_: Exception) {
    }
  }

  private fun writeFrame(client: SseClient, frame: ByteArray) {
    val alive = synchronized(client.writeLock) {
      try {
        client.out.write(frame)
        client.out.flush()
        true
      } catch (_: Exception) {
        false
      }
    }
    if (!alive) {
      sseClients.remove(client.id)
      try {
        client.socket.close()
      } catch (_: Exception) {
      }
    }
  }

  private fun acceptLoop(ss: ServerSocket) {
    while (running.get()) {
      val sock = try {
        ss.accept()
      } catch (_: Exception) {
        if (running.get()) continue else break
      }
      if (boundHost == "127.0.0.1" && !sock.inetAddress.isLoopbackAddress) {
        try {
          sock.close()
        } catch (_: Exception) {
        }
        continue
      }
      workers?.execute { handleConnection(sock) }
    }
  }

  private fun handleConnection(socket: Socket) {
    var keepOpenForSse = false
    try {
      socket.soTimeout = 20_000
      val input = BufferedInputStream(socket.getInputStream())
      val output = BufferedOutputStream(socket.getOutputStream())
      val req = readHttpRequest(input, socket.inetAddress.isLoopbackAddress) ?: return

      if (req.method == "OPTIONS") {
        writeResponse(output, HttpResponse(204, "No Content", contentType = "text/plain", body = ""))
        return
      }

      if (req.method == "GET" && (req.path == "/sse" || req.path == "/mcp")) {
        if (!handler.authorize(req)) {
          writeResponse(output, HttpResponse(401, "Unauthorized", body = """{"error":"Unauthorized"}"""))
          return
        }
        keepOpenForSse = true
        socket.soTimeout = 0
        val sid = req.headers["mcp-session-id"]?.takeIf { it.isNotBlank() }
          ?: UUID.randomUUID().toString()
        val initialPayload = if (req.path == "/sse") {
          "event: endpoint\ndata: /messages?sessionId=$sid\n\n"
        } else {
          ": connected\n\n"
        }
        val head = (
          "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Connection: keep-alive\r\n" +
            "Mcp-Session-Id: $sid\r\n" +
            corsHeaders() +
            "\r\n" +
            initialPayload
          ).toByteArray(StandardCharsets.UTF_8)
        output.write(head)
        output.flush()
        sseClients[sid] = SseClient(sid, socket, output)
        return
      }

      if (req.method == "POST" && req.path == "/messages") {
        if (!handler.authorize(req)) {
          writeResponse(output, HttpResponse(401, "Unauthorized", body = """{"error":"Unauthorized"}"""))
          return
        }
        val sid = req.queryParams["sessionId"] ?: req.headers["mcp-session-id"] ?: ""
        val replyJson = handler.handleLegacyMessage(sid, req)
        if (replyJson != null && sid.isNotEmpty()) {
          sendSseToSession(sid, "message", replyJson)
        }
        writeResponse(
          output,
          HttpResponse(
            status = 202,
            statusText = "Accepted",
            contentType = "application/json; charset=utf-8",
            body = replyJson ?: """{"accepted":true}""",
          ),
        )
        return
      }

      val res = handler.handleHttp(req)
      writeResponse(output, res)
    } catch (_: Exception) {
      // Malformed request or peer disconnect.
    } finally {
      if (!keepOpenForSse) {
        try {
          socket.close()
        } catch (_: Exception) {
        }
      }
    }
  }

  private fun readHttpRequest(input: BufferedInputStream, isLoopback: Boolean): HttpRequest? {
    val requestLine = readAsciiLine(input) ?: return null
    val parts = requestLine.trim().split(' ')
    if (parts.size < 2) return null
    val method = parts[0].uppercase()
    val rawTarget = parts[1]
    val path = rawTarget.substringBefore('?')
    val queryStr = rawTarget.substringAfter('?', "")
    val queryParams = parseQuery(queryStr)

    val headers = LinkedHashMap<String, String>()
    while (true) {
      val line = readAsciiLine(input) ?: break
      if (line.isEmpty()) break
      val colon = line.indexOf(':')
      if (colon > 0) {
        headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
      }
    }

    val contentLength = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, MAX_BODY_BYTES)
    val bodyBytes = ByteArray(contentLength)
    var read = 0
    while (read < contentLength) {
      val n = input.read(bodyBytes, read, contentLength - read)
      if (n <= 0) break
      read += n
    }
    val body = String(bodyBytes, 0, read, StandardCharsets.UTF_8)
    return HttpRequest(
      method = method,
      path = path,
      queryParams = queryParams,
      headers = headers,
      body = body,
      isLoopbackPeer = isLoopback,
    )
  }

  private fun parseQuery(query: String): Map<String, String> {
    if (query.isEmpty()) return emptyMap()
    val out = LinkedHashMap<String, String>()
    for (pair in query.split('&')) {
      val eq = pair.indexOf('=')
      if (eq > 0) {
        val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
        val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
        out[k] = v
      }
    }
    return out
  }

  private fun readAsciiLine(input: BufferedInputStream): String? {
    val buf = ByteArrayOutputStream(128)
    var b = input.read()
    if (b == -1) return null
    while (b != -1 && b != '\n'.code) {
      if (b != '\r'.code) buf.write(b)
      if (buf.size() > 8192) break
      b = input.read()
    }
    return buf.toString(StandardCharsets.UTF_8.name())
  }

  private fun writeResponse(output: OutputStream, res: HttpResponse) {
    val bodyBytes = res.body.toByteArray(StandardCharsets.UTF_8)
    val extra = buildString {
      for ((k, v) in res.extraHeaders) {
        append("$k: $v\r\n")
      }
    }
    val head = (
      "HTTP/1.1 ${res.status} ${res.statusText}\r\n" +
        "Content-Type: ${res.contentType}\r\n" +
        "Content-Length: ${bodyBytes.size}\r\n" +
        "Connection: close\r\n" +
        corsHeaders() +
        extra +
        "\r\n"
      ).toByteArray(StandardCharsets.UTF_8)
    output.write(head)
    output.write(bodyBytes)
    output.flush()
  }

  private fun corsHeaders(): String =
    "Access-Control-Allow-Origin: *\r\n" +
      "Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n" +
      "Access-Control-Allow-Headers: Content-Type, Accept, Authorization, Mcp-Session-Id, MCP-Protocol-Version\r\n" +
      "Access-Control-Expose-Headers: Mcp-Session-Id, MCP-Protocol-Version\r\n"

  companion object {
    private const val TAG = "CinderMcpHttp"
    private const val MAX_BODY_BYTES = 2 * 1024 * 1024
  }
}

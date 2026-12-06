package dev.cinder.browser.automation

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Append-only JSONL audit log for every automation action taken inside Cinder.
 * Stored at `/data/data/dev.cinder.browser/files/automation-audit.jsonl`.
 */
class AutomationAuditLog(context: Context) {

  private val logFile = File(context.filesDir, FILE_NAME)
  private val lock = Any()

  fun append(
    taskId: String?,
    tabId: Long?,
    method: String,
    ref: String? = null,
    origin: String? = null,
    result: String,
    screenshotHash: String? = null,
  ) {
    val entry = JSONObject().apply {
      put("ts", System.currentTimeMillis())
      put("taskId", taskId ?: "")
      put("tabId", tabId ?: JSONObject.NULL)
      put("method", method)
      put("ref", ref ?: "")
      put("origin", origin ?: "")
      put("result", redact(result))
      if (!screenshotHash.isNullOrEmpty()) {
        put("screenshotHash", screenshotHash)
      }
    }
    val line = (entry.toString() + "\n").toByteArray(StandardCharsets.UTF_8)
    synchronized(lock) {
      try {
        FileOutputStream(logFile, true).use { out ->
          out.write(line)
          out.flush()
        }
      } catch (_: Exception) {
        // Best-effort audit persistence; never crash automation flow.
      }
    }
  }

  fun readTail(maxLines: Int = 80): List<String> {
    synchronized(lock) {
      if (!logFile.exists()) return emptyList()
      return try {
        val all = logFile.readLines(StandardCharsets.UTF_8)
        if (all.size <= maxLines) all else all.subList(all.size - maxLines, all.size)
      } catch (_: Exception) {
        emptyList()
      }
    }
  }

  fun filePath(): String = logFile.absolutePath

  private fun redact(value: String): String {
    if (SENSITIVE_RE.containsMatchIn(value)) return "[REDACTED]"
    return value.take(240)
  }

  companion object {
    const val FILE_NAME = "automation-audit.jsonl"
    private val SENSITIVE_RE = Regex(
      """(password|passwd|cvc|cvv|card[-_\s]?number|one[-_\s]?time[-_\s]?code|bearer\s+[a-f0-9]{16,})""",
      RegexOption.IGNORE_CASE,
    )

    fun sha256Hex(bytes: ByteArray): String {
      val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
      return digest.joinToString("") { "%02x".format(it) }
    }
  }
}

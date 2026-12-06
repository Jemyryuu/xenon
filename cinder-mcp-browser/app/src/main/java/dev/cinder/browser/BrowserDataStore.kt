package dev.cinder.browser

import android.content.Context
import android.net.Uri
import androidx.webkit.WebViewCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists browser bookmarks, browsing history, and search engine preference
 * under versioned `SharedPreferences`.
 */
class BrowserDataStore(context: Context) {

  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  data class Bookmark(val url: String, val title: String, val createdAt: Long)
  data class HistoryEntry(val url: String, val title: String, val visitedAt: Long)

  init {
    seedDefaultBookmarksIfNeeded()
  }

  @Synchronized
  fun getSearchEngine(): String =
    prefs.getString(KEY_SEARCH_ENGINE, ENGINE_GOOGLE) ?: ENGINE_GOOGLE

  @Synchronized
  fun setSearchEngine(engine: String) {
    val normalized = if (engine == ENGINE_DUCKDUCKGO) ENGINE_DUCKDUCKGO else ENGINE_GOOGLE
    prefs.edit().putString(KEY_SEARCH_ENGINE, normalized).apply()
  }

  fun buildSearchUrl(query: String): String {
    val encoded = Uri.encode(query)
    return if (getSearchEngine() == ENGINE_DUCKDUCKGO) {
      "https://duckduckgo.com/?q=$encoded"
    } else {
      "https://www.google.com/search?q=$encoded"
    }
  }

  @Synchronized
  fun listBookmarks(): List<Bookmark> {
    val raw = prefs.getString(KEY_BOOKMARKS, null) ?: return emptyList()
    return try {
      val arr = JSONArray(raw)
      (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        Bookmark(
          url = o.getString("url"),
          title = o.optString("title", o.getString("url")),
          createdAt = o.optLong("createdAt", 0L),
        )
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  @Synchronized
  fun isBookmarked(url: String?): Boolean {
    val key = normalizeBookmarkUrl(url) ?: return false
    return listBookmarks().any { it.url == key }
  }

  @Synchronized
  fun toggleBookmark(url: String, title: String): Boolean {
    val key = normalizeBookmarkUrl(url) ?: return false
    val current = listBookmarks().toMutableList()
    val existingIdx = current.indexOfFirst { it.url == key }
    return if (existingIdx >= 0) {
      current.removeAt(existingIdx)
      saveBookmarksLocked(current)
      false
    } else {
      current.add(0, Bookmark(key, title.ifBlank { key }, System.currentTimeMillis()))
      saveBookmarksLocked(current)
      true
    }
  }

  @Synchronized
  fun removeBookmark(url: String) {
    val key = normalizeBookmarkUrl(url) ?: return
    val filtered = listBookmarks().filterNot { it.url == key }
    saveBookmarksLocked(filtered)
  }

  @Synchronized
  fun listHistory(): List<HistoryEntry> {
    val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
    return try {
      val arr = JSONArray(raw)
      (0 until arr.length()).map { i ->
        val o = arr.getJSONObject(i)
        HistoryEntry(
          url = o.getString("url"),
          title = o.optString("title", o.getString("url")),
          visitedAt = o.optLong("visitedAt", 0L),
        )
      }
    } catch (_: Exception) {
      emptyList()
    }
  }

  @Synchronized
  fun recordVisit(url: String?, title: String?, isPrivate: Boolean) {
    if (isPrivate) return
    val display = CinderHosts.displayUrl(url)
    if (display.isEmpty() || display.startsWith(CinderHosts.NEWTAB_DISPLAY_URL) ||
      display.startsWith(CinderHosts.DEVTOOLS_DISPLAY_URL)
    ) {
      return
    }
    val current = listHistory().toMutableList()
    current.removeAll { it.url == display }
    current.add(
      0,
      HistoryEntry(
        url = display,
        title = (title ?: "").ifBlank { display },
        visitedAt = System.currentTimeMillis(),
      ),
    )
    if (current.size > MAX_HISTORY) {
      current.subList(MAX_HISTORY, current.size).clear()
    }
    saveHistoryLocked(current)
  }

  @Synchronized
  fun clearHistory() {
    prefs.edit().remove(KEY_HISTORY).apply()
  }

  fun createHomeMessageListener(
    onOpenUrl: (url: String, newTab: Boolean) -> Unit,
    onOpenDevTools: () -> Unit,
  ): WebViewCompat.WebMessageListener =
    WebViewCompat.WebMessageListener { _, message, sourceOrigin, isMainFrame, replyProxy ->
      if (!isMainFrame || sourceOrigin.toString() != "https://cinder.internal") {
        return@WebMessageListener
      }
      val req = try {
        JSONObject(message.data ?: return@WebMessageListener)
      } catch (_: Exception) {
        return@WebMessageListener
      }

      val id = req.optString("id", "")
      val action = req.optString("action", "")
      when (action) {
        "getHomeData" -> replyProxy.postMessage(buildHomeDataPayload(id).toString())

        "removeBookmark" -> {
          removeBookmark(req.optString("url", ""))
          replyProxy.postMessage(buildHomeDataPayload(id).toString())
        }

        "clearHistory" -> {
          clearHistory()
          replyProxy.postMessage(buildHomeDataPayload(id).toString())
        }

        "setSearchEngine" -> {
          setSearchEngine(req.optString("engine", ENGINE_GOOGLE))
          replyProxy.postMessage(buildHomeDataPayload(id).toString())
        }

        "openUrl" -> {
          val raw = req.optString("url", "")
          val newTab = req.optBoolean("newTab", false)
          if (raw.isNotEmpty()) {
            onOpenUrl(raw, newTab)
          }
          replyProxy.postMessage(JSONObject().apply { put("id", id); put("ok", true) }.toString())
        }

        "openDevTools" -> {
          onOpenDevTools()
          replyProxy.postMessage(JSONObject().apply { put("id", id); put("ok", true) }.toString())
        }

        else -> replyProxy.postMessage(
          JSONObject().apply { put("id", id); put("ok", false) }.toString(),
        )
      }
    }

  private fun buildHomeDataPayload(id: String): JSONObject {
    val bmArr = JSONArray()
    for (b in listBookmarks()) {
      bmArr.put(
        JSONObject().apply {
          put("url", b.url)
          put("title", b.title)
          put("createdAt", b.createdAt)
        },
      )
    }
    val histArr = JSONArray()
    for (h in listHistory()) {
      histArr.put(
        JSONObject().apply {
          put("url", h.url)
          put("title", h.title)
          put("visitedAt", h.visitedAt)
        },
      )
    }
    return JSONObject().apply {
      put("id", id)
      put("ok", true)
      put("searchEngine", getSearchEngine())
      put("bookmarks", bmArr)
      put("history", histArr)
    }
  }

  private fun normalizeBookmarkUrl(url: String?): String? {
    val display = CinderHosts.displayUrl(url).trim()
    if (display.isEmpty() || display.startsWith(CinderHosts.NEWTAB_DISPLAY_URL) ||
      display.startsWith(CinderHosts.DEVTOOLS_DISPLAY_URL)
    ) {
      return null
    }
    return display
  }

  private fun seedDefaultBookmarksIfNeeded() {
    if (prefs.getBoolean(KEY_BOOKMARKS_SEEDED, false)) return
    val defaults = listOf(
      Bookmark("https://www.google.com/", "Google", System.currentTimeMillis()),
      Bookmark("https://en.m.wikipedia.org/", "Wikipedia", System.currentTimeMillis()),
      Bookmark("https://github.com/", "GitHub", System.currentTimeMillis()),
      Bookmark("cinder://userscripts", "Userscripts", System.currentTimeMillis()),
      Bookmark("http://cinder.test/", "Cinder Proof", System.currentTimeMillis()),
    )
    saveBookmarksLocked(defaults)
    prefs.edit().putBoolean(KEY_BOOKMARKS_SEEDED, true).apply()
  }

  private fun saveBookmarksLocked(list: List<Bookmark>) {
    val arr = JSONArray()
    for (b in list) {
      arr.put(
        JSONObject().apply {
          put("url", b.url)
          put("title", b.title)
          put("createdAt", b.createdAt)
        },
      )
    }
    prefs.edit()
      .putInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION)
      .putString(KEY_BOOKMARKS, arr.toString())
      .apply()
  }

  private fun saveHistoryLocked(list: List<HistoryEntry>) {
    val arr = JSONArray()
    for (h in list) {
      arr.put(
        JSONObject().apply {
          put("url", h.url)
          put("title", h.title)
          put("visitedAt", h.visitedAt)
        },
      )
    }
    prefs.edit()
      .putInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION)
      .putString(KEY_HISTORY, arr.toString())
      .apply()
  }

  companion object {
    private const val PREFS_NAME = "cinder_browser_v1"
    private const val KEY_SCHEMA_VERSION = "schema_version"
    private const val KEY_BOOKMARKS = "bookmarks"
    private const val KEY_HISTORY = "history"
    private const val KEY_BOOKMARKS_SEEDED = "bookmarks_seeded_v1"
    private const val KEY_SEARCH_ENGINE = "search_engine"
    private const val SCHEMA_VERSION = 1
    private const val MAX_HISTORY = 200
    const val ENGINE_GOOGLE = "google"
    const val ENGINE_DUCKDUCKGO = "duckduckgo"
  }
}

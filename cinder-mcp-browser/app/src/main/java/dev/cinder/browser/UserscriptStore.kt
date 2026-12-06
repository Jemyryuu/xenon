package dev.cinder.browser

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import dev.cinder.browser.engine.CompiledPattern
import dev.cinder.browser.engine.RunAt
import dev.cinder.browser.engine.Userscript
import dev.cinder.browser.engine.UserscriptException
import dev.cinder.browser.engine.UserscriptRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.Collator
import java.util.UUID

/**
 * Owns installed userscripts, versioned persistence, eager `@require` caching,
 * and generation of the single `addDocumentStartJavaScript` bootstrap payload.
 */
class UserscriptStore(private val context: Context) {

  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val requirePrefs = context.getSharedPreferences(REQUIRE_PREFS_NAME, Context.MODE_PRIVATE)

  /**
   * Durable script memory. The preferences mirror alone is not enough: its
   * `apply()` is asynchronous, so a process kill right after an install can
   * drop the last write. `AtomicFile` writes to a temp file, fsyncs, and
   * renames, so the on-disk set is always either the previous complete set or
   * the new one — never a half-written file.
   */
  private val storeDir = File(context.filesDir, STORE_DIR)
  private val storeFile = File(storeDir, STORE_FILE)
  private val atomicStore = AtomicFile(storeFile)

  val registry = UserscriptRegistry()

  sealed class InstallResult {
    data class Ok(val script: Userscript, val requireWarnings: List<String>) : InstallResult()
    data class Error(val code: String, val message: String) : InstallResult()
  }

  init {
    loadFromDisk()
    seedBundledIfFirstRun()
    refreshManagedScripts()
  }

  /** Forces the in-memory set to disk. Safe to call from the Activity lifecycle. */
  @Synchronized
  fun flush() {
    persistLocked()
  }

  @Synchronized
  fun listSorted(): List<Userscript> =
    registry.all().sortedWith(DISPLAY_ORDER)

  @Synchronized
  fun get(uuid: String): Userscript? = registry.get(uuid)

  /**
   * Parses, eagerly fetches `@require` dependencies, and persists a userscript.
   * Call from a background thread when `@require` URLs may hit the network.
   */
  fun install(source: String, installUrl: String = ""): InstallResult {
    val parsed = try {
      Userscript.fromSource(source)
    } catch (e: UserscriptException) {
      return InstallResult.Error(e.code, e.message ?: "Invalid userscript")
    }

    val requireWarnings = mutableListOf<String>()
    for (reqUrl in parsed.requires) {
      val body = fetchRequire(reqUrl)
      if (body == null) {
        requireWarnings.add("Failed to fetch @require: $reqUrl")
      }
    }

    synchronized(this) {
      val now = System.currentTimeMillis()
      val existing = findDuplicate(parsed)
      val uuid = existing?.uuid ?: UUID.randomUUID().toString()
      val installedAt = existing?.installedAt ?: now
      val enabled = existing?.enabled ?: true

      val finalScript = Userscript(
        metadata = parsed.metadata,
        source = source,
        url = installUrl.ifEmpty { existing?.url ?: "" },
        uuid = uuid,
        enabled = enabled,
        installedAt = installedAt,
        updatedAt = now,
      )

      registry.add(finalScript)
      persistLocked()
      return InstallResult.Ok(finalScript, requireWarnings)
    }
  }

  @Synchronized
  fun setEnabled(uuid: String, enabled: Boolean): Boolean {
    val existing = registry.get(uuid) ?: return false
    registry.add(
      Userscript(
        metadata = existing.metadata,
        source = existing.source,
        url = existing.url,
        uuid = existing.uuid,
        enabled = enabled,
        installedAt = existing.installedAt,
        updatedAt = existing.updatedAt,
      ),
    )
    persistLocked()
    return true
  }

  @Synchronized
  fun remove(uuid: String): Boolean {
    val removed = registry.remove(uuid)
    if (removed) {
      context.getSharedPreferences(valuePrefsName(uuid), Context.MODE_PRIVATE)
        .edit()
        .clear()
        .apply()
      persistLocked()
    }
    return removed
  }

  @Synchronized
  fun buildBootstrapJs(): String {
    val template = context.assets.open("dispatcher.js")
      .bufferedReader(StandardCharsets.UTF_8)
      .use { it.readText() }

    val orderedEnabled = registry.enabled().sortedWith(INJECTION_ORDER)
    val scriptsJson = JSONArray()
    for (script in orderedEnabled) {
      scriptsJson.put(serializeScriptForBootstrap(script))
    }

    val safeJson = scriptsJson.toString()
      .replace("\u2028", "\\u2028")
      .replace("\u2029", "\\u2029")

    return template.replace("/*__CINDER_SCRIPTS__*/[]", safeJson)
  }

  @Synchronized
  fun buildContextMenuRunnerJs(uuid: String): String? {
    val script = registry.get(uuid) ?: return null
    if (!script.enabled) return null
    val json = serializeScriptForBootstrap(script).toString()
      .replace("\u2028", "\\u2028")
      .replace("\u2029", "\\u2029")
    return "window.__cinderRunScript && window.__cinderRunScript($json);"
  }

  @Synchronized
  fun serializeForManager(): JSONArray {
    val arr = JSONArray()
    for (script in listSorted()) {
      arr.put(serializeScriptForManager(script))
    }
    return arr
  }

  fun serializeScriptForManager(script: Userscript): JSONObject {
    val warningsArr = JSONArray()
    for (w in script.metadata.warnings) {
      warningsArr.put(
        JSONObject().apply {
          put("kind", w.kind)
          put("value", w.value ?: "")
        },
      )
    }
    for (p in script.invalidPatterns) {
      warningsArr.put(
        JSONObject().apply {
          put("kind", p.reason)
          put("value", "${p.kind}: ${p.value}")
        },
      )
    }

    return JSONObject().apply {
      put("uuid", script.uuid ?: "")
      put("name", script.name)
      put("displayName", script.displayName)
      put("namespace", script.namespace)
      put("version", script.version)
      put("description", script.metadata.description)
      put("enabled", script.enabled)
      put("runAt", script.runAt)
      put("runAtDeclared", script.runAtDeclared)
      put("grantNone", script.grantNone)
      put("noframes", script.noframes)
      put("matches", JSONArray(script.metadata.matches))
      put("includes", JSONArray(script.metadata.includes))
      put("excludeMatches", JSONArray(script.metadata.excludeMatches))
      put("excludes", JSONArray(script.metadata.excludes))
      put("grants", JSONArray(script.grants))
      put("connects", JSONArray(script.connects))
      put("requires", JSONArray(script.requires))
      put("unknownKeys", JSONArray(script.metadata.unknownKeys))
      put("warnings", warningsArr)
      put("installedAt", script.installedAt)
    }
  }

  private fun serializeScriptForBootstrap(script: Userscript): JSONObject {
    val requireBodies = JSONArray()
    for (reqUrl in script.requires) {
      val cached = requirePrefs.getString(sha256(reqUrl), null)
      if (cached != null) requireBodies.put(cached)
    }

    return JSONObject().apply {
      put("uuid", script.uuid ?: "")
      put("name", script.name)
      put("displayName", script.displayName)
      put("namespace", script.namespace)
      put("version", script.version)
      put("description", script.metadata.description)
      put("enabled", script.enabled)
      put("runAt", script.runAt)
      put("noframes", script.noframes)
      put("contextMenu", script.contextMenu)
      put("catchAll", script.catchAll)
      put("grantNone", script.grantNone)
      put("unwrap", script.metadata.unwrap)
      put("grants", JSONArray(script.grants))
      put("connects", JSONArray(script.connects))
      put("matches", serializePatterns(script.matchMatchers))
      put("excludeMatches", serializePatterns(script.excludeMatchMatchers))
      put("includes", serializePatterns(script.includeMatchers))
      put("excludes", serializePatterns(script.excludeMatchers))
      put("requireBodies", requireBodies)
      put("code", script.source)
    }
  }

  private fun serializePatterns(patterns: List<CompiledPattern>): JSONArray {
    val arr = JSONArray()
    for (p in patterns) {
      arr.put(
        JSONObject().apply {
          put("source", p.source)
          put("flags", p.flags)
        },
      )
    }
    return arr
  }

  private fun findDuplicate(candidate: Userscript): Userscript? {
    if (candidate.name.isEmpty()) return null
    return registry.all().firstOrNull {
      it.name == candidate.name && it.namespace == candidate.namespace
    }
  }

  private fun loadFromDisk() {
    val stored = readStoredPayload() ?: return
    val version = stored.optInt("schemaVersion", stored.optInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION))
    if (version > SCHEMA_VERSION) {
      Log.w(TAG, "Newer storage schema $version encountered; leaving store untouched")
      return
    }

    val arr = stored.optJSONArray("scripts") ?: return
    for (i in 0 until arr.length()) {
      val obj = arr.optJSONObject(i) ?: continue
      val source = obj.optString("source", "")
      if (source.isEmpty()) continue
      val script = Userscript.tryFromSource(
        source = source,
        url = obj.optString("url", ""),
        uuid = obj.optString("uuid", "").takeIf { it.isNotEmpty() },
        enabled = obj.optBoolean("enabled", true),
        installedAt = obj.optLong("installedAt", 0L),
        updatedAt = obj.optLong("updatedAt", 0L),
      )
      if (script != null) {
        registry.add(script)
      }
    }

    // Normalise whatever was read — a legacy prefs array, a prefs-only install
    // from an older build, or a stale mirror — into the file-backed form.
    synchronized(this) { persistLocked() }
  }

  /**
   * Reads both persistence slots and returns the newer one. The file is
   * authoritative in a tie; preferences still hold data written by a build
   * that predates the file store, so an upgrade has to see it.
   */
  private fun readStoredPayload(): JSONObject? {
    val fromFile = readFilePayload()
    val fromPrefs = readPrefsPayload()
    if (fromFile == null) return fromPrefs
    if (fromPrefs == null) return fromFile
    val fileSavedAt = fromFile.optLong("savedAt", 0L)
    val prefsSavedAt = fromPrefs.optLong("savedAt", 0L)
    return if (fileSavedAt >= prefsSavedAt) fromFile else fromPrefs
  }

  private fun readFilePayload(): JSONObject? {
    if (!storeFile.exists()) return null
    return try {
      val text = String(atomicStore.readFully(), StandardCharsets.UTF_8)
      if (text.isBlank()) null else JSONObject(text)
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read script store file", e)
      null
    }
  }

  private fun readPrefsPayload(): JSONObject? {
    val raw = prefs.getString(KEY_SCRIPTS_JSON, null) ?: return null
    return try {
      val obj = runCatching { JSONObject(raw) }.getOrNull()
      if (obj != null && obj.has("scripts")) {
        obj.put("savedAt", obj.optLong("savedAt", 0L))
      } else {
        // Legacy shape: the key held a bare JSON array.
        JSONObject()
          .put("schemaVersion", prefs.getInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION))
          .put("savedAt", 0L)
          .put("scripts", JSONArray(raw))
      }
    } catch (e: Exception) {
      Log.e(TAG, "Failed to read persisted scripts from preferences", e)
      null
    }
  }

  private fun seedBundledIfFirstRun() {
    if (prefs.getBoolean(KEY_SEEDED_V1, false)) return

    val bundledAssets = listOf(
      "test-userscript.user.js",
      "test-userscript-idle.user.js",
    )
    for (asset in bundledAssets) {
      try {
        val source = context.assets.open(asset)
          .bufferedReader(StandardCharsets.UTF_8)
          .use { it.readText() }
        install(source, "asset://$asset")
      } catch (e: Exception) {
        Log.e(TAG, "Failed to seed bundled script $asset", e)
      }
    }
    prefs.edit().putBoolean(KEY_SEEDED_V1, true).apply()
  }

  /**
   * Keeps app-shipped scripts current. When a rebuild changes a bundled script
   * — new `@match` hosts, a fixed hook — the copy already on the device still
   * holds the old source, and reinstalling the APK does not touch app data. So
   * each managed asset is compared with the installed script of the same
   * name/namespace and re-installed when they differ. [install] carries the
   * existing uuid, `installedAt` and `enabled` across, so a refresh updates the
   * code without resurrecting a script the operator switched off.
   *
   * Deliberately additive-only: a managed script that is not installed (never
   * seeded, or removed) is left alone. Seeding puts it there on a first run;
   * this only refreshes.
   */
  @Synchronized
  private fun refreshManagedScripts() {
    for (asset in MANAGED_ASSETS) {
      val source = readAssetText(asset) ?: continue
      val parsed = try {
        Userscript.fromSource(source)
      } catch (e: UserscriptException) {
        Log.e(TAG, "Bundled script $asset is not parseable", e)
        continue
      }
      val existing = findDuplicate(parsed) ?: continue
      if (existing.source == source) continue
      install(source, "asset://$asset")
    }
  }

  private fun readAssetText(asset: String): String? = try {
    context.assets.open(asset)
      .bufferedReader(StandardCharsets.UTF_8)
      .use { it.readText() }
  } catch (e: Exception) {
    Log.e(TAG, "Failed to read bundled script $asset", e)
    null
  }

  private fun persistLocked() {
    val arr = JSONArray()
    for (script in registry.all()) {
      arr.put(
        JSONObject().apply {
          put("uuid", script.uuid)
          put("url", script.url)
          put("enabled", script.enabled)
          put("installedAt", script.installedAt)
          put("updatedAt", script.updatedAt)
          put("source", script.source)
        },
      )
    }

    val payload = JSONObject()
      .put("schemaVersion", SCHEMA_VERSION)
      .put("savedAt", System.currentTimeMillis())
      .put("scripts", arr)

    writeFilePayload(payload)
    writePrefsMirror(payload)
  }

  private fun writeFilePayload(payload: JSONObject) {
    var stream: FileOutputStream? = null
    try {
      if (!storeDir.exists() && !storeDir.mkdirs()) {
        Log.e(TAG, "Could not create script store directory")
        return
      }
      stream = atomicStore.startWrite()
      stream.write(payload.toString().toByteArray(StandardCharsets.UTF_8))
      atomicStore.finishWrite(stream)
    } catch (e: Exception) {
      if (stream != null) atomicStore.failWrite(stream)
      Log.e(TAG, "Failed to write script store file", e)
    }
  }

  private fun writePrefsMirror(payload: JSONObject) {
    // commit(), not apply(): the mirror has to be on disk before the next
    // process start reads it. This runs on install/remove/toggle, not on
    // navigation, so a synchronous write is cheap.
    prefs.edit()
      .putInt(KEY_SCHEMA_VERSION, SCHEMA_VERSION)
      .putString(KEY_SCRIPTS_JSON, payload.toString())
      .commit()
  }

  private fun fetchRequire(urlString: String): String? {
    val cacheKey = sha256(urlString)
    requirePrefs.getString(cacheKey, null)?.let { return it }

    val parsedUrl = try {
      URL(urlString)
    } catch (_: Exception) {
      return null
    }
    if (parsedUrl.protocol != "http" && parsedUrl.protocol != "https") return null

    var conn: HttpURLConnection? = null
    return try {
      conn = (parsedUrl.openConnection() as HttpURLConnection).apply {
        connectTimeout = 10_000
        readTimeout = 10_000
        instanceFollowRedirects = true
        requestMethod = "GET"
      }
      if (conn.responseCode !in 200..299) return null

      val buf = ByteArrayOutputStream()
      val tmp = ByteArray(8192)
      var total = 0
      conn.inputStream.use { input ->
        while (true) {
          val n = input.read(tmp)
          if (n <= 0) break
          total += n
          if (total > MAX_REQUIRE_BYTES) return null
          buf.write(tmp, 0, n)
        }
      }
      val body = buf.toString(StandardCharsets.UTF_8.name())
      requirePrefs.edit().putString(cacheKey, body).apply()
      body
    } catch (e: Exception) {
      Log.w(TAG, "Failed to fetch @require $urlString: ${e.message}")
      null
    } finally {
      conn?.disconnect()
    }
  }

  companion object {
    private const val TAG = "Cinder"
    private const val PREFS_NAME = "cinder_userscripts_v1"
    private const val REQUIRE_PREFS_NAME = "cinder_require_cache_v1"
    private const val STORE_DIR = "userscripts"
    private const val STORE_FILE = "scripts.json"

    /** Shipped scripts whose source the store keeps in step with the APK. */
    private val MANAGED_ASSETS = emptyList<String>()
    private const val KEY_SCHEMA_VERSION = "schema_version"
    private const val KEY_SCRIPTS_JSON = "scripts_json"
    private const val KEY_SEEDED_V1 = "seeded_v1"
    private const val SCHEMA_VERSION = 1
    private const val MAX_REQUIRE_BYTES = 2 * 1024 * 1024

    fun valuePrefsName(uuid: String): String = "cinder_gm_values_$uuid"

    private val INJECTION_ORDER = Comparator<Userscript> { a, b ->
      if (a.runAtOrder != b.runAtOrder) return@Comparator a.runAtOrder - b.runAtOrder
      val collator = Collator.getInstance()
      val byName = collator.compare(a.displayName, b.displayName)
      if (byName != 0) return@Comparator byName
      collator.compare(a.uuid.toString(), b.uuid.toString())
    }

    private val DISPLAY_ORDER = Comparator<Userscript> { a, b ->
      val collator = Collator.getInstance()
      val byName = collator.compare(a.displayName, b.displayName)
      if (byName != 0) return@Comparator byName
      RunAt.order(a.runAt) - RunAt.order(b.runAt)
    }

    private fun sha256(input: String): String {
      val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
      return digest.joinToString("") { "%02x".format(it) }
    }
  }
}

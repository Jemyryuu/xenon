package dev.cinder.browser.engine

/**
 * Parser for the `// ==UserScript== ... // ==/UserScript==` block, ported from
 * `engine/src/metadata.js`.
 *
 * Three properties drive the shape of the result:
 *
 *   - **Lossless.** Every declared key survives in [Metadata.raw] as a list,
 *     including keys this engine does not interpret, because the manager UI has
 *     to display and round-trip them.
 *   - **Order-preserving.** [Metadata.raw] is a [LinkedHashMap] and
 *     [Metadata.entries] keeps file order, so `@resource` blocks stay positional
 *     and hand-inspection reads the same as the file.
 *   - **Degrading.** A malformed line is dropped with a warning. A missing or
 *     unterminated block is a hard null, because a file without one is not a
 *     userscript.
 *
 * Localization follows Tampermonkey: `@name:pt-BR`. Only `name` and
 * `description` are localizable; a colon in any other key is left verbatim,
 * since `@match` values contain colons of their own.
 */
object MetadataParser {

  const val OPEN_MARKER = "==UserScript=="
  const val CLOSE_MARKER = "==/UserScript=="

  /**
   * The block belongs at the top of the file. The cap stops a pathological
   * multi-megabyte input from costing a full scan.
   */
  const val MAX_SCAN_LINES = 8192

  /** Keys whose values accumulate instead of replacing. */
  private val MULTI_VALUE = setOf(
    "antifeature", "connect", "exclude", "exclude-match", "grant",
    "icon", "include", "match", "require", "resource",
  )

  /** Keys that accept a `:locale` suffix. */
  private val LOCALIZABLE = setOf("name", "description")

  /** Every key this parser gives meaning to; the rest surface as unknown. */
  private val KNOWN_KEYS = setOf(
    "antifeature", "author", "connect", "copyright", "description",
    "downloadurl", "exclude", "exclude-match", "grant", "homepage",
    "homepageurl", "icon", "include", "license", "match", "name", "namespace",
    "noframes", "require", "resource", "run-at", "sandbox", "supporturl",
    "unwrap", "updateurl", "version", "website",
  )

  private val ENTRY_RE = Regex("^@(\\S+)(?:\\s+([\\s\\S]*))?$")

  data class Block(val start: Int, val end: Int, val lines: List<String>)

  /** Parses a source file, or returns null when it carries no usable block. */
  fun parse(source: String?): Metadata? {
    val block = extractBlock(source) ?: return null

    val raw = LinkedHashMap<String, MutableList<String>>()
    val entries = ArrayList<MetadataEntry>()

    for (line in block.lines) {
      val entry = parseEntry(line) ?: continue
      raw.getOrPut(entry.key) { ArrayList() }.add(entry.value)
      entries.add(entry)
    }

    return build(block, raw, entries)
  }

  /** Locates the block and returns its interior lines, or null. */
  fun extractBlock(source: String?): Block? {
    if (source.isNullOrEmpty()) return null

    val text = if (source[0] == '\uFEFF') source.substring(1) else source
    val lines = splitLines(text)
    val limit = minOf(lines.size, MAX_SCAN_LINES)

    var open = -1
    for (i in 0 until limit) {
      if (stripComment(lines[i]) == OPEN_MARKER) {
        open = i
        break
      }
    }
    if (open == -1) return null

    for (i in open + 1 until limit) {
      if (stripComment(lines[i]) == CLOSE_MARKER) {
        return Block(open, i, lines.subList(open + 1, i))
      }
    }

    // An opening marker with no closing marker is malformed, not empty.
    return null
  }

  /** Strips a leading comment prefix from a candidate marker or directive. */
  fun stripComment(line: String): String {
    var text = line.trim()

    text = when {
      text.startsWith("/*") -> text.substring(2).trim()
      text.startsWith("//") -> text.substring(2).trim()
      text.startsWith("*") -> text.substring(1).trim()
      else -> text
    }

    // Tolerates the block-comment form, where the closing marker shares a line
    // with the last directive.
    if (text.endsWith("*/")) text = text.substring(0, text.length - 2).trim()

    return text
  }

  /** Splits one line into key parts, or null when it is not a directive. */
  fun parseEntry(line: String): MetadataEntry? {
    val text = stripComment(line)
    if (text.isEmpty() || text[0] != '@') return null

    val match = ENTRY_RE.find(text) ?: return null
    val declared = match.groupValues[1]
    val value = match.groupValues[2].trim()

    // Keys are case-insensitive so the base is folded. The locale tag is kept as
    // written: `pt-BR` is how the author typed it and mangling it in the manager
    // UI is a gratuitous loss.
    val colon = declared.indexOf(':')
    val lower = declared.lowercase()
    val base = if (colon == -1) lower else lower.substring(0, colon)
    val localized = colon != -1 && LOCALIZABLE.contains(base)
    val locale = if (localized) declared.substring(colon + 1) else ""

    return MetadataEntry(
      key = if (localized) "$base:$locale" else lower,
      base = base,
      locale = locale,
      value = value,
    )
  }

  /** Splits on `\r\n`, `\r` or `\n`, keeping a trailing empty segment. */
  private fun splitLines(text: String): List<String> {
    val out = ArrayList<String>()
    val current = StringBuilder()
    var i = 0
    while (i < text.length) {
      when (text[i]) {
        '\r' -> {
          out.add(current.toString())
          current.setLength(0)
          if (i + 1 < text.length && text[i + 1] == '\n') i += 1
        }
        '\n' -> {
          out.add(current.toString())
          current.setLength(0)
        }
        else -> current.append(text[i])
      }
      i += 1
    }
    out.add(current.toString())
    return out
  }

  private fun build(
    block: Block,
    raw: Map<String, MutableList<String>>,
    entries: List<MetadataEntry>,
  ): Metadata {
    fun values(key: String): List<String> = raw[key] ?: emptyList()
    fun first(key: String): String = values(key).firstOrNull() ?: ""
    fun list(key: String): List<String> = values(key).filter { it.isNotEmpty() }

    val names = collectLocales(raw, "name")
    val descriptions = collectLocales(raw, "description")
    val grants = list("grant")

    val declaredRunAt = first("run-at")
    val normalizedRunAt = RunAt.normalize(declaredRunAt)

    val warnings = ArrayList<MetadataWarning>()
    if (declaredRunAt.isNotEmpty() && normalizedRunAt == null) {
      warnings.add(MetadataWarning("unknown-run-at", declaredRunAt))
    }

    val name = pickLocalized(names, "en")
    if (name.isEmpty()) warnings.add(MetadataWarning("missing-name"))

    val resources = ArrayList<Resource>()
    for (value in list("resource")) {
      val parsed = parseResource(value)
      if (parsed != null) resources.add(parsed)
      else warnings.add(MetadataWarning("empty-resource", value))
    }

    val antifeatures = ArrayList<Antifeature>()
    for (value in list("antifeature")) {
      parseAntifeature(value)?.let { antifeatures.add(it) }
    }

    val homepage = first("homepage")
      .ifEmpty { first("homepageurl") }
      .ifEmpty { first("website") }

    return Metadata(
      blockStart = block.start,
      blockEnd = block.end,
      raw = raw.mapValues { it.value.toList() },
      entries = entries,
      warnings = warnings,
      name = name,
      names = names,
      description = pickLocalized(descriptions, "en"),
      descriptions = descriptions,
      namespace = first("namespace"),
      version = first("version"),
      author = first("author"),
      license = first("license"),
      copyright = first("copyright"),
      icons = list("icon"),
      homepage = homepage,
      supportURL = first("supporturl"),
      updateURL = first("updateurl"),
      downloadURL = first("downloadurl"),
      matches = list("match"),
      excludeMatches = list("exclude-match"),
      includes = list("include"),
      excludes = list("exclude"),
      runAt = normalizedRunAt ?: RunAt.DEFAULT,
      runAtDeclared = declaredRunAt,
      runAtExplicit = normalizedRunAt != null,
      noframes = raw.containsKey("noframes"),
      unwrap = raw.containsKey("unwrap"),
      sandbox = first("sandbox"),
      grants = grants,
      grantNone = grants.any { it.lowercase() == "none" },
      connects = list("connect"),
      requires = list("require"),
      resources = resources,
      antifeatures = antifeatures,
      unknownKeys = raw.keys.filter { !KNOWN_KEYS.contains(baseKey(it)) },
    )
  }

  private fun baseKey(key: String): String {
    val colon = key.indexOf(':')
    if (colon == -1) return key
    val base = key.substring(0, colon)
    return if (LOCALIZABLE.contains(base)) base else key
  }

  private fun collectLocales(raw: Map<String, List<String>>, base: String): Map<String, String> {
    val out = LinkedHashMap<String, String>()
    raw[base]?.let { out[""] = it.firstOrNull() ?: "" }

    val prefix = "$base:"
    for ((key, list) in raw) {
      if (!key.startsWith(prefix)) continue
      out[key.substring(prefix.length)] = list.firstOrNull() ?: ""
    }
    return out
  }

  /**
   * Picks the best localized string: the requested tag, then the unqualified
   * value, then the base language, then any locale at all.
   */
  private fun pickLocalized(map: Map<String, String>, locale: String): String {
    map[locale]?.let { return it }
    map[""]?.let { return it }

    val language = locale.substringBefore('-').lowercase()
    for ((tag, value) in map) {
      val lower = tag.lowercase()
      if (lower == language) return value
      if (lower.substringBefore('-') == language) return value
    }

    return map.values.firstOrNull() ?: ""
  }

  private fun parseResource(value: String): Resource? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null

    val gap = trimmed.indexOfFirst { it.isWhitespace() }
    if (gap == -1) return Resource(null, trimmed)

    val name = trimmed.substring(0, gap)
    val url = trimmed.substring(gap).trim()

    // `@resource name` with the URL forgotten is a typo, not a named resource
    // with an empty target.
    if (url.isEmpty()) return Resource(null, name)
    return Resource(name, url)
  }

  private fun parseAntifeature(value: String): Antifeature? {
    val trimmed = value.trim()
    if (trimmed.isEmpty()) return null

    val gap = trimmed.indexOfFirst { it.isWhitespace() }
    if (gap == -1) return Antifeature(trimmed.lowercase(), "")

    return Antifeature(
      type = trimmed.substring(0, gap).lowercase(),
      description = trimmed.substring(gap).trim(),
    )
  }
}

data class MetadataEntry(val key: String, val base: String, val locale: String, val value: String)

data class MetadataWarning(val kind: String, val value: String = "")

data class Resource(val name: String?, val url: String)

data class Antifeature(val type: String, val description: String)

/**
 * The parsed metadata block. Every field is derived once at install time so the
 * injector never re-scans source text on a navigation.
 */
data class Metadata(
  val blockStart: Int,
  val blockEnd: Int,
  val raw: Map<String, List<String>>,
  val entries: List<MetadataEntry>,
  val warnings: List<MetadataWarning>,
  val name: String,
  val names: Map<String, String>,
  val description: String,
  val descriptions: Map<String, String>,
  val namespace: String,
  val version: String,
  val author: String,
  val license: String,
  val copyright: String,
  val icons: List<String>,
  val homepage: String,
  val supportURL: String,
  val updateURL: String,
  val downloadURL: String,
  val matches: List<String>,
  val excludeMatches: List<String>,
  val includes: List<String>,
  val excludes: List<String>,
  val runAt: String,
  val runAtDeclared: String,
  val runAtExplicit: Boolean,
  val noframes: Boolean,
  val unwrap: Boolean,
  val sandbox: String,
  val grants: List<String>,
  val grantNone: Boolean,
  val connects: List<String>,
  val requires: List<String>,
  val resources: List<Resource>,
  val antifeatures: List<Antifeature>,
  val unknownKeys: List<String>,
)

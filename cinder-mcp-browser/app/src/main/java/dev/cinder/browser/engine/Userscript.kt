package dev.cinder.browser.engine

/**
 * A compiled userscript: metadata, URL matchers, and the derived facts the
 * injector needs, ported from `engine/src/script.js`.
 *
 * Two semantics are pinned here rather than left to the caller, because getting
 * either wrong is silent:
 *
 *   1. **Veto before selection.** `@exclude` and `@exclude-match` are evaluated
 *      first and short-circuit. A script that both includes and excludes the
 *      same host does not run.
 *   2. **Union of positive patterns.** A script declaring both `@match` and
 *      `@include` runs when *either* matches. Both lists stay exposed, so a
 *      caller that wants the other reading can layer it on without loss.
 *
 * One failure mode is deliberately not silent: a script that declared positive
 * patterns but had every one rejected gets **no** match. It does not fall back to
 * "unmatched means everywhere" — a typo must never run a script on every site.
 */
class Userscript(
  val metadata: Metadata,
  val source: String = "",
  val url: String = "",
  val uuid: String? = null,
  val enabled: Boolean = true,
  val installedAt: Long = 0,
  val updatedAt: Long = installedAt,
) {

  /** Matchers from `@match`. */
  val matchMatchers: List<CompiledPattern>

  /** Matchers from `@include`. */
  val includeMatchers: List<CompiledPattern>

  /** Veto matchers from `@exclude-match`. */
  val excludeMatchMatchers: List<CompiledPattern>

  /** Veto matchers from `@exclude`. */
  val excludeMatchers: List<CompiledPattern>

  /** Patterns that were declared but rejected, with the reason. */
  val invalidPatterns: List<InvalidPattern>

  init {
    val invalid = ArrayList<InvalidPattern>()

    val match = compilePositive("match", metadata.matches, invalid) { MatchPattern.compile(it) }
    val excludeMatch = compilePositive("exclude-match", metadata.excludeMatches, invalid) { MatchPattern.compile(it) }
    val include = compileInclude("include", metadata.includes, invalid)
    val exclude = compileInclude("exclude", metadata.excludes, invalid)

    matchMatchers = match
    excludeMatchMatchers = excludeMatch
    includeMatchers = include
    excludeMatchers = exclude
    invalidPatterns = invalid
  }

  // -- Identity ------------------------------------------------------------

  val name: String get() = metadata.name

  /**
   * A label that is never empty. Falls back through namespace, the host the
   * script was installed from, and finally the uuid.
   */
  val displayName: String
    get() {
      if (metadata.name.isNotEmpty()) return metadata.name
      if (metadata.namespace.isNotEmpty()) return metadata.namespace

      hostOf(url).takeIf { it.isNotEmpty() }?.let { return it }

      return uuid ?: "unnamed"
    }

  val namespace: String get() = metadata.namespace

  val version: String get() = metadata.version

  // -- Targeting -----------------------------------------------------------

  /** True when the script declared no positive targeting at all. */
  val catchAll: Boolean get() = metadata.matches.size + metadata.includes.size == 0

  /**
   * Decides whether this script runs on a URL.
   *
   * Not the gate for `context-menu` scripts — those are user-invoked — but the
   * same test still decides whether the menu item is offered.
   */
  fun matches(url: String?): Boolean {
    if (url.isNullOrEmpty()) return false

    for (pattern in excludeMatchMatchers) {
      if (pattern.toRegex().containsMatchIn(url)) return false
    }
    for (pattern in excludeMatchers) {
      if (pattern.toRegex().containsMatchIn(url)) return false
    }

    if (catchAll) return true

    // Positive patterns were declared. If none survived compilation the
    // declaration is broken, and the safe reading is "match nothing".
    if (matchMatchers.size + includeMatchers.size == 0) return false

    for (pattern in matchMatchers) {
      if (pattern.toRegex().containsMatchIn(url)) return true
    }
    for (pattern in includeMatchers) {
      if (pattern.toRegex().containsMatchIn(url)) return true
    }

    return false
  }

  // -- Injection -----------------------------------------------------------

  val runAt: String get() = metadata.runAt

  val runAtDeclared: String get() = metadata.runAtDeclared

  /** Sort position for an injection pass. */
  val runAtOrder: Int get() = RunAt.order(runAt)

  /** True when the script asks not to be injected into subframes. */
  val noframes: Boolean get() = metadata.noframes

  /** True for scripts offered from the manager menu instead of auto-injected. */
  val contextMenu: Boolean get() = RunAt.isContextMenu(runAt)

  // -- API surface ---------------------------------------------------------

  /** `@grant` values verbatim, including a possible `none`. */
  val grants: List<String> get() = metadata.grants

  /** `@grant none` — no GM_* APIs, so no privileged bridge is built. */
  val grantNone: Boolean get() = metadata.grantNone

  /**
   * True when the script needs the sandboxed world. A script that grants nothing
   * gets no privileged bindings and would only be paying for the sandbox.
   */
  val needsSandbox: Boolean get() = !grantNone

  fun hasGrant(name: String): Boolean = grants.any { it.equals(name, ignoreCase = true) }

  /** Hosts the script may call cross-origin through `GM_xmlhttpRequest`. */
  val connects: List<String> get() = metadata.connects

  val requires: List<String> get() = metadata.requires

  val resources: List<Resource> get() = metadata.resources

  val antifeatures: List<Antifeature> get() = metadata.antifeatures

  // -- Compilation ---------------------------------------------------------

  /**
   * A pattern is only usable once both engines agree it compiles, so the Java
   * regex is built here and a failure drops the pattern instead of surfacing
   * later as an exception on navigation.
   */
  private fun compilePositive(
    kind: String,
    patterns: List<String>,
    invalid: MutableList<InvalidPattern>,
    compiler: (String?) -> CompiledPattern?,
  ): List<CompiledPattern> {
    val out = ArrayList<CompiledPattern>(patterns.size)
    for (value in patterns) {
      val compiled = compiler(value)
      if (compiled != null && compiles(compiled)) {
        out.add(compiled)
      } else {
        invalid.add(InvalidPattern(kind, value, "invalid-match-pattern"))
      }
    }
    return out
  }

  /**
   * `@include`/`@exclude` accept both URL globs and RegExp literals. A value
   * clearly meant as a literal that does not compile is reported as invalid
   * instead of being reinterpreted as a glob, which would change its meaning
   * completely.
   */
  private fun compileInclude(
    kind: String,
    patterns: List<String>,
    invalid: MutableList<InvalidPattern>,
  ): List<CompiledPattern> {
    val out = ArrayList<CompiledPattern>(patterns.size)
    for (value in patterns) {
      val intendedLiteral = value.isNotEmpty() && value[0] == '/' && value.lastIndexOf('/') > 0

      if (intendedLiteral && Glob.parseRegexLiteral(value) == null) {
        invalid.add(InvalidPattern(kind, value, "invalid-regexp-literal"))
        continue
      }

      val compiled = Glob.compileInclude(value)
      if (compiled != null && compiles(compiled)) {
        out.add(stateless(compiled))
      } else {
        invalid.add(InvalidPattern(kind, value, "invalid-glob"))
      }
    }
    return out
  }

  private fun compiles(pattern: CompiledPattern): Boolean = try {
    pattern.toRegex()
    true
  } catch (_: Exception) {
    false
  }

  /**
   * Drops `g` and `y`. Both make matching stateful through `lastIndex` in
   * JavaScript, so a shared matcher would alternate hit and miss across calls.
   * [CompiledPattern.normalizeFlags] already filters them, but the guard stays
   * so the invariant survives a future compiler that does not.
   */
  private fun stateless(pattern: CompiledPattern): CompiledPattern {
    if (!pattern.flags.contains('g') && !pattern.flags.contains('y')) return pattern
    return CompiledPattern(pattern.source, pattern.flags.filter { it != 'g' && it != 'y' })
  }

  override fun toString(): String = "Userscript($displayName)"

  companion object {
    /** Builds a script from source text, throwing when there is no block. */
    fun fromSource(
      source: String,
      url: String = "",
      uuid: String? = null,
      enabled: Boolean = true,
      installedAt: Long = 0,
      updatedAt: Long = installedAt,
    ): Userscript {
      val metadata = MetadataParser.parse(source)
        ?: throw UserscriptException("no-metadata", "No // ==UserScript== metadata block found")
      return Userscript(metadata, source, url, uuid, enabled, installedAt, updatedAt)
    }

    /** Same as [fromSource], but returns null instead of throwing. */
    fun tryFromSource(
      source: String,
      url: String = "",
      uuid: String? = null,
      enabled: Boolean = true,
      installedAt: Long = 0,
      updatedAt: Long = installedAt,
    ): Userscript? = try {
      fromSource(source, url, uuid, enabled, installedAt, updatedAt)
    } catch (_: UserscriptException) {
      null
    }

    /**
     * Mirrors `new URL(url).hostname`. [java.net.URI] is stricter than the
     * JavaScript parser, so an unparseable URL yields an empty host rather than
     * throwing; that only affects the display-name fallback.
     */
    private fun hostOf(url: String?): String {
      if (url.isNullOrEmpty()) return ""
      return try {
        java.net.URI(url).host ?: ""
      } catch (_: Exception) {
        ""
      }
    }
  }
}

data class InvalidPattern(val kind: String, val value: String, val reason: String)

/** Thrown when a source file cannot be turned into a userscript at all. */
class UserscriptException(val code: String, message: String) : Exception(message)

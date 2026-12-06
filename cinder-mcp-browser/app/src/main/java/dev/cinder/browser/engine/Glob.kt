package dev.cinder.browser.engine

/**
 * Compiler for the Greasemonkey/Tampermonkey glob syntax used by `@include` and
 * `@exclude`, ported from `engine/src/glob.js`.
 *
 * Three documented forms are accepted:
 *   1. `/regexp/flags`  -- a RegExp literal.
 *   2. `https://host/&#42;` -- a full URL glob.
 *   3. `*.host/path`    -- a host-and-path shorthand, which assumes any scheme.
 *
 * The important divergence from `@match` is the scheme wildcard. Here `*://`
 * really is any scheme, including file, data and extension URLs. In `@match`,
 * `*://` is http and https only. Scripts rely on both readings, so the two
 * compilers must not be shared.
 */
object Glob {

  private const val ANY_SCHEME_SOURCE = "[a-z][a-z0-9+.-]*"

  /** The flag alphabet ECMAScript accepts on a RegExp literal. */
  private val REGEX_FLAGS_RE = Regex("^[dgimsuvy]*$")

  /**
   * Compiles an `@include`/`@exclude` value, or null when the value is empty or
   * an unparseable RegExp literal.
   */
  fun compileInclude(pattern: String?): CompiledPattern? {
    if (pattern.isNullOrEmpty()) return null
    parseRegexLiteral(pattern)?.let { return it }
    return compileGlob(pattern)
  }

  /** Convenience wrapper for callers that only need the Kotlin matcher. */
  fun includeToRegex(pattern: String?): Regex? = compileInclude(pattern)?.toRegex()

  /**
   * Recognises `/body/flags`. A pattern is only treated as a literal when it has
   * a second slash and the text after that slash is a valid flag string, which
   * keeps URL globs whose second slash is followed by non-flag text from being
   * misread as regular expressions.
   */
  fun parseRegexLiteral(pattern: String?): CompiledPattern? {
    if (pattern.isNullOrEmpty()) return null
    if (pattern[0] != '/') return null

    val end = pattern.lastIndexOf('/')
    if (end <= 0) return null

    val body = pattern.substring(1, end)
    val flags = pattern.substring(end + 1)
    if (!REGEX_FLAGS_RE.matches(flags)) return null

    // An invalid body is a user mistake, not a crash, so the pattern is
    // rejected rather than thrown.
    val compiled = CompiledPattern(body, CompiledPattern.normalizeFlags(flags))
    return try {
      compiled.toRegex()
      compiled
    } catch (_: Exception) {
      null
    }
  }

  /**
   * Compiles a URL glob to an anchored, case-insensitive matcher.
   */
  fun compileGlob(pattern: String?): CompiledPattern? {
    if (pattern.isNullOrEmpty()) return null

    var source = pattern
    if (!source.contains("://")) {
      // Host shorthand. A leading slash means the pattern starts at the path
      // already, so a host wildcard has to be inserted to keep the URL valid.
      val rest = if (source.startsWith("/")) "*$source" else source
      source = "*://$rest"
    }

    val separator = source.indexOf("://")
    val scheme = source.substring(0, separator)
    val remainder = source.substring(separator + 3)

    val schemeSource = if (scheme == "*") ANY_SCHEME_SOURCE else MatchPattern.escapeRegex(scheme)
    return CompiledPattern("^$schemeSource://${globBody(remainder)}$", "i")
  }

  /**
   * Converts glob text to regex source. `*` spans any run of characters
   * including slashes and query text; `?` is exactly one character.
   */
  private fun globBody(text: String): String {
    val out = StringBuilder(text.length + 8)
    for (ch in text) {
      when (ch) {
        '*' -> out.append(".*")
        '?' -> out.append('.')
        else -> out.append(MatchPattern.escapeRegex(ch.toString()))
      }
    }
    return out.toString()
  }
}

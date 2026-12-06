package dev.cinder.browser.engine

/**
 * Compiler for Chrome match patterns, ported from `engine/src/match-pattern.js`.
 *
 * A pattern is `scheme://host/path`. Wildcards are legal in exactly three
 * places, so this is a validator as much as a compiler: a pattern Chrome would
 * reject must come back as null so the registry can drop it and report it,
 * rather than keeping a regex that silently matches nothing.
 *
 * Semantics pinned by the JS test suite and reproduced here:
 *   - `*` as a scheme means http or https ONLY. That narrow reading is what
 *     separates `@match` from `@include`.
 *   - `*.example.com` covers the bare `example.com` as well as subdomains.
 *   - A missing path means `/&#42;`.
 *   - A wildcard path also spans the query and fragment, so `/&#42;` matches
 *     `/page?q=1`.
 *
 * Divergence from the JS engine: this compiles to `java.util.regex`, so a
 * handful of exotic patterns valid in ECMAScript will not compile here. The set
 * of patterns that matter in practice — scheme, host, path globs — is identical.
 */
object MatchPattern {

  private val SCHEME_RE = Regex("^[a-z][a-z0-9+.-]*$")

  /** Chrome's `*` scheme is deliberately not "any scheme". */
  private const val STAR_SCHEME_SOURCE = "https?"

  data class Parts(val scheme: String, val host: String, val path: String)

  /**
   * Splits a pattern into its three parts, or returns null when it is not a
   * pattern Chrome would accept.
   */
  fun parse(pattern: String?): Parts? {
    if (pattern.isNullOrEmpty()) return null

    val separator = pattern.indexOf("://")
    if (separator == -1) return null

    val scheme = pattern.substring(0, separator)
    if (!isValidScheme(scheme)) return null

    val remainder = pattern.substring(separator + 3)
    val slash = remainder.indexOf('/')
    val host = if (slash == -1) remainder else remainder.substring(0, slash)
    val path = if (slash == -1) "/*" else remainder.substring(slash)

    if (!isValidHost(host, scheme)) return null
    if (!path.startsWith("/")) return null

    return Parts(scheme, host, path)
  }

  /**
   * Compiles a match pattern to an anchored, case-insensitive matcher, or null
   * when the pattern is invalid.
   */
  fun compile(pattern: String?): CompiledPattern? {
    val parts = parse(pattern) ?: return null

    val scheme = if (parts.scheme == "*") STAR_SCHEME_SOURCE else escapeRegex(parts.scheme)
    val host = hostToRegex(parts.host)

    // A port is part of the host segment of a URL but is not addressable in a
    // match pattern, so any port satisfies it. This is why *.example.com covers
    // example.com:8080.
    val source = "^$scheme://$host(?::\\d+)?${pathToRegex(parts.path)}$"
    return CompiledPattern(source, "i")
  }

  /** Convenience wrapper for callers that only need the Kotlin matcher. */
  fun toRegex(pattern: String?): Regex? = compile(pattern)?.toRegex()

  private fun isValidScheme(scheme: String): Boolean =
    scheme == "*" || SCHEME_RE.matches(scheme)

  private fun isValidHost(host: String, scheme: String): Boolean {
    // file:// URLs have an empty host and are written file:///path.
    if (host.isEmpty()) return scheme == "file"
    if (host == "*") return true

    // A match pattern addresses a host, never a port and never a bracketed IPv6
    // literal, so a colon in this segment makes the pattern malformed rather
    // than precise. Whitespace is always a mistake.
    if (host.contains(':') || host.any { it.isWhitespace() }) return false

    if (host.startsWith("*.")) {
      val rest = host.substring(2)
      return rest.isNotEmpty() && !rest.contains('*') && !rest.contains('/')
    }

    return !host.contains('*') && !host.contains('/')
  }

  private fun hostToRegex(host: String): String {
    if (host.isEmpty()) return ""
    if (host == "*") return "[^/]+"

    if (host.startsWith("*.")) {
      // `*.example.com` also covers the bare domain, and the escaped dot is what
      // stops it matching `notexample.com`.
      return "(?:[^/]*\\.)?" + escapeRegex(host.substring(2))
    }

    return escapeRegex(host)
  }

  private fun pathToRegex(path: String): String =
    path.split("*").joinToString(".*") { escapeRegex(it) }

  /**
   * Escapes the regex metacharacters ECMAScript's `escapeRegex` handles. The
   * set is identical so both compilers produce the same source text.
   */
  fun escapeRegex(text: String): String {
    val out = StringBuilder(text.length + 8)
    for (ch in text) {
      when (ch) {
        '.', '*', '+', '?', '^', '$', '{', '}', '(', ')', '|', '[', ']', '\\' -> {
          out.append('\\').append(ch)
        }
        else -> out.append(ch)
      }
    }
    return out.toString()
  }
}

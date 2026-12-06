package dev.cinder.browser.engine

/**
 * The `@run-at` vocabulary, ported verbatim from `engine/src/run-at.js`.
 *
 * The set of legal values is small and closed, so this is a lookup table rather
 * than a parser: anything outside the table is treated as absent and the script
 * falls back to the default. Two facts are load-bearing:
 *
 *   - The default is `document-idle`, matching Tampermonkey rather than
 *     Greasemonkey's older `document-end`.
 *   - `context-menu` is not a document position. It marks a script that must not
 *     be auto-injected, and the injector handles it as a separate branch.
 */
object RunAt {

  /** Canonical values in lifecycle order. `context-menu` sorts last. */
  val ORDER: List<String> = listOf(
    "document-start",
    "document-body",
    "document-end",
    "document-idle",
    "context-menu",
  )

  const val DEFAULT: String = "document-idle"

  private val INDEX: Map<String, Int> = ORDER.withIndex().associate { it.value to it.index }

  /**
   * Normalizes a raw `@run-at` value, or returns null when the engine does not
   * understand it. The caller decides whether an unknown value is an error or a
   * silent fallback.
   */
  fun normalize(value: String?): String? {
    if (value == null) return null
    val trimmed = value.trim().lowercase()
    return if (INDEX.containsKey(trimmed)) trimmed else null
  }

  /**
   * Normalizes with a fallback to the default. This is the form the injector
   * uses: a misspelled `@run-at` should degrade to normal behaviour rather than
   * leave the script in limbo.
   */
  fun orDefault(value: String?): String = normalize(value) ?: DEFAULT

  /** True for the value that means "do not auto-inject". */
  fun isContextMenu(value: String?): Boolean = value == "context-menu"

  /**
   * Sort key for a run-at value. Unknown values sort with the default so a
   * malformed script does not jump the queue.
   */
  fun order(value: String?): Int = INDEX.getValue(orDefault(value))
}

package dev.cinder.browser.engine

/**
 * A URL matcher both engines can execute: [source] and [flags] are exactly what
 * `new RegExp(source, flags)` takes, and [toRegex] builds the equivalent for
 * Kotlin.
 *
 * Carrying source and flags rather than a [Regex] is deliberate. A [Regex] has
 * already folded its options into an internal Pattern and cannot hand them back,
 * so a matcher compiled here could not be re-created in the page without
 * silently losing `m` or `s`. Keeping the two strings is what makes the Kotlin
 * matcher and the JavaScript matcher provably the same expression.
 */
data class CompiledPattern(val source: String, val flags: String) {

  fun toRegex(): Regex = Regex(source, options())

  private fun options(): Set<RegexOption> {
    val out = mutableSetOf<RegexOption>()
    if (flags.contains('i')) out.add(RegexOption.IGNORE_CASE)
    if (flags.contains('m')) out.add(RegexOption.MULTILINE)
    if (flags.contains('s')) out.add(RegexOption.DOT_MATCHES_ALL)
    return out
  }

  companion object {
    /**
     * Keeps only the flags both engines honour.
     *
     * `g` and `y` are statefulness controls that make `RegExp.prototype.test`
     * alternate between hit and miss across calls; they are dropped at compile
     * time so a shared matcher can never go stale. `d` and `v` have no Java
     * analogue, and `u` is dropped because Java's regex is Unicode-aware by
     * default.
     */
    fun normalizeFlags(flags: String): String =
      flags.filter { it == 'i' || it == 'm' || it == 's' }
  }
}

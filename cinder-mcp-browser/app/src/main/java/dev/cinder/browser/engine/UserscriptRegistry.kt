package dev.cinder.browser.engine

/**
 * The installed-script collection and the query the injector runs against it,
 * ported from `engine/src/registry.js`.
 *
 * It owns ordering and enablement and nothing else: it does not parse, does not
 * persist, and does not inject. Keeping those out of here is what lets the same
 * class serve the manager UI, the conformance tests, and the injector without
 * any of them dragging in the others.
 *
 * Ordering is by `@run-at` position, then by name, then by uuid. The last two
 * exist purely so two scripts injected in the same pass always land in the same
 * order across runs — an unstable order would make "which script won" depend on
 * hash iteration order, which is fine until it is not.
 */
class UserscriptRegistry(
  /** Derives a key for a script that has no uuid. */
  private val keyOf: (Userscript) -> String = ::defaultKey,
) {

  private val scripts = LinkedHashMap<String, Userscript>()

  val size: Int get() = scripts.size

  /** Adds or replaces a script, keyed by uuid. Returns the stored script. */
  fun add(script: Userscript): Userscript {
    scripts[keyOf(script)] = script
    return script
  }

  fun remove(uuid: String): Boolean = scripts.remove(uuid) != null

  fun get(uuid: String): Userscript? = scripts[uuid]

  fun has(uuid: String): Boolean = scripts.containsKey(uuid)

  fun all(): List<Userscript> = scripts.values.toList()

  fun enabled(): List<Userscript> = all().filter { it.enabled }

  /** Every lifecycle stage that currently has at least one script. */
  fun stages(): List<String> = RunAt.ORDER.filter { at(it).isNotEmpty() }

  /**
   * Enabled scripts whose `@run-at` is exactly [stage], in injection order.
   * `context-menu` scripts are excluded: they are never auto-injected.
   */
  fun at(stage: String): List<Userscript> = enabled()
    .filter { !it.contextMenu && it.runAt == stage }
    .sortedWith(SCRIPT_ORDER)

  /**
   * Enabled scripts that apply to a URL, in injection order. Pass [stage] to
   * restrict to one lifecycle position, or [includeContextMenu] to include
   * scripts that are only offered from the menu.
   */
  fun forUrl(
    url: String,
    stage: String? = null,
    includeContextMenu: Boolean = false,
  ): List<Userscript> = enabled()
    .filter { includeContextMenu || !it.contextMenu }
    .filter { stage == null || it.runAt == stage }
    .filter { it.matches(url) }
    .sortedWith(SCRIPT_ORDER)

  /** Same query, grouped by lifecycle stage, for a single document load. */
  fun byStageForUrl(
    url: String,
    stage: String? = null,
    includeContextMenu: Boolean = false,
  ): Map<String, List<Userscript>> {
    val grouped = LinkedHashMap<String, MutableList<Userscript>>()
    for (script in forUrl(url, stage, includeContextMenu)) {
      grouped.getOrPut(script.runAt) { ArrayList() }.add(script)
    }
    return grouped
  }

  companion object {
    /**
     * `runAtOrder` first so a document-start script always beats a document-idle
     * one regardless of name, then the display name, then the uuid.
     *
     * The JS original compares `String(uuid)` so an absent uuid sorts as the
     * literal text "null". Reproduced here rather than treating null as empty,
     * because that would reorder scripts relative to the reference engine.
     */
    val SCRIPT_ORDER: Comparator<Userscript> = Comparator { a, b ->
      val byStage = a.runAtOrder - b.runAtOrder
      if (byStage != 0) {
        byStage
      } else {
        val byName = a.displayName.compareTo(b.displayName)
        if (byName != 0) byName else (a.uuid ?: "null").compareTo(b.uuid ?: "null")
      }
    }

    fun defaultKey(script: Userscript): String =
      script.uuid ?: "${script.metadata.namespace}\n${script.metadata.name}"
  }
}

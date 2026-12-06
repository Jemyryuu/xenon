package dev.cinder.browser.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EngineConformanceTest {

  private fun makeScript(
    vararg lines: String,
    uuid: String? = null,
    url: String = "",
    enabled: Boolean = true,
  ): Userscript {
    val source = (listOf("// ==UserScript==") + lines.toList() + listOf("// ==/UserScript=="))
      .joinToString("\n")
    return Userscript.fromSource(source, url = url, uuid = uuid, enabled = enabled)
  }

  @Test
  fun runAtVocabularyAndOrdering() {
    assertEquals(
      listOf("document-start", "document-body", "document-end", "document-idle", "context-menu"),
      RunAt.ORDER,
    )
    assertEquals("document-idle", RunAt.DEFAULT)
    assertEquals("document-start", RunAt.normalize("  Document-Start "))
    assertNull(RunAt.normalize("document-something"))
    assertNull(RunAt.normalize(""))
    assertNull(RunAt.normalize(null))
    assertEquals("document-idle", RunAt.orDefault("nonsense"))
    assertTrue(RunAt.isContextMenu("context-menu"))
    assertFalse(RunAt.isContextMenu("document-end"))
    assertTrue(RunAt.order("document-start") < RunAt.order("document-body"))
    assertTrue(RunAt.order("document-end") < RunAt.order("document-idle"))
    assertTrue(RunAt.order("document-idle") < RunAt.order("context-menu"))
    assertEquals(RunAt.order("document-idle"), RunAt.order("bogus"))
  }

  @Test
  fun matchPatternParsingAndMatching() {
    assertEquals(
      MatchPattern.Parts("https", "example.com", "/foo"),
      MatchPattern.parse("https://example.com/foo"),
    )
    assertEquals(
      MatchPattern.Parts("https", "example.com", "/*"),
      MatchPattern.parse("https://example.com"),
    )
    assertNull(MatchPattern.parse(""))
    assertNull(MatchPattern.parse("example.com"))
    assertNull(MatchPattern.parse("https://"))
    assertNull(MatchPattern.parse("ht!tp://example.com/"))
    assertNull(MatchPattern.parse("https://exa*mple.com/"))
    assertNull(MatchPattern.parse("https://example.com:8080/*"))

    val starScheme = MatchPattern.toRegex("*://*/*")!!
    assertTrue(starScheme.containsMatchIn("http://example.com/"))
    assertTrue(starScheme.containsMatchIn("https://example.com/a/b?c=1#d"))
    assertFalse(starScheme.containsMatchIn("file:///tmp/x"))
    assertFalse(starScheme.containsMatchIn("ftp://example.com/"))

    val sub = MatchPattern.toRegex("*://*.example.com/*")!!
    assertTrue(sub.containsMatchIn("https://example.com/"))
    assertTrue(sub.containsMatchIn("https://www.example.com/"))
    assertTrue(sub.containsMatchIn("https://a.b.example.com/"))
    assertFalse(sub.containsMatchIn("https://notexample.com/"))
    assertFalse(sub.containsMatchIn("https://example.com.evil.net/"))

    val port = MatchPattern.toRegex("https://example.com/*")!!
    assertTrue(port.containsMatchIn("https://example.com:8443/x"))
    assertTrue(port.containsMatchIn("https://example.com/page?q=1#frag"))

    val filePat = MatchPattern.toRegex("file:///*")!!
    assertTrue(filePat.containsMatchIn("file:///home/user/x.html"))
  }

  @Test
  fun globAndRegexLiterals() {
    val lit = Glob.parseRegexLiteral("/^https:\\/\\//i")!!.toRegex()
    assertTrue(lit.containsMatchIn("HTTPS://x"))
    assertNull(Glob.parseRegexLiteral(""))
    assertNull(Glob.parseRegexLiteral("/foo"))
    assertNull(Glob.parseRegexLiteral("/foo/zz"))
    assertNull(Glob.parseRegexLiteral("foo/bar"))
    assertNull(Glob.parseRegexLiteral("/(/"))

    val incLit = Glob.includeToRegex("/example\\.com/")!!
    assertTrue(incLit.containsMatchIn("http://example.com/x"))
    assertTrue(incLit.containsMatchIn("file://example.com"))

    val anyScheme = Glob.includeToRegex("*://example.com/*")!!
    assertTrue(anyScheme.containsMatchIn("https://example.com/x"))
    assertTrue(anyScheme.containsMatchIn("ftp://example.com/x"))
    assertTrue(anyScheme.containsMatchIn("file://example.com/x"))

    val bareHost = Glob.includeToRegex("*.example.com/*")!!
    assertTrue(bareHost.containsMatchIn("https://sub.example.com/x"))
    assertFalse(bareHost.containsMatchIn("https://example.com/x"))

    val qm = Glob.includeToRegex("https://example.com/fo?")!!
    assertTrue(qm.containsMatchIn("https://example.com/foo"))
    assertFalse(qm.containsMatchIn("https://example.com/fo"))
    assertFalse(qm.containsMatchIn("https://example.com/fooo"))

    val leadSlash = Glob.includeToRegex("/*/edit")!!
    assertTrue(leadSlash.containsMatchIn("https://any.host/foo/edit"))
    assertFalse(leadSlash.containsMatchIn("https://any.host/foo/view"))
    assertNull(Glob.includeToRegex(""))
  }

  @Test
  fun metadataFullBlockAndEdgeCases() {
    val full = listOf(
      "// ==UserScript==",
      "// @name        Demo Script",
      "// @namespace   example.com/demo",
      "// @version     1.2.3",
      "// @description A demo script",
      "// @author      Someone",
      "// @license     MIT",
      "// @match       https://example.com/*",
      "// @match       *://*.example.org/*",
      "// @include     /^https:\\/\\/included\\.test\\//",
      "// @exclude     https://example.com/private/*",
      "// @run-at      document-start",
      "// @grant       GM_setValue",
      "// @grant       GM_getValue",
      "// @connect     api.example.com",
      "// @require     https://cdn.example.com/lib.js",
      "// @resource    logo https://example.com/logo.png",
      "// @noframes",
      "// ==/UserScript==",
      "",
      "console.log(\"demo\");",
    ).joinToString("\n")

    val d = MetadataParser.parse(full)
    assertNotNull(d)
    d!!
    assertEquals("Demo Script", d.name)
    assertEquals("example.com/demo", d.namespace)
    assertEquals("1.2.3", d.version)
    assertEquals("A demo script", d.description)
    assertEquals("Someone", d.author)
    assertEquals("MIT", d.license)
    assertEquals(listOf("https://example.com/*", "*://*.example.org/*"), d.matches)
    assertEquals(listOf("/^https:\\/\\/included\\.test\\//"), d.includes)
    assertEquals(listOf("https://example.com/private/*"), d.excludes)
    assertEquals("document-start", d.runAt)
    assertEquals("document-start", d.runAtDeclared)
    assertTrue(d.runAtExplicit)
    assertEquals(listOf("GM_setValue", "GM_getValue"), d.grants)
    assertFalse(d.grantNone)
    assertEquals(listOf("api.example.com"), d.connects)
    assertEquals(listOf("https://cdn.example.com/lib.js"), d.requires)
    assertEquals(listOf(Resource("logo", "https://example.com/logo.png")), d.resources)
    assertTrue(d.noframes)
    assertEquals(0, d.warnings.size)
    assertTrue(d.unknownKeys.isEmpty())
    assertEquals(17, d.entries.size)

    val loc = MetadataParser.parse(
      "// ==UserScript==\n// @name English Name\n// @name:pt-BR Nome\n// @name:fr Nom\n// ==/UserScript==",
    )!!
    assertEquals("English Name", loc.name)
    assertEquals("Nome", loc.names["pt-BR"])
    assertEquals("Nom", loc.names["fr"])
    assertTrue(loc.unknownKeys.isEmpty())

    val colon = MetadataParser.parse("// ==UserScript==\n// @name X\n// @foo:bar value\n// ==/UserScript==")!!
    assertEquals(listOf("value"), colon.raw["foo:bar"])
    assertEquals(listOf("foo:bar"), colon.unknownKeys)

    val badRun = MetadataParser.parse("// ==UserScript==\n// @name X\n// @run-at document-something\n// ==/UserScript==")!!
    assertEquals("document-idle", badRun.runAt)
    assertEquals("document-something", badRun.runAtDeclared)
    assertFalse(badRun.runAtExplicit)
    assertTrue(badRun.warnings.any { it.kind == "unknown-run-at" })

    val noName = MetadataParser.parse("// ==UserScript==\n// @version 1.0\n// ==/UserScript==")!!
    assertEquals("", noName.name)
    assertTrue(noName.warnings.any { it.kind == "missing-name" })

    assertNull(MetadataParser.parse("console.log(1);"))
    assertNull(MetadataParser.parse(""))
    assertNull(MetadataParser.parse("// ==UserScript==\n// @name X"))

    val bom = MetadataParser.parse("\uFEFF// ==UserScript==\r\n// @name Win\r\n// ==/UserScript==\r\n")!!
    assertEquals("Win", bom.name)

    val blockComment = MetadataParser.parse("/* ==UserScript==\n@name Block Form\n==/UserScript== */")!!
    assertEquals("Block Form", blockComment.name)

    val res = MetadataParser.parse(
      "// ==UserScript==\n// @name X\n// @resource logo https://e.com/l.png\n// @resource https://e.com/u.png\n// ==/UserScript==",
    )!!
    assertEquals(
      listOf(
        Resource("logo", "https://e.com/l.png"),
        Resource(null, "https://e.com/u.png"),
      ),
      res.resources,
    )

    val af = MetadataParser.parse(
      "// ==UserScript==\n// @name X\n// @antifeature tracking This script phones home\n// ==/UserScript==",
    )!!
    assertEquals(listOf(Antifeature("tracking", "This script phones home")), af.antifeatures)
  }

  @Test
  fun userscriptMatchingAndPrecedence() {
    val basic = makeScript(
      "// @name        Demo",
      "// @match       https://example.com/*",
      "// @match       *://*.example.org/*",
      "// @include     https://included.test/*",
      "// @exclude     https://example.com/private/*",
    )
    assertTrue(basic.matches("https://example.com/page"))
    assertFalse(basic.matches("https://example.com/private/x"))
    assertTrue(basic.matches("http://sub.example.org/"))
    assertTrue(basic.matches("https://included.test/foo"))
    assertFalse(basic.matches("https://unrelated.net/"))

    val catchall = makeScript("// @name Catchall", "// @exclude https://bad.example/*")
    assertTrue(catchall.catchAll)
    assertTrue(catchall.matches("https://good.example/"))
    assertFalse(catchall.matches("https://bad.example/x"))

    val brokenMatch = makeScript("// @name Broken", "// @match not-a-pattern")
    assertFalse(brokenMatch.catchAll)
    assertEquals(
      listOf(InvalidPattern("match", "not-a-pattern", "invalid-match-pattern")),
      brokenMatch.invalidPatterns,
    )
    assertFalse(brokenMatch.matches("https://example.com/"))

    val brokenRegex = makeScript("// @name X", "// @include /(/")
    assertEquals(
      listOf(InvalidPattern("include", "/(/", "invalid-regexp-literal")),
      brokenRegex.invalidPatterns,
    )
    assertFalse(brokenRegex.matches("https://example.com/"))

    val globalInclude = makeScript("// @name X", "// @include /example\\.com/g")
    assertTrue(globalInclude.matches("https://example.com/"))
    assertTrue(globalInclude.matches("https://example.com/"))
    assertFalse(globalInclude.includeMatchers[0].flags.contains('g'))

    val grantNone = makeScript("// @name X", "// @grant none")
    assertTrue(grantNone.grantNone)
    assertFalse(grantNone.needsSandbox)

    val grantVal = makeScript("// @name X", "// @grant GM_setValue")
    assertTrue(grantVal.needsSandbox)
    assertTrue(grantVal.hasGrant("gm_setvalue"))
    assertFalse(grantVal.hasGrant("GM_getValue"))

    assertEquals("ns.example", makeScript("// @namespace ns.example").displayName)
    assertNull(Userscript.tryFromSource("nope"))
  }

  @Test
  fun registryOrderingAndQueries() {
    val registry = UserscriptRegistry()
    registry.add(makeScript("// @name Zebra", "// @run-at document-end", "// @match https://x.test/*", uuid = "z"))
    registry.add(makeScript("// @name Alpha", "// @run-at document-start", "// @match https://x.test/*", uuid = "a"))
    registry.add(makeScript("// @name Elsewhere", "// @match https://y.test/*", uuid = "y"))
    registry.add(makeScript("// @name Ctx", "// @run-at context-menu", "// @match https://x.test/*", uuid = "c"))
    registry.add(makeScript("// @name Disabled", "// @match https://x.test/*", uuid = "d", enabled = false))

    assertEquals(5, registry.size)
    assertEquals(4, registry.enabled().size)
    assertEquals(listOf("a"), registry.at("document-start").map { it.uuid })
    assertEquals(listOf("a", "z"), registry.forUrl("https://x.test/page").map { it.uuid })
    assertEquals(
      listOf("a", "z", "c"),
      registry.forUrl("https://x.test/page", includeContextMenu = true).map { it.uuid },
    )

    val grouped = registry.byStageForUrl("https://x.test/page")
    assertEquals(listOf("document-start", "document-end"), grouped.keys.toList())
    assertEquals(listOf("a"), grouped["document-start"]?.map { it.uuid })
  }
}

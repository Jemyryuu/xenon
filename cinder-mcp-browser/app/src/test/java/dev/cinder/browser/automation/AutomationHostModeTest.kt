package dev.cinder.browser.automation

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationHostModeTest {

  @Test
  fun defaultModeIsService() {
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.DEFAULT)
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue(null))
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue(""))
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue("   "))
  }

  @Test
  fun wireValuesAndRoundTripMatch() {
    assertEquals("service", AutomationHostMode.SERVICE.wireValue)
    assertEquals("activity", AutomationHostMode.ACTIVITY.wireValue)

    for (mode in AutomationHostMode.entries) {
      assertEquals(mode, AutomationHostMode.fromWireValue(mode.wireValue))
    }
  }

  @Test
  fun fromWireValueIsCaseInsensitiveAndTrimsWhitespace() {
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue("SERVICE"))
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue("  Service  "))
    assertEquals(AutomationHostMode.ACTIVITY, AutomationHostMode.fromWireValue("ACTIVITY"))
    assertEquals(AutomationHostMode.ACTIVITY, AutomationHostMode.fromWireValue("  Activity\t"))
  }

  @Test
  fun unknownWireValueFallsBackToDefaultServiceMode() {
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue("unknown"))
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue("headless"))
    assertEquals(AutomationHostMode.SERVICE, AutomationHostMode.fromWireValue("tab"))
  }

  @Test
  fun tabSummaryPreservesFields() {
    val summary = AutomationTabSummary(
      id = 10_000L,
      url = "https://example.com",
      title = "Example",
      isAutomation = true,
    )
    assertEquals(10_000L, summary.id)
    assertEquals("https://example.com", summary.url)
    assertEquals("Example", summary.title)
    assertTrue(summary.isAutomation)
  }
}

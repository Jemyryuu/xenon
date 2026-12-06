package dev.cinder.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserDisplayTest {

  @Test
  fun desktopUserAgentPreservesRealChromeVersionAndDropsMobileMarkers() {
    val mobileUa =
      "Mozilla/5.0 (Linux; Android 15; Pixel 8 Build/AP3A.241005.015; wv) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 " +
        "Chrome/134.0.6998.108 Mobile Safari/537.36"

    val desktopUa = BrowserSettings.buildDesktopUserAgent(mobileUa)
    assertEquals(
      "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
        "Chrome/134.0.6998.108 Safari/537.36",
      desktopUa,
    )
    assertFalse(desktopUa.contains("Mobile"))
    assertFalse(desktopUa.contains("Android"))
    assertFalse(desktopUa.contains("; wv"))
  }

  @Test
  fun desktopUserAgentFallsBackWhenChromeTokenMissing() {
    val desktopUa = BrowserSettings.buildDesktopUserAgent("CustomWebView/1.0")
    assertTrue(desktopUa.contains("X11; Linux x86_64"))
    assertTrue(desktopUa.contains("Chrome/"))
  }

  @Test
  fun zoomStepsAdvanceAndClampCorrectly() {
    assertEquals(110, BrowserSettings.nextZoomIn(100))
    assertEquals(125, BrowserSettings.nextZoomIn(110))
    assertEquals(300, BrowserSettings.nextZoomIn(250))
    assertEquals(300, BrowserSettings.nextZoomIn(300))

    assertEquals(90, BrowserSettings.nextZoomOut(100))
    assertEquals(80, BrowserSettings.nextZoomOut(90))
    assertEquals(50, BrowserSettings.nextZoomOut(67))
    assertEquals(50, BrowserSettings.nextZoomOut(50))

    // Non-step intermediate values snap to adjacent step.
    assertEquals(125, BrowserSettings.nextZoomIn(115))
    assertEquals(110, BrowserSettings.nextZoomOut(115))

    assertEquals(50, BrowserSettings.clampZoom(10))
    assertEquals(300, BrowserSettings.clampZoom(500))
    assertEquals(135, BrowserSettings.clampZoom(135))
  }

  @Test
  fun displayBootstrapReturnsNullAtDefaults() {
    assertNull(
      WebViewDisplayController.buildDisplayBootstrapJs(
        desktopMode = false,
        zoomPercent = 100,
      ),
    )
  }

  @Test
  fun displayBootstrapIncludesDesktopViewportOnlyOutsideInternalOrigin() {
    val js = WebViewDisplayController.buildDisplayBootstrapJs(
      desktopMode = true,
      zoomPercent = 100,
    )
    assertNotNull(js)
    assertTrue(js!!.contains("window!==window.top"))
    assertTrue(js.contains("https://cinder.internal"))
    assertTrue(js.contains("width=1024"))
    assertTrue(js.contains("Linux x86_64"))
    assertFalse(js.contains("__cinder_page_zoom"))
  }

  @Test
  fun displayBootstrapIncludesZoomStyleWhenNonDefault() {
    val js = WebViewDisplayController.buildDisplayBootstrapJs(
      desktopMode = false,
      zoomPercent = 125,
    )
    assertNotNull(js)
    assertTrue(js!!.contains("window!==window.top"))
    assertTrue(js.contains("__cinder_page_zoom"))
    assertTrue(js.contains(":root{zoom:1.25 !important;}"))
    assertFalse(js.contains("width=1024"))
  }

  @Test
  fun liveZoomJsAppliesAndClearsZoomCleanly() {
    val zoomed = WebViewDisplayController.buildLiveZoomJs(75)
    assertTrue(zoomed.contains(":root{zoom:0.75 !important;}"))

    val reset = WebViewDisplayController.buildLiveZoomJs(100)
    assertTrue(reset.contains("st.remove()"))
    assertFalse(reset.contains(":root{zoom:"))
  }
}

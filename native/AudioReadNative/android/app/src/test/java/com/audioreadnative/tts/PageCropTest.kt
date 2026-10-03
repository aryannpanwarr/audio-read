package com.audioreadnative.tts

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PageCropTest {
  @Test
  fun keepsOnlyTheInside() {
    val crop = PageCrop(top = 0.1f, bottom = 0.08f, left = 0.05f, right = 0.05f)
    assertFalse("header", crop.keeps(0.4f, 0.05f, 0.01f, 0.01f))
    assertFalse("footer", crop.keeps(0.5f, 0.95f, 0.01f, 0.01f))
    assertFalse("left margin note", crop.keeps(0.01f, 0.5f, 0.01f, 0.01f))
    assertTrue("body", crop.keeps(0.5f, 0.5f, 0.01f, 0.01f))
    // Baseline just below the cut but the glyph mostly above it: dropped.
    assertFalse("line cut through at the top", crop.keeps(0.5f, 0.105f, 0.01f, 0.02f))
  }

  @Test
  fun readsFromTheLibraryItemAndClamps() {
    val item = JSONObject().put("cropTop", 0.12).put("cropBottom", 0.9).put("cropLeft", -1)
    assertEquals(PageCrop(0.12f, 0.45f, 0f, 0f), PageCrop.of(item))
    assertTrue(PageCrop.of(JSONObject()).isEmpty)
    assertTrue(PageCrop.of(null).isEmpty)
  }
}

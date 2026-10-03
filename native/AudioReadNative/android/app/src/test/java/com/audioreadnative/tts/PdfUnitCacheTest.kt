package com.audioreadnative.tts

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PdfUnitCacheTest {
  private val units = listOf(
    PdfSentence("The Father of Waters.", 3, listOf(LineRect(0.1f, 0.2f, 0.8f, 0.02f)), listOf(WordSpan(0.1f, 0.2f, 0.05f, 0.02f, 0, 3))),
  )

  @Test
  fun roundTripsAndChecksTheCrop() {
    val file = File.createTempFile("units", ".json").also { it.deleteOnExit() }
    val crop = PageCrop(0.1f, 0.05f, 0f, 0f)
    PdfUnitCache.write(file, crop, units)
    val back = PdfUnitCache.read(file, crop)!!
    assertEquals(units[0].text, back[0].text)
    assertEquals(units[0].page, back[0].page)
    assertEquals(units[0].words[0].end, back[0].words[0].end)
    assertEquals(units[0].rects[0].w, back[0].rects[0].w, 1e-6f)
    assertNull("a different crop must re-extract", PdfUnitCache.read(file, PageCrop.NONE))
  }
}

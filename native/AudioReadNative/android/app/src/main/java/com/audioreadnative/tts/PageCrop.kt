package com.audioreadnative.tts

import org.json.JSONObject

/**
 * The part of every page that is read, set by the user per book ("Crop pages"):
 * fractions of the page cut from each edge. Text outside it, typically running
 * headers, footers and page numbers, is skipped. [RunningHeaders] still runs
 * afterwards for the ones a crop does not cover.
 */
internal data class PageCrop(val top: Float, val bottom: Float, val left: Float, val right: Float) {

  val isEmpty: Boolean get() = top <= 0f && bottom <= 0f && left <= 0f && right <= 0f

  /**
   * Whether a glyph is kept: its centre must be inside. [baseline] is its
   * baseline and [h] its height above it (PDFBox's yDirAdj and heightDir), so
   * a line the user cut through counts by where most of it is.
   */
  fun keeps(x: Float, baseline: Float, w: Float, h: Float): Boolean {
    val cx = x + w / 2f
    val cy = baseline - h / 2f
    return cy >= top && cy <= 1f - bottom && cx >= left && cx <= 1f - right
  }

  companion object {
    val NONE = PageCrop(0f, 0f, 0f, 0f)

    /** At most 45% from any edge, so a page can never be cropped away entirely. */
    private fun edge(item: JSONObject, key: String) = item.optDouble(key, 0.0).toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 0.45f) ?: 0f

    /** The crop saved on a library item, or [NONE]. */
    fun of(item: JSONObject?): PageCrop = if (item == null) {
      NONE
    } else {
      PageCrop(edge(item, "cropTop"), edge(item, "cropBottom"), edge(item, "cropLeft"), edge(item, "cropRight"))
    }
  }
}

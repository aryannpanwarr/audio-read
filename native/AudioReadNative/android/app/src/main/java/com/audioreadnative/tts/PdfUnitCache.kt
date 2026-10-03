package com.audioreadnative.tts

import java.io.ByteArrayInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Disk cache of a PDF's reading units, so a book opens in a moment after the
 * first time (extraction parses the whole PDF: ~12 s for 575 pages). Binary,
 * because JSON took ~4 s to parse for the same book. Keyed by [VERSION] (bump
 * it whenever extraction changes: header removal, letter spacing,
 * paragraphing) and by the page crop.
 */
internal object PdfUnitCache {
  private const val MAGIC = 0x41525055 // "ARPU"
  private const val VERSION = 4

  fun read(file: File, crop: PageCrop): List<PdfSentence>? = runCatching {
    if (!file.isFile) return null
    // One read of the whole file, then parsing from memory: ~2M small reads
    // through a file stream were most of the cost.
    DataInputStream(ByteArrayInputStream(file.readBytes())).use { input ->
      if (input.readInt() != MAGIC || input.readInt() != VERSION || input.readUTF() != crop.toString()) return null
      List(input.readInt()) {
        val text = input.readUTF()
        val page = input.readInt()
        val rects = List(input.readInt()) { LineRect(input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat()) }
        val words = List(input.readInt()) {
          WordSpan(input.readFloat(), input.readFloat(), input.readFloat(), input.readFloat(), input.readInt(), input.readInt())
        }
        PdfSentence(text, page, rects, words)
      }
    }
  }.getOrNull()

  fun write(file: File, crop: PageCrop, units: List<PdfSentence>) {
    runCatching {
      val tmp = File(file.parentFile, file.name + ".tmp")
      DataOutputStream(BufferedOutputStream(tmp.outputStream(), 1 shl 16)).use { out ->
        out.writeInt(MAGIC)
        out.writeInt(VERSION)
        out.writeUTF(crop.toString())
        out.writeInt(units.size)
        for (u in units) {
          // writeUTF holds at most 64 KB; a unit is a paragraph chunk, far below that.
          out.writeUTF(u.text)
          out.writeInt(u.page)
          out.writeInt(u.rects.size)
          u.rects.forEach { out.writeFloat(it.x); out.writeFloat(it.y); out.writeFloat(it.w); out.writeFloat(it.h) }
          out.writeInt(u.words.size)
          u.words.forEach {
            out.writeFloat(it.x); out.writeFloat(it.y); out.writeFloat(it.w); out.writeFloat(it.h)
            out.writeInt(it.start); out.writeInt(it.end)
          }
        }
      }
      tmp.renameTo(file)
    }
  }
}

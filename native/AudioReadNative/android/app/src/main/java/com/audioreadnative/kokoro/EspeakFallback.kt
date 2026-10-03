package com.audioreadnative.kokoro

/** JNI binding to libaudioread_espeak.so (src/main/cpp/espeak_jni.c). */
internal object EspeakNative {
  init {
    System.loadLibrary("audioread_espeak")
  }

  /** [dataParent] is the folder that *contains* espeak-ng-data. */
  @JvmStatic external fun init(dataParent: String, voice: String): Boolean

  /** IPA with U+0361 ties, or null before a successful [init]. */
  @JvmStatic external fun phonemize(text: String): String?
}

/**
 * misaki's EspeakFallback: espeak-ng IPA mapped onto misaki's phoneme symbols.
 *
 * Only used for words the dictionaries do not know, about 1 in 150-200 words
 * of book text, mostly names and Latin. Without it those words are silently
 * dropped, which was every one of the 7M model's errors in the A/B.
 */
class EspeakFallback(private val ipa: (String) -> String?) : G2PFallback {

  override fun phonemize(word: String): String? {
    var ps = ipa(word)?.trim()?.replace('\n', ' ')?.replace("  ", " ") ?: return null
    if (ps.isEmpty()) return null
    ps = ps.replace('\u0361', '^')
    for ((old, new) in E2M) ps = ps.replace(old, new)
    ps = SYLLABIC.replace(ps, "ᵊ$1").replace("\u0329", "")
    ps = ps.replace("o^ʊ", "O").replace("ɜːɹ", "ɜɹ").replace("ɜː", "ɜɹ").replace("ɪə", "iə").replace("ː", "")
    ps = ps.replace('o', 'ɔ')
    ps = ps.replace('ɾ', 'T').replace('ʔ', 't')
    return ps.replace("^", "")
  }

  companion object {
    /** Native espeak with the voice misaki uses; null if the library or data is missing. */
    fun create(espeakDataParent: String): EspeakFallback? = runCatching {
      if (EspeakNative.init(espeakDataParent, "en-us")) EspeakFallback(EspeakNative::phonemize) else null
    }.getOrNull()

    private val SYLLABIC = Regex("(\\S)\u0329")

    /** misaki EspeakFallback.E2M, longest first (stable for equal lengths). */
    private val E2M: List<Pair<String, String>> = listOf(
      "ʔˌn\u0329" to "ʔn", "ʔn\u0329" to "ʔn",
      "a^ɪ" to "I", "a^ʊ" to "W",
      "d^ʒ" to "ʤ",
      "e^ɪ" to "A", "e" to "A",
      "t^ʃ" to "ʧ",
      "ɔ^ɪ" to "Y",
      "ə^l" to "ᵊl",
      "ʲo" to "jo", "ʲə" to "jə", "ʲ" to "",
      "ɚ" to "əɹ",
      "r" to "ɹ",
      "x" to "k", "ç" to "k",
      "ɐ" to "ə",
      "ɬ" to "l",
      "\u0303" to "",
    ).sortedByDescending { it.first.length }
  }
}

package com.audioreadnative.ribbit

/**
 * English number words, matching the Python `num2words` package that misaki
 * (and so the voice's training data) uses: "one thousand, eight hundred and
 * fifty-nine", "eighteen fifty-nine" as a year, "twenty-first" as an ordinal.
 *
 * Exact punctuation matters less than it looks: the G2P splits the result on
 * anything that is not a letter and drops "and". The words themselves, and
 * where "and" and "oh" appear, must match.
 */
internal object NumberWords {

  private val low = listOf(
    "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine",
    "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen",
    "seventeen", "eighteen", "nineteen",
  )
  private val tens = listOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

  /** Powers of a thousand, as num2words names them (short scale). */
  private val scales = listOf(
    1_000_000_000_000_000_000L to "quintillion",
    1_000_000_000_000_000L to "quadrillion",
    1_000_000_000_000L to "trillion",
    1_000_000_000L to "billion",
    1_000_000L to "million",
    1_000L to "thousand",
  )

  private val ordinalWords = mapOf(
    "one" to "first", "two" to "second", "three" to "third", "four" to "fourth",
    "five" to "fifth", "six" to "sixth", "seven" to "seventh", "eight" to "eighth",
    "nine" to "ninth", "ten" to "tenth", "eleven" to "eleventh", "twelve" to "twelfth",
  )

  fun cardinal(value: Long): String {
    if (value < 0) return "minus " + cardinal(-value)
    if (value == 0L) return "zero"
    val parts = mutableListOf<String>()
    var rest = value
    for ((size, name) in scales) {
      if (rest >= size) {
        parts += "${belowThousand((rest / size).toInt())} $name"
        rest %= size
      }
    }
    if (rest > 0) {
      // num2words joins a trailing part under 100 with "and" when anything
      // bigger came before it: "one thousand and one".
      val tail = belowThousand(rest.toInt())
      if (parts.isNotEmpty() && rest < 100) {
        parts[parts.size - 1] = parts.last() + " and " + tail
      } else {
        parts += tail
      }
    }
    return parts.joinToString(", ")
  }

  private fun belowThousand(n: Int): String {
    val hundreds = n / 100
    val rest = n % 100
    val restText = when {
      rest == 0 -> ""
      rest < 20 -> low[rest]
      rest % 10 == 0 -> tens[rest / 10]
      else -> "${tens[rest / 10]}-${low[rest % 10]}"
    }
    return when {
      hundreds == 0 -> restText
      rest == 0 -> "${low[hundreds]} hundred"
      else -> "${low[hundreds]} hundred and $restText"
    }
  }

  fun ordinal(value: Long): String {
    val words = cardinal(value).split(" ").toMutableList()
    val last = words.last().split("-").toMutableList()
    val word = last.last()
    last[last.size - 1] = ordinalWords[word]
      ?: (if (word.endsWith("y")) word.dropLast(1) + "ie" else word) + "th"
    words[words.size - 1] = last.joinToString("-")
    return words.joinToString(" ")
  }

  fun year(value: Long): String {
    val v = kotlin.math.abs(value)
    val high = v / 100
    val low = v % 100
    val text = if (high == 0L || (high % 10 == 0L && low < 10) || high >= 100) {
      cardinal(v)
    } else {
      val lowText = when {
        low == 0L -> "hundred"
        low < 10 -> "oh-${cardinal(low)}"
        else -> cardinal(low)
      }
      "${cardinal(high)} $lowText"
    }
    return if (value < 0) "$text BC" else text
  }

  /** "3.14" -> "three point one four", reading the digits as written. */
  fun decimal(text: String): String {
    val negative = text.startsWith("-")
    val body = text.removePrefix("-")
    val dot = body.indexOf('.')
    val whole = if (dot < 0) body else body.substring(0, dot)
    // num2words goes through a float, so trailing zeros vanish: 2.50 -> "two point five".
    val frac = if (dot < 0) "" else body.substring(dot + 1).trimEnd('0')
    val sb = StringBuilder()
    if (negative) sb.append("minus ")
    sb.append(cardinal(whole.ifEmpty { "0" }.toLong()))
    // A whole float reads as an integer: num2words(3.0) is "three".
    if (frac.isEmpty()) return sb.toString()
    sb.append(" point")
    for (d in frac) sb.append(' ').append(low[d - '0'])
    return sb.toString()
  }
}

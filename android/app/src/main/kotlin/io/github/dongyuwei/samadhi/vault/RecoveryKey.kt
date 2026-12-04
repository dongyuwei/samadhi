package io.github.dongyuwei.samadhi.vault

import io.github.dongyuwei.samadhi.crypto.Crypto

/**
 * Recovery key codec. The key is 32 random bytes shown to the user as RFC 4648
 * Base32 in 13 groups of four: `XXXX-XXXX-…-XXXX`. Confusing glyphs are
 * tolerated on input (0 → O, 1 → I) since the alphabet never contains them.
 */
object RecoveryKey {
  private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
  private const val KEY_BYTES = Crypto.KEY_BYTES
  private const val KEY_CHARS = 52
  private const val GROUP = 4

  fun generate(): ByteArray = Crypto.randomBytes(KEY_BYTES)

  fun format(key: ByteArray): String = encode(key).chunked(GROUP).joinToString("-")

  fun parse(text: String): ByteArray {
    val cleaned = text.trim()
      .replace("-", "")
      .replace(" ", "")
      .replace('0', 'O')
      .replace('1', 'I')
      .uppercase()
    val key = try {
      decode(cleaned)
    } catch (e: IllegalArgumentException) {
      throw IllegalArgumentException("Recovery key must be $KEY_CHARS Base32 characters", e)
    }
    // The last character carries four padding bits; a value with them set is a typo,
    // not a different key, and must not be silently accepted.
    require(encode(key) == cleaned) { "Recovery key has an invalid last character" }
    return key
  }

  private fun encode(bytes: ByteArray): String {
    val out = StringBuilder()
    var buffer = 0L
    var bits = 0
    for (b in bytes) {
      buffer = (buffer shl 8) or (b.toLong() and 0xff)
      bits += 8
      while (bits >= 5) {
        out.append(ALPHABET[((buffer shr (bits - 5)) and 0x1f).toInt()])
        bits -= 5
      }
    }
    if (bits > 0) out.append(ALPHABET[((buffer shl (5 - bits)) and 0x1f).toInt()])
    return out.toString()
  }

  private fun decode(text: String): ByteArray {
    require(text.length == KEY_CHARS && text.all { it in ALPHABET }) { "Wrong length or alphabet" }
    val out = ByteArray(KEY_BYTES)
    var buffer = 0L
    var bits = 0
    var offset = 0
    for (c in text) {
      buffer = (buffer shl 5) or ALPHABET.indexOf(c).toLong()
      bits += 5
      if (bits >= 8 && offset < KEY_BYTES) {
        out[offset++] = ((buffer shr (bits - 8)) and 0xff).toByte()
        bits -= 8
      }
    }
    return out
  }
}

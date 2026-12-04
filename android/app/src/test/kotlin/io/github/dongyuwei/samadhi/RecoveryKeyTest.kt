package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.vault.RecoveryKey
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RecoveryKeyTest {
  @Test
  fun formatParseRoundTrip() {
    val key = RecoveryKey.generate()
    val text = RecoveryKey.format(key)
    assertEquals(52 + 12, text.length) // 52 chars + 12 dashes
    assertTrue(text.split("-").all { it.length == 4 })
    assertArrayEquals(key, RecoveryKey.parse(text))
  }

  @Test
  fun parseIsLenientAboutCaseSeparatorsAndLookalikes() {
    val key = RecoveryKey.generate()
    val messy = RecoveryKey.format(key)
      .replace("O", "0")
      .replace("I", "1")
      .lowercase()
      .replace("-", " ")
    assertArrayEquals(key, RecoveryKey.parse("  $messy \n"))
  }

  @Test
  fun parseRejectsGarbage() {
    assertThrows(IllegalArgumentException::class.java) { RecoveryKey.parse("") }
    assertThrows(IllegalArgumentException::class.java) { RecoveryKey.parse("A".repeat(51)) }
    assertThrows(IllegalArgumentException::class.java) { RecoveryKey.parse("8".repeat(52)) }
  }

  @Test
  fun aMistypedKeyIsADifferentKey() {
    val text = RecoveryKey.format(RecoveryKey.generate())
    // Change one character in the middle of the first group.
    val replacement = if (text[1] == 'B') 'C' else 'B'
    val changed = text.substring(0, 1) + replacement + text.substring(2)
    val original = RecoveryKey.parse(text)
    val mistyped = RecoveryKey.parse(changed)
    assertFalse(original.contentEquals(mistyped))
  }

  @Test
  fun nonCanonicalLastCharacterIsRejected() {
    val text = RecoveryKey.format(RecoveryKey.generate())
    val tampered = text.dropLast(1) + 'B'
    assertThrows(IllegalArgumentException::class.java) { RecoveryKey.parse(tampered) }
    assertThrows(IllegalArgumentException::class.java) { RecoveryKey.parse(text + "A") }
  }
}

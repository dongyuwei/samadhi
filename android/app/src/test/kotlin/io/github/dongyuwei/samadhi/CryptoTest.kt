package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.AEADBadTagException

private fun hex(s: String): ByteArray = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

class CryptoTest {
  @Test
  fun hkdfMatchesRfc5869TestCase1() {
    // RFC 5869 A.1 (SHA-256)
    val ikm = hex("0b".repeat(22))
    val salt = hex("000102030405060708090a0b0c")
    val info = hex("f0f1f2f3f4f5f6f7f8f9")
    val okm = Crypto.hkdfSha256(ikm, salt, info, 42)
    assertArrayEquals(
      hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"),
      okm,
    )
  }

  @Test
  fun hkdfLongerOutputIsConsistent() {
    val ikm = Crypto.randomBytes(32)
    val long = Crypto.hkdfSha256(ikm, null, "info".toByteArray(), 100)
    val short = Crypto.hkdfSha256(ikm, null, "info".toByteArray(), 32)
    assertArrayEquals(short, long.copyOf(32))
  }

  @Test
  fun pbkdf2MatchesKnownVector() {
    // PBKDF2-HMAC-SHA256, P="passwd", S="salt", c=1, first 32 bytes of the 64-byte vector
    val out = Crypto.pbkdf2Sha256("passwd".toCharArray(), "salt".toByteArray(), 1)
    assertArrayEquals(
      hex("55ac046e56e3089fec1691c22544b605f94185216dde0465e68b9d57c20dacbc"),
      out,
    )
  }

  @Test
  fun sealAndOpenRoundTrip() {
    val key = Crypto.randomBytes(32)
    val nonce = Crypto.randomBytes(12)
    val aad = "aad".toByteArray()
    val plain = "hello samadhi".toByteArray()
    val sealed = Crypto.seal(key, nonce, plain, aad)
    assertEquals(plain.size + Crypto.TAG_BYTES, sealed.size)
    assertArrayEquals(plain, Crypto.open(key, nonce, sealed, aad))
  }

  @Test
  fun openFailsClosed() {
    val key = Crypto.randomBytes(32)
    val nonce = Crypto.randomBytes(12)
    val sealed = Crypto.seal(key, nonce, "payload".toByteArray(), "aad".toByteArray())

    assertThrows(CryptoException::class.java) { Crypto.open(Crypto.randomBytes(32), nonce, sealed, "aad".toByteArray()) }
    assertThrows(CryptoException::class.java) { Crypto.open(key, Crypto.randomBytes(12), sealed, "aad".toByteArray()) }
    assertThrows(CryptoException::class.java) { Crypto.open(key, nonce, sealed, "other".toByteArray()) }
    assertThrows(CryptoException::class.java) { Crypto.open(key, nonce, sealed.copyOf(sealed.size - 1), "aad".toByteArray()) }
  }

  @Test
  fun tamperedBitBreaksAuthentication() {
    val key = Crypto.randomBytes(32)
    val nonce = Crypto.randomBytes(12)
    val sealed = Crypto.seal(key, nonce, ByteArray(64))
    sealed[10] = (sealed[10].toInt() xor 1).toByte()
    assertThrows(CryptoException::class.java) { Crypto.open(key, nonce, sealed) }
  }

  @Test
  fun randomBytesAreNotReused() {
    assertFalse(Crypto.constantTimeEquals(Crypto.randomBytes(32), Crypto.randomBytes(32)))
    assertEquals(64, Crypto.randomHex(32).length)
    assertTrue(Crypto.randomHex().all { it in "0123456789abcdef" })
  }

  @Test
  fun tagFailureIsWrapped() {
    // Sanity: the JCA exception type we translate is the one the provider throws.
    val key = Crypto.randomBytes(32)
    val nonce = Crypto.randomBytes(12)
    val sealed = Crypto.seal(key, nonce, "x".toByteArray())
    val cipher = Crypto.newCipher(javax.crypto.Cipher.DECRYPT_MODE, key, nonce)
    sealed[sealed.size - 1] = (sealed[sealed.size - 1].toInt() xor 0x80).toByte()
    assertThrows(AEADBadTagException::class.java) { cipher.doFinal(sealed) }
  }
}

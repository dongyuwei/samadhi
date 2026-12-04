package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.crypto.EncryptMeta
import io.github.dongyuwei.samadhi.crypto.FileCrypto
import io.github.dongyuwei.samadhi.crypto.ForeignVaultException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Random

class FileCryptoTest {
  private val masterKey = Crypto.randomBytes(Crypto.KEY_BYTES)
  private val fileCrypto = FileCrypto(masterKey)
  private val meta = EncryptMeta(
    originalName = "周末的照片 #1.jpg",
    plaintextSize = 0,
    lockId = "lock-1",
    lockedUntil = 1_900_000_000_000L,
    vaultId = "vaultid",
  )

  private fun encrypt(plain: ByteArray, chunkLimit: Int = Int.MAX_VALUE): ByteArray {
    val input = if (chunkLimit == Int.MAX_VALUE) {
      ByteArrayInputStream(plain)
    } else {
      // SAF pipes hand out short reads; the codec must cope.
      DribbleInputStream(ByteArrayInputStream(plain), chunkLimit)
    }
    val out = ByteArrayOutputStream()
    val written = fileCrypto.encrypt(input, out, meta.copy(plaintextSize = plain.size.toLong()))
    assertEquals(plain.size.toLong(), written)
    return out.toByteArray()
  }

  @Test
  fun roundTripsEveryBoundarySize() {
    val chunk = 64 * 1024
    val sizes = listOf(0, 1, 15, 16, 17, chunk - 1, chunk, chunk + 1, 2 * chunk, 3 * chunk + 37)
    for (size in sizes) {
      val plain = Random(size.toLong()).nextBytesOf(size)
      for (chunkLimit in listOf(Int.MAX_VALUE, 7)) {
        val container = encrypt(plain, chunkLimit)
        val out = ByteArrayOutputStream()
        fileCrypto.open(ByteArrayInputStream(container)).use { it.copyTo(out) }
        assertArrayEquals("size=$size chunkLimit=$chunkLimit", plain, out.toByteArray())
      }
    }
  }

  @Test
  fun containerHasDocumentedOverhead() {
    val container = encrypt(ByteArray(1000))
    val headerLength = ((container[10].toInt() and 0xff) shl 8) or (container[11].toInt() and 0xff)
    assertEquals(12 + headerLength + 60 + 12 + 1000 + 16, container.size)
    assertEquals("SAMADHI", container.copyOfRange(0, 7).toString(Charsets.ISO_8859_1))
    assertEquals(1, container[8].toInt())
  }

  @Test
  fun headerExposesNameSizeAndDeadline() {
    val reader = fileCrypto.open(ByteArrayInputStream(encrypt(ByteArray(10))))
    assertEquals("周末的照片 #1.jpg", reader.originalName)
    assertEquals(10L, reader.plaintextSize)
    assertEquals(1_900_000_000_000L, reader.header.lockedUntil)
    assertEquals("lock-1", reader.header.lockId)
    assertEquals("vaultid", reader.header.vaultId)
    // The name must not be readable from the container bytes.
    assertTrue(!String(encrypt(ByteArray(10)), Charsets.ISO_8859_1).contains("照片"))
  }

  @Test
  fun wrongMasterKeyIsRejected() {
    val container = encrypt("secret".toByteArray())
    val other = FileCrypto(Crypto.randomBytes(Crypto.KEY_BYTES))
    assertThrows(CryptoException::class.java) { other.open(ByteArrayInputStream(container)) }
  }

  @Test
  fun foreignVaultIsRejected() {
    val container = encrypt("secret".toByteArray())
    assertThrows(ForeignVaultException::class.java) {
      fileCrypto.open(ByteArrayInputStream(container), expectedVaultId = "someone-else")
    }
    // Without an expectation the vault id is only reported, not enforced.
    assertEquals("vaultid", fileCrypto.open(ByteArrayInputStream(container)).header.vaultId)
  }

  @Test
  fun headerTamperingIsRejected() {
    val container = encrypt("secret".toByteArray())
    val headerLength = ((container[10].toInt() and 0xff) shl 8) or (container[11].toInt() and 0xff)
    // Flip one bit inside the JSON header: the deadline must not be editable.
    container[12 + headerLength / 2] = (container[12 + headerLength / 2].toInt() xor 1).toByte()
    assertThrows(CryptoException::class.java) { fileCrypto.open(ByteArrayInputStream(container)) }
  }

  @Test
  fun contentTamperingIsRejectedAtTheEnd() {
    val container = encrypt(ByteArray(70_000) { (it % 251).toByte() })
    container[container.size - 20] = (container[container.size - 20].toInt() xor 1).toByte()
    val reader = fileCrypto.open(ByteArrayInputStream(container))
    assertThrows(CryptoException::class.java) { reader.copyTo(ByteArrayOutputStream()) }
  }

  @Test
  fun truncatedContentIsRejected() {
    val container = encrypt(ByteArray(70_000))
    val cut = container.copyOf(container.size - 1)
    val reader = fileCrypto.open(ByteArrayInputStream(cut))
    assertThrows(CryptoException::class.java) { reader.copyTo(ByteArrayOutputStream()) }
  }

  @Test
  fun garbageIsRejected() {
    assertThrows(CryptoException::class.java) { fileCrypto.open(ByteArrayInputStream(ByteArray(4))) }
    assertThrows(CryptoException::class.java) { fileCrypto.open(ByteArrayInputStream("NOTSAMADHI123".toByteArray())) }
  }

  @Test
  fun verifyChecksTheWholeContainer() {
    val container = encrypt(ByteArray(1000))
    assertEquals(1000L, fileCrypto.open(ByteArrayInputStream(container)).use { it.verify() })
  }

  @Test
  fun sizeMismatchIsDetectedWhileEncrypting() {
    val out = ByteArrayOutputStream()
    assertThrows(IllegalStateException::class.java) {
      fileCrypto.encrypt(ByteArrayInputStream(ByteArray(10)), out, meta.copy(plaintextSize = 5))
    }
  }

  /** Returns at most [limit] bytes per read, like a pipe. */
  private class DribbleInputStream(input: InputStream, private val limit: Int) : FilterInputStream(input) {
    override fun read(b: ByteArray, off: Int, len: Int): Int = `in`.read(b, off, minOf(len, limit))
  }
}

private fun Random.nextBytesOf(size: Int): ByteArray = ByteArray(size).also { nextBytes(it) }

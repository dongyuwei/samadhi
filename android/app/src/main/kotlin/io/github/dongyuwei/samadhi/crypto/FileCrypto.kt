package io.github.dongyuwei.samadhi.crypto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.Closeable
import java.security.GeneralSecurityException
import java.io.InputStream
import java.io.OutputStream
import javax.crypto.Cipher

/** What the engine knows about a file before encrypting it. */
data class EncryptMeta(
  /** Set by the engine from the file itself; callers pass a placeholder. */
  val originalName: String,
  val plaintextSize: Long,
  val lockId: String,
  val lockedUntil: Long,
  val vaultId: String,
)

/**
 * Authenticated (AAD) header of an encrypted container. `encName` carries the
 * original file name sealed with the per-file key, so file names stay secret.
 */
@Serializable
data class FileHeader(
  @SerialName("n") val encName: String,
  @SerialName("s") val size: Long,
  @SerialName("l") val lockId: String,
  @SerialName("t") val lockedUntil: Long,
  @SerialName("v") val vaultId: String,
)

/**
 * Envelope encryption: each file gets a random data-encryption key (DEK); the
 * DEK is wrapped with the vault master key and stored in the file together
 * with an authenticated header. Layout (design.md §6.4):
 *
 * ```
 * magic(8) version(1) flags(1) headerLen(2 BE) header(JSON, AAD)
 * wrappedDek(60 = nonce 12 | ct 32 | tag 16, AAD = header) dataNonce(12)
 * ciphertext(= plaintext size) tag(16)
 * ```
 *
 * Content is processed in 64 KiB blocks, a multiple of the 16-byte AES block
 * some GCM providers require for intermediate updates. Only the final block
 * may be shorter, and it goes through doFinal.
 */
class FileCrypto(private val masterKey: ByteArray) {

  /** Streams one file into an encrypted container. Returns the plaintext size. */
  fun encrypt(input: InputStream, out: OutputStream, meta: EncryptMeta): Long {
    require(meta.plaintextSize >= 0) { "Negative plaintext size" }
    val dek = Crypto.randomBytes(Crypto.KEY_BYTES)
    val header = sealedHeader(dek, meta)
    val headerBytes = JSON.encodeToString(header).toByteArray(Charsets.UTF_8)
    require(headerBytes.size in 1..MAX_HEADER_BYTES) { "Header too large" }

    val wrapNonce = Crypto.randomBytes(Crypto.NONCE_BYTES)
    val wrappedDek = wrapNonce + Crypto.seal(masterKey, wrapNonce, dek, headerBytes)
    val dataNonce = Crypto.randomBytes(Crypto.NONCE_BYTES)
    val cipher = Crypto.newCipher(Cipher.ENCRYPT_MODE, dek, dataNonce, headerBytes)

    out.write(MAGIC)
    out.write(VERSION)
    out.write(0) // flags, reserved
    out.write((headerBytes.size shr 8) and 0xff)
    out.write(headerBytes.size and 0xff)
    out.write(headerBytes)
    out.write(wrappedDek)
    out.write(dataNonce)

    val buffer = ByteArray(CHUNK_BYTES)
    var processed = 0L
    while (true) {
      val n = readUpTo(input, buffer, buffer.size)
      // A short read means EOF, so this is the last block.
      val produced = (if (n < buffer.size) cipher.doFinal(buffer, 0, n) else cipher.update(buffer, 0, n)) ?: ByteArray(0)
      if (produced.isNotEmpty()) out.write(produced)
      processed += n
      if (n < buffer.size) break
    }
    check(processed == meta.plaintextSize) {
      "Plaintext size changed while encrypting: expected ${meta.plaintextSize}, got $processed"
    }
    dek.wipe()
    return processed
  }

  /**
   * Opens an encrypted container. The header is parsed and authenticated and
   * the DEK unwrapped eagerly, so [DecryptingReader.originalName] is available
   * before deciding where the plaintext should go. The content itself is only
   * trusted after [DecryptingReader.copyTo] returns.
   */
  fun open(input: InputStream, expectedVaultId: String? = null): DecryptingReader =
    DecryptingReader(input, expectedVaultId)

  inner class DecryptingReader(
    private val input: InputStream,
    expectedVaultId: String?,
  ) : Closeable {
    val header: FileHeader
    val originalName: String
    private val cipher: Cipher
    private val dek: ByteArray
    private var remaining: Long

    init {
      val fixed = readFully(input, FIXED_BYTES)
      if (!fixed.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
        throw CryptoException("Not a samadhi container")
      }
      if (fixed[8].toInt() != VERSION) throw CryptoException("Unsupported container version ${fixed[8]}")
      val headerLength = ((fixed[10].toInt() and 0xff) shl 8) or (fixed[11].toInt() and 0xff)
      if (headerLength <= 0 || headerLength > MAX_HEADER_BYTES) throw CryptoException("Bad header length")
      val headerBytes = readFully(input, headerLength)
      header = try {
        JSON.decodeFromString(FileHeader.serializer(), headerBytes.toString(Charsets.UTF_8))
      } catch (e: Exception) {
        throw CryptoException("Malformed header", e)
      }
      if (header.size < 0) throw CryptoException("Bad plaintext size")
      if (expectedVaultId != null && header.vaultId != expectedVaultId) throw ForeignVaultException(header.vaultId)

      val wrapped = readFully(input, WRAPPED_DEK_BYTES)
      dek = try {
        Crypto.open(
          masterKey,
          wrapped.copyOfRange(0, Crypto.NONCE_BYTES),
          wrapped.copyOfRange(Crypto.NONCE_BYTES, wrapped.size),
          headerBytes,
        )
      } catch (e: CryptoException) {
        throw CryptoException("File does not belong to this vault or its header was altered", e)
      }
      val dataNonce = readFully(input, Crypto.NONCE_BYTES)
      cipher = Crypto.newCipher(Cipher.DECRYPT_MODE, dek, dataNonce, headerBytes)
      remaining = header.size + Crypto.TAG_BYTES

      originalName = try {
        openName(dek, header.encName)
      } catch (e: Exception) {
        dek.wipe()
        throw CryptoException("Cannot recover the original file name", e)
      }
    }

    /** Number of plaintext bytes that will be produced. */
    val plaintextSize: Long get() = header.size

    /**
     * Writes the plaintext to [out]. Throws [CryptoException] if the content is
     * truncated or fails authentication, in which case whatever was written to
     * [out] must be discarded by the caller.
     */
    fun copyTo(out: OutputStream): Long {
      val buffer = ByteArray(CHUNK_BYTES)
      var written = 0L
      try {
        while (remaining > 0) {
          val n = readUpTo(input, buffer, minOf(buffer.size.toLong(), remaining).toInt())
          if (n <= 0) throw CryptoException("Truncated container")
          val last = remaining == n.toLong()
          val produced = (if (last) cipher.doFinal(buffer, 0, n) else cipher.update(buffer, 0, n)) ?: ByteArray(0)
          if (produced.isNotEmpty()) out.write(produced)
          written += produced.size
          remaining -= n
        }
      } catch (e: GeneralSecurityException) {
        // AEADBadTagException surfaces here on the final block: any bit flipped, anywhere.
        throw CryptoException("Content failed authentication", e)
      }
      return written
    }

    /** Verifies the whole container without keeping the plaintext. */
    fun verify(): Long = copyTo(NullOutputStream)

    override fun close() {
      dek.wipe()
    }
  }

  companion object {
    const val VERSION = 1
    const val ENCRYPTED_SUFFIX = ".samadhi"
    /** Staging file for encryption: becomes the container after verification. */
    const val TEMP_SUFFIX = ".samadhi.tmp"
    /** Staging file for decryption: becomes the plaintext after verification. */
    const val DECRYPT_TEMP_SUFFIX = ".samadhi.restoring"
    const val WRAPPED_DEK_BYTES = Crypto.NONCE_BYTES + Crypto.KEY_BYTES + Crypto.TAG_BYTES
    private const val FIXED_BYTES = 12
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val CHUNK_BYTES = 64 * 1024
    private val MAGIC: ByteArray = "SAMADHI\u001a".toByteArray(Charsets.ISO_8859_1)
    private val AAD_NAME: ByteArray = "samadhi/v1/name".toByteArray(Charsets.UTF_8)
    private val JSON = Json { ignoreUnknownKeys = true }

    private fun sealedHeader(dek: ByteArray, meta: EncryptMeta): FileHeader {
      val nameNonce = Crypto.randomBytes(Crypto.NONCE_BYTES)
      val sealedName = Crypto.seal(dek, nameNonce, meta.originalName.toByteArray(Charsets.UTF_8), AAD_NAME)
      return FileHeader(
        encName = Crypto.encode(nameNonce + sealedName),
        size = meta.plaintextSize,
        lockId = meta.lockId,
        lockedUntil = meta.lockedUntil,
        vaultId = meta.vaultId,
      )
    }

    private fun openName(dek: ByteArray, encName: String): String {
      val sealed = Crypto.decode(encName)
      require(sealed.size > Crypto.NONCE_BYTES + Crypto.TAG_BYTES) { "Name blob too short" }
      val nonce = sealed.copyOfRange(0, Crypto.NONCE_BYTES)
      val plain = Crypto.open(dek, nonce, sealed.copyOfRange(Crypto.NONCE_BYTES, sealed.size), AAD_NAME)
      return plain.toString(Charsets.UTF_8)
    }

    /** Reads exactly [count] bytes or throws. */
    private fun readFully(input: InputStream, count: Int): ByteArray {
      val buffer = ByteArray(count)
      if (readUpTo(input, buffer, count) != count) throw CryptoException("Truncated container header")
      return buffer
    }

    /** Reads until [count] bytes are read or EOF; returns the number of bytes read. */
    private fun readUpTo(input: InputStream, buffer: ByteArray, count: Int): Int {
      var offset = 0
      while (offset < count) {
        val n = input.read(buffer, offset, count - offset)
        if (n < 0) break
        offset += n
      }
      return offset
    }

    private object NullOutputStream : OutputStream() {
      override fun write(b: Int) {}
      override fun write(b: ByteArray, off: Int, len: Int) {}
    }
  }
}

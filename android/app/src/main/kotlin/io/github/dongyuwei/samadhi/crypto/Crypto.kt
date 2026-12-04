package io.github.dongyuwei.samadhi.crypto

import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Any failure that means "this key does not open this data" or "the data is malformed". */
open class CryptoException(message: String, cause: Throwable? = null) :
  GeneralSecurityException(message, cause)

class WrongPasswordException : CryptoException("Wrong password")

/** The container belongs to a different vault than the one on this device. */
class ForeignVaultException(vaultId: String) : CryptoException("File belongs to vault $vaultId")

/**
 * Plain cryptographic primitives. Everything here runs on the platform JCA
 * providers; nothing in this file touches the Android Keystore, so it is
 * fully covered by JVM unit tests.
 */
object Crypto {
  const val KEY_BYTES = 32
  const val NONCE_BYTES = 12
  const val TAG_BYTES = 16

  private const val TRANSFORMATION = "AES/GCM/NoPadding"
  private const val HMAC = "HmacSHA256"

  private val random = SecureRandom()

  fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

  /** Lower-case hex id of [bytes] random bytes. */
  fun randomHex(bytes: Int = 8): String =
    randomBytes(bytes).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

  fun newCipher(mode: Int, key: ByteArray, nonce: ByteArray, aad: ByteArray? = null): Cipher {
    require(key.size == KEY_BYTES) { "Key must be $KEY_BYTES bytes" }
    require(nonce.size == NONCE_BYTES) { "Nonce must be $NONCE_BYTES bytes" }
    return Cipher.getInstance(TRANSFORMATION).apply {
      init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * 8, nonce))
      if (aad != null) updateAAD(aad)
    }
  }

  /** AES-256-GCM; returns ciphertext followed by the 16-byte tag. */
  fun seal(key: ByteArray, nonce: ByteArray, plaintext: ByteArray, aad: ByteArray? = null): ByteArray =
    newCipher(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plaintext)

  /** Inverse of [seal]; throws [CryptoException] if the key, nonce or aad is wrong. */
  fun open(key: ByteArray, nonce: ByteArray, sealed: ByteArray, aad: ByteArray? = null): ByteArray {
    try {
      return newCipher(Cipher.DECRYPT_MODE, key, nonce, aad).doFinal(sealed)
    } catch (e: AEADBadTagException) {
      throw CryptoException("Authentication failed", e)
    }
  }

  /** RFC 5869 HKDF with SHA-256. */
  fun hkdfSha256(ikm: ByteArray, salt: ByteArray?, info: ByteArray, length: Int = KEY_BYTES): ByteArray {
    val mac = Mac.getInstance(HMAC)
    mac.init(SecretKeySpec(salt?.takeIf { it.isNotEmpty() } ?: ByteArray(KEY_BYTES), HMAC))
    val prk = mac.doFinal(ikm)

    mac.init(SecretKeySpec(prk, HMAC))
    val out = ByteArray(length)
    var block = ByteArray(0)
    var offset = 0
    var counter = 1
    while (offset < length) {
      mac.init(SecretKeySpec(prk, HMAC))
      mac.update(block)
      mac.update(info)
      mac.update(counter.toByte())
      block = mac.doFinal()
      val n = minOf(block.size, length - offset)
      System.arraycopy(block, 0, out, offset, n)
      offset += n
      counter++
    }
    return out
  }

  fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray =
    Mac.getInstance(HMAC).apply { init(SecretKeySpec(key, HMAC)) }.doFinal(data)

  fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

  fun pbkdf2Sha256(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
    require(iterations > 0)
    val spec = PBEKeySpec(password, salt, iterations, KEY_BYTES * 8)
    try {
      return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
    } finally {
      spec.clearPassword()
    }
  }

  fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

  fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

  fun decode(text: String): ByteArray = Base64.getUrlDecoder().decode(text)
}

/** Overwrites secret material in place. Best effort; call when a key is no longer needed. */
fun ByteArray.wipe() {
  fill(0)
}

fun CharArray.wipe() {
  fill('\u0000')
}

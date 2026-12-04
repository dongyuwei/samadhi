package io.github.dongyuwei.samadhi.vault

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Protects the fingerprint share. In production the sealing key lives in the
 * Android Keystore and is bound to a strong biometric: every [wrap] and
 * [unwrap] needs a cipher that the system authorised through a
 * BiometricPrompt. The debug build provides a software stand-in for tests.
 */
interface BiometricKeyProvider {
  val mode: VaultMode

  /** True when a BiometricPrompt must authorise the cipher before use. */
  val requiresPrompt: Boolean

  /** Cipher for sealing the biometric share. */
  fun encryptCipher(): Cipher

  /** Cipher bound to the nonce stored in [blob], for opening the biometric share. */
  fun decryptCipher(blob: WrappedBlob): Cipher

  fun wrap(authorised: Cipher, share: ByteArray): WrappedBlob

  fun unwrap(authorised: Cipher, blob: WrappedBlob): ByteArray

  /** Deletes the underlying key so that a fresh one can be created (recovery). */
  fun reset()
}

/** The Keystore key is gone for good (all fingerprints were re-enrolled); see design.md §5.3. */
class BiometricKeyInvalidatedException(cause: Throwable) : CryptoException("Biometric key invalidated", cause)

/** Android Keystore implementation: AES-256-GCM key, authentication per operation. */
class KeystoreBiometricKeys : BiometricKeyProvider {
  private val keyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

  override val mode = VaultMode.BIOMETRIC
  override val requiresPrompt = true

  private fun key(): SecretKey {
    (keyStore.getKey(ALIAS, null) as? SecretKey)?.let { return it }

    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
    generator.init(
      KeyGenParameterSpec.Builder(
        ALIAS,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
      )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        // Every single use needs a fresh fingerprint; no "trusted for N seconds" window.
        .setUserAuthenticationRequired(true)
        .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
        // Adding another finger must not destroy the key; removing all of them still does.
        .setInvalidatedByBiometricEnrollment(false)
        .build()
    )
    return generator.generateKey()
  }

  private inline fun <T> invalidatedAsFailure(block: () -> T): T = try {
    block()
  } catch (e: KeyPermanentlyInvalidatedException) {
    throw BiometricKeyInvalidatedException(e)
  }

  override fun encryptCipher(): Cipher = invalidatedAsFailure {
    Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key()) }
  }

  override fun decryptCipher(blob: WrappedBlob): Cipher = invalidatedAsFailure {
    val nonce = Crypto.decode(blob.nonce)
    Cipher.getInstance(TRANSFORMATION).apply {
      init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(Crypto.TAG_BYTES * 8, nonce))
    }
  }

  override fun wrap(authorised: Cipher, share: ByteArray): WrappedBlob {
    val nonce = authorised.iv?.clone() ?: throw CryptoException("Keystore returned no IV")
    return WrappedBlob(Crypto.encode(nonce), Crypto.encode(authorised.doFinal(share)))
  }

  override fun unwrap(authorised: Cipher, blob: WrappedBlob): ByteArray {
    try {
      return authorised.doFinal(Crypto.decode(blob.blob))
    } catch (e: AEADBadTagException) {
      throw CryptoException("Fingerprint share failed authentication", e)
    }
  }

  override fun reset() {
    if (keyStore.containsAlias(ALIAS)) keyStore.deleteEntry(ALIAS)
  }

  companion object {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "samadhi.fp.v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
  }
}

package io.github.dongyuwei.samadhi.debug

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.vault.BiometricKeyProvider
import io.github.dongyuwei.samadhi.vault.VaultMode
import io.github.dongyuwei.samadhi.vault.WrappedBlob
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher

/**
 * Debug-build hooks. The release build has a stub with the same shape, so the
 * main code never references anything that only exists here.
 */
object DebugSupport {
  const val AVAILABLE: Boolean = true

  /** Fingerprint stand-in for automated tests: a fixed software key, no prompt. */
  fun softwareBiometricKeys(): BiometricKeyProvider? = SoftwareTestKeys()
}

/**
 * Replaces the Keystore biometric key in password-only test mode. Everything
 * else (KDF, shares, master key, file encryption) is the production code.
 */
class SoftwareTestKeys : BiometricKeyProvider {
  private val key: ByteArray = Crypto.sha256("samadhi-test-biometric-key".toByteArray(Charsets.UTF_8))

  override val mode = VaultMode.SOFTWARE_TEST
  override val requiresPrompt = false

  override fun encryptCipher(): Cipher = Crypto.newCipher(Cipher.ENCRYPT_MODE, key, Crypto.randomBytes(Crypto.NONCE_BYTES))

  override fun decryptCipher(blob: WrappedBlob): Cipher =
    Crypto.newCipher(Cipher.DECRYPT_MODE, key, Crypto.decode(blob.nonce))

  override fun wrap(authorised: Cipher, share: ByteArray): WrappedBlob {
    val nonce = authorised.iv ?: throw CryptoException("No IV")
    return WrappedBlob(Crypto.encode(nonce), Crypto.encode(authorised.doFinal(share)))
  }

  override fun unwrap(authorised: Cipher, blob: WrappedBlob): ByteArray {
    try {
      return authorised.doFinal(Crypto.decode(blob.blob))
    } catch (e: AEADBadTagException) {
      throw CryptoException("Fingerprint share failed authentication", e)
    }
  }

  override fun reset() = Unit
}

/**
 * `adb shell am broadcast -a io.github.dongyuwei.samadhi.debug.TEST_MODE --es mode password_only`
 * (or `--es mode off`), then `adb shell am force-stop io.github.dongyuwei.samadhi`:
 * the receiver itself runs in an app process that was started with the old mode.
 * Debug builds only; the release manifest declares no such receiver.
 */
class TestModeReceiver : android.content.BroadcastReceiver() {
  override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
    if (intent.action != ACTION) return
    val prefs = context.getSharedPreferences("samadhi", android.content.Context.MODE_PRIVATE)
    val on = intent.getStringExtra("mode") == "password_only"
    prefs.edit().putBoolean("password_test_mode", on).apply()
    if (isOrderedBroadcast) {
      resultCode = 1
      resultData = "password_test_mode=$on"
    }
  }

  companion object {
    const val ACTION = "io.github.dongyuwei.samadhi.debug.TEST_MODE"
  }
}

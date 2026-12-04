package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.storage.IntegrityMac
import io.github.dongyuwei.samadhi.storage.TamperedException
import io.github.dongyuwei.samadhi.time.ClockSource
import io.github.dongyuwei.samadhi.time.TimeState
import io.github.dongyuwei.samadhi.time.TimeStateStore
import io.github.dongyuwei.samadhi.vault.BiometricKeyProvider
import io.github.dongyuwei.samadhi.vault.VaultMode
import io.github.dongyuwei.samadhi.vault.WrappedBlob
import java.io.File
import java.nio.file.Files
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher

/** A clock the test moves by hand. */
class FakeClock(var wall: Long, var elapsed: Long = 0, var boot: Int = 1) : ClockSource {
  override fun wall(): Long = wall
  override fun elapsed(): Long = elapsed
  override fun bootCount(): Int? = boot

  /** Lets both clocks advance naturally. */
  fun advance(ms: Long) {
    wall += ms
    elapsed += ms
  }
}

class MemoryTimeStore : TimeStateStore {
  var state: TimeState? = null
  var tampered = false

  override fun load(): TimeState? {
    if (tampered) throw TamperedException()
    return state
  }

  override fun save(state: TimeState) {
    this.state = state
  }
}

/** HMAC with a fixed test key, standing in for the Keystore. */
class TestMac(private val key: ByteArray = "samadhi-test-integrity-key".toByteArray()) : IntegrityMac {
  override fun sign(data: ByteArray): ByteArray = Crypto.hmacSha256(key, data)
  override fun verify(data: ByteArray, tag: ByteArray): Boolean = Crypto.constantTimeEquals(sign(data), tag)
}

/** Software stand-in for the Keystore biometric key. */
class TestBiometricKeys(seed: String = "test-biometric-key") : BiometricKeyProvider {
  private val key = Crypto.sha256(seed.toByteArray())

  override val mode = VaultMode.SOFTWARE_TEST
  override val requiresPrompt = false

  override fun encryptCipher(): Cipher = Crypto.newCipher(Cipher.ENCRYPT_MODE, key, Crypto.randomBytes(Crypto.NONCE_BYTES))

  override fun decryptCipher(blob: WrappedBlob): Cipher = Crypto.newCipher(Cipher.DECRYPT_MODE, key, Crypto.decode(blob.nonce))

  override fun wrap(authorised: Cipher, share: ByteArray): WrappedBlob =
    WrappedBlob(Crypto.encode(authorised.iv), Crypto.encode(authorised.doFinal(share)))

  override fun unwrap(authorised: Cipher, blob: WrappedBlob): ByteArray =
    try {
      authorised.doFinal(Crypto.decode(blob.blob))
    } catch (e: AEADBadTagException) {
      throw CryptoException("bad share", e)
    }

  override fun reset() = Unit
}

fun newTempDir(name: String): File = Files.createTempDirectory("samadhi-$name").toFile().apply { deleteOnExit() }

package io.github.dongyuwei.samadhi.vault

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.crypto.wipe
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** BIOMETRIC uses an Android Keystore key bound to the fingerprint; SOFTWARE_TEST is debug-only. */
@Serializable
enum class VaultMode { BIOMETRIC, SOFTWARE_TEST }

/** A sealed secret: the AES-GCM nonce and the ciphertext with its tag, base64url. */
@Serializable
data class WrappedBlob(val nonce: String, val blob: String) {
  fun open(key: ByteArray): ByteArray = Crypto.open(key, Crypto.decode(nonce), Crypto.decode(blob))

  companion object {
    fun seal(key: ByteArray, plain: ByteArray, nonce: ByteArray = Crypto.randomBytes(Crypto.NONCE_BYTES)): WrappedBlob =
      WrappedBlob(Crypto.encode(nonce), Crypto.encode(Crypto.seal(key, nonce, plain)))
  }
}

@Serializable
data class KdfParams(val salt: String, val iterations: Int) {
  val saltBytes: ByteArray get() = Crypto.decode(salt)
}

/**
 * On-disk vault (design.md §5.4). Every field is either public or a sealed
 * secret, so the file is safe to export as a backup; it is useless without
 * the password and the fingerprint (or the recovery key).
 */
@Serializable
data class VaultFile(
  val version: Int = VERSION,
  val vaultId: String,
  val mode: VaultMode,
  /** Salt for the HKDF steps. */
  val salt: String,
  val kdf: KdfParams,
  /** Password share KA, sealed under the PBKDF2-derived password key. */
  val pw: WrappedBlob,
  /** Fingerprint share KB, sealed under the Keystore biometric key. */
  val fp: WrappedBlob,
  /** Master key, sealed under HKDF(KA || KB). */
  val mk: WrappedBlob,
  /** Known plaintext sealed under the master key, to prove the unlock worked. */
  val check: WrappedBlob,
  /** Master key sealed under HKDF(recoveryKey || passwordKey): the break-glass path. */
  val recovery: WrappedBlob? = null,
  /** Recovery key sealed under the master key, so a password change can re-seal [recovery]. */
  val recoveryKey: WrappedBlob? = null,
  /** Digest of the recovery key, so the key can be verified without opening the vault. */
  val recoveryCheck: String? = null,
  val createdAt: Long,
) {
  val saltBytes: ByteArray get() = Crypto.decode(salt)

  companion object {
    const val VERSION = 1
  }
}

/** Key-derivation rules shared by setup, unlock and recovery. */
object VaultKeys {
  const val PBKDF2_ITERATIONS = 210_000

  private val CHECK_PLAINTEXT: ByteArray = "samadhi-check-v1".toByteArray(Charsets.UTF_8)

  private fun info(name: String): ByteArray = "samadhi/v1/$name".toByteArray(Charsets.UTF_8)

  fun newKdfParams(): KdfParams = KdfParams(Crypto.encode(Crypto.randomBytes(16)), PBKDF2_ITERATIONS)

  fun passwordKey(password: CharArray, kdf: KdfParams): ByteArray =
    Crypto.pbkdf2Sha256(password, kdf.saltBytes, kdf.iterations)

  fun bothKey(shareA: ByteArray, shareB: ByteArray, salt: ByteArray): ByteArray =
    Crypto.hkdfSha256(shareA + shareB, salt, info("mk-wrap"))

  fun recoveryKeyKey(recoveryKey: ByteArray, passwordKey: ByteArray, salt: ByteArray): ByteArray =
    Crypto.hkdfSha256(recoveryKey + passwordKey, salt, info("recovery"))

  fun recoveryCheck(recoveryKey: ByteArray, salt: ByteArray): String =
    Crypto.encode(Crypto.hkdfSha256(recoveryKey, salt, info("recovery-check")))

  fun sealCheck(masterKey: ByteArray): WrappedBlob = WrappedBlob.seal(masterKey, CHECK_PLAINTEXT)

  /** Throws [CryptoException] unless [masterKey] opens the vault's check blob. */
  fun verifyCheck(masterKey: ByteArray, check: WrappedBlob) {
    if (!check.open(masterKey).contentEquals(CHECK_PLAINTEXT)) {
      throw CryptoException("Master key failed the vault check")
    }
  }
}

/** The three secrets held in memory during an authenticated session. */
class SessionKeys(
  val shareA: ByteArray,
  val shareB: ByteArray,
  val masterKey: ByteArray,
) {
  fun wipe() {
    shareA.wipe()
    shareB.wipe()
    masterKey.wipe()
  }
}

/** Reads and writes [VaultFile] as JSON. */
class VaultStore(private val file: File) {
  private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

  fun exists(): Boolean = file.isFile

  fun load(): VaultFile {
    if (!file.isFile) throw CryptoException("Vault is not initialised")
    return try {
      json.decodeFromString(VaultFile.serializer(), file.readText())
    } catch (e: Exception) {
      throw CryptoException("Vault file is unreadable", e)
    }
  }

  fun save(vault: VaultFile) {
    file.parentFile?.mkdirs()
    val tmp = File(file.path + ".tmp")
    tmp.writeText(json.encodeToString(vault))
    if (!tmp.renameTo(file)) {
      file.delete()
      check(tmp.renameTo(file)) { "Cannot write vault file" }
    }
  }

  fun delete() {
    file.delete()
    File(file.path + ".tmp").delete()
  }
}

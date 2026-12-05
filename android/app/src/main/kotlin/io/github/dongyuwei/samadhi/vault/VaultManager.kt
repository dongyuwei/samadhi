package io.github.dongyuwei.samadhi.vault

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.crypto.WrongPasswordException
import io.github.dongyuwei.samadhi.crypto.wipe
import javax.crypto.Cipher

/**
 * Setup, unlock, recovery and password changes for the vault (design.md §5).
 *
 * Operations that need the fingerprint come in two halves: one that prepares
 * the material and one that takes the cipher the BiometricPrompt authorised.
 * In the debug software-test mode the cipher is ready without a prompt.
 * Callers must run the PBKDF2 steps off the main thread.
 */
class VaultManager(
  private val store: VaultStore,
  private val biometrics: BiometricKeyProvider,
) {
  val biometricMode: VaultMode get() = biometrics.mode
  val needsPrompt: Boolean get() = biometrics.requiresPrompt

  fun exists(): Boolean = store.exists()

  /**
   * A vault may only be opened by the kind of key that sealed it: one made
   * in password-only test mode (debug builds, design.md §5.6) cannot be
   * opened with the fingerprint key, or the other way round.
   */
  @Synchronized
  fun load(): VaultFile {
    val vault = store.load()
    if (vault.mode != biometrics.mode) throw CryptoException("Vault was created for a different unlock method")
    return vault
  }

  // ---- setup -----------------------------------------------------------------

  /** Everything for a new vault except the fingerprint binding. */
  class Setup internal constructor(
    internal val file: VaultFile,
    internal val shareA: ByteArray,
    internal val shareB: ByteArray,
    internal val masterKey: ByteArray,
    /** Plaintext recovery key, shown to the user exactly once. */
    val recoveryKey: ByteArray,
  )

  @Synchronized
  fun prepareSetup(password: CharArray): Setup {
    val kdf = VaultKeys.newKdfParams()
    val passwordKey = VaultKeys.passwordKey(password, kdf)
    val shareA = Crypto.randomBytes(Crypto.KEY_BYTES)
    val shareB = Crypto.randomBytes(Crypto.KEY_BYTES)
    val masterKey = Crypto.randomBytes(Crypto.KEY_BYTES)
    val recoveryKey = RecoveryKey.generate()
    val salt = Crypto.randomBytes(Crypto.KEY_BYTES)
    val recoveryKeyKey = VaultKeys.recoveryKeyKey(recoveryKey, passwordKey, salt)
    val file = VaultFile(
      vaultId = Crypto.randomHex(8),
      mode = biometrics.mode,
      salt = Crypto.encode(salt),
      kdf = kdf,
      pw = WrappedBlob.seal(passwordKey, shareA),
      // Replaced by bind(); never persisted in this state.
      fp = PLACEHOLDER,
      mk = PLACEHOLDER,
      check = VaultKeys.sealCheck(masterKey),
      recovery = WrappedBlob.seal(recoveryKeyKey, masterKey),
      recoveryKey = WrappedBlob.seal(masterKey, recoveryKey),
      recoveryCheck = VaultKeys.recoveryCheck(recoveryKey, salt),
      createdAt = System.currentTimeMillis(),
    )
    passwordKey.wipe()
    recoveryKeyKey.wipe()
    return Setup(file, shareA, shareB, masterKey, recoveryKey)
  }

  /** Seals the fingerprint share with the authorised [cipher]. Nothing is stored yet. */
  @Synchronized
  fun bind(setup: Setup, cipher: Cipher): VaultFile =
    bindShare(setup.file, setup.shareA, setup.shareB, setup.masterKey, cipher)

  /** Stores a bound vault. This is the moment the vault starts to exist. */
  @Synchronized
  fun install(file: VaultFile) = store.save(file)

  // ---- unlock ----------------------------------------------------------------

  class PasswordTicket internal constructor(
    internal val passwordKey: ByteArray,
    internal val shareA: ByteArray,
  )

  /** Derives the password key and opens the password share; throws [WrongPasswordException]. */
  fun verifyPassword(password: CharArray): PasswordTicket {
    val vault = load()
    val passwordKey = VaultKeys.passwordKey(password, vault.kdf)
    try {
      return PasswordTicket(passwordKey, vault.pw.open(passwordKey))
    } catch (e: CryptoException) {
      passwordKey.wipe()
      throw WrongPasswordException()
    }
  }

  /** Cipher to hand to the BiometricPrompt (already usable when [needsPrompt] is false). */
  @Synchronized
  fun unlockCipher(): Cipher = biometrics.decryptCipher(load().fp)

  /** Combines both shares into the master key. */
  @Synchronized
  fun openSession(ticket: PasswordTicket, cipher: Cipher): SessionKeys {
    val vault = load()
    val shareB = biometrics.unwrap(cipher, vault.fp)
    val masterKey = try {
      vault.mk.open(VaultKeys.bothKey(ticket.shareA, shareB, vault.saltBytes))
    } catch (e: CryptoException) {
      shareB.wipe()
      throw CryptoException("Vault contents are inconsistent", e)
    }
    try {
      VaultKeys.verifyCheck(masterKey, vault.check)
    } catch (e: CryptoException) {
      shareB.wipe()
      masterKey.wipe()
      throw e
    }
    return SessionKeys(ticket.shareA, shareB, masterKey)
  }

  // ---- recovery --------------------------------------------------------------

  /** Recovery key + password → master key, without the fingerprint share. */
  @Synchronized
  fun recover(password: CharArray, recoveryKeyText: String): SessionKeys {
    val vault = load()
    val recovery = vault.recovery ?: throw CryptoException("Recovery is not enabled for this vault")
    val ticket = verifyPassword(password)
    val recoveryKey = RecoveryKey.parse(recoveryKeyText)
    val recoveryKeyKey = VaultKeys.recoveryKeyKey(recoveryKey, ticket.passwordKey, vault.saltBytes)
    val masterKey = try {
      recovery.open(recoveryKeyKey)
    } catch (e: CryptoException) {
      throw CryptoException("Recovery key does not match", e)
    } finally {
      recoveryKeyKey.wipe()
    }
    VaultKeys.verifyCheck(masterKey, vault.check)
    // A brand-new fingerprint share is minted here; it still has to be bound.
    return SessionKeys(ticket.shareA, Crypto.randomBytes(Crypto.KEY_BYTES), masterKey)
  }

  /** Binds a fresh fingerprint share for an open [session] and saves the vault. */
  @Synchronized
  fun rebindFingerprint(session: SessionKeys, cipher: Cipher) {
    val vault = load()
    store.save(bindShare(vault, session.shareA, session.shareB, session.masterKey, cipher))
  }

  /** Deletes the stale Keystore key so the next cipher starts from a clean one. */
  @Synchronized
  fun resetBiometricKey() = biometrics.reset()

  // ---- maintenance -----------------------------------------------------------

  @Synchronized
  fun changePassword(session: SessionKeys, newPassword: CharArray) {
    val vault = load()
    val kdf = VaultKeys.newKdfParams()
    val passwordKey = VaultKeys.passwordKey(newPassword, kdf)
    try {
      var updated = vault.copy(kdf = kdf, pw = WrappedBlob.seal(passwordKey, session.shareA))
      if (vault.recoveryKey != null && vault.recovery != null) {
        val recoveryKey = vault.recoveryKey.open(session.masterKey)
        val recoveryKeyKey = VaultKeys.recoveryKeyKey(recoveryKey, passwordKey, vault.saltBytes)
        updated = updated.copy(recovery = WrappedBlob.seal(recoveryKeyKey, session.masterKey))
        recoveryKey.wipe()
        recoveryKeyKey.wipe()
      }
      store.save(updated)
    } finally {
      passwordKey.wipe()
    }
  }

  /** The recovery key again; needs an authenticated session. */
  @Synchronized
  fun revealRecoveryKey(session: SessionKeys): ByteArray {
    val vault = load()
    val wrapped = vault.recoveryKey ?: throw CryptoException("Recovery is not enabled for this vault")
    return wrapped.open(session.masterKey)
  }

  /** Checks a typed recovery key against the stored digest; used by the "forgot password" reset. */
  @Synchronized
  fun verifyRecoveryKey(recoveryKeyText: String): Boolean {
    val vault = load()
    val expected = vault.recoveryCheck ?: return false
    val given = VaultKeys.recoveryCheck(RecoveryKey.parse(recoveryKeyText), vault.saltBytes)
    return Crypto.constantTimeEquals(Crypto.decode(expected), Crypto.decode(given))
  }

  /** Forgets the vault and its Keystore key. Encrypted files stay encrypted. */
  @Synchronized
  fun wipe() {
    store.delete()
    biometrics.reset()
  }

  private fun bindShare(vault: VaultFile, shareA: ByteArray, shareB: ByteArray, masterKey: ByteArray, cipher: Cipher): VaultFile =
    vault.copy(
      fp = biometrics.wrap(cipher, shareB),
      mk = WrappedBlob.seal(VaultKeys.bothKey(shareA, shareB, vault.saltBytes), masterKey),
    )

  private companion object {
    val PLACEHOLDER = WrappedBlob("", "")
  }
}

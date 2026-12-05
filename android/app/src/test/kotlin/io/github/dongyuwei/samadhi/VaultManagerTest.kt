package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.crypto.EncryptMeta
import io.github.dongyuwei.samadhi.crypto.FileCrypto
import io.github.dongyuwei.samadhi.crypto.WrongPasswordException
import io.github.dongyuwei.samadhi.vault.RecoveryKey
import io.github.dongyuwei.samadhi.vault.SessionKeys
import io.github.dongyuwei.samadhi.vault.VaultManager
import io.github.dongyuwei.samadhi.vault.VaultMode
import io.github.dongyuwei.samadhi.vault.VaultKeys
import io.github.dongyuwei.samadhi.vault.VaultStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class VaultManagerTest {
  private lateinit var dir: File
  private val keys = TestBiometricKeys()
  private lateinit var manager: VaultManager
  private val password = "correct horse battery staple".toCharArray()

  @Before
  fun setUp() {
    dir = newTempDir("vault")
    manager = newManager()
  }

  private fun newManager() = VaultManager(VaultStore(File(dir, "vault.json")), keys)

  private fun create(): VaultManager.Setup {
    val setup = manager.prepareSetup(password)
    manager.install(manager.bind(setup, keys.encryptCipher()))
    return setup
  }

  private fun unlock(password: CharArray = this.password): SessionKeys {
    val ticket = manager.verifyPassword(password)
    return manager.openSession(ticket, manager.unlockCipher())
  }

  @Test
  fun setupThenUnlockOpensTheSameMasterKey() {
    val setup = create()
    val file = manager.load()
    assertEquals(VaultMode.SOFTWARE_TEST, file.mode)
    assertFalse(manager.needsPrompt)

    val first = unlock()
    val second = unlock()
    assertArrayEquals(first.masterKey, second.masterKey)
    assertArrayEquals(setup.masterKey, first.masterKey)
  }

  @Test
  fun theVaultOnlyExistsOnceInstalled() {
    assertFalse(manager.exists())

    val bound = manager.bind(manager.prepareSetup(password), keys.encryptCipher())
    assertFalse(manager.exists())

    manager.install(bound)
    assertTrue(manager.exists())
    assertEquals(bound.vaultId, manager.load().vaultId)
  }

  @Test
  fun aVaultIsOnlyOpenedByTheKindOfKeyThatSealedIt() {
    manager.install(manager.bind(manager.prepareSetup(password), keys.encryptCipher()))
    val other = VaultManager(VaultStore(File(dir, "vault.json")), object : io.github.dongyuwei.samadhi.vault.BiometricKeyProvider by keys {
      override val mode = VaultMode.BIOMETRIC
    })

    val error = assertThrows(CryptoException::class.java) { other.verifyPassword(password) }
    assertTrue(error.message!!.contains("different unlock method"))
    assertThrows(CryptoException::class.java) {
      other.recover("anything".toCharArray(), RecoveryKey.format(RecoveryKey.generate()))
    }
  }

  @Test
  fun unlockedKeyDecryptsFilesEncryptedWithTheSetupKey() {
    val setup = create()
    val crypto = FileCrypto(setup.masterKey)
    val out = ByteArrayOutputStream()
    crypto.encrypt(
      ByteArrayInputStream("top secret".toByteArray()),
      out,
      EncryptMeta("secret.txt", 10, "lock", 1L, manager.load().vaultId),
    )
    val reader = FileCrypto(unlock().masterKey).open(ByteArrayInputStream(out.toByteArray()))
    assertEquals("secret.txt", reader.originalName)
    val plain = ByteArrayOutputStream()
    reader.copyTo(plain)
    assertEquals("top secret", plain.toString("UTF-8"))
  }

  @Test
  fun wrongPasswordIsRejected() {
    create()
    assertThrows(WrongPasswordException::class.java) { manager.verifyPassword("wrong".toCharArray()) }
  }

  @Test
  fun eitherShareAloneCannotOpenTheMasterKey() {
    val setup = create()
    val vault = manager.load()
    val passwordKey = VaultKeys.passwordKey(password, vault.kdf)
    val shareA = vault.pw.open(passwordKey)
    assertArrayEquals(setup.shareA, shareA)

    // Knowing KA (the password) is not enough: MK only opens with the real KB.
    assertThrows(CryptoException::class.java) { vault.mk.open(VaultKeys.bothKey(shareA, ByteArray(32), vault.saltBytes)) }
    assertThrows(CryptoException::class.java) { vault.mk.open(VaultKeys.bothKey(shareA, setup.masterKey, vault.saltBytes)) }

    // And KB cannot be unwrapped by a key other than the enrolled biometric key.
    val ticket = manager.verifyPassword(password)
    val foreignCipher = TestBiometricKeys("someone-elses-finger").decryptCipher(vault.fp)
    assertThrows(CryptoException::class.java) { manager.openSession(ticket, foreignCipher) }
  }

  @Test
  fun recoveryKeyAndPasswordRestoreTheMasterKey() {
    val setup = create()
    val original = unlock().masterKey
    val recovered = manager.recover(password, RecoveryKey.format(setup.recoveryKey))
    assertArrayEquals(original, recovered.masterKey)
  }

  @Test
  fun recoveryNeedsBothTheKeyAndThePassword() {
    val setup = create()
    assertThrows(CryptoException::class.java) { manager.recover("wrong".toCharArray(), RecoveryKey.format(setup.recoveryKey)) }
    assertThrows(CryptoException::class.java) {
      manager.recover(password, RecoveryKey.format(RecoveryKey.generate()))
    }
  }

  @Test
  fun rebindAfterRecoveryKeepsTheMasterKeyAndRotatesTheShare() {
    val setup = create()
    val original = unlock().masterKey
    val oldFpBlob = manager.load().fp

    // Fingerprints re-enrolled: the old Keystore key is gone for good.
    manager.resetBiometricKey()
    val recovered = manager.recover(password, RecoveryKey.format(setup.recoveryKey))
    manager.rebindFingerprint(recovered, keys.encryptCipher())

    assertFalse(oldFpBlob == manager.load().fp)
    assertArrayEquals(original, unlock().masterKey)
  }

  @Test
  fun changePasswordKeepsTheMasterKeyAndRecovery() {
    val setup = create()
    val original = unlock().masterKey
    manager.changePassword(unlock(), "new password".toCharArray())

    assertThrows(WrongPasswordException::class.java) { manager.verifyPassword(password) }
    assertArrayEquals(original, unlock("new password".toCharArray()).masterKey)
    // The recovery path must follow the password change as well.
    val recovered = manager.recover("new password".toCharArray(), RecoveryKey.format(setup.recoveryKey))
    assertArrayEquals(original, recovered.masterKey)
  }

  @Test
  fun recoveryKeyCanBeShownAgainAndVerifiedWithoutOpening() {
    val setup = create()
    assertArrayEquals(setup.recoveryKey, manager.revealRecoveryKey(unlock()))
    assertTrue(manager.verifyRecoveryKey(RecoveryKey.format(setup.recoveryKey)))
    assertFalse(manager.verifyRecoveryKey(RecoveryKey.format(RecoveryKey.generate())))
  }

  @Test
  fun wipeForgetsEverything() {
    create()
    manager.wipe()
    assertFalse(manager.exists())
    assertThrows(CryptoException::class.java) { manager.load() }
  }

  @Test
  fun vaultSurvivesARestart() {
    val setup = create()
    manager = newManager()
    assertArrayEquals(setup.masterKey, unlock().masterKey)
  }
}

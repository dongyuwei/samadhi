package io.github.dongyuwei.samadhi

import io.github.dongyuwei.samadhi.crypto.EncryptMeta
import io.github.dongyuwei.samadhi.crypto.FileCrypto
import io.github.dongyuwei.samadhi.gate.UnlockGate
import io.github.dongyuwei.samadhi.locks.LockManager
import io.github.dongyuwei.samadhi.locks.LockStore
import io.github.dongyuwei.samadhi.locks.LockStoreFile
import io.github.dongyuwei.samadhi.storage.SignedFile
import io.github.dongyuwei.samadhi.time.TrustedTime
import io.github.dongyuwei.samadhi.vault.VaultManager
import io.github.dongyuwei.samadhi.vault.VaultStore
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

class UnlockGateTest {
  private val start = 1_800_000_000_000L
  private val clock = FakeClock(start)
  private val password = "pw-123456".toCharArray()
  private val keys = TestBiometricKeys()
  private lateinit var dir: File
  private lateinit var time: TrustedTime
  private lateinit var lockManager: LockManager
  private lateinit var vault: VaultManager
  private lateinit var gate: UnlockGate

  @Before
  fun setUp() {
    dir = newTempDir("gate")
    time = TrustedTime(MemoryTimeStore(), clock)
    lockManager = LockManager(
      LockStore(SignedFile(File(dir, "locks.json"), TestMac(), LockStoreFile.serializer())),
      time,
    )
    vault = VaultManager(VaultStore(File(dir, "vault.json")), keys)
    vault.install(vault.bind(vault.prepareSetup(password), keys.encryptCipher()))
    gate = UnlockGate(vault, lockManager, time)
  }

  private fun open(password: String = String(this.password)): UnlockGate.PasswordResult =
    runBlocking { gate.submitPassword(password.toCharArray()) }

  @Test
  fun passwordThenFingerprintOpensASession() = runBlocking<Unit> {
    assertNull(gate.currentSession())
    assertEquals(UnlockGate.PasswordResult.Accepted, gate.submitPassword(password))
    assertNull(gate.currentSession()) // the password alone never opens anything

    val session = gate.completeUnlock(gate.newUnlockCipher()).getOrThrow()
    assertArrayEquals(session.masterKey, gate.currentSession()!!.masterKey)

    // The session key is the real master key: it decrypts vault files.
    val out = ByteArrayOutputStream()
    val setupKey = vault.revealRecoveryKey(session) // proves MK opens vault blobs
    assertTrue(setupKey.isNotEmpty())

    gate.endSession()
    assertNull(gate.currentSession())
  }

  @Test
  fun sessionKeyEncryptsAndDecrypts() {
    open()
    val session = gate.completeUnlock(gate.newUnlockCipher()).getOrThrow()
    val crypto = FileCrypto(session.masterKey)
    val out = ByteArrayOutputStream()
    crypto.encrypt(ByteArrayInputStream("data".toByteArray()), out, EncryptMeta("d.txt", 4, "l", 1, vault.load().vaultId))
    val plain = ByteArrayOutputStream()
    crypto.open(ByteArrayInputStream(out.toByteArray())).copyTo(plain)
    assertEquals("data", plain.toString("UTF-8"))
  }

  @Test
  fun wrongPasswordIsRejected() = runBlocking<Unit> {
    assertEquals(UnlockGate.PasswordResult.Rejected, gate.submitPassword("nope".toCharArray()))
    assertEquals(1, lockManager.flow.value.passwordFailures)
  }

  @Test
  fun repeatedMistakesBackOff() = runBlocking<Unit> {
    repeat(UnlockGate.FREE_ATTEMPTS) {
      assertEquals(UnlockGate.PasswordResult.Rejected, gate.submitPassword("nope".toCharArray()))
    }
    val throttled = gate.submitPassword(password) // even the right password has to wait
    assertEquals(UnlockGate.PasswordResult.Throttled(start + UnlockGate.BACKOFF_STEP_MS), throttled)

    clock.advance(UnlockGate.BACKOFF_STEP_MS)
    assertEquals(UnlockGate.PasswordResult.Accepted, gate.submitPassword(password))
    assertEquals(0, lockManager.flow.value.passwordFailures)
  }

  @Test
  fun backOffGrowsWithEveryFurtherMistake() = runBlocking<Unit> {
    repeat(UnlockGate.FREE_ATTEMPTS) {
      assertEquals(UnlockGate.PasswordResult.Rejected, gate.submitPassword("nope".toCharArray()))
    }
    // Mistake #5 blocks for 30 s; after that wait, #6 blocks for 60 s, then #7 for 90 s.
    var blockedFrom = start
    repeat(3) { index ->
      val retryAt = blockedFrom + (index + 1) * UnlockGate.BACKOFF_STEP_MS
      assertEquals(UnlockGate.PasswordResult.Throttled(retryAt), gate.submitPassword("nope".toCharArray()))
      clock.advance(retryAt - clock.wall)
      assertEquals(UnlockGate.PasswordResult.Rejected, gate.submitPassword("nope".toCharArray()))
      blockedFrom = retryAt
    }
  }

  @Test
  fun passwordOnlyCheckDoesNotOpenTheGate() = runBlocking<Unit> {
    assertEquals(UnlockGate.PasswordResult.Accepted, gate.verifyPasswordOnly(password))
    assertNull(gate.currentSession())
    assertNull(gate.ticket)
    assertTrue(gate.completeUnlock(gate.newUnlockCipher()).isFailure)
    assertNull(gate.currentSession())
  }

  @Test
  fun passwordStepExpiresWhileWaitingForTheFingerprint() = runBlocking<Unit> {
    assertEquals(UnlockGate.PasswordResult.Accepted, gate.submitPassword(password))
    clock.advance(5 * 60_000)
    assertNull(gate.ticket)
    assertTrue(gate.completeUnlock(gate.newUnlockCipher()).isFailure)
    assertNull(gate.currentSession())
  }

  @Test
  fun unavailableWithoutVaultOrWhenTampered() = runBlocking<Unit> {
    assertEquals(UnlockGate.PasswordResult.Accepted, gate.submitPassword(password))

    vault.wipe()
    assertEquals(UnlockGate.PasswordResult.Unavailable, gate.submitPassword(password))

    vault.install(vault.bind(vault.prepareSetup(password), keys.encryptCipher()))
    File(dir, "locks.json").writeText("garbage")
    lockManager.store.reload()
    assertEquals(UnlockGate.PasswordResult.Unavailable, gate.submitPassword(password))
  }

  @Test
  fun throttleStateIsPersistedWithTheLocks() {
    runBlocking { repeat(UnlockGate.FREE_ATTEMPTS) { gate.submitPassword("nope".toCharArray()) } }
    val reloaded = SignedFile(File(dir, "locks.json"), TestMac(), LockStoreFile.serializer()).load()
    assertEquals(UnlockGate.FREE_ATTEMPTS, reloaded.passwordFailures)
    assertTrue(reloaded.passwordBlockedUntil > start)
    assertEquals(reloaded.passwordFailures, lockManager.flow.value.passwordFailures)
  }
}

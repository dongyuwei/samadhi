package io.github.dongyuwei.samadhi.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.dongyuwei.samadhi.AppContainer
import io.github.dongyuwei.samadhi.SamadhiApp
import io.github.dongyuwei.samadhi.crypto.wipe
import io.github.dongyuwei.samadhi.folder.FolderProgress
import io.github.dongyuwei.samadhi.folder.JobOutcome
import io.github.dongyuwei.samadhi.locks.AppInfo
import io.github.dongyuwei.samadhi.locks.LockRecord
import io.github.dongyuwei.samadhi.locks.LockStoreFile
import io.github.dongyuwei.samadhi.locks.LockType
import io.github.dongyuwei.samadhi.service.FolderJobRunner
import io.github.dongyuwei.samadhi.shizuku.ShizukuState
import io.github.dongyuwei.samadhi.time.TrustedTime
import io.github.dongyuwei.samadhi.vault.RecoveryKey
import io.github.dongyuwei.samadhi.vault.SessionKeys
import io.github.dongyuwei.samadhi.vault.VaultFile
import io.github.dongyuwei.samadhi.vault.VaultManager
import javax.crypto.Cipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val GRANT_FLAGS = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
  android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION

/**
 * Everything the screens need, and nothing they do not. A thin facade over
 * [AppContainer]: operations stay on the classes that own them; this class
 * only adds lifecycle, a busy flag, and a clock that ticks while visible.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {
  val c: AppContainer = (application as SamadhiApp).container

  val locks: StateFlow<LockStoreFile> = c.lockManager.flow
  val shizuku: StateFlow<ShizukuState> = c.privileged.state
  val session: StateFlow<SessionKeys?> = c.gate.session
  val jobs: StateFlow<Map<String, FolderProgress>> = FolderJobRunner.active

  /** Set while a suspend operation runs, so screens can disable their buttons. */
  val busy = MutableStateFlow(false)

  /** Whether a vault exists on this device; flips after setup and after a reset. */
  val vaultReady = MutableStateFlow(c.vault.exists())

  /** For each active folder lock: how many files are still plaintext (plus staging leftovers). */
  val folderScans = MutableStateFlow<Map<String, Int>>(emptyMap())

  /**
   * Trusted time while a screen is looking at it. It does not tick every
   * second: nothing on screen changes that often. It wakes on the next full
   * minute (countdowns count minutes) and at the moment the next lock
   * expires, so "Expired" appears right on time and nothing else redraws.
   */
  val ticking: StateFlow<Long> =
    flow {
      while (true) {
        val now = c.time.now()
        emit(now)
        val nextMinute = (now / 60_000 + 1) * 60_000
        val nextExpiry = c.lockManager.locks().filter { it.lockedUntil > now }.minOfOrNull { it.lockedUntil }
        delay(listOfNotNull(nextMinute, nextExpiry).min() - now + 50)
      }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), c.time.now())

  init {
    // Whenever Shizuku becomes usable (started, allowed, back after a
    // restart), line the app locks up with it again.
    viewModelScope.launch {
      c.privileged.state
        .map { it == ShizukuState.READY }
        .distinctUntilChanged()
        .filter { it }
        .collect { reconcileSoon() }
    }
  }

  private var lastReconcile = 0L
  private var lastNetworkTime = 0L

  fun now(): Long = ticking.value
  fun time(): TrustedTime = c.time
  fun vault(): VaultManager = c.vault
  fun gate() = c.gate
  fun vaultExists(): Boolean = c.vault.exists()
  fun tampered(): Boolean = c.lockManager.tampered

  // ---- setup ---------------------------------------------------------------------

  suspend fun prepareSetup(password: String): Result<VaultManager.Setup> = busy { c.vault.prepareSetup(password.toCharArray()) }

  /** Cipher for the BiometricPrompt that authorises sealing the fingerprint share. */
  fun newBindCipher(): Cipher = c.biometricKeys.encryptCipher()

  fun needsFingerprint(): Boolean = c.vault.needsPrompt

  suspend fun bindVault(setup: VaultManager.Setup, cipher: Cipher): Result<VaultFile> = busy {
    try {
      c.vault.bind(setup, cipher)
    } finally {
      // Whatever happened, the plaintext shares in the pending setup are no longer needed.
      setup.shareA.wipe()
      setup.shareB.wipe()
      setup.masterKey.wipe()
      setup.recoveryKey.wipe()
    }
  }

  /** The user has written the recovery key down: now, and only now, the vault becomes real. */
  suspend fun installVault(file: VaultFile): Result<Unit> = busy {
    c.vault.install(file)
    vaultReady.value = true
  }

  // ---- gate ----------------------------------------------------------------------

  suspend fun submitPassword(password: String) = c.gate.submitPassword(password.toCharArray())
  suspend fun verifyPasswordOnly(password: String) = c.gate.verifyPasswordOnly(password.toCharArray())
  fun newUnlockCipher(): Cipher = c.gate.newUnlockCipher()
  fun completeUnlock(cipher: Cipher): Result<SessionKeys> = c.gate.completeUnlock(cipher)
  fun endSession() = c.gate.endSession()

  /**
   * A session still open from earlier in this same foreground stint. Privileged
   * operations reuse it instead of asking for password and fingerprint again;
   * it dies the moment the app leaves the screen, so nothing is remembered
   * between stints.
   */
  fun liveSession(): SessionKeys? = c.gate.currentSession()

  // ---- app locks -------------------------------------------------------------------

  /** Blocking and slow; call from Dispatchers.IO. */
  fun loadApps(): List<AppInfo> = c.appCatalog.launchableApps()

  suspend fun lockApps(apps: List<AppInfo>, lockedUntil: Long): Result<List<LockRecord>> = busy {
    c.appLocker.lock(apps, lockedUntil).getOrThrow()
  }

  suspend fun reconcileAppLocks(): Result<List<String>> = busy { c.appLocker.reconcile().getOrThrow() }

  // ---- network lock ------------------------------------------------------------------

  suspend fun lockNetwork(lockedUntil: Long): Result<LockRecord> = busy {
    // Recording the lock tells the watchdog (see AppContainer).
    c.networkLocker.lock(lockedUntil).getOrThrow()
  }

  // ---- folder locks --------------------------------------------------------------------

  suspend fun scanFolder(treeUri: Uri) = withContext(Dispatchers.IO) { c.folderCoordinator.scan(treeUri) }

  fun persistFolderGrant(treeUri: Uri) {
    getApplication<Application>().contentResolver.takePersistableUriPermission(treeUri, GRANT_FLAGS)
  }

  fun releaseFolderGrant(treeUri: Uri) {
    getApplication<Application>().contentResolver.releasePersistableUriPermission(treeUri, GRANT_FLAGS)
  }

  suspend fun createFolderLock(treeUri: Uri, lockedUntil: Long): Result<LockRecord> = busy {
    c.folderCoordinator.createLock(treeUri, lockedUntil).getOrThrow()
  }

  /** The job keeps its own copy of the key, so the session may end while it runs. */
  fun startEncrypt(lock: LockRecord, keys: SessionKeys) = startFolderJob(lock, keys, decrypting = false) { key, report ->
    c.folderCoordinator.encryptNewFiles(lock, key, report)
  }

  fun startDecrypt(lock: LockRecord, keys: SessionKeys) = startFolderJob(lock, keys, decrypting = true) { key, report ->
    val outcome = c.folderCoordinator.decryptAll(lock, key, report)
    // A fully restored folder is no longer ours to touch: hand the grant back too.
    if (outcome.clean) lock.treeUri?.let { releaseFolderGrant(Uri.parse(it)) }
    outcome
  }

  private fun startFolderJob(
    lock: LockRecord,
    keys: SessionKeys,
    decrypting: Boolean,
    work: suspend (ByteArray, (FolderProgress) -> Unit) -> JobOutcome,
  ) {
    val masterKey = keys.masterKey.copyOf()
    FolderJobRunner.start(getApplication(), lock.id, decrypting) { report ->
      try {
        work(masterKey, report)
      } finally {
        masterKey.wipe()
      }
    }
  }

  /** Refreshes the "files still plaintext" count of every active folder lock. */
  fun rescanFolders() {
    viewModelScope.launch(Dispatchers.IO) {
      folderScans.value = c.lockManager.active(LockType.FOLDER).mapNotNull { lock ->
        c.folderCoordinator.scan(lock).getOrNull()?.let { lock.id to (it.plainFiles + it.leftovers) }
      }.toMap()
    }
  }

  // ---- shared -------------------------------------------------------------------------------

  /** Before the deadline nothing can be unlocked; throws [io.github.dongyuwei.samadhi.locks.StillLockedException]. */
  fun assertUnlockable(lock: LockRecord) = c.lockManager.assertUnlockable(lock)

  suspend fun unlockRecord(lock: LockRecord): Result<Unit> = busy {
    when (lock.type) {
      LockType.APP -> c.appLocker.unlock(lock).getOrThrow()
      LockType.NETWORK -> c.networkLocker.unlock(lock).getOrThrow()
      LockType.FOLDER -> error("A folder lock is lifted by decrypting it")
    }
  }

  suspend fun extend(lock: LockRecord, newLockedUntil: Long): Result<Unit> = busy {
    withContext(Dispatchers.IO) { c.lockManager.extend(lock.id, newLockedUntil) }
  }

  /** Cheap: asks Shizuku whether it is usable right now; the state flow tells the screens. */
  fun refreshShizuku() = c.privileged.refresh()

  /**
   * The app is back in the foreground: line the world up with the lock
   * records and, once in a while, check the true time (design.md §7.3, §9.2).
   * Rate-limited, because this also runs when the user only switched apps.
   */
  fun onForeground() {
    refreshShizuku()
    val now = c.time.now()
    if (now - lastReconcile >= RECHECK_EVERY_MS) reconcileSoon()
    if (now - lastNetworkTime >= RECHECK_EVERY_MS) {
      lastNetworkTime = now
      viewModelScope.launch { checkNetworkTime() }
    }
    rescanFolders()
  }

  private fun reconcileSoon() {
    lastReconcile = c.time.now()
    viewModelScope.launch { reconcileAppLocks() }
  }

  /** Only while a lock is running, and it can only ever make a lock last longer. */
  private suspend fun checkNetworkTime() {
    if (c.lockManager.locks().none { it.lockedUntil > c.time.now() }) return
    c.networkTime.fetch()?.let { c.time.applyNetworkSample(it.earliest) }
  }

  fun requestShizukuPermission(code: Int) = c.privileged.requestPermission(code)

  // ---- settings --------------------------------------------------------------------------------

  suspend fun changePassword(keys: SessionKeys, newPassword: String): Result<Unit> = busy {
    withContext(Dispatchers.IO) { c.vault.changePassword(keys, newPassword.toCharArray()) }
  }

  /** Formatted recovery key; needs an open session. */
  suspend fun revealRecoveryKey(keys: SessionKeys): Result<String> = busy {
    val key = withContext(Dispatchers.IO) { c.vault.revealRecoveryKey(keys) }
    try {
      RecoveryKey.format(key)
    } finally {
      key.wipe()
    }
  }

  /** Recovery key + password, for when the fingerprint key was invalidated. */
  suspend fun recover(password: String, recoveryKey: String): Result<SessionKeys> = busy {
    withContext(Dispatchers.IO) { c.vault.recover(password.toCharArray(), recoveryKey) }
  }

  /** Drops the stale Keystore key so a fresh fingerprint share can be bound to a new one. */
  suspend fun resetBiometricKey(): Result<Unit> = busy { withContext(Dispatchers.IO) { c.vault.resetBiometricKey() } }

  suspend fun rebindFingerprint(keys: SessionKeys, cipher: Cipher): Result<Unit> = busy {
    c.vault.rebindFingerprint(keys, cipher)
  }

  /** Forgets the vault, every lock, the time anchors and the integrity key. Encrypted files stay as they are. */
  suspend fun resetVault(recoveryKey: String): Result<Unit> = busy {
    withContext(Dispatchers.IO) {
      require(c.vault.verifyRecoveryKey(recoveryKey)) { "The recovery key does not match" }
      // Lift what we can first, so no app stays suspended and the network comes back.
      for (lock in c.lockManager.locks()) {
        runCatching {
          when (lock.type) {
            LockType.APP -> c.appLocker.unlock(lock).getOrThrow()
            LockType.NETWORK -> c.networkLocker.unlock(lock).getOrThrow()
            LockType.FOLDER -> Unit
          }
        }
      }
      c.wipeAllState()
      vaultReady.value = c.vault.exists()
    }
  }

  // ---- housekeeping ---------------------------------------------------------------------------------

  /** Runs [block] with [busy] set and turns anything thrown into a failed Result. */
  private companion object {
    const val RECHECK_EVERY_MS = 60_000L
  }

  private suspend fun <T> busy(block: suspend () -> T): Result<T> {
    busy.value = true
    try {
      return Result.success(block())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      return Result.failure(e)
    } finally {
      busy.value = false
    }
  }
}

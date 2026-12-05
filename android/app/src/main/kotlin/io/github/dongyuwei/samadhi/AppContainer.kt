package io.github.dongyuwei.samadhi

import android.app.Application
import android.content.Context
import io.github.dongyuwei.samadhi.debug.DebugSupport
import io.github.dongyuwei.samadhi.folder.FolderCoordinator
import io.github.dongyuwei.samadhi.gate.UnlockGate
import io.github.dongyuwei.samadhi.locks.AppCatalog
import io.github.dongyuwei.samadhi.locks.AppLocker
import io.github.dongyuwei.samadhi.locks.LockManager
import io.github.dongyuwei.samadhi.locks.LockRecord
import io.github.dongyuwei.samadhi.locks.LockStore
import io.github.dongyuwei.samadhi.locks.LockStoreFile
import io.github.dongyuwei.samadhi.locks.LockType
import io.github.dongyuwei.samadhi.locks.NetworkLocker
import io.github.dongyuwei.samadhi.service.WatchdogService
import io.github.dongyuwei.samadhi.shizuku.PrivilegedClient
import io.github.dongyuwei.samadhi.storage.KeystoreIntegrityMac
import io.github.dongyuwei.samadhi.storage.SignedFile
import io.github.dongyuwei.samadhi.time.FileTimeStateStore
import io.github.dongyuwei.samadhi.time.NetworkTime
import io.github.dongyuwei.samadhi.time.SystemClockSource
import io.github.dongyuwei.samadhi.time.TimeState
import io.github.dongyuwei.samadhi.time.TrustedTime
import io.github.dongyuwei.samadhi.vault.BiometricKeyProvider
import io.github.dongyuwei.samadhi.vault.KeystoreBiometricKeys
import io.github.dongyuwei.samadhi.vault.VaultManager
import io.github.dongyuwei.samadhi.vault.VaultStore
import java.io.File

/**
 * Manual dependency container, built in every process (the UI process and the
 * lean `:guard` process alike). It deliberately holds no UI classes, so the
 * watchdog process never pays for Compose.
 */
class AppContainer(val appContext: Context) {
  private val filesDir: File get() = appContext.filesDir

  val prefs = Prefs(appContext)

  /** One HMAC key authenticates every signed file. */
  val integrityMac = KeystoreIntegrityMac()

  /** Everything signed lives under one key. */
  private val timeStateStore = FileTimeStateStore(
    SignedFile(File(filesDir, "time.json"), integrityMac, TimeState.serializer())
  )
  private val lockFile = SignedFile(File(filesDir, "locks.json"), integrityMac, LockStoreFile.serializer())

  val time: TrustedTime = TrustedTime(timeStateStore, SystemClockSource(appContext))

  val lockStore = LockStore(lockFile)
  val lockManager = LockManager(lockStore, time)

  val biometricKeys: BiometricKeyProvider =
    if (prefs.passwordTestMode) {
      checkNotNull(DebugSupport.softwareBiometricKeys()) { "Test mode is only available in debug builds" }
    } else {
      KeystoreBiometricKeys()
    }

  val vault = VaultManager(VaultStore(File(filesDir, "vault.json")), biometricKeys)

  val gate = UnlockGate(vault, lockManager, time)

  val networkTime = NetworkTime()

  val privileged = PrivilegedClient(appContext)
  val appCatalog = AppCatalog(appContext)
  val appLocker = AppLocker(privileged, lockManager, time)
  val networkLocker = NetworkLocker(appContext, privileged, lockManager, time)
  val folderCoordinator = FolderCoordinator(appContext, lockManager, vault, time)

  private var lastLocks: List<LockRecord> = lockStore.current().locks

  init {
    // The main process is the only one that writes the lock records; the
    // watchdog is another process and hears about changes this way (design.md §8.2).
    if (isMainProcess()) {
      // Start it when a network lock appears; when one goes away, the same call
      // makes a running watchdog re-read the records and stop itself.
      lockStore.onLocksChanged = { locks ->
        val had = lastLocks.any { it.type == LockType.NETWORK }
        val has = locks.any { it.type == LockType.NETWORK }
        if (has || had) WatchdogService.start(appContext)
        lastLocks = locks
      }
    }
  }

  private fun isMainProcess(): Boolean = Application.getProcessName() == appContext.packageName

  /**
   * Factory reset of everything on this device: the vault, every lock, the
   * time anchors and the integrity key. Encrypted files stay encrypted. The
   * caller has verified the recovery key and released what it could.
   */
  fun wipeAllState() {
    vault.wipe()
    lockStore.wipe()
    timeStateStore.wipe()
    integrityMac.delete()
  }
}

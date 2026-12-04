package io.github.dongyuwei.samadhi

import android.content.Context
import io.github.dongyuwei.samadhi.debug.DebugSupport
import io.github.dongyuwei.samadhi.folder.FolderCoordinator
import io.github.dongyuwei.samadhi.gate.UnlockGate
import io.github.dongyuwei.samadhi.locks.AppCatalog
import io.github.dongyuwei.samadhi.locks.AppLocker
import io.github.dongyuwei.samadhi.locks.LockManager
import io.github.dongyuwei.samadhi.locks.LockStore
import io.github.dongyuwei.samadhi.locks.LockStoreFile
import io.github.dongyuwei.samadhi.locks.NetworkLocker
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

  val time: TrustedTime = TrustedTime(
    FileTimeStateStore(SignedFile(File(filesDir, "time.json"), integrityMac, TimeState.serializer())),
    SystemClockSource(appContext),
  )

  val lockStore = LockStore(
    SignedFile(File(filesDir, "locks.json"), integrityMac, LockStoreFile.serializer())
  )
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
}

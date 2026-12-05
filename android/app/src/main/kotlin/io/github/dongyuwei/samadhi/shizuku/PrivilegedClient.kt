package io.github.dongyuwei.samadhi.shizuku

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import io.github.dongyuwei.samadhi.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider

/** Why privileged operations are unavailable right now. */
enum class ShizukuState { NOT_INSTALLED, NOT_RUNNING, NO_PERMISSION, READY }

class PrivilegedException(message: String) : Exception(message)

/**
 * The app-side handle on [PrivilegedService] (design.md §7.2).
 *
 * Shizuku hands out a binder to a process running as the shell user. The
 * binder is bound lazily and rebound whenever Shizuku reports a new one, so
 * [state] is the one thing the UI and the watchdog need to observe.
 */
class PrivilegedClient(private val context: Context) {
  private val stateFlow = MutableStateFlow(ShizukuState.NOT_INSTALLED)
  val state: StateFlow<ShizukuState> get() = stateFlow

  private var service: IPrivileged? = null
  private var binding = false

  private val args = Shizuku.UserServiceArgs(ComponentName(BuildConfig.APPLICATION_ID, PrivilegedService::class.java.name))
    .daemon(true)
    .processNameSuffix("privileged")
    .tag("privileged")
    .version(VERSION)

  private val connection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
      service = IPrivileged.Stub.asInterface(binder)
      binding = false
      refreshState()
    }

    override fun onServiceDisconnected(name: ComponentName) {
      service = null
      refreshState()
    }
  }

  private val binderReceived = Shizuku.OnBinderReceivedListener { onBinder(true) }
  private val binderDead = Shizuku.OnBinderDeadListener { onBinder(false) }

  /** Must be called once from Application.onCreate, on the main thread. */
  fun start() {
    Shizuku.addBinderReceivedListenerSticky(binderReceived)
    Shizuku.addBinderDeadListener(binderDead)
    Shizuku.addRequestPermissionResultListener { _, _ -> bindIfNeeded(); refreshState() }
    refreshState()
  }

  /** Ask Shizuku to show its permission dialog; the result arrives via the listener above. */
  fun requestPermission(requestCode: Int) {
    if (Shizuku.isPreV11()) return
    try {
      Shizuku.requestPermission(requestCode)
    } catch (e: IllegalStateException) {
      // The binder is still being handed over; the next refresh offers the button again.
    }
  }

  private fun onBinder(alive: Boolean) {
    if (alive) bindIfNeeded() else service = null
    refreshState()
  }

  private fun bindIfNeeded() {
    if (service != null || binding || !Shizuku.pingBinder()) return
    if (!permissionGranted()) return
    binding = true
    try {
      Shizuku.bindUserService(args, connection)
    } catch (e: Exception) {
      binding = false
    }
  }

  /** Re-evaluates availability; call after returning to the foreground. */
  fun refresh() {
    if (Shizuku.pingBinder()) bindIfNeeded()
    refreshState()
  }

  private fun refreshState() {
    val next = when {
      !isManagerInstalled() -> ShizukuState.NOT_INSTALLED
      !Shizuku.pingBinder() -> ShizukuState.NOT_RUNNING
      !permissionGranted() -> ShizukuState.NO_PERMISSION
      else -> ShizukuState.READY
    }
    stateFlow.value = next
  }

  /**
   * Whether Shizuku lets this app use it. Its API throws while the binder is
   * still being handed over on another thread (Shizuku.pingBinder is already
   * true then, and this runs during Application.onCreate), which is "not yet".
   */
  private fun permissionGranted(): Boolean = try {
    Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
  } catch (e: IllegalStateException) {
    false
  }

  /** The Shizuku manager app, by its published package name. */
  private fun isManagerInstalled(): Boolean = try {
    context.packageManager.getPackageInfo(ShizukuProvider.MANAGER_APPLICATION_ID, 0)
    true
  } catch (e: android.content.pm.PackageManager.NameNotFoundException) {
    false
  }

  /**
   * Runs [block] with the service, waiting briefly for a bind if Shizuku just
   * came back. Fails with [PrivilegedException] when unavailable.
   */
  suspend fun <T> withService(timeoutMs: Long = 5_000, block: (IPrivileged) -> T): T = withContext(Dispatchers.IO) {
    val target = awaitService(timeoutMs)
    try {
      block(target)
    } catch (e: android.os.DeadObjectException) {
      service = null
      refreshState()
      throw PrivilegedException("Shizuku service went away")
    }
  }

  /** Waits for the binder, or fails fast with the reason it cannot be had. */
  private suspend fun awaitService(timeoutMs: Long): IPrivileged {
    refreshState()
    service?.let { return it }
    if (stateFlow.value != ShizukuState.READY) throw unavailable(stateFlow.value)
    return withTimeoutOrNull(timeoutMs) {
      while (service == null) delay(50)
      service
    } ?: throw PrivilegedException("Shizuku service did not connect")
  }

  private fun unavailable(state: ShizukuState) = PrivilegedException(
    when (state) {
      ShizukuState.NOT_INSTALLED -> "Shizuku is not installed"
      ShizukuState.NOT_RUNNING -> "Shizuku is not running"
      ShizukuState.NO_PERMISSION -> "Shizuku permission was not granted"
      ShizukuState.READY -> "Shizuku is unavailable"
    },
  )

  companion object {
    /** Bump to force Shizuku to restart the user service after a code change. */
    const val VERSION = 1
  }
}

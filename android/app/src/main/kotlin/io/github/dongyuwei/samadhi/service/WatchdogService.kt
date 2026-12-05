package io.github.dongyuwei.samadhi.service

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import androidx.core.app.NotificationCompat
import io.github.dongyuwei.samadhi.AppContainer
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.SamadhiApp
import io.github.dongyuwei.samadhi.shizuku.ShizukuState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The network watchdog (design.md §8.2). It lives in the lean `:guard`
 * process, which never loads Compose, and it does nothing at all until the
 * system calls it:
 *
 * - a `ContentObserver` on the two switches, and
 * - the default-network callback, for the case where a radio comes back on.
 *
 * There are no timers and no wake locks, so an untouched phone costs zero
 * wakeups. When one of those events fires and a network lock exists, both
 * switches are turned off again. The service stops itself as soon as the last
 * network lock is gone.
 */
class WatchdogService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val handler = Handler(Looper.getMainLooper())
  private lateinit var container: AppContainer
  private lateinit var connectivity: ConnectivityManager
  private var observing = false

  /** Switches bounce for a moment while they change; one delayed reaction covers the whole burst. */
  private val react = Runnable { enforce() }

  private val observer = object : ContentObserver(handler) {
    override fun onChange(selfChange: Boolean) = poke()
  }

  private val networkCallback = object : ConnectivityManager.NetworkCallback() {
    override fun onAvailable(network: Network) = poke()

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
      if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) poke()
    }
  }

  override fun onCreate() {
    super.onCreate()
    container = (application as SamadhiApp).container
    Channels.ensure(this)
    startAsForeground(
      NOTIFICATION_ID,
      NotificationCompat.Builder(this, Channels.GUARD)
        .setSmallIcon(R.drawable.ic_notification)
        .setContentTitle(getString(R.string.guard_notification_title))
        .setContentText(getString(R.string.guard_notification_text))
        .setOngoing(true)
        .setSilent(true)
        .setContentIntent(openAppIntent())
        .build(),
      ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
    )

    contentResolver.registerContentObserver(Settings.Global.getUriFor(Settings.Global.WIFI_ON), false, observer)
    contentResolver.registerContentObserver(Settings.Global.getUriFor("mobile_data"), false, observer)
    connectivity = getSystemService(ConnectivityManager::class.java)
    connectivity.registerDefaultNetworkCallback(networkCallback)
    observing = true

    // Shizuku coming back (it does not survive a reboot) is the moment to enforce again.
    scope.launch {
      container.privileged.state.collect { state -> if (state == ShizukuState.READY) enforce() }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    // The main process starts the service again whenever the locks change, so
    // this is also how the watchdog hears that the network lock is gone.
    enforce()
    return START_STICKY
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    if (observing) {
      contentResolver.unregisterContentObserver(observer)
      connectivity.unregisterNetworkCallback(networkCallback)
    }
    handler.removeCallbacks(react)
    scope.cancel()
    super.onDestroy()
  }

  private fun poke() {
    handler.removeCallbacks(react)
    handler.postDelayed(react, DEBOUNCE_MS)
  }

  /**
   * Applies the network lock if there still is one, and stops otherwise.
   *
   * This process keeps no live copy of the lock records: the main process
   * writes them, and a snapshot taken at start-up would never learn that the
   * lock was unlocked. So every wake-up re-reads the signed file first. That
   * is one small read per system event, and nothing at all while idle.
   */
  private fun enforce() {
    scope.launch {
      container.lockManager.store.reload()
      if (container.networkLocker.currentLock() == null) {
        stopSelf()
        return@launch
      }
      container.networkLocker.enforceOff()
    }
  }

  companion object {
    /**
     * Starts the watchdog, or tells a running one to look at the lock records
     * again: it enforces them, and stops itself when no network lock is left.
     * The main process calls this whenever the lock records change.
     */
    fun start(context: Context) {
      context.startForegroundService(Intent(context, WatchdogService::class.java))
    }

    private const val NOTIFICATION_ID = 100
    private const val DEBOUNCE_MS = 400L
  }
}

/**
 * Runs in the `:guard` process. After a reboot or an app update nothing else
 * is alive, so this is what brings the watchdog back, and only when a network
 * lock actually exists.
 */
class BootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
    val container = (context.applicationContext as SamadhiApp).container
    // This process may have been started earlier for something else, so do not
    // trust its copy of the lock records.
    container.lockManager.store.reload()
    if (container.networkLocker.currentLock() != null) WatchdogService.start(context)
  }
}

package io.github.dongyuwei.samadhi.locks

import android.content.Context
import android.telephony.TelephonyManager
import android.provider.Settings
import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.shizuku.IPrivileged
import io.github.dongyuwei.samadhi.shizuku.PrivilegedClient
import io.github.dongyuwei.samadhi.shizuku.PrivilegedService
import io.github.dongyuwei.samadhi.time.TrustedTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Both switches as the device reports them right now. */
data class NetworkState(val wifiOn: Boolean, val dataOn: Boolean)

/**
 * The network lock (design.md §8): switches Wi-Fi and mobile data off through
 * Shizuku and remembers what they were, so a later unlock can put them back.
 * Staying off is the watchdog's job; this class only performs transitions.
 */
class NetworkLocker(
  context: Context,
  private val privileged: PrivilegedClient,
  private val lockManager: LockManager,
  private val time: TrustedTime,
) {
  private val resolver = context.contentResolver
  private val telephony = context.getSystemService(TelephonyManager::class.java)

  /** No privilege needed: this is what the quick-settings tiles read too. */
  fun currentState(): NetworkState = NetworkState(
    wifiOn = Settings.Global.getInt(resolver, Settings.Global.WIFI_ON, 0) == 1,
    dataOn = runCatching { telephony.isDataEnabled }
      .getOrElse { Settings.Global.getInt(resolver, "mobile_data", 0) == 1 },
  )

  /** The network lock, if one exists. There is at most one. */
  fun currentLock(): LockRecord? = lockManager.locks().firstOrNull { it.type == LockType.NETWORK }

  /**
   * Switches everything off and records the lock. If either switch refuses to
   * go off, the previous state is restored and nothing is recorded.
   */
  suspend fun lock(lockedUntil: Long): Result<LockRecord> = guarded {
    val now = time.now()
    require(lockedUntil > now) { "The lock must end in the future" }
    require(currentLock() == null) { "A network lock already exists" }

    val before = currentState()
    val wakeupWas = privileged.withService { service ->
      val wakeup = service.getGlobalSetting(WIFI_WAKEUP)
      ensureOk(wakeup, "read $WIFI_WAKEUP")
      ensureOk(service.setWifiEnabled(false), "turn off Wi-Fi")
      ensureOk(service.setMobileDataEnabled(false), "turn off mobile data")
      // Android 12+ can switch Wi-Fi back on by itself near saved networks.
      ensureOk(service.putGlobalSetting(WIFI_WAKEUP, "0"), "disable Wi-Fi wakeup")
      wakeup.getString("value")
    }

    delay(SETTLE_MS)
    val after = currentState()
    if (after.wifiOn || after.dataOn) {
      privileged.withService { service -> restore(service, before, wakeupWas) }
      error("The device refused to switch off Wi-Fi or mobile data")
    }

    val record = LockRecord(
      id = Crypto.randomHex(8),
      type = LockType.NETWORK,
      createdAt = now,
      lockedUntil = lockedUntil,
      displayName = "network",
      wifiWasOn = before.wifiOn,
      dataWasOn = before.dataOn,
      wifiWakeupWas = wakeupWas,
    )
    lockManager.mutate { it.copy(locks = it.locks + record) }
    record
  }

  /** Puts the switches back the way they were and removes the record. */
  suspend fun unlock(lock: LockRecord): Result<Unit> = guarded {
    require(lock.type == LockType.NETWORK) { "Not a network lock" }
    privileged.withService { service ->
      restore(
        service,
        NetworkState(lock.wifiWasOn == true, lock.dataWasOn == true),
        lock.wifiWakeupWas,
      )
    }
    lockManager.remove(lock.id)
  }

  /**
   * The watchdog's hammer: if a network lock exists, both switches go off
   * again. A no-op without a lock, so it is safe to call on every event.
   */
  suspend fun enforceOff(): Result<Unit> = guarded {
    if (currentLock() == null) return@guarded Unit
    privileged.withService { service ->
      ensureOk(service.setWifiEnabled(false), "turn off Wi-Fi")
      ensureOk(service.setMobileDataEnabled(false), "turn off mobile data")
      ensureOk(service.putGlobalSetting(WIFI_WAKEUP, "0"), "disable Wi-Fi wakeup")
    }
  }

  private fun restore(service: IPrivileged, state: NetworkState, wakeupWas: String?) {
    // Order matters: undo the forced setting first, then bring the radios back.
    ensureOk(service.putGlobalSetting(WIFI_WAKEUP, wakeupWas ?: "null"), "restore $WIFI_WAKEUP")
    ensureOk(service.setWifiEnabled(state.wifiOn), "restore Wi-Fi")
    ensureOk(service.setMobileDataEnabled(state.dataOn), "restore mobile data")
  }

  private fun ensureOk(reply: android.os.Bundle, what: String) {
    if (!reply.getBoolean(PrivilegedService.KEY_OK)) {
      throw IllegalStateException(reply.getString("error") ?: "$what failed")
    }
  }

  private suspend fun <T> guarded(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
      Result.success(block())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

  companion object {
    /** Global setting behind "Turn on Wi-Fi automatically". */
    const val WIFI_WAKEUP = "wifi_wakeup"
    private const val SETTLE_MS = 800L
  }
}

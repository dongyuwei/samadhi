package io.github.dongyuwei.samadhi.time

import android.os.SystemClock
import android.provider.Settings
import io.github.dongyuwei.samadhi.storage.SignedFile
import io.github.dongyuwei.samadhi.storage.TamperedException
import kotlinx.serialization.Serializable

interface ClockSource {
  /** Wall-clock time, which the user can change. */
  fun wall(): Long

  /** Milliseconds since boot, including deep sleep. Resets on reboot. */
  fun elapsed(): Long

  /** Boot counter, or null when the device does not expose one. */
  fun bootCount(): Int?
}

class SystemClockSource(private val context: android.content.Context) : ClockSource {
  override fun wall(): Long = System.currentTimeMillis()

  override fun elapsed(): Long = SystemClock.elapsedRealtime()

  override fun bootCount(): Int? = try {
    Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT)
  } catch (e: Exception) {
    null
  }
}

/**
 * Persisted anchors. `anchorRealtime`/`anchorElapsed` pin the effective time
 * to the monotonic clock for one boot; `lastEffective` is the latest time we
 * ever reported, so a reboot can never move time backwards.
 */
@Serializable
data class TimeState(
  val bootCount: Int?,
  val anchorRealtime: Long,
  val anchorElapsed: Long,
  val lastEffective: Long,
  /** Latest true time proven by a network sample; a lower bound after reboots. */
  val networkFloor: Long = 0,
  /** How often the wall clock was caught disagreeing with the monotonic clock. */
  val tamperEvents: Int = 0,
)

interface TimeStateStore {
  fun load(): TimeState?
  fun save(state: TimeState)
}

/**
 * Trusted time (design.md §9.2).
 *
 * Within one boot the effective time follows `elapsedRealtime` exclusively, so
 * changing the system clock has no effect at all. On reboot the monotonic
 * clock resets and the effective time is re-anchored to the wall clock, but
 * never earlier than the last time already reported or a network time sample.
 */
class TrustedTime(
  private val store: TimeStateStore,
  private val clock: ClockSource,
) {
  private val lock = Any()
  private var state: TimeState? = null
  private var tampered = false

  /** True once the persisted anchors failed verification; unlocks must be refused then. */
  fun isTampered(): Boolean = synchronized(lock) {
    ensureState()
    return tampered
  }

  /** Effective now, in epoch milliseconds. */
  fun now(): Long = synchronized(lock) {
    val current = ensureState()
    val now = current.anchorRealtime + (clock.elapsed() - current.anchorElapsed)
    // Never report a time earlier than one already handed out.
    val effective = maxOf(now, current.lastEffective)
    if (effective - current.lastEffective >= PERSIST_INTERVAL_MS) {
      val updated = current.copy(lastEffective = effective)
      state = updated
      store.save(updated)
    }
    effective
  }

  fun wallClock(): Long = clock.wall()

  /** True when the system clock roughly agrees with the trusted time. */
  fun isWallClockTrusted(): Boolean = synchronized(lock) {
    val drift = clock.wall() - now()
    return drift in -TOLERANCE_MS..TOLERANCE_MS
  }

  /**
   * Call from ACTION_TIME_CHANGED. The effective time is unaffected; this only
   * counts the event. Returns true if the new wall clock disagrees with us.
   */
  fun onWallClockChanged(): Boolean = synchronized(lock) {
    val current = ensureState()
    val drift = clock.wall() - now()
    if (drift !in -TOLERANCE_MS..TOLERANCE_MS) {
      val updated = current.copy(tamperEvents = current.tamperEvents + 1)
      state = updated
      store.save(updated)
      return true
    }
    false
  }

  /**
   * Feeds a time observed on the network. If the device is running ahead of
   * the true time (the clock was moved forward and then rebooted), the
   * effective time is pulled back. Returns true when that happened.
   */
  fun applyNetworkSample(serverTime: Long): Boolean = synchronized(lock) {
    val current = ensureState()
    val floor = maxOf(current.networkFloor, minOf(serverTime, current.lastEffective))
    if (serverTime + TOLERANCE_MS < now()) {
      val shift = now() - serverTime
      state = current.copy(
        anchorRealtime = current.anchorRealtime - shift,
        lastEffective = minOf(current.lastEffective, serverTime),
        networkFloor = floor,
      )
      store.save(state!!)
      return true
    }
    if (floor != current.networkFloor) {
      state = current.copy(networkFloor = floor)
      store.save(state!!)
    }
    false
  }

  fun tamperEvents(): Int = synchronized(lock) { ensureState().tamperEvents }

  private fun ensureState(): TimeState {
    val cached = state
    val elapsed = clock.elapsed()
    // elapsedRealtime only ever goes backwards after a reboot. In production that
    // also means a fresh process, but re-anchoring here keeps the rule total.
    if (cached != null && elapsed >= cached.anchorElapsed) return cached
    state = null

    val persisted = try {
      store.load()
    } catch (e: TamperedException) {
      tampered = true
      null
    }
    val boot = clock.bootCount()
    val anchored = if (persisted == null || rebooted(persisted, boot, elapsed)) {
      // A new boot: elapsedRealtime restarted, so trust the wall clock once,
      // clamped from below by everything we already know for sure.
      val floor = maxOf(persisted?.lastEffective ?: Long.MIN_VALUE, persisted?.networkFloor ?: Long.MIN_VALUE)
      val anchor = maxOf(clock.wall(), floor)
      TimeState(
        bootCount = boot,
        anchorRealtime = anchor,
        anchorElapsed = elapsed,
        lastEffective = anchor,
        networkFloor = persisted?.networkFloor ?: 0,
        tamperEvents = persisted?.tamperEvents ?: 0,
      )
    } else {
      persisted
    }
    state = anchored
    store.save(anchored)
    return anchored
  }

  private fun rebooted(previous: TimeState, boot: Int?, elapsed: Long): Boolean =
    if (boot != null && previous.bootCount != null) {
      boot != previous.bootCount
    } else {
      // Without a boot counter, a monotonic clock that went backwards means a reboot.
      elapsed < previous.anchorElapsed
    }

  companion object {
    /** Differences up to this size are normal clock synchronisation noise. */
    const val TOLERANCE_MS = 2 * 60 * 1000L
    private const val PERSIST_INTERVAL_MS = 5 * 60 * 1000L
  }
}

/**
 * Persists [TimeState] in a signed file. The anchors decide when locks expire,
 * so a file that fails verification is reported as tampering instead of being
 * trusted; [TrustedTime] then restarts from the wall clock and refuses unlocks.
 */
class FileTimeStateStore(private val signed: SignedFile<TimeState>) : TimeStateStore {
  override fun load(): TimeState? = if (signed.exists()) signed.load() else null

  override fun save(state: TimeState) = signed.save(state)

  fun wipe() = signed.delete()
}

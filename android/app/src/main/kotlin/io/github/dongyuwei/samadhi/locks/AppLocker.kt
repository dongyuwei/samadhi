package io.github.dongyuwei.samadhi.locks

import android.os.Process
import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.shizuku.IPrivileged
import io.github.dongyuwei.samadhi.shizuku.PrivilegedClient
import io.github.dongyuwei.samadhi.shizuku.PrivilegedService
import io.github.dongyuwei.samadhi.time.TrustedTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** The system would not suspend these packages (protected apps, or not installed for this user). */
class UnsuspendableAppsException(val labels: List<String>) :
  Exception("Cannot lock: ${labels.joinToString()}")

/** Creates and lifts app locks by suspending packages through Shizuku (design.md §7). */
class AppLocker(
  private val privileged: PrivilegedClient,
  private val lockManager: LockManager,
  private val time: TrustedTime,
) {
  // Android allocates uids in blocks of 100000 per user; the integer division recovers the user.
  private val userId: Int = Process.myUid() / 100_000

  /**
   * Suspends every app and records one lock per app. All or nothing: if the
   * system refuses any package, the ones already suspended are restored and
   * nothing is recorded.
   */
  suspend fun lock(apps: List<AppInfo>, lockedUntil: Long): Result<List<LockRecord>> = guarded {
    require(apps.isNotEmpty()) { "No apps selected" }
    val now = time.now()
    require(lockedUntil > now) { "The lock must end in the future" }

    val suspended = ArrayList<AppInfo>()
    val refused = ArrayList<AppInfo>()
    privileged.withService { service ->
      for (app in apps) {
        val reply = service.suspend(app.packageName, userId)
        ensureOk(reply, "suspend ${app.packageName}")
        if (reply.getBoolean("suspended")) suspended.add(app) else refused.add(app)
      }
    }
    if (refused.isNotEmpty()) {
      privileged.withService { service ->
        for (app in suspended) runCatching { service.unsuspend(app.packageName, userId) }
      }
      throw UnsuspendableAppsException(refused.map { it.label })
    }

    val records = apps.map { app ->
      LockRecord(
        id = Crypto.randomHex(8),
        type = LockType.APP,
        createdAt = now,
        lockedUntil = lockedUntil,
        packageName = app.packageName,
        appLabel = app.label,
      )
    }
    lockManager.mutate { it.copy(locks = it.locks + records) }
    records
  }

  /** Lifts the lock and removes the record. The caller has already passed the gate and the deadline. */
  suspend fun unlock(lock: LockRecord): Result<Unit> = guarded {
    require(lock.type == LockType.APP) { "Not an app lock" }
    // The unsuspend lands asynchronously; a busy package manager can still
    // report the old state for a moment. Settle, then trust it.
    var still = true
    for (attempt in 1..10) {
      privileged.withService { service ->
        val reply = service.unsuspend(lock.packageName!!, userId)
        ensureOk(reply, "unsuspend ${lock.packageName}")
        still = reply.getBoolean("suspended")
      }
      if (!still) break
      if (attempt < 10) delay(500)
    }
    if (still) error("${lock.packageName} is still suspended")
    lockManager.remove(lock.id)
  }

  /**
   * Compares every app lock with the package manager. Active locks whose app is
   * not suspended right now (older Android after a reboot, a reinstall) are
   * suspended again. Returns the packages that could not be enforced.
   */
  suspend fun reconcile(): Result<List<String>> = guarded {
    val stale = ArrayList<String>()
    val active = lockManager.active(LockType.APP)
    if (active.isEmpty()) return@guarded emptyList()
    privileged.withService { service ->
      for (lock in active) {
        val pkg = lock.packageName ?: continue
        val state = service.isSuspended(pkg, userId)
        if (!state.getBoolean(PrivilegedService.KEY_OK) || !state.getBoolean("exists")) {
          stale.add(pkg)
          continue
        }
        if (!state.getBoolean("suspended")) {
          val reply = service.suspend(pkg, userId)
          if (!reply.getBoolean(PrivilegedService.KEY_OK) || !reply.getBoolean("suspended")) stale.add(pkg)
        }
      }
    }
    stale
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
}

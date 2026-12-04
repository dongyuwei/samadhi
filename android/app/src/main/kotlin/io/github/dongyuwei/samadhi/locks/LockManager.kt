package io.github.dongyuwei.samadhi.locks

import io.github.dongyuwei.samadhi.storage.TamperedException
import io.github.dongyuwei.samadhi.time.TrustedTime
import kotlinx.coroutines.flow.StateFlow

/** Thrown when an unlock is attempted before [lockedUntil]. */
class StillLockedException(val lockedUntil: Long) : Exception("Locked until $lockedUntil")

/** Domain operations on locks. Every time-based decision goes through [TrustedTime]. */
class LockManager(
  /** Exposed for the gate, which persists its password throttle in the same signed file. */
  val store: LockStore,
  private val time: TrustedTime,
) {
  /** True when either signed file failed verification: nothing may be unlocked then. */
  val tampered: Boolean get() = store.tampered || time.isTampered()

  val flow: StateFlow<LockStoreFile> get() = store.flow

  fun now(): Long = time.now()

  fun locks(): List<LockRecord> = store.current().locks

  fun get(id: String): LockRecord? = locks().firstOrNull { it.id == id }

  fun isExpired(record: LockRecord): Boolean = record.isExpired(now())

  /** Locks whose deadline has not passed yet. */
  fun active(type: LockType): List<LockRecord> {
    val now = now()
    return locks().filter { it.type == type && !it.isExpired(now) }
  }

  fun expired(type: LockType): List<LockRecord> {
    val now = now()
    return locks().filter { it.type == type && it.isExpired(now) }
  }

  fun activeOf(type: LockType, predicate: (LockRecord) -> Boolean): List<LockRecord> =
    active(type).filter(predicate)

  fun add(record: LockRecord) = store.update { it.copy(locks = it.locks + record) }

  fun remove(id: String) = store.update { state ->
    state.copy(locks = state.locks.filterNot { it.id == id })
  }

  /** Changes the whole signed document; the file write happens on the calling thread. */
  fun mutate(transform: (LockStoreFile) -> LockStoreFile): LockStoreFile = store.update(transform)

  fun update(id: String, transform: (LockRecord) -> LockRecord) = store.update { state ->
    state.copy(
      locks = state.locks.map { if (it.id == id) transform(it) else it },
    )
  }

  /** Only ever extends a lock; there is no way to shorten one. */
  fun extend(id: String, newLockedUntil: Long) = update(id) { record ->
    require(newLockedUntil > record.lockedUntil) { "A lock can only be extended" }
    record.copy(lockedUntil = newLockedUntil)
  }

  /**
   * The single rule that makes the time lock real: before [LockRecord.lockedUntil]
   * no key, fingerprint or password may open it.
   */
  fun assertUnlockable(record: LockRecord) {
    if (tampered) throw TamperedException()
    val now = now()
    if (now < record.lockedUntil) throw StillLockedException(record.lockedUntil)
  }
}

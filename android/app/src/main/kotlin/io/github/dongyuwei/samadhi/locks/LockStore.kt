package io.github.dongyuwei.samadhi.locks

import io.github.dongyuwei.samadhi.storage.SingleSource
import io.github.dongyuwei.samadhi.storage.SignedFile
import io.github.dongyuwei.samadhi.storage.TamperedException
import kotlinx.coroutines.flow.StateFlow
import java.io.IOException

/**
 * Signed persistence for [LockStoreFile]. If the file fails verification the
 * store goes into a tampered state: it exposes nothing and every update throws
 * [TamperedException] (fail-closed, design.md §9.4).
 */
class LockStore(private val signed: SignedFile<LockStoreFile>) {
  private val mutex = Any()
  private val source = SingleSource(LockStoreFile())
  private val tamperFlag = SingleSource(false)

  val flow: StateFlow<LockStoreFile> get() = source.flow
  val tampered: Boolean get() = tamperFlag.value

  /**
   * Told after every write, with the locks as they are now. The watchdog runs
   * in another process and keeps no live copy of the file, so it has to hear
   * about changes; it then re-reads them and enforces, or stops. Set by the
   * main process only.
   */
  var onLocksChanged: ((List<LockRecord>) -> Unit)? = null

  init {
    reload()
  }

  fun reload() = synchronized(mutex) {
    try {
      source.set(if (signed.exists()) signed.load() else LockStoreFile())
      tamperFlag.set(false)
    } catch (e: IOException) {
      source.set(LockStoreFile())
      tamperFlag.set(true)
    }
  }

  fun current(): LockStoreFile = source.value

  /** Forgets every lock and the signed file they lived in. */
  fun wipe(): Unit = synchronized(mutex) {
    val hadLocks = source.value.locks.isNotEmpty()
    signed.delete()
    source.set(LockStoreFile())
    tamperFlag.set(false)
    if (hadLocks) onLocksChanged?.invoke(emptyList())
  }

  /** Applies [transform] and persists the result atomically. */
  fun update(transform: (LockStoreFile) -> LockStoreFile): LockStoreFile = synchronized(mutex) {
    if (tamperFlag.value) throw TamperedException("Lock store is tampered")
    val before = source.value.locks
    val next = transform(source.value)
    signed.save(next)
    source.set(next)
    if (next.locks != before) onLocksChanged?.invoke(next.locks)
    next
  }
}

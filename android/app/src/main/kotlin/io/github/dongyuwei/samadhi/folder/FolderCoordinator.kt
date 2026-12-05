package io.github.dongyuwei.samadhi.folder

import android.content.Context
import android.net.Uri
import android.util.Log
import io.github.dongyuwei.samadhi.crypto.Crypto
import io.github.dongyuwei.samadhi.crypto.EncryptMeta
import io.github.dongyuwei.samadhi.crypto.FileCrypto
import io.github.dongyuwei.samadhi.locks.FolderJobState
import io.github.dongyuwei.samadhi.locks.LockManager
import io.github.dongyuwei.samadhi.locks.LockRecord
import io.github.dongyuwei.samadhi.locks.LockType
import io.github.dongyuwei.samadhi.locks.StillLockedException
import io.github.dongyuwei.samadhi.time.TrustedTime
import io.github.dongyuwei.samadhi.vault.VaultManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** What a scan found in a tree. */
data class FolderScan(
  val plainFiles: Int = 0,
  val plainBytes: Long = 0,
  val containers: Int = 0,
  val leftovers: Int = 0,
)

/** Live progress of a folder job; pushed to the UI and the notification. */
data class FolderProgress(
  val lockId: String,
  val decrypting: Boolean,
  val done: Int = 0,
  val total: Int = 0,
  val bytesDone: Long = 0,
  val bytesTotal: Long = 0,
  val failed: Int = 0,
)

/** How a folder job ended. [firstError] is the first failure, in words a person can act on. */
data class JobOutcome(val done: Int, val failed: Int, val stillLocked: Int, val firstError: String?) {
  val clean: Boolean get() = failed == 0 && stillLocked == 0
}

/** A failure in words, followed by its root cause when that says more. */
internal fun describe(e: Throwable): String {
  var root: Throwable = e
  while (root.cause != null && root.cause !== root) root = root.cause!!
  val message = e.message ?: e.javaClass.simpleName
  val deeper = root.message
  return if (root === e || deeper == null || message.contains(deeper)) message
  else "$message ($deeper)"
}

/**
 * Turns folder locks into work for [FolderEngine] (design.md §6): scans a
 * tree, encrypts whatever is still plaintext, and decrypts everything once the
 * lock has expired. Jobs are serialised so two of them can never fight over
 * the same staging files.
 */
class FolderCoordinator(
  private val context: Context,
  private val lockManager: LockManager,
  private val vault: VaultManager,
  private val time: TrustedTime,
) {
  private val jobMutex = Mutex()

  private fun store(lock: LockRecord): SafDocumentStore = SafDocumentStore(context, Uri.parse(lock.treeUri!!))

  private companion object {
    const val TAG = "SamadhiFolder"
  }

  /** Blocking: SAF queries go over binder. Call off the main thread. */
  fun scan(treeUri: Uri): Result<FolderScan> = guarded { scan(SafDocumentStore(context, treeUri)) }

  fun scan(lock: LockRecord): Result<FolderScan> = guarded { scan(store(lock)) }

  private fun scan(store: DocumentStore): FolderScan {
    val result = FolderEngine.scan(store)
    return FolderScan(
      plainFiles = result.plainFiles.size,
      plainBytes = result.plainFiles.sumOf { it.size },
      containers = result.containers.size,
      leftovers = result.leftovers.size,
    )
  }

  /** Records a new folder lock for a tree the user just granted. */
  suspend fun createLock(treeUri: Uri, lockedUntil: Long): Result<LockRecord> = inIo {
    val now = time.now()
    require(lockedUntil > now) { "The lock must end in the future" }
    val store = SafDocumentStore(context, treeUri)
    val name = store.displayName()
    val scan = scan(store)
    LockRecord(
      id = Crypto.randomHex(8),
      type = LockType.FOLDER,
      createdAt = now,
      lockedUntil = lockedUntil,
      treeUri = treeUri.toString(),
      displayName = name,
      job = FolderJobState(
        phase = FolderJobState.Phase.SCANNING,
        totalFiles = scan.plainFiles,
        totalBytes = scan.plainBytes,
        updatedAt = now,
      ),
    ).also { record -> lockManager.mutate { it.copy(locks = it.locks + record) } }
  }

  /**
   * Encrypts every plaintext file in the tree; new containers carry the lock's
   * deadline. Needs the master key, so the caller has passed the gate.
   */
  suspend fun encryptNewFiles(lock: LockRecord, masterKey: ByteArray, onProgress: (FolderProgress) -> Unit = {}): JobOutcome {
    val now = time.now()
    if (now >= lock.lockedUntil) throw StillLockedException(lock.lockedUntil)
    val engine = FolderEngine(FileCrypto(masterKey))
    val vaultId = vault.load().vaultId
    val outcome = job(lock, decrypting = false, onProgress) { store, run ->
      val first = FolderEngine.scan(store)
      for (leftover in first.leftovers) store.delete(leftover)
      val plain = FolderEngine.scan(store).plainFiles
      run.total = plain.size
      run.bytesTotal = plain.sumOf { it.size }
      run.report()
      for (doc in plain) {
        val meta = EncryptMeta("", doc.size, lock.id, lock.lockedUntil, vaultId)
        run.attempt(doc.size, doc.name) { engine.encryptFile(store, doc, meta) }
      }
    }
    savePhase(lock, if (outcome.clean) FolderJobState.Phase.DONE else FolderJobState.Phase.FAILED, outcome)
    return outcome
  }

  /**
   * Decrypts every container whose deadline has passed. A container whose own
   * header carries a later deadline is left alone and reported. The lock
   * record is removed only when the tree is fully restored.
   */
  suspend fun decryptAll(lock: LockRecord, masterKey: ByteArray, onProgress: (FolderProgress) -> Unit = {}): JobOutcome {
    val now = time.now()
    if (now < lock.lockedUntil) throw StillLockedException(lock.lockedUntil)
    val engine = FolderEngine(FileCrypto(masterKey))
    val vaultId = vault.load().vaultId
    val outcome = job(lock, decrypting = true, onProgress) { store, run ->
      val first = FolderEngine.scan(store)
      for (leftover in first.leftovers) store.delete(leftover)
      val containers = FolderEngine.scan(store).containers
      run.total = containers.size
      run.bytesTotal = containers.sumOf { it.size }
      run.report()
      for (doc in containers) {
        val info = run.attempting(doc.size, doc.name) { engine.readHeader(store, doc, vaultId) } ?: continue
        if (now < info.lockedUntil) {
          // The file itself still says it is locked; the record is not the only word.
          run.locked(doc.size)
        } else {
          run.attempt(doc.size, doc.name) { engine.decryptFile(store, doc, info) }
        }
      }
    }
    if (outcome.clean) {
      lockManager.remove(lock.id)
    } else {
      savePhase(lock, FolderJobState.Phase.FAILED, outcome)
    }
    return outcome
  }

  /** Counters for one job. */
  private class Run(val lock: LockRecord, val decrypting: Boolean, private val onProgress: (FolderProgress) -> Unit) {
    var total = 0
    var bytesTotal = 0L
    var bytesDone = 0L
    var done = 0
    var failed = 0
    var stillLocked = 0
    var firstError: String? = null

    fun report() = onProgress(FolderProgress(lock.id, decrypting, done, total, bytesDone, bytesTotal, failed))

    /** Runs one file and returns its result, or null when it failed. A failure never stops the job. */
    inline fun <T> attempting(bytes: Long, what: String = "", action: () -> T): T? {
      val result = try {
        action()
      } catch (e: Exception) {
        failed++
        // Kept in full: without the cause, a failure on a real device is a guess.
        Log.e(TAG, "Could not handle $what in ${lock.id}", e)
        if (firstError == null) firstError = describe(e)
        null
      }
      if (result != null) done++
      bytesDone += bytes
      report()
      return result
    }

    inline fun attempt(bytes: Long, what: String = "", action: () -> Unit) {
      attempting(bytes, what, action)
    }

    /** A container whose own deadline has not passed yet. */
    fun locked(bytes: Long) {
      stillLocked++
      bytesDone += bytes
      report()
    }

    fun outcome() = JobOutcome(done, failed, stillLocked, firstError)
  }

  private suspend fun job(
    lock: LockRecord,
    decrypting: Boolean,
    onProgress: (FolderProgress) -> Unit,
    block: (DocumentStore, Run) -> Unit,
  ): JobOutcome {
    val run = Run(lock, decrypting, onProgress)
    jobMutex.withLock {
      withContext(Dispatchers.IO) {
        store(lock).use { block(it, run) }
      }
    }
    return run.outcome()
  }

  /** Lets the job state follow the run so a later screen can show what happened. */
  private suspend fun savePhase(lock: LockRecord, phase: FolderJobState.Phase, outcome: JobOutcome? = null) {
    lockManager.update(lock.id) { record ->
      record.copy(
        job = FolderJobState(
          phase = phase,
          totalFiles = outcome?.let { it.done + it.failed + it.stillLocked } ?: record.job?.totalFiles ?: 0,
          doneFiles = outcome?.done ?: 0,
          failedFiles = outcome?.failed ?: 0,
          lastError = outcome?.firstError,
          updatedAt = time.now(),
        ),
      )
    }
  }

  private fun <T> guarded(block: () -> T): Result<T> = try {
    Result.success(block())
  } catch (e: CancellationException) {
    throw e
  } catch (e: Exception) {
    Result.failure(e)
  }

  private suspend fun <T> inIo(block: suspend () -> T): Result<T> = withContext(Dispatchers.IO) {
    try {
      Result.success(block())
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      Result.failure(e)
    }
  }

}

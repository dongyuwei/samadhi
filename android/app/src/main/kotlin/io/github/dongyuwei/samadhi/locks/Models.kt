package io.github.dongyuwei.samadhi.locks

import kotlinx.serialization.Serializable

@Serializable
enum class LockType { APP, FOLDER, NETWORK }

/** Progress of a folder lock's last encryption / decryption run. */
@Serializable
data class FolderJobState(
  val phase: Phase,
  val totalFiles: Int = 0,
  val doneFiles: Int = 0,
  val totalBytes: Long = 0,
  val doneBytes: Long = 0,
  val failedFiles: Int = 0,
  val lastError: String? = null,
  val updatedAt: Long = 0,
) {
  @Serializable
  enum class Phase { SCANNING, ENCRYPTING, DECRYPTING, DONE, FAILED }
}

/**
 * One lock (design.md §9.1). `lockedUntil` only ever moves forward. All times
 * are trusted times from [io.github.dongyuwei.samadhi.time.TrustedTime].
 */
@Serializable
data class LockRecord(
  val id: String,
  val type: LockType,
  val createdAt: Long,
  val lockedUntil: Long,
  val packageName: String? = null,
  val appLabel: String? = null,
  /** SAF tree URI, persisted across reboots. */
  val treeUri: String? = null,
  val displayName: String? = null,
  /** Network state before the lock, restored when it ends. */
  val wifiWasOn: Boolean? = null,
  val dataWasOn: Boolean? = null,
  /** Previous `wifi_wakeup` global setting ("1", "0" or "null"), restored when it ends. */
  val wifiWakeupWas: String? = null,
  val job: FolderJobState? = null,
) {
  init {
    require(lockedUntil > createdAt) { "lockedUntil must be after createdAt" }
    when (type) {
      LockType.APP -> require(!packageName.isNullOrBlank()) { "App locks need a package" }
      LockType.FOLDER -> require(!treeUri.isNullOrBlank()) { "Folder locks need a tree URI" }
      LockType.NETWORK -> Unit
    }
  }

  fun isExpired(now: Long): Boolean = now >= lockedUntil
}

/** Everything that is persisted about locks. Signed as a whole. */
@Serializable
data class LockStoreFile(
  val version: Int = 1,
  val locks: List<LockRecord> = emptyList(),
  /** Consecutive wrong passwords, and until when the next attempt has to wait. */
  val passwordFailures: Int = 0,
  val passwordBlockedUntil: Long = 0,
)

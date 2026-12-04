package io.github.dongyuwei.samadhi.gate

import io.github.dongyuwei.samadhi.crypto.CryptoException
import io.github.dongyuwei.samadhi.crypto.WrongPasswordException
import io.github.dongyuwei.samadhi.crypto.wipe
import io.github.dongyuwei.samadhi.locks.LockManager
import io.github.dongyuwei.samadhi.storage.SingleSource
import io.github.dongyuwei.samadhi.storage.TamperedException
import io.github.dongyuwei.samadhi.time.TrustedTime
import io.github.dongyuwei.samadhi.vault.SessionKeys
import io.github.dongyuwei.samadhi.vault.VaultManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import javax.crypto.Cipher

/**
 * The two-factor gate (design.md §5.5): password first, then fingerprint. A
 * successful run leaves a [SessionKeys] in memory until [endSession] is called,
 * which the UI does as soon as the app goes to the background.
 *
 * Password attempts are throttled with a persisted, growing delay.
 */
class UnlockGate(
  private val vault: VaultManager,
  private val lockManager: LockManager,
  private val time: TrustedTime,
) {
  sealed interface PasswordResult {
    data object Accepted : PasswordResult
    data object Rejected : PasswordResult
    data class Throttled(val retryAt: Long) : PasswordResult

    /** The vault is missing or signed data failed verification. */
    data object Unavailable : PasswordResult
  }

  class PasswordTicket internal constructor(
    internal val vaultTicket: VaultManager.PasswordTicket,
    val createdAt: Long,
  )

  private val sessionSource = SingleSource<SessionKeys?>(null)
  private val ticketHolder = arrayOfNulls<PasswordTicket>(1)

  /** Non-null while the user is authenticated. */
  val session: StateFlow<SessionKeys?> get() = sessionSource.flow

  fun currentSession(): SessionKeys? = sessionSource.value

  fun endSession() {
    sessionSource.value?.wipe()
    sessionSource.set(null)
  }

  /** How long the password step stays valid while the fingerprint prompt is shown. */
  var ticket: PasswordTicket?
    get() = synchronized(ticketHolder) {
      ticketHolder[0]?.takeIf { time.now() - it.createdAt <= TICKET_LIFETIME_MS }
    }
    set(value) = synchronized(ticketHolder) {
      ticketHolder[0] = value
    }

  /** Step 1 for a full unlock. On [PasswordResult.Accepted], a ticket is held for the biometric step. */
  suspend fun submitPassword(password: CharArray): PasswordResult =
    withContext(Dispatchers.Default) { submitPasswordBlocking(password, full = true) }

  /** Password-only check for creating or extending a lock. */
  suspend fun verifyPasswordOnly(password: CharArray): PasswordResult =
    withContext(Dispatchers.Default) { submitPasswordBlocking(password, full = false) }

  /** Cipher to pass to the BiometricPrompt for the pending ticket. */
  fun newUnlockCipher(): Cipher = vault.unlockCipher()

  /**
   * Step 2. In software-test mode pass [newUnlockCipher] directly; otherwise pass
   * the cipher the BiometricPrompt authorised.
   */
  fun completeUnlock(cipher: Cipher): Result<SessionKeys> {
    val ticket = ticket ?: return Result.failure(IllegalStateException("No pending password step"))
    return try {
      val keys = vault.openSession(ticket.vaultTicket, cipher)
      this.ticket = null
      endSession()
      sessionSource.set(keys)
      Result.success(keys)
    } catch (e: CryptoException) {
      Result.failure(e)
    }
  }

  private fun submitPasswordBlocking(password: CharArray, full: Boolean): PasswordResult {
    if (!vault.exists() || lockManager.tampered) return PasswordResult.Unavailable
    val now = time.now()
    val state = lockManager.flow.value
    if (now < state.passwordBlockedUntil) return PasswordResult.Throttled(state.passwordBlockedUntil)

    val ticket = try {
      vault.verifyPassword(password)
    } catch (e: WrongPasswordException) {
      recordFailure(now)
      return PasswordResult.Rejected
    } catch (e: CryptoException) {
      return PasswordResult.Unavailable
    } catch (e: TamperedException) {
      return PasswordResult.Unavailable
    }

    try {
      lockManager.store.update { it.copy(passwordFailures = 0, passwordBlockedUntil = 0) }
    } catch (e: TamperedException) {
      return PasswordResult.Unavailable
    }
    if (full) this.ticket = PasswordTicket(ticket, now)
    return PasswordResult.Accepted
  }

  private fun recordFailure(now: Long) {
    try {
      lockManager.store.update { state ->
        val failures = state.passwordFailures + 1
        state.copy(
          passwordFailures = failures,
          // From the fifth consecutive mistake: 30 s, 60 s, 90 s, ...
          passwordBlockedUntil = if (failures >= FREE_ATTEMPTS) {
            now + (failures - FREE_ATTEMPTS + 1) * BACKOFF_STEP_MS
          } else {
            0L
          },
        )
      }
    } catch (e: TamperedException) {
      // Already fail-closed; nothing more to record.
    }
  }

  companion object {
    const val FREE_ATTEMPTS = 5
    const val BACKOFF_STEP_MS = 30_000L
    private const val TICKET_LIFETIME_MS = 2 * 60 * 1000L
  }
}

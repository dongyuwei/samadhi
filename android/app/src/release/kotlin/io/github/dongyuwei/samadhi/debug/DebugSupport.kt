package io.github.dongyuwei.samadhi.debug

import io.github.dongyuwei.samadhi.vault.BiometricKeyProvider

/** Release stub: test-mode hooks exist in debug builds only. */
object DebugSupport {
  const val AVAILABLE: Boolean = false

  fun softwareBiometricKeys(): BiometricKeyProvider? = null
}

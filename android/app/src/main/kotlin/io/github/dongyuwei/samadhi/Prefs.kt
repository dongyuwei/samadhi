package io.github.dongyuwei.samadhi

import android.content.Context
import android.content.SharedPreferences

/** Small non-secret preferences. Secrets never go here; see the vault and the signed stores. */
class Prefs(context: Context) {
  private val prefs: SharedPreferences = context.getSharedPreferences("samadhi", Context.MODE_PRIVATE)

  /** Debug builds only: skip the fingerprint step (design.md §5.6). */
  var passwordTestMode: Boolean
    get() = BuildConfig.DEBUG && prefs.getBoolean(KEY_TEST_MODE, false)
    set(value) = prefs.edit().putBoolean(KEY_TEST_MODE, value).apply()

  private companion object {
    const val KEY_TEST_MODE = "password_test_mode"
  }
}

package io.github.dongyuwei.samadhi

import android.app.Application
import android.content.Context
import rikka.shizuku.ShizukuProvider

class SamadhiApp : Application() {
  lateinit var container: AppContainer
    private set

  override fun attachBaseContext(base: Context) {
    super.attachBaseContext(base)
    // Gates how the app receives the Shizuku server's binder; required even
    // though the app is a single process now. Must run before the provider,
    // hence attachBaseContext rather than onCreate.
    ShizukuProvider.enableMultiProcessSupport(true)
  }

  override fun onCreate() {
    super.onCreate()
    // One process: the watchdog and the UI share this Shizuku connection, so
    // there is no binder handoff between processes to go wrong.
    container = AppContainer(this)
    container.privileged.start()
  }
}

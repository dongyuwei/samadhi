package io.github.dongyuwei.samadhi

import android.app.Application
import android.content.Context
import rikka.shizuku.ShizukuProvider

class SamadhiApp : Application() {
  lateinit var container: AppContainer
    private set

  override fun attachBaseContext(base: Context) {
    super.attachBaseContext(base)
    // ShizukuProvider is a ContentProvider, so this has to precede its creation.
    // Not in init: the base context, and with it the package name, is not attached yet.
    ShizukuProvider.enableMultiProcessSupport(isMainProcess())
  }

  override fun onCreate() {
    super.onCreate()
    if (!isMainProcess()) ShizukuProvider.requestBinderForNonProviderProcess(this)
    container = AppContainer(this)
    container.privileged.start()
  }

  private fun isMainProcess(): Boolean = Application.getProcessName() == packageName
}

package io.github.dongyuwei.samadhi

import android.app.Application
import rikka.shizuku.ShizukuProvider

class SamadhiApp : Application() {
  lateinit var container: AppContainer
    private set

  init {
    // ShizukuProvider is a ContentProvider, so this has to precede its creation.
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

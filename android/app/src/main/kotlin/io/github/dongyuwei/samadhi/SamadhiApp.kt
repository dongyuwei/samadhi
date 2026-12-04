package io.github.dongyuwei.samadhi

import android.app.Application

class SamadhiApp : Application() {
  lateinit var container: AppContainer
    private set

  override fun onCreate() {
    super.onCreate()
    container = AppContainer(this)
  }
}

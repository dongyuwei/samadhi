package io.github.dongyuwei.samadhi.locks

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import io.github.dongyuwei.samadhi.BuildConfig
import rikka.shizuku.ShizukuProvider
import java.text.Collator

data class AppInfo(val packageName: String, val label: String)

/** Lists the apps the user may lock. */
class AppCatalog(private val context: Context) {
  private val pm: PackageManager = context.packageManager

  /** Apps with a launcher icon, sorted by their display name. Heavy: call off the main thread. */
  fun launchableApps(): List<AppInfo> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = pm.queryIntentActivities(intent, 0)
    val byPackage = resolved
      .asSequence()
      .filter { it.activityInfo != null && it.activityInfo.enabled }
      .mapNotNull { resolve ->
        val info: ApplicationInfo = resolve.activityInfo.applicationInfo
        val label = runCatching { pm.getApplicationLabel(info).toString() }.getOrNull() ?: return@mapNotNull null
        AppInfo(info.packageName, label)
      }
      .groupBy { it.packageName }
      .map { (_, apps) -> apps.first() }
    val collator = Collator.getInstance()
    return byPackage
      .filter { isLockable(it.packageName) }
      .sortedWith(compareBy(collator) { it.label })
  }

  fun label(packageName: String): String? = try {
    pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
  } catch (e: PackageManager.NameNotFoundException) {
    null
  }

  fun icon(packageName: String): Drawable? = try {
    pm.getApplicationIcon(packageName)
  } catch (e: PackageManager.NameNotFoundException) {
    null
  }

  /**
   * samādhi itself and the Shizuku manager must stay reachable, otherwise a
   * lock could never be lifted again. The system refuses other protected
   * packages (launcher, IME, Settings, …) on its own.
   */
  fun isLockable(packageName: String): Boolean =
    packageName != BuildConfig.APPLICATION_ID && packageName != ShizukuProvider.MANAGER_APPLICATION_ID
}

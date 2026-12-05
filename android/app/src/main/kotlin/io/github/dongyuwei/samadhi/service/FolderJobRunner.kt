package io.github.dongyuwei.samadhi.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import io.github.dongyuwei.samadhi.MainActivity
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.folder.FolderProgress
import io.github.dongyuwei.samadhi.folder.JobOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Notification channels. Both are low-importity: silent, no vibration. */
object Channels {
  const val GUARD = "guard"
  const val JOBS = "jobs"

  fun ensure(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    for ((id, name) in listOf(GUARD to R.string.channel_guard, JOBS to R.string.channel_jobs)) {
      manager.createNotificationChannel(
        NotificationChannel(id, context.getString(name), NotificationManager.IMPORTANCE_LOW).apply {
          setShowBadge(false)
        },
      )
    }
  }
}

internal fun Context.openAppIntent(): PendingIntent = PendingIntent.getActivity(
  this,
  0,
  Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
  PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

internal fun Service.startAsForeground(id: Int, notification: Notification, type: Int) {
  if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
    startForeground(id, notification, type)
  } else {
    startForeground(id, notification)
  }
}

internal fun folderJobNotification(context: Context, jobs: Collection<FolderProgress>): Notification {
  Channels.ensure(context)
  val first = jobs.first()
  val text = context.getString(
    if (first.decrypting) R.string.job_notification_decrypting else R.string.job_notification_encrypting,
    jobs.sumOf { it.done }, jobs.sumOf { it.total },
  )
  return NotificationCompat.Builder(context, Channels.JOBS)
    .setSmallIcon(R.drawable.ic_notification)
    .setContentTitle(context.getString(R.string.job_notification_title))
    .setContentText(text)
    .setOngoing(true)
    .setOnlyAlertOnce(true)
    .setSilent(true)
    .setContentIntent(context.openAppIntent())
    .build()
}

/**
 * Runs folder jobs and keeps the process alive while they run (design.md
 * §8.4): a foreground service exists only for the duration of a job and stops
 * itself the moment none is left. Nothing here is scheduled or repeated.
 */
object FolderJobRunner {
  data class JobEvent(val lockId: String, val decrypting: Boolean, val outcome: JobOutcome?, val error: Throwable?)

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  private val state = MutableStateFlow<Map<String, FolderProgress>>(emptyMap())
  private val events = MutableSharedFlow<JobEvent>(extraBufferCapacity = 16)

  /** Progress of every running job, keyed by lock id. Empty when idle. */
  val active: StateFlow<Map<String, FolderProgress>> = state

  /** One event per finished job; the UI shows the outcome. */
  val finished: SharedFlow<JobEvent> = events

  fun isActive(lockId: String): Boolean = state.value.containsKey(lockId)

  fun start(
    context: Context,
    lockId: String,
    decrypting: Boolean,
    work: suspend (report: (FolderProgress) -> Unit) -> JobOutcome,
  ) {
    if (isActive(lockId)) return
    // Register first so the service never observes an empty job list on start-up.
    state.value = state.value + (lockId to FolderProgress(lockId, decrypting))
    try {
      context.startForegroundService(Intent(context, FileJobService::class.java))
    } catch (e: Exception) {
      // If the OS refuses a background start the job still runs while the process lives.
    }
    scope.launch {
      try {
        val outcome = work { progress -> state.value = state.value + (lockId to progress) }
        events.tryEmit(JobEvent(lockId, decrypting, outcome, null))
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        android.util.Log.e("SamadhiFolder", "Folder job for $lockId stopped", e)
        events.tryEmit(JobEvent(lockId, decrypting, null, e))
      } finally {
        state.value = state.value - lockId
      }
    }
  }
}

/** Foreground face of [FolderJobRunner]; it owns nothing and stops as soon as the jobs are done. */
class FileJobService : Service() {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

  override fun onCreate() {
    super.onCreate()
    startAsForeground(ID, folderJobNotification(this, FolderJobRunner.active.value.values), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    scope.launch {
      FolderJobRunner.active.collect { jobs ->
        if (jobs.isEmpty()) {
          stopSelf()
        } else {
          getSystemService(NotificationManager::class.java).notify(ID, folderJobNotification(this@FileJobService, jobs.values))
        }
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }

  private companion object {
    const val ID = 200
  }
}

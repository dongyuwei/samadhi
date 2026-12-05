package io.github.dongyuwei.samadhi.ui.home

import android.app.Application
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.locks.FolderJobState
import io.github.dongyuwei.samadhi.folder.FolderProgress
import io.github.dongyuwei.samadhi.locks.LockRecord
import io.github.dongyuwei.samadhi.locks.LockType
import io.github.dongyuwei.samadhi.service.FolderJobRunner
import io.github.dongyuwei.samadhi.shizuku.ShizukuState
import io.github.dongyuwei.samadhi.ui.GateSheet
import io.github.dongyuwei.samadhi.ui.LocalSnackbar
import io.github.dongyuwei.samadhi.ui.LockKind
import io.github.dongyuwei.samadhi.ui.MainViewModel
import io.github.dongyuwei.samadhi.ui.Screen
import io.github.dongyuwei.samadhi.ui.add.ExtendDialog
import io.github.dongyuwei.samadhi.ui.add.openUrl
import io.github.dongyuwei.samadhi.ui.countdown
import io.github.dongyuwei.samadhi.ui.errorText
import io.github.dongyuwei.samadhi.ui.fileCount
import io.github.dongyuwei.samadhi.ui.formatDateTime
import io.github.dongyuwei.samadhi.ui.lockKindLabel
import io.github.dongyuwei.samadhi.vault.SessionKeys
import android.util.Log
import io.github.dongyuwei.samadhi.vault.VaultMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the user asked to do once the gate opens. */
private enum class GateAction { UNLOCK, ENCRYPT }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: MainViewModel, onOpen: (Screen) -> Unit) {
  val locks by vm.locks.collectAsStateWithLifecycle()
  val now by vm.ticking.collectAsStateWithLifecycle()
  val shizuku by vm.shizuku.collectAsStateWithLifecycle()
  val scans by vm.folderScans.collectAsStateWithLifecycle()
  val jobs by vm.jobs.collectAsStateWithLifecycle()
  val show = LocalSnackbar.current
  val scope = rememberCoroutineScope()
  var showAdd by remember { mutableStateOf(false) }
  var gateRequest by remember { mutableStateOf<Pair<LockRecord, GateAction>?>(null) }
  var extendTarget by remember { mutableStateOf<LockRecord?>(null) }
  var lastEvent by remember { mutableStateOf<FolderJobRunner.JobEvent?>(null) }

  // With a session already open in this stint, the action runs straight
  // away; only a fresh stint asks for password and fingerprint.
  fun runOrOpenGate(lock: LockRecord, action: GateAction) {
    val live = vm.liveSession()
    if (live != null) scope.launch { withGate(vm, lock, action, live, show) } else gateRequest = lock to action
  }


  // Coming back to the app is the moment to re-check the world; all of it runs off the main thread.
  LaunchedEffect(Unit) { vm.refreshShizuku() }
  LaunchedEffect(Unit) { FolderJobRunner.finished.collect { lastEvent = it } }
  val context = LocalContext.current
  LaunchedEffect(lastEvent) {
    val event = lastEvent ?: return@LaunchedEffect
    val outcome = event.outcome
    when {
      event.error != null -> show(errorText(context, event.error!!))
      outcome?.clean == true ->
        show(if (event.decrypting) context.getString(R.string.result_restored) else context.getString(R.string.result_encrypted, outcome.done))
      else -> show(
        context.getString(
          R.string.result_with_failures,
          outcome?.done ?: 0,
          (outcome?.failed ?: 0) + (outcome?.stillLocked ?: 0),
        ) + (outcome?.firstError?.let { " " + context.getString(R.string.result_because, it) } ?: ""),
      )
    }
    vm.rescanFolders()
  }

  val needsShizuku = locks.locks.any { it.type != LockType.FOLDER }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text(stringResource(R.string.app_name)) },
        actions = {
          IconButton(onClick = { onOpen(Screen.Settings) }) {
            Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.settings))
          }
        },
      )
    },
    floatingActionButton = {
      FloatingActionButton(onClick = { showAdd = true }) {
        Icon(Icons.Default.Add, contentDescription = stringResource(R.string.add_lock))
      }
    },
  ) { padding ->
    LazyColumn(
      Modifier.fillMaxSize().padding(padding),
      contentPadding = PaddingValues(16.dp),
      verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      // Read the keys actually in use, not the preference: that only applies after a process restart.
    if (vm.c.biometricKeys.mode == VaultMode.SOFTWARE_TEST) item { TestModeBanner() }
      if (!vm.time().isWallClockTrusted()) item { ClockWarning() }
      if (needsShizuku && shizuku != ShizukuState.READY) item { ShizukuBanner(vm, shizuku) }
      if (locks.locks.isEmpty()) item { EmptyState() }
      for (type in LockType.entries) {
        val section = locks.locks.filter { it.type == type }
        if (section.isEmpty()) continue
        item(key = "header-${type}") { SectionHeader(type) }
        items(section, key = { it.id }) { lock ->
          LockCard(
            vm = vm,
            lock = lock,
            now = now,
            shizukuReady = shizuku == ShizukuState.READY,
            plainFiles = scans[lock.id],
            progress = jobs[lock.id],
            onUnlock = { runOrOpenGate(lock, GateAction.UNLOCK) },
            onEncrypt = { runOrOpenGate(lock, GateAction.ENCRYPT) },
            onExtend = { extendTarget = lock },
          )
        }
      }
    }
  }

  if (showAdd) {
    AlertDialog(
      onDismissRequest = { showAdd = false },
      title = { Text(stringResource(R.string.add_lock)) },
      text = {
        Column {
          for ((kind, target) in listOf(
            LockKind.APP to Screen.AddApp,
            LockKind.FOLDER to Screen.AddFolder,
            LockKind.NETWORK to Screen.AddNetwork,
          )) {
            TextButton(onClick = { showAdd = false; onOpen(target) }, modifier = Modifier.fillMaxWidth()) {
              Text(lockKindLabel(kind))
            }
          }
        }
      },
      confirmButton = {},
      dismissButton = { TextButton(onClick = { showAdd = false }) { Text(stringResource(R.string.cancel)) } },
    )
  }

  gateRequest?.let { (lock, action) ->
    GateSheet(
      vm = vm,
      onDismiss = { gateRequest = null },
      onUnlocked = { keys ->
        gateRequest = null
        scope.launch { withGate(vm, lock, action, keys, show) }
      },
    )
  }

  extendTarget?.let { lock -> ExtendDialog(vm = vm, lock = lock, onDismiss = { extendTarget = null }) }
}

/** Runs what the gate was opened for, then always ends the session. */
private suspend fun withGate(vm: MainViewModel, lock: LockRecord, action: GateAction, keys: SessionKeys, show: (String) -> Unit) {
  try {
    when (action) {
      // Encrypting happens while the lock runs, which is exactly when
      // unlocking is refused, so there is no deadline to check here;
      // encryptNewFiles insists that the lock is still active.
      GateAction.ENCRYPT -> {
        vm.startEncrypt(lock, keys)
        show(string(vm, R.string.result_encrypting))
      }
      // Nothing is unlocked, restored or released before the deadline.
      GateAction.UNLOCK -> {
        vm.assertUnlockable(lock)
        if (lock.type == LockType.FOLDER) {
          vm.startDecrypt(lock, keys)
          show(string(vm, R.string.result_restoring))
        } else {
          val message = if (lock.type == LockType.NETWORK) R.string.result_network_restored else R.string.result_unlocked
          vm.unlockRecord(lock)
            .onSuccess { show(string(vm, message)) }
            .onFailure {
              Log.e(TAG, "unlock of ${lock.id} failed", it)
              show(errorText(vm.getApplication(), it))
            }
        }
      }
    }
  } catch (e: Exception) {
    // Logged as well as shown: a job that never starts leaves no other trace.
    Log.e(TAG, "Could not run $action for ${lock.id}", e)
    show(errorText(vm.getApplication(), e))
  }
}

/** Message text for code that runs outside composition. */
private fun string(vm: MainViewModel, res: Int): String = vm.getApplication<Application>().getString(res)

@Composable
private fun TestModeBanner() {
  Banner(stringResource(R.string.banner_test_mode), warning = false)
}

@Composable
private fun ClockWarning() {
  Banner(stringResource(R.string.banner_clock), warning = true)
}

@Composable
private fun Banner(text: String, warning: Boolean) {
  Card(colors = cardColors(warning)) {
    Text(text, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
  }
}

@Composable
private fun cardColors(warning: Boolean) = androidx.compose.material3.CardDefaults.cardColors(
  containerColor = if (warning) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
  contentColor = if (warning) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
)

@Composable
private fun ShizukuBanner(vm: MainViewModel, state: ShizukuState) {
  val context = LocalContext.current
  Card(colors = cardColors(warning = true)) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(
        when (state) {
          ShizukuState.NOT_INSTALLED -> stringResource(R.string.shizuku_not_installed)
          ShizukuState.NOT_RUNNING -> stringResource(R.string.shizuku_not_running)
          else -> stringResource(R.string.shizuku_no_permission)
        },
        style = MaterialTheme.typography.bodyMedium,
      )
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { vm.refreshShizuku() }) { Text(stringResource(R.string.retry)) }
        if (state == ShizukuState.NO_PERMISSION) {
          TextButton(onClick = { vm.requestShizukuPermission(1) }) { Text(stringResource(R.string.shizuku_grant)) }
        }
        TextButton(onClick = { openUrl(context, SHIZUKU_SETUP_URL) }) { Text(stringResource(R.string.shizuku_howto)) }
      }
    }
  }
}

private const val SHIZUKU_SETUP_URL = "https://shizuku.rikka.app/guide/setup/"
private const val TAG = "SamadhiFolder"

@Composable
private fun EmptyState() {
  Card {
    Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Icon(painterResource(R.drawable.ic_notification), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
      Text(stringResource(R.string.empty_title), style = MaterialTheme.typography.titleMedium)
      Text(stringResource(R.string.empty_body), style = MaterialTheme.typography.bodyMedium)
    }
  }
}

@Composable
private fun SectionHeader(type: LockType) {
  val kind = when (type) {
    LockType.APP -> LockKind.APP
    LockType.FOLDER -> LockKind.FOLDER
    LockType.NETWORK -> LockKind.NETWORK
  }
  Text(
    lockKindLabel(kind),
    style = MaterialTheme.typography.titleMedium,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(top = 8.dp),
  )
}

@Composable
private fun LockCard(
  vm: MainViewModel,
  lock: LockRecord,
  now: Long,
  shizukuReady: Boolean,
  plainFiles: Int?,
  progress: FolderProgress?,
  onUnlock: () -> Unit,
  onEncrypt: () -> Unit,
  onExtend: () -> Unit,
) {
  val expired = lock.isExpired(now)
  Card(Modifier.fillMaxWidth()) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        LeadingIcon(vm, lock)
        Column(Modifier.weight(1f)) {
          Text(title(lock), style = MaterialTheme.typography.titleMedium)
          Text(stringResource(R.string.locked_until, formatDateTime(lock.lockedUntil)), style = MaterialTheme.typography.bodySmall)
        }
      }

      when {
        progress != null -> {
          val label = if (progress.decrypting) R.string.status_restoring else R.string.status_encrypting
          Text(stringResource(label, progress.done, progress.total))
          LinearProgressIndicator(
            progress = { if (progress.total == 0) 0f else progress.done.toFloat() / progress.total },
            modifier = Modifier.fillMaxWidth(),
          )
        }
        expired -> Text(stringResource(R.string.status_expired), style = MaterialTheme.typography.bodyMedium)
        else -> Text(
          stringResource(R.string.status_countdown, countdown(lock.lockedUntil - now)),
          style = MaterialTheme.typography.bodyMedium,
        )
      }

      StatusLine(lock, expired, shizukuReady, plainFiles, progress)

      Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        TextButton(onClick = onExtend) { Text(stringResource(R.string.extend)) }
        Spacer(Modifier.weight(1f))
        val plain = plainFiles ?: 0
        if (lock.type == LockType.FOLDER && !expired && plain > 0 && progress == null) {
          Button(onClick = onEncrypt) { Text(stringResource(R.string.encrypt_now)) }
        }
        if (expired && progress == null) {
          Button(onClick = onUnlock) { Text(stringResource(R.string.unlock)) }
        }
      }
    }
  }
}

@Composable
private fun title(lock: LockRecord): String = when (lock.type) {
  LockType.APP -> lock.appLabel ?: lock.packageName ?: ""
  LockType.FOLDER -> lock.displayName ?: stringResource(R.string.kind_folder)
  LockType.NETWORK -> stringResource(R.string.kind_network)
}

@Composable
private fun StatusLine(lock: LockRecord, expired: Boolean, shizukuReady: Boolean, plainFiles: Int?, progress: FolderProgress?) {
  val warning = MaterialTheme.colorScheme.error
  when (lock.type) {
    LockType.FOLDER -> {
      val plain = plainFiles ?: 0
      val job = lock.job
      when {
        progress != null -> Unit
        plain > 0 -> Text(stringResource(R.string.status_unencrypted, fileCount(plain)), color = warning, style = MaterialTheme.typography.bodySmall)
        job != null && job.phase == FolderJobState.Phase.FAILED ->
          Text(stringResource(R.string.status_job_failed, job.failedFiles), color = warning, style = MaterialTheme.typography.bodySmall)
        job != null && job.doneFiles > 0 ->
          Text(stringResource(R.string.status_job_done, fileCount(job.doneFiles)), style = MaterialTheme.typography.bodySmall)
      }
    }
    LockType.NETWORK -> if (!shizukuReady) {
      Text(stringResource(R.string.status_watchdog_offline), color = warning, style = MaterialTheme.typography.bodySmall)
    }
    LockType.APP -> if (expired && !shizukuReady) {
      Text(stringResource(R.string.status_unlock_needs_shizuku), color = warning, style = MaterialTheme.typography.bodySmall)
    }
  }
}

/** App icon, or the lock kind's own glyph; loaded off the main thread. */
@Composable
private fun LeadingIcon(vm: MainViewModel, lock: LockRecord) {
  val size = Modifier.size(40.dp)
  if (lock.type == LockType.APP && lock.packageName != null) {
    val icon by produceState<ImageBitmap?>(initialValue = null, key1 = lock.packageName) {
      value = withContext(Dispatchers.IO) {
        vm.c.appCatalog.icon(lock.packageName)?.toBitmap(96, 96)?.asImageBitmap()
      }
    }
    val bitmap = icon
    if (bitmap != null) Image(bitmap, contentDescription = null, modifier = size)
    else Icon(painterResource(R.drawable.ic_launcher_foreground), contentDescription = null, modifier = size)
  } else {
    val glyph = when (lock.type) {
      LockType.FOLDER -> R.drawable.ic_folder
      else -> R.drawable.ic_network
    }
    Icon(painterResource(glyph), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = size)
  }
}

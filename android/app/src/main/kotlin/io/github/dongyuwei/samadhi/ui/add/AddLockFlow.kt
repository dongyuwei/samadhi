package io.github.dongyuwei.samadhi.ui.add

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.DateFormat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.folder.FolderScan
import io.github.dongyuwei.samadhi.gate.UnlockGate
import io.github.dongyuwei.samadhi.vault.SessionKeys
import io.github.dongyuwei.samadhi.locks.AppInfo
import io.github.dongyuwei.samadhi.locks.LockRecord
import io.github.dongyuwei.samadhi.locks.LockType
import io.github.dongyuwei.samadhi.shizuku.ShizukuState
import io.github.dongyuwei.samadhi.ui.GateSheet
import io.github.dongyuwei.samadhi.ui.LocalBusyFlow
import io.github.dongyuwei.samadhi.ui.LocalSnackbar
import io.github.dongyuwei.samadhi.ui.LockKind
import io.github.dongyuwei.samadhi.ui.MainViewModel
import io.github.dongyuwei.samadhi.ui.PasswordDialog
import io.github.dongyuwei.samadhi.ui.byteSize
import io.github.dongyuwei.samadhi.ui.errorText
import io.github.dongyuwei.samadhi.ui.fileCount
import io.github.dongyuwei.samadhi.ui.formatDateTime
import io.github.dongyuwei.samadhi.ui.lockKindLabel
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SHIZUKU_SETUP_URL = "https://shizuku.rikka.app/guide/setup/"

/** The shortest lock; long enough that "unlock" cannot be used as an undo. */
private const val MIN_LOCK_MILLIS = 60_000L

fun openUrl(context: Context, url: String) {
  try {
    context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
  } catch (e: Exception) {
    // No browser installed: nothing to open.
  }
}

/** Message text for code that runs outside composition. */
internal fun string(vm: MainViewModel, res: Int, vararg args: Any): String =
  vm.getApplication<Application>().getString(res, *args)

internal fun failureText(vm: MainViewModel, e: Throwable): String = errorText(vm.getApplication(), e)

internal fun kindOf(type: LockType): LockKind = when (type) {
  LockType.APP -> LockKind.APP
  LockType.FOLDER -> LockKind.FOLDER
  LockType.NETWORK -> LockKind.NETWORK
}

// ---- duration choice ----------------------------------------------------------------------

private class Preset(val labelRes: Int, val millis: Long, val labelArg: Long? = null)

/** Presets (design.md §9.5): the day steps from the brief, plus hours for apps and network. */
private fun presets(type: LockType): List<Preset> {
  val hour = 3_600_000L
  val day = 24 * hour
  val days = listOf(7L, 15L, 30L, 90L, 150L, 365L).map { d -> Preset(R.string.duration_nd, d * day, d) }
  if (type == LockType.FOLDER) return days
  return listOf(
    Preset(R.string.duration_1h, hour),
    Preset(R.string.duration_3h, 3 * hour),
    Preset(R.string.duration_6h, 6 * hour),
    Preset(R.string.duration_12h, 12 * hour),
  ) + days
}

/** Selection state shared by the create and the extend flows. Exactly one of the two is set. */
class DurationChoice {
  var millis by mutableStateOf<Long?>(null)
  var custom by mutableStateOf<Long?>(null)

  /** Absolute unlock time: a duration from [now], or the custom time. */
  fun unlockAt(now: Long): Long? = millis?.let { now + it } ?: custom
}

@Composable
fun rememberDurationChoice(): DurationChoice = remember { DurationChoice() }

/**
 * Presets plus a custom date and time. [earliest] is the first moment that
 * would make sense (now, or the lock's current deadline when extending).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DurationChooser(type: LockType, choice: DurationChoice, earliest: Long) {
  var showCustom by remember { mutableStateOf(false) }
  val tooEarly = stringResource(R.string.duration_in_past)
  val context = LocalContext.current

  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(stringResource(R.string.duration_title), style = MaterialTheme.typography.titleSmall)
    val chips: List<Pair<String, Long?>> = presets(type).map { preset ->
      val label = if (preset.labelArg != null) stringResource(preset.labelRes, preset.labelArg) else stringResource(preset.labelRes)
      label to preset.millis
    } + (stringResource(R.string.duration_custom) to null)
    // Three per row keeps long labels readable on a phone.
    chips.chunked(3).forEach { row ->
      Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, millis) in row) {
          val isCustom = millis == null
          FilterChip(
            selected = if (isCustom) choice.custom != null else choice.millis == millis,
            onClick = {
              if (isCustom) showCustom = true else {
                choice.custom = null
                choice.millis = millis
              }
            },
            label = { Text(label) },
          )
        }
      }
    }
  }

  if (showCustom) {
    CustomTimeDialog(
      onDismiss = { showCustom = false },
      onPicked = { epoch ->
        showCustom = false
        if (epoch > earliest) {
          choice.millis = null
          choice.custom = epoch
        } else {
          android.widget.Toast.makeText(context, tooEarly, android.widget.Toast.LENGTH_SHORT).show()
        }
      },
    )
  }
}

/**
 * Typed date and time in one dialog; the result is an absolute time. Input
 * mode rather than a calendar: it fits a dialog without scrolling, and the
 * field order follows the locale.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CustomTimeDialog(onDismiss: () -> Unit, onPicked: (Long) -> Unit) {
  val context = LocalContext.current
  val zone = ZoneId.systemDefault()
  val tomorrow = LocalDate.now(zone).plusDays(1)
  // selectedDateMillis is always UTC midnight of the day, whatever the zone.
  val date = rememberDatePickerState(
    initialSelectedDateMillis = tomorrow.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
    initialDisplayMode = DisplayMode.Input,
  )
  val time = rememberTimePickerState(initialHour = 9, initialMinute = 0, is24Hour = DateFormat.is24HourFormat(context))

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.duration_custom)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        DatePicker(state = date, showModeToggle = false, title = null)
        TimeInput(state = time)
      }
    },
    confirmButton = {
      TextButton(
        enabled = date.selectedDateMillis != null,
        onClick = {
          // selectedDateMillis is UTC midnight of the chosen day.
          val day = Instant.ofEpochMilli(date.selectedDateMillis!!).atZone(ZoneId.of("UTC")).toLocalDate()
          onPicked(day.atTime(time.hour, time.minute).atZone(zone).toInstant().toEpochMilli())
        },
      ) { Text(stringResource(R.string.confirm)) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

// ---- shared pieces ------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BackBar(title: String, onBack: () -> Unit) {
  TopAppBar(
    title = { Text(title) },
    navigationIcon = {
      IconButton(onClick = onBack) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
      }
    },
  )
}

/**
 * What to do when Shizuku is not ready: retry, allow, and how to start it.
 * [message] repeats the reason; leave it out where the caller already shows it.
 */
@Composable
internal fun ShizukuRequired(vm: MainViewModel, state: ShizukuState, message: Boolean = true) {
  val context = LocalContext.current
  Card(
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.errorContainer,
      contentColor = MaterialTheme.colorScheme.onErrorContainer,
    ),
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      if (message) {
        Text(
          when (state) {
            ShizukuState.NOT_INSTALLED -> stringResource(R.string.shizuku_not_installed)
            ShizukuState.NOT_RUNNING -> stringResource(R.string.shizuku_not_running)
            else -> stringResource(R.string.shizuku_no_permission)
          },
          style = MaterialTheme.typography.bodyMedium,
        )
      }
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

@Composable
private fun AppIcon(vm: MainViewModel, packageName: String) {
  val icon by produceState<ImageBitmap?>(initialValue = null, key1 = packageName) {
    value = withContext(Dispatchers.IO) { vm.c.appCatalog.icon(packageName)?.toBitmap(96, 96)?.asImageBitmap() }
  }
  val bitmap = icon
  if (bitmap != null) {
    Image(bitmap, contentDescription = null, modifier = Modifier.size(40.dp))
  } else {
    Icon(painterResource(R.drawable.ic_network), contentDescription = null, modifier = Modifier.size(40.dp))
  }
}

/** True when [password] is the vault password; the gate throttles wrong attempts. */
private suspend fun passwordIsRight(vm: MainViewModel, password: String): Boolean =
  vm.verifyPasswordOnly(password) is UnlockGate.PasswordResult.Accepted

// ---- step 1: what to lock --------------------------------------------------------------------

@Composable
fun AddAppScreen(vm: MainViewModel, onBack: () -> Unit, onNext: (List<AppInfo>) -> Unit) {
  val apps by produceState<List<AppInfo>?>(initialValue = null) { value = withContext(Dispatchers.IO) { vm.loadApps() } }
  var query by rememberSaveable { mutableStateOf("") }
  val selected = remember { mutableStateListOf<String>() }

  Scaffold(topBar = { BackBar(stringResource(R.string.pick_apps), onBack) }) { padding ->
    Column(Modifier.fillMaxSize().padding(padding)) {
      OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        label = { Text(stringResource(R.string.search)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
      )
      Spacer(Modifier.height(8.dp))
      val list = apps
      if (list == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
      } else {
        val filtered = list.filter {
          query.isBlank() || it.label.contains(query, ignoreCase = true) || it.packageName.contains(query, ignoreCase = true)
        }
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
          items(filtered, key = { it.packageName }) { app ->
            // The whole row toggles; the checkbox only shows the state.
            Row(
              verticalAlignment = Alignment.CenterVertically,
              modifier = Modifier.fillMaxWidth().toggleable(
                value = app.packageName in selected,
                role = Role.Checkbox,
                onValueChange = { on -> if (on) selected.add(app.packageName) else selected.remove(app.packageName) },
              ),
            ) {
              AppIcon(vm, app.packageName)
              Spacer(Modifier.width(12.dp))
              Column(Modifier.weight(1f)) {
                Text(app.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(app.packageName, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
              }
              Checkbox(checked = app.packageName in selected, onCheckedChange = null)
            }
          }
        }
      }
      Button(
        onClick = { onNext(list?.filter { it.packageName in selected } ?: emptyList()) },
        enabled = selected.isNotEmpty() && list != null,
        modifier = Modifier.fillMaxWidth().padding(16.dp),
      ) { Text(stringResource(R.string.next_with_count, selected.size)) }
    }
  }
}

@Composable
fun AddFolderScreen(vm: MainViewModel, onBack: () -> Unit, onNext: (Uri) -> Unit) {
  var chosen by remember { mutableStateOf<Uri?>(null) }
  var scan by remember { mutableStateOf<Result<FolderScan>?>(null) }
  val show = LocalSnackbar.current
  val context = LocalContext.current
  val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
    if (uri != null) {
      try {
        // Keep the grant: encryption and decryption run long after this screen is gone.
        vm.persistFolderGrant(uri)
        scan = null
        chosen = uri
      } catch (e: Exception) {
        show(errorText(context, e))
      }
    }
  }
  LaunchedEffect(chosen) { chosen?.let { scan = vm.scanFolder(it) } }
  val summary = scan?.getOrNull()

  SimplePage(
    title = stringResource(R.string.pick_folder),
    onBack = onBack,
    primaryEnabled = summary != null,
    primaryLabel = stringResource(R.string.next),
    onPrimary = { chosen?.let(onNext) },
  ) {
    Text(stringResource(R.string.folder_explain), style = MaterialTheme.typography.bodyMedium)
    OutlinedButton(onClick = { picker.launch(null) }) { Text(stringResource(R.string.choose_folder)) }
    if (chosen != null && scan == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    scan?.exceptionOrNull()?.let { Text(errorText(it), color = MaterialTheme.colorScheme.error) }
    if (chosen != null && summary != null) {
      Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
          Text(chosen!!.lastPathSegment?.substringAfter(':') ?: "", style = MaterialTheme.typography.titleMedium)
          Text(stringResource(R.string.folder_summary_plain, fileCount(summary.plainFiles), byteSize(summary.plainBytes)))
          if (summary.containers > 0) Text(stringResource(R.string.folder_summary_encrypted, fileCount(summary.containers)))
        }
      }
    }
  }
}

@Composable
fun AddNetworkScreen(vm: MainViewModel, onBack: () -> Unit, onNext: () -> Unit) {
  val shizuku by vm.shizuku.collectAsStateWithLifecycle()
  SimplePage(
    title = stringResource(R.string.lock_network),
    onBack = onBack,
    primaryEnabled = true,
    primaryLabel = stringResource(R.string.next),
    onPrimary = onNext,
  ) {
    Text(stringResource(R.string.network_explain), style = MaterialTheme.typography.bodyMedium)
    if (shizuku != ShizukuState.READY) ShizukuRequired(vm, shizuku)
  }
}

/** Frame with a back arrow, scrollable content and one primary button at the bottom. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SimplePage(
  title: String,
  onBack: () -> Unit,
  primaryEnabled: Boolean,
  primaryLabel: String,
  onPrimary: () -> Unit,
  content: @Composable () -> Unit,
) {
  Scaffold(topBar = { BackBar(title, onBack) }) { padding ->
    Column(Modifier.fillMaxSize().padding(padding).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
      Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        content()
      }
      Button(onClick = onPrimary, enabled = primaryEnabled, modifier = Modifier.fillMaxWidth()) { Text(primaryLabel) }
    }
  }
}

@Composable
private fun targetLabel(type: LockType, apps: List<AppInfo>, treeUri: Uri?): String = when (type) {
  LockType.APP -> apps.joinToString(", ") { it.label }
  // "primary:Download/Photos" → "Download/Photos"
  LockType.FOLDER -> treeUri?.lastPathSegment?.substringAfter(':') ?: stringResource(R.string.kind_folder)
  LockType.NETWORK -> stringResource(R.string.kind_network)
}

// ---- step 2: duration, warning, password ----------------------------------------------------------------

@Composable
fun PickDurationScreen(
  vm: MainViewModel,
  type: LockType,
  apps: List<AppInfo>,
  treeUri: Uri?,
  onBack: () -> Unit,
  onDone: () -> Unit,
) {
  val choice = rememberDurationChoice()
  val now by vm.ticking.collectAsStateWithLifecycle()
  val shizuku by vm.shizuku.collectAsStateWithLifecycle()
  val busy by LocalBusyFlow.current.collectAsStateWithLifecycle()
  val show = LocalSnackbar.current
  val scope = rememberCoroutineScope()
  val context = LocalContext.current
  var askPassword by remember { mutableStateOf(false) }   // app and network: password only
  var gateForFolder by remember { mutableStateOf(false) } // folder: the gate is the one confirmation

  val needsShizuku = type != LockType.FOLDER && shizuku != ShizukuState.READY
  val unlockAt = choice.unlockAt(now)?.coerceAtLeast(now + MIN_LOCK_MILLIS)

  fun startFolderLock(keys: SessionKeys, at: Long) {
    scope.launch {
      try {
        val uri = treeUri ?: return@launch
        val lock = vm.createFolderLock(uri, at).getOrThrow()
        vm.startEncrypt(lock, keys)
        show(string(vm, R.string.result_encrypting))
        onDone()
      } catch (e: Exception) {
        show(failureText(vm, e))
      }
    }
  }

  SimplePage(
    title = stringResource(R.string.lock_this, lockKindLabel(kindOf(type))),
    onBack = onBack,
    primaryEnabled = unlockAt != null && !needsShizuku && !busy,
    primaryLabel = stringResource(R.string.lock),
    onPrimary = {
      if (type == LockType.FOLDER) {
        // A session opened earlier in this same stint is not asked for again.
        val live = vm.liveSession()
        val at = unlockAt
        if (live != null && at != null) startFolderLock(live, at) else gateForFolder = true
      } else {
        askPassword = true
      }
    },
  ) {
    Text(targetLabel(type, apps, treeUri), style = MaterialTheme.typography.titleMedium)
    DurationChooser(type, choice, earliest = now + MIN_LOCK_MILLIS)
    if (unlockAt != null) {
      Text(stringResource(R.string.unlocks_at, formatDateTime(unlockAt)), style = MaterialTheme.typography.bodyLarge)
    }
    Card(
      colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
      ),
    ) { Text(stringResource(R.string.lock_warning), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium) }
    if (needsShizuku) ShizukuRequired(vm, shizuku)
  }

  // Apps and the network are locked with the password alone (an onlooker
  // must not be able to lock somebody's phone).
  if (askPassword && unlockAt != null) {
    PasswordDialog(
      title = stringResource(R.string.confirm_with_password),
      body = stringResource(R.string.lock_warning_short),
      confirmLabel = stringResource(R.string.lock),
      onDismiss = { askPassword = false },
      onSubmit = { password ->
        val ok = passwordIsRight(vm, password)
        if (ok) {
          scope.launch { createLock(vm, type, apps, treeUri, unlockAt, show, onDone = onDone) }
        }
        ok
      },
    )
  }

  // A folder lock is one gesture: the gate (password, then fingerprint) is
  // the only confirmation, and on success the lock is created and its files
  // start encrypting right away — the master key is why the gate is needed.
  if (gateForFolder && unlockAt != null) {
    GateSheet(
      vm = vm,
      onDismiss = { gateForFolder = false },
      onUnlocked = { keys ->
        gateForFolder = false
        // The session stays open: more locks or an "Encrypt now" within this
        // stint reuse it. It ends by itself when the app goes to background.
        startFolderLock(keys, unlockAt!!)
      },
    )
  }
}

private suspend fun createLock(
  vm: MainViewModel,
  type: LockType,
  apps: List<AppInfo>,
  treeUri: Uri?,
  unlockAt: Long,
  show: (String) -> Unit,
  onDone: () -> Unit,
) {
  when (type) {
    LockType.APP -> vm.lockApps(apps, unlockAt).fold(
      onSuccess = { show(string(vm, R.string.result_locked_apps, it.size)); onDone() },
      onFailure = { show(failureText(vm, it)) },
    )
    LockType.NETWORK -> vm.lockNetwork(unlockAt).fold(
      onSuccess = { show(string(vm, R.string.result_locked_network)); onDone() },
      onFailure = { show(failureText(vm, it)) },
    )
    // Reached only through the password dialog, never for folders.
    LockType.FOLDER -> error("A folder lock is created behind the gate")
  }
}

// ---- extend ------------------------------------------------------------------------------------------

/** From a lock card: only ever later, and never without the password. */
@Composable
fun ExtendDialog(vm: MainViewModel, lock: LockRecord, onDismiss: () -> Unit) {
  val choice = rememberDurationChoice()
  val now by vm.ticking.collectAsStateWithLifecycle()
  val busy by LocalBusyFlow.current.collectAsStateWithLifecycle()
  val show = LocalSnackbar.current
  val scope = rememberCoroutineScope()
  var askPassword by remember { mutableStateOf<Long?>(null) }
  val earliest = maxOf(now, lock.lockedUntil) + MIN_LOCK_MILLIS
  val later = choice.unlockAt(now)?.coerceAtLeast(earliest)

  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.extend_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.extend_body, formatDateTime(lock.lockedUntil)))
        DurationChooser(lock.type, choice, earliest = earliest)
        if (later != null) Text(stringResource(R.string.unlocks_at, formatDateTime(later)))
      }
    },
    confirmButton = {
      TextButton(enabled = later != null && !busy, onClick = { askPassword = later }) { Text(stringResource(R.string.extend)) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )

  askPassword?.let { at ->
    PasswordDialog(
      title = stringResource(R.string.confirm_with_password),
      onDismiss = { askPassword = null },
      onSubmit = { password ->
        val ok = passwordIsRight(vm, password)
        if (ok) {
          scope.launch {
            vm.extend(lock, at).fold(
              onSuccess = { show(string(vm, R.string.result_extended)) },
              onFailure = { show(failureText(vm, it)) },
            )
            onDismiss()
          }
        }
        ok
      },
    )
  }
}

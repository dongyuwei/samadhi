package io.github.dongyuwei.samadhi.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dongyuwei.samadhi.BuildConfig
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.shizuku.ShizukuState
import io.github.dongyuwei.samadhi.ui.GateSheet
import io.github.dongyuwei.samadhi.ui.LocalBusyFlow
import io.github.dongyuwei.samadhi.ui.LocalSnackbar
import io.github.dongyuwei.samadhi.ui.MainViewModel
import io.github.dongyuwei.samadhi.ui.add.ShizukuRequired
import io.github.dongyuwei.samadhi.ui.add.openUrl
import io.github.dongyuwei.samadhi.ui.errorText
import io.github.dongyuwei.samadhi.ui.rememberBiometricAuth
import io.github.dongyuwei.samadhi.ui.wasDismissed
import io.github.dongyuwei.samadhi.vault.SessionKeys
import kotlinx.coroutines.launch

private const val REPO_URL = "https://github.com/dongyuwei/samadhi"

/** Which dialog is open. The three that need a session start with the gate. */
private enum class Dialog { CHANGE_PASSWORD, SHOW_RECOVERY, RECOVER, RESET }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: MainViewModel, onBack: () -> Unit) {
  val shizuku by vm.shizuku.collectAsStateWithLifecycle()
  var dialog by remember { mutableStateOf<Dialog?>(null) }

  Scaffold(
    topBar = {
      TopAppBar(
        title = { Text(stringResource(R.string.settings)) },
        navigationIcon = {
          IconButton(onClick = onBack) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
          }
        },
      )
    },
  ) { padding ->
    Column(
      Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      SectionTitle(stringResource(R.string.settings_shizuku))
      ShizukuStatus(vm, shizuku)
      Spacer(Modifier.height(8.dp))

      SectionTitle(stringResource(R.string.settings_security))
      ClickRow(stringResource(R.string.change_password)) { dialog = Dialog.CHANGE_PASSWORD }
      ClickRow(stringResource(R.string.show_recovery_key)) { dialog = Dialog.SHOW_RECOVERY }
      ClickRow(stringResource(R.string.recover_access)) { dialog = Dialog.RECOVER }
      ClickRow(stringResource(R.string.reset_vault), danger = true) { dialog = Dialog.RESET }
      Spacer(Modifier.height(8.dp))

      SectionTitle(stringResource(R.string.settings_about))
      About()
    }
  }

  when (dialog) {
    Dialog.CHANGE_PASSWORD -> SessionFlow(vm, Dialog.CHANGE_PASSWORD, onClose = { dialog = null }) { keys, done ->
      ChangePasswordDialog(vm, keys, onClose = done)
    }
    Dialog.SHOW_RECOVERY -> SessionFlow(vm, Dialog.SHOW_RECOVERY, onClose = { dialog = null }) { keys, done ->
      ShowRecoveryDialog(vm, keys, onClose = done)
    }
    Dialog.RECOVER -> RecoverDialog(vm, onClose = { dialog = null })
    Dialog.RESET -> ResetVaultDialog(vm, onDone = { dialog = null }, onClose = { dialog = null })
    null -> Unit
  }
}

/** Opens the gate, and only then composes the dialog that needs the session. */
@Composable
private fun SessionFlow(vm: MainViewModel, tag: Dialog, onClose: () -> Unit, content: @Composable (SessionKeys, () -> Unit) -> Unit) {
  var keys by remember(tag) { mutableStateOf<SessionKeys?>(null) }
  val current = keys
  if (current == null) {
    GateSheet(vm, onDismiss = onClose, onUnlocked = { keys = it })
  } else {
    content(current) {
      vm.endSession()
      onClose()
    }
  }
}

@Composable
private fun SectionTitle(text: String) {
  Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun ClickRow(text: String, danger: Boolean = false, onClick: () -> Unit) {
  TextButton(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
    Text(
      text,
      color = if (danger) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
      style = MaterialTheme.typography.bodyLarge,
    )
  }
}

@Composable
private fun ShizukuStatus(vm: MainViewModel, state: ShizukuState) {
  val context = LocalContext.current
  val (color, text) = when (state) {
    ShizukuState.READY -> MaterialTheme.colorScheme.primary to stringResource(R.string.shizuku_ready)
    ShizukuState.NOT_INSTALLED -> MaterialTheme.colorScheme.error to stringResource(R.string.shizuku_not_installed)
    ShizukuState.NOT_RUNNING -> MaterialTheme.colorScheme.error to stringResource(R.string.shizuku_not_running)
    ShizukuState.NO_PERMISSION -> MaterialTheme.colorScheme.error to stringResource(R.string.shizuku_no_permission)
  }
  Card {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        androidx.compose.foundation.Canvas(Modifier.size(10.dp)) { drawCircle(color) }
        Text(text, style = MaterialTheme.typography.bodyLarge)
      }
      Text(stringResource(R.string.shizuku_explain), style = MaterialTheme.typography.bodySmall)
      if (state != ShizukuState.READY) ShizukuRequired(vm, state, message = false)
      if (state == ShizukuState.READY) {
        TextButton(onClick = { openUrl(context, "https://github.com/RikkaApps/Shizuku") }) { Text(stringResource(R.string.shizuku_project)) }
      }
    }
  }
}

@Composable
private fun About() {
  val context = LocalContext.current
  val stamp = listOf(BuildConfig.GIT_TAG, BuildConfig.VERSION_NAME, BuildConfig.GIT_HASH, BuildConfig.BUILD_DATE)
    .filter { it.isNotBlank() }
    .joinToString("-")
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.titleMedium)
    Text(stamp, style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { openUrl(context, REPO_URL) }) { Text(stringResource(R.string.open_repo)) }
  }
}

@Composable
private fun DialogFrame(
  title: String,
  onDismiss: () -> Unit,
  confirmEnabled: Boolean,
  onConfirm: () -> Unit,
  body: @Composable () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = body,
    confirmButton = { TextButton(onClick = onConfirm, enabled = confirmEnabled) { Text(stringResource(R.string.confirm)) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
  )
}

@Composable
private fun ChangePasswordDialog(vm: MainViewModel, keys: SessionKeys, onClose: () -> Unit) {
  val show = LocalSnackbar.current
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val busy by LocalBusyFlow.current.collectAsStateWithLifecycle()
  var password by remember { mutableStateOf("") }
  var confirm by remember { mutableStateOf("") }
  var error by remember { mutableStateOf<String?>(null) }
  val tooShort = stringResource(R.string.setup_password_too_short, 6)
  val mismatch = stringResource(R.string.setup_password_mismatch)
  val changed = stringResource(R.string.result_password_changed)

  DialogFrame(
    title = stringResource(R.string.change_password),
    onDismiss = onClose,
    confirmEnabled = !busy,
    onConfirm = {
      when {
        password.length < 6 -> error = tooShort
        password != confirm -> error = mismatch
        else -> scope.launch {
          vm.changePassword(keys, password).fold(
            onSuccess = { show(changed) },
            onFailure = { show(errorText(context, it)) },
          )
          onClose()
        }
      }
    },
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(stringResource(R.string.change_password_body), style = MaterialTheme.typography.bodySmall)
      OutlinedTextField(
        value = password, onValueChange = { password = it; error = null },
        label = { Text(stringResource(R.string.new_password)) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
      )
      OutlinedTextField(
        value = confirm, onValueChange = { confirm = it; error = null },
        label = { Text(stringResource(R.string.password_confirm)) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
      )
      if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
  }
}

@Composable
private fun ShowRecoveryDialog(vm: MainViewModel, keys: SessionKeys, onClose: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  val show = LocalSnackbar.current
  val context = LocalContext.current
  var key by remember { mutableStateOf<String?>(null) }
  androidx.compose.runtime.LaunchedEffect(keys) {
    vm.revealRecoveryKey(keys).fold(
      onSuccess = { key = it },
      onFailure = { show(errorText(context, it)) },
    )
  }
  val text = key
  AlertDialog(
    onDismissRequest = onClose,
    title = { Text(stringResource(R.string.show_recovery_key)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.setup_recovery_body), style = MaterialTheme.typography.bodySmall)
        SelectionContainer {
          Text(
            text?.replace('-', ' ') ?: "…",
            style = MaterialTheme.typography.titleMedium,
            fontFamily = FontFamily.Monospace,
          )
        }
      }
    },
    confirmButton = {
      TextButton(enabled = text != null, onClick = { text?.let { clipboard.setText(AnnotatedString(it)) }; onClose() }) {
        Text(stringResource(R.string.copy))
      }
    },
    dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.close)) } },
  )
}

/**
 * For when the Keystore key is gone for good (design.md §5.3): recovery key
 * plus password, then a fresh fingerprint share is bound to a new key.
 */
@Composable
private fun RecoverDialog(vm: MainViewModel, onClose: () -> Unit) {
  val show = LocalSnackbar.current
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val authenticate = rememberBiometricAuth()
  val busy by LocalBusyFlow.current.collectAsStateWithLifecycle()
  var password by remember { mutableStateOf("") }
  var recovery by remember { mutableStateOf("") }
  var working by remember { mutableStateOf(false) }
  val restored = stringResource(R.string.result_access_restored)

  /** Seals the new fingerprint share. The session's plaintext keys are wiped either way. */
  fun bind(keys: SessionKeys, cipher: javax.crypto.Cipher) {
    scope.launch {
      vm.rebindFingerprint(keys, cipher).fold(
        onSuccess = { show(restored) },
        onFailure = { show(errorText(context, it)) },
      )
      keys.wipe()
      working = false
      onClose()
    }
  }

  fun submit() {
    working = true
    scope.launch {
      val keys = vm.recover(password, recovery).getOrElse {
        working = false
        show(errorText(context, it))
        return@launch
      }
      // The old Keystore key is dead; drop it so the next cipher creates a fresh one.
      vm.resetBiometricKey()
      val cipher = try {
        vm.newBindCipher()
      } catch (e: Exception) {
        keys.wipe()
        working = false
        show(errorText(context, e))
        onClose()
        return@launch
      }
      if (!vm.needsFingerprint()) {
        bind(keys, cipher)
      } else {
        authenticate(cipher) { result ->
          result.onSuccess { bind(keys, it) }
            .onFailure {
              keys.wipe()
              working = false
              if (!wasDismissed(it)) show(errorText(context, it))
            }
        }
      }
    }
  }

  DialogFrame(
    title = stringResource(R.string.recover_access),
    onDismiss = { if (!working) onClose() },
    confirmEnabled = password.isNotEmpty() && recovery.isNotBlank() && !working && !busy,
    onConfirm = { submit() },
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(stringResource(R.string.recover_access_body), style = MaterialTheme.typography.bodySmall)
      OutlinedTextField(
        value = password, onValueChange = { password = it },
        label = { Text(stringResource(R.string.password)) }, singleLine = true,
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
      )
      OutlinedTextField(
        value = recovery, onValueChange = { recovery = it },
        label = { Text(stringResource(R.string.recovery_key)) }, singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier.fillMaxWidth(),
      )
    }
  }
}

/** Forget everything. Encrypted files stay encrypted, so this needs the recovery key and a tick. */
@Composable
fun ResetVaultDialog(vm: MainViewModel, onDone: () -> Unit, onClose: () -> Unit) {
  val show = LocalSnackbar.current
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val busy by LocalBusyFlow.current.collectAsStateWithLifecycle()
  var recovery by remember { mutableStateOf("") }
  var understood by remember { mutableStateOf(false) }
  val reset = stringResource(R.string.result_reset)

  DialogFrame(
    title = stringResource(R.string.reset_vault),
    onDismiss = onClose,
    confirmEnabled = recovery.isNotBlank() && understood && !busy,
    onConfirm = {
      scope.launch {
        vm.resetVault(recovery).fold(
          onSuccess = { show(reset) },
          onFailure = { show(errorText(context, it)) },
        )
        onDone()
      }
    },
  ) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(stringResource(R.string.reset_vault_body), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
      OutlinedTextField(
        value = recovery, onValueChange = { recovery = it },
        label = { Text(stringResource(R.string.recovery_key)) }, singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
        modifier = Modifier.fillMaxWidth(),
      )
      Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = understood, onCheckedChange = { understood = it })
        Text(stringResource(R.string.reset_vault_confirm), style = MaterialTheme.typography.bodySmall)
      }
    }
  }
}

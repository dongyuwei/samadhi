package io.github.dongyuwei.samadhi.ui.setup

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.crypto.wipe
import io.github.dongyuwei.samadhi.ui.MainViewModel
import io.github.dongyuwei.samadhi.ui.biometricAvailable
import io.github.dongyuwei.samadhi.ui.errorText
import io.github.dongyuwei.samadhi.ui.rememberBiometricAuth
import io.github.dongyuwei.samadhi.ui.wasDismissed
import io.github.dongyuwei.samadhi.vault.RecoveryKey
import io.github.dongyuwei.samadhi.vault.VaultManager
import kotlinx.coroutines.launch

private enum class Step { WELCOME, PASSWORD, FINGERPRINT, RECOVERY }

private const val MIN_PASSWORD_LENGTH = 6

/**
 * First-run wizard (design.md §11): password, fingerprint, recovery key. The
 * vault only exists once the fingerprint share has been sealed, and the wizard
 * does not finish before the recovery key has been shown.
 */
@Composable
fun SetupFlow(vm: MainViewModel, onDone: () -> Unit) {
  var step by remember { mutableStateOf(Step.WELCOME) }
  // Plaintext secrets for the vault being created; only alive while the wizard runs.
  var pending by remember { mutableStateOf<VaultManager.Setup?>(null) }
  var recoveryText by remember { mutableStateOf<String?>(null) }

  DisposableEffect(Unit) {
    onDispose {
      pending?.let { it.shareA.wipe(); it.shareB.wipe(); it.masterKey.wipe(); it.recoveryKey.wipe() }
    }
  }

  when (step) {
    Step.WELCOME -> Welcome { step = Step.PASSWORD }
    Step.PASSWORD -> PasswordStep(vm) { setup ->
      recoveryText = RecoveryKey.format(setup.recoveryKey)
      setup.recoveryKey.wipe()
      pending = setup
      step = Step.FINGERPRINT
    }
    Step.FINGERPRINT -> FingerprintStep(
      vm,
      setup = checkNotNull(pending),
      onBound = { pending = null; step = Step.RECOVERY },
    )
    Step.RECOVERY -> RecoveryStep(
      recoveryText = checkNotNull(recoveryText),
      onSaved = {
        vm.markRecoveryKeySaved()
        recoveryText = null
        onDone()
      },
    )
  }
}

@Composable
private fun WizardPage(
  title: String,
  body: String,
  content: @Composable () -> Unit = {},
  actions: @Composable () -> Unit,
) {
  Column(
    Modifier
      .fillMaxSize()
      .verticalScroll(rememberScrollState())
      .padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Text(title, style = MaterialTheme.typography.headlineMedium)
    Text(body, style = MaterialTheme.typography.bodyMedium)
    content()
    Spacer(Modifier.weight(1f, fill = false))
    actions()
  }
}

@Composable
private fun Welcome(onNext: () -> Unit) {
  WizardPage(
    title = stringResource(R.string.setup_welcome_title),
    body = stringResource(R.string.setup_welcome_body),
    actions = {
      Button(onClick = onNext, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.get_started)) }
    },
  )
}

@Composable
private fun PasswordStep(vm: MainViewModel, onNext: (VaultManager.Setup) -> Unit) {
  var password by rememberSaveable { mutableStateOf("") }
  var confirm by rememberSaveable { mutableStateOf("") }
  var error by remember { mutableStateOf<String?>(null) }
  var working by remember { mutableStateOf(false) }
  val tooShort = stringResource(R.string.setup_password_too_short, MIN_PASSWORD_LENGTH)
  val mismatch = stringResource(R.string.setup_password_mismatch)
  val scope = rememberCoroutineScope()
  val context = LocalContext.current

  fun submit() {
    when {
      password.length < MIN_PASSWORD_LENGTH -> error = tooShort
      password != confirm -> error = mismatch
      else -> {
        working = true
        error = null
        scope.launch {
          vm.prepareSetup(password)
            .onSuccess { onNext(it) }
            .onFailure { error = errorText(context, it) }
          working = false
        }
      }
    }
  }

  WizardPage(
    title = stringResource(R.string.setup_password_title),
    body = stringResource(R.string.setup_password_body),
    content = {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
          value = password,
          onValueChange = { password = it; error = null },
          label = { Text(stringResource(R.string.password)) },
          singleLine = true,
          enabled = !working,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
          value = confirm,
          onValueChange = { confirm = it; error = null },
          label = { Text(stringResource(R.string.password_confirm)) },
          singleLine = true,
          enabled = !working,
          isError = error != null,
          visualTransformation = PasswordVisualTransformation(),
          modifier = Modifier.fillMaxWidth(),
        )
        if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
      }
    },
    actions = {
      Button(onClick = { submit() }, enabled = !working && password.isNotEmpty() && confirm.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
        if (working) CircularProgressIndicator(Modifier.height(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.continue_label))
      }
    },
  )
}

@Composable
private fun FingerprintStep(vm: MainViewModel, setup: VaultManager.Setup, onBound: () -> Unit) {
  val context = LocalContext.current
  val authenticate = rememberBiometricAuth()
  val needsFingerprint = vm.needsFingerprint()
  val available = biometricAvailable(context)
  var error by remember { mutableStateOf<String?>(null) }
  var working by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  fun bind(cipher: javax.crypto.Cipher) {
    scope.launch {
      vm.bindAndInstall(setup, cipher)
        .onSuccess { onBound() }
        .onFailure { working = false; error = errorText(context, it) }
    }
  }

  fun start() {
    working = true
    error = null
    if (!needsFingerprint) {
      bind(vm.newBindCipher())
      return
    }
    val cipher = try {
      vm.newBindCipher()
    } catch (e: Exception) {
      working = false
      error = errorText(context, e)
      return
    }
    authenticate(cipher) { result ->
      result.onSuccess { bind(it) }
        .onFailure {
          working = false
          if (!wasDismissed(it)) error = errorText(context, it)
        }
    }
  }

  WizardPage(
    title = stringResource(R.string.setup_fingerprint_title),
    body = if (needsFingerprint) stringResource(R.string.setup_fingerprint_body) else stringResource(R.string.setup_password_only_body),
    content = {
      if (needsFingerprint && !available) {
        Card {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.setup_no_fingerprint), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = {
              context.startActivity(Intent(Settings.ACTION_BIOMETRIC_ENROLL))
            }) {
              Text(stringResource(R.string.setup_enroll_fingerprint))
            }
          }
        }
      }
      if (error != null) Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    },
    actions = {
      Button(
        onClick = { start() },
        enabled = !working && (!needsFingerprint || available),
        modifier = Modifier.fillMaxWidth(),
      ) {
        if (working) CircularProgressIndicator(Modifier.height(18.dp), strokeWidth = 2.dp) else Text(stringResource(R.string.setup_bind_fingerprint))
      }
    },
  )
}

@Composable
private fun RecoveryStep(recoveryText: String, onSaved: () -> Unit) {
  val clipboard = LocalClipboardManager.current
  val copied = stringResource(R.string.copied)
  val context = LocalContext.current

  WizardPage(
    title = stringResource(R.string.setup_recovery_title),
    body = stringResource(R.string.setup_recovery_body),
    content = {
      Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
          SelectionContainer {
            Text(
              recoveryText.chunked(4).joinToString("  "),
              style = MaterialTheme.typography.titleMedium,
              fontFamily = FontFamily.Monospace,
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
              clipboard.setText(AnnotatedString(recoveryText))
              android.widget.Toast.makeText(context, copied, android.widget.Toast.LENGTH_SHORT).show()
            }) { Text(stringResource(R.string.copy)) }
            OutlinedButton(onClick = { context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, recoveryText), null)) }) {
              Text(stringResource(R.string.share))
            }
          }
        }
      }
    },
    actions = {
      Button(onClick = onSaved, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.setup_recovery_saved)) }
    },
  )
}

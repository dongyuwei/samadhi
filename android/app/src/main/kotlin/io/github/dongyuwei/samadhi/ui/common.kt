package io.github.dongyuwei.samadhi.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.gate.UnlockGate
import io.github.dongyuwei.samadhi.locks.StillLockedException
import io.github.dongyuwei.samadhi.locks.UnsuspendableAppsException
import io.github.dongyuwei.samadhi.shizuku.PrivilegedException
import io.github.dongyuwei.samadhi.storage.TamperedException
import io.github.dongyuwei.samadhi.vault.BiometricKeyInvalidatedException
import io.github.dongyuwei.samadhi.vault.SessionKeys
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.text.SimpleDateFormat
import java.util.Locale
import javax.crypto.Cipher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Shows one-line messages from anywhere in the UI. */
val LocalSnackbar = staticCompositionLocalOf<(String) -> Unit> { error("No snackbar host") }

/** The view model's busy flag, for widgets that are not handed the view model. */
val LocalBusyFlow = staticCompositionLocalOf<StateFlow<Boolean>> { MutableStateFlow(false) }

/** Turns an exception into something a person can act on. */
@Composable
fun errorText(e: Throwable): String = errorText(LocalContext.current, e)

/** Same as the composable [errorText], for callbacks and coroutines. */
fun errorText(context: Context, e: Throwable): String = when (e) {
  is StillLockedException -> context.getString(R.string.error_still_locked)
  is TamperedException -> context.getString(R.string.error_tampered)
  is PrivilegedException -> context.getString(R.string.error_shizuku_with, e.message ?: "")
  is UnsuspendableAppsException -> context.getString(R.string.error_cannot_lock_apps, e.labels.joinToString(", "))
  is BiometricKeyInvalidatedException -> context.getString(R.string.error_fingerprint_invalidated)
  else -> e.message?.takeIf { it.isNotBlank() }?.let { context.getString(R.string.error_with_details, it) }
    ?: context.getString(R.string.error_generic)
}

/**
 * Medium date and short time the way this device shows them. Built from the
 * system's own patterns because Java's localized formats follow the locale
 * and ignore the 12/24-hour setting.
 */
private fun dateTimeFormat(context: Context): DateTimeFormatter {
  val date = (android.text.format.DateFormat.getDateFormat(context) as SimpleDateFormat).toPattern()
  val time = (android.text.format.DateFormat.getTimeFormat(context) as SimpleDateFormat).toPattern()
  return DateTimeFormatter.ofPattern("$date $time", Locale.getDefault())
}

/** For callbacks and coroutines; composables should call [formatDateTime]. */
fun formatDateTime(context: Context, epochMillis: Long): String =
  dateTimeFormat(context).format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))

@Composable
fun formatDateTime(epochMillis: Long): String {
  val context = LocalContext.current
  val format = remember(context) { dateTimeFormat(context) }
  return format.format(Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault()))
}

/** "2d 3h 04m", "3h 04m" or "4m" for a duration that is still running; never shorter than "1m". */
@Composable
fun countdown(remainingMs: Long): String {
  val totalMinutes = remainingMs / 60_000
  val days = totalMinutes / (24 * 60)
  val hours = totalMinutes % (24 * 60) / 60
  val minutes = totalMinutes % 60
  return when {
    days > 0 -> stringResource(R.string.countdown_days, days, hours, minutes)
    hours > 0 -> stringResource(R.string.countdown_hours, hours, minutes)
    // Rounded up, so the last minute reads "1m" right up to the deadline.
    else -> stringResource(R.string.countdown_minutes, (remainingMs + 59_999) / 60_000)
  }
}

@Composable
fun fileCount(count: Int): String =
  if (count == 1) stringResource(R.string.file_one) else stringResource(R.string.file_many, count)

/** "12 B", "3.40 MB", "120 MB", "1.20 GB". */
@Composable
fun byteSize(bytes: Long): String {
  val units = listOf("B", "KB", "MB", "GB", "TB")
  var value = bytes.toDouble()
  var unit = 0
  while (value >= 1024 && unit < units.lastIndex) {
    value /= 1024
    unit++
  }
  return if (unit == 0) "$bytes B" else {
    val text = String.format(Locale.getDefault(), if (value >= 100) "%.0f" else "%.2f", value)
    stringResource(R.string.size_with_unit, text, units[unit])
  }
}

/**
 * The activity behind whatever context composition was handed. Inside a
 * dialog or a bottom sheet that context is a themed wrapper around the
 * activity, not the activity itself.
 */
fun Context.findActivity(): FragmentActivity? {
  var context: Context = this
  while (true) {
    if (context is FragmentActivity) return context
    context = (context as? ContextWrapper)?.baseContext ?: return null
  }
}

/** Whether a strong biometric is enrolled, which the Keystore key requires. */
fun biometricAvailable(context: Context): Boolean =
  BiometricManager.from(context).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) ==
    BiometricManager.BIOMETRIC_SUCCESS

/** The prompt failed for a reason other than the user dismissing it. */
class BiometricFailed(val errorCode: Int, message: String) : Exception(message)

/** A dismissed prompt is not a failure the user needs to read about. */
fun wasDismissed(failure: Throwable?): Boolean {
  val code = (failure as? BiometricFailed)?.errorCode
  return code == BiometricPrompt.ERROR_USER_CANCELED || code == BiometricPrompt.ERROR_NEGATIVE_BUTTON
}

/**
 * Wires a BiometricPrompt to the hosting activity. The returned function starts
 * an authentication for a [Cipher] and reports the authorised cipher, or a
 * failure, exactly once.
 */
@Composable
fun rememberBiometricAuth(): (Cipher, (Result<Cipher>) -> Unit) -> Unit {
  val activity = checkNotNull(LocalContext.current.findActivity()) { "The biometric prompt needs the activity" }
  val title = stringResource(R.string.biometric_title)
  val subtitle = stringResource(R.string.biometric_subtitle)
  val cancel = stringResource(R.string.cancel)
  // Holds the callback between starting the prompt and its result.
  val pending = remember { arrayOfNulls<(Result<Cipher>) -> Unit>(1) }
  val promptInfo = remember(title, subtitle, cancel) {
    BiometricPrompt.PromptInfo.Builder()
      .setTitle(title)
      .setSubtitle(subtitle)
      .setNegativeButtonText(cancel)
      .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_STRONG)
      .setConfirmationRequired(false)
      .build()
  }
  val prompt = remember(activity, promptInfo) {
    BiometricPrompt(activity, ContextCompat.getMainExecutor(activity), object : BiometricPrompt.AuthenticationCallback() {
      override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
        val cipher = result.cryptoObject?.cipher
        dispatch(if (cipher != null) Result.success(cipher) else Result.failure(BiometricFailed(0, "No cipher")))
      }

      override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
        dispatch(Result.failure(BiometricFailed(errorCode, errString.toString())))
      }

      private fun dispatch(result: Result<Cipher>) {
        val callback = pending[0]
        pending[0] = null
        callback?.invoke(result)
      }
    })
  }
  return remember(prompt, promptInfo) {
    { cipher, callback ->
      pending[0] = callback
      prompt.authenticate(promptInfo, BiometricPrompt.CryptoObject(cipher))
    }
  }
}

@Composable
private fun PasswordField(
  value: String,
  onValueChange: (String) -> Unit,
  onDone: () -> Unit,
  enabled: Boolean,
  isError: Boolean = false,
) {
  OutlinedTextField(
    value = value,
    onValueChange = onValueChange,
    label = { Text(stringResource(R.string.password)) },
    singleLine = true,
    enabled = enabled,
    isError = isError,
    visualTransformation = PasswordVisualTransformation(),
    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
    keyboardActions = KeyboardActions(onDone = { onDone() }),
    modifier = Modifier.fillMaxWidth(),
  )
}

/**
 * Asks for the password alone. Used for actions that must not happen by
 * accident, such as creating or extending a lock; [onSubmit] returns whether
 * the password was right.
 */
@Composable
fun PasswordDialog(
  title: String,
  body: String? = null,
  confirmLabel: String = stringResource(R.string.confirm),
  onDismiss: () -> Unit,
  onSubmit: suspend (String) -> Boolean,
) {
  var password by rememberSaveable { mutableStateOf("") }
  var working by remember { mutableStateOf(false) }
  var rejected by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()
  val keyboard = LocalSoftwareKeyboardController.current

  fun submit() {
    if (password.isEmpty() || working) return
    working = true
    scope.launch {
      val ok = onSubmit(password)
      working = false
      if (ok) {
        keyboard?.hide()
        onDismiss()
      } else {
        rejected = true
      }
    }
  }

  AlertDialog(
    onDismissRequest = { if (!working) onDismiss() },
    title = { Text(title) },
    text = {
      Column {
        if (body != null) {
          Text(body, style = MaterialTheme.typography.bodyMedium)
          Spacer(Modifier.height(12.dp))
        }
        PasswordField(password, { password = it; rejected = false }, { submit() }, enabled = !working, isError = rejected)
        if (rejected) {
          Spacer(Modifier.height(8.dp))
          Text(
            stringResource(R.string.error_wrong_password),
            color = MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall,
          )
        }
      }
    },
    confirmButton = {
      Button(onClick = { submit() }, enabled = password.isNotEmpty() && !working) { Text(confirmLabel) }
    },
    dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text(stringResource(R.string.cancel)) } },
  )
}

/**
 * The two-factor gate (design.md §5.5): password first, then fingerprint. On
 * success [onUnlocked] receives the session; the caller ends it when done.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GateSheet(vm: MainViewModel, onDismiss: () -> Unit, onUnlocked: (SessionKeys) -> Unit) {
  val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
  ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
    GateContent(vm, onUnlocked)
  }
}

@Composable
private fun GateContent(vm: MainViewModel, onUnlocked: (SessionKeys) -> Unit) {
  var password by rememberSaveable { mutableStateOf("") }
  var working by remember { mutableStateOf(false) }
  var error by remember { mutableStateOf<String?>(null) }
  val authenticate = rememberBiometricAuth()
  val keyboard = LocalSoftwareKeyboardController.current
  val scope = rememberCoroutineScope()
  val needsFingerprint = vm.needsFingerprint()
  val wrongPassword = stringResource(R.string.error_wrong_password)
  val unavailable = stringResource(R.string.error_unavailable)
  val context = LocalContext.current

  fun fail(e: Throwable) {
    working = false
    error = errorText(context, e)
  }

  fun finish(cipher: Cipher) {
    vm.completeUnlock(cipher)
      .onSuccess {
        keyboard?.hide()
        onUnlocked(it)
      }
      .onFailure { fail(it) }
  }

  fun submit() {
    if (password.isEmpty() || working) return
    working = true
    error = null
    scope.launch {
      when (val result = vm.submitPassword(password)) {
        UnlockGate.PasswordResult.Accepted -> if (needsFingerprint) {
          val cipher = try {
            vm.newUnlockCipher()
          } catch (e: Exception) {
            fail(e)
            return@launch
          }
          authenticate(cipher) { outcome ->
            outcome.onSuccess { finish(it) }
              .onFailure {
                if (wasDismissed(it)) working = false else fail(it)
              }
          }
        } else {
          finish(vm.newUnlockCipher())
        }
        UnlockGate.PasswordResult.Rejected -> {
          working = false
          error = wrongPassword
        }
        is UnlockGate.PasswordResult.Throttled -> {
          working = false
          error = context.getString(R.string.error_throttled, formatDateTime(context, result.retryAt))
        }
        UnlockGate.PasswordResult.Unavailable -> {
          working = false
          error = unavailable
        }
      }
    }
  }

  Column(Modifier.padding(horizontal = 24.dp).padding(bottom = 32.dp)) {
    Text(stringResource(R.string.gate_title), style = MaterialTheme.typography.titleLarge)
    Spacer(Modifier.height(8.dp))
    Text(
      if (needsFingerprint) stringResource(R.string.gate_body_with_fingerprint) else stringResource(R.string.gate_body_password_only),
      style = MaterialTheme.typography.bodyMedium,
    )
    Spacer(Modifier.height(16.dp))
    PasswordField(password, { password = it }, { submit() }, enabled = !working, isError = error != null)
    if (error != null) {
      Spacer(Modifier.height(8.dp))
      Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    Spacer(Modifier.height(16.dp))
    Button(onClick = { submit() }, enabled = password.isNotEmpty() && !working, modifier = Modifier.fillMaxWidth()) {
      if (working) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
      } else {
        Text(stringResource(R.string.gate_unlock))
      }
    }
  }
}

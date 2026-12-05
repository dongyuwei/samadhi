package io.github.dongyuwei.samadhi

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.dongyuwei.samadhi.ui.AppRoot
import io.github.dongyuwei.samadhi.ui.LocalBusyFlow
import io.github.dongyuwei.samadhi.ui.MainViewModel
import io.github.dongyuwei.samadhi.ui.setup.SetupFlow
import io.github.dongyuwei.samadhi.ui.settings.ResetVaultDialog
import io.github.dongyuwei.samadhi.ui.theme.SamadhiTheme

// FragmentActivity, not ComponentActivity: BiometricPrompt needs a FragmentManager.
class MainActivity : FragmentActivity() {
  private val vm: MainViewModel by viewModels()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      SamadhiTheme {
        CompositionLocalProvider(LocalBusyFlow provides vm.busy) { Root(vm) }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    // Back on screen: re-check the world (design.md §7.3, §9.2).
    vm.onForeground()
  }

  override fun onStop() {
    // The moment the app leaves the screen, nothing in memory proves who the user is.
    vm.endSession()
    super.onStop()
  }
}

@Composable
private fun Root(vm: MainViewModel) {
  val vaultReady by vm.vaultReady.collectAsStateWithLifecycle()
  val tampered = remember { vm.tampered() }
  AskForNotifications()

  when {
    // Fail closed: with untrustworthy lock data the only way out is a full reset.
    tampered -> TamperedScreen(vm)
    !vaultReady -> SetupFlow(vm)
    else -> AppRoot(vm)
  }
}

@Composable
private fun TamperedScreen(vm: MainViewModel) {
  var confirmReset by remember { mutableStateOf(false) }
  Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
    verticalArrangement = Arrangement.spacedBy(16.dp),
  ) {
    Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineMedium)
    Card(
      colors = CardDefaults.cardColors(
        containerColor = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
      ),
    ) { Text(stringResource(R.string.tampered_body), Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium) }
    TextButton(onClick = { confirmReset = true }) { Text(stringResource(R.string.reset_vault)) }
  }
  if (confirmReset) ResetVaultDialog(vm, onDone = { confirmReset = false }, onClose = { confirmReset = false })
}

/** The watchdog and folder jobs are foreground services; on Android 13+ their notification needs consent. */
@Composable
private fun AskForNotifications() {
  if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
  val context = androidx.compose.ui.platform.LocalContext.current
  val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
  LaunchedEffect(Unit) {
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
      launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
  }
}

package io.github.dongyuwei.samadhi.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import io.github.dongyuwei.samadhi.R
import io.github.dongyuwei.samadhi.locks.AppInfo
import io.github.dongyuwei.samadhi.locks.LockType
import io.github.dongyuwei.samadhi.ui.add.AddAppScreen
import io.github.dongyuwei.samadhi.ui.add.AddFolderScreen
import io.github.dongyuwei.samadhi.ui.add.AddNetworkScreen
import io.github.dongyuwei.samadhi.ui.add.PickDurationScreen
import io.github.dongyuwei.samadhi.ui.home.HomeScreen
import io.github.dongyuwei.samadhi.ui.settings.SettingsScreen
import kotlinx.coroutines.launch

/** Where the user is. A plain back stack; nothing here is persisted. */
sealed interface Screen {
  data object Home : Screen
  data object Settings : Screen
  data object AddApp : Screen
  data object AddFolder : Screen
  data object AddNetwork : Screen

  /** Second step of every "add lock" flow: pick the duration, confirm, lock. */
  data class PickDuration(val type: LockType, val apps: List<AppInfo> = emptyList(), val treeUri: android.net.Uri? = null) : Screen
}

/** The lock picker that opens from the floating action button. */
enum class LockKind { APP, FOLDER, NETWORK }

@Composable
fun lockKindLabel(kind: LockKind): String = when (kind) {
  LockKind.APP -> stringResource(R.string.kind_app)
  LockKind.FOLDER -> stringResource(R.string.kind_folder)
  LockKind.NETWORK -> stringResource(R.string.kind_network)
}

@Composable
fun AppRoot(vm: MainViewModel) {
  val stack = remember { mutableStateListOf<Screen>(Screen.Home) }
  val snackbar = remember { SnackbarHostState() }
  val scope = rememberCoroutineScope()
  val showMessage: (String) -> Unit = { message ->
    scope.launch {
      snackbar.currentSnackbarData?.dismiss()
      // Results such as "4 files encrypted" are what the user did this for; give them time to read it.
      snackbar.showSnackbar(message, duration = SnackbarDuration.Long)
    }
  }
  val back: () -> Unit = { if (stack.size > 1) stack.removeAt(stack.lastIndex) }
  val open: (Screen) -> Unit = { stack.add(it) }

  BackHandler(enabled = stack.size > 1, onBack = back)

  CompositionLocalProvider(LocalSnackbar provides showMessage, LocalBusyFlow provides vm.busy) {
    Scaffold(
      snackbarHost = { SnackbarHost(snackbar) },
      contentWindowInsets = androidx.compose.foundation.layout.WindowInsets(0, 0, 0, 0),
    ) { padding ->
      Box(Modifier.padding(padding).consumeWindowInsets(padding)) {
        when (val screen = stack.last()) {
          Screen.Home -> HomeScreen(vm, onOpen = open)
          Screen.Settings -> SettingsScreen(vm, onBack = back)
          Screen.AddApp -> AddAppScreen(vm, onBack = back, onNext = { open(Screen.PickDuration(LockType.APP, apps = it)) })
          Screen.AddFolder -> AddFolderScreen(vm, onBack = back, onNext = { open(Screen.PickDuration(LockType.FOLDER, treeUri = it)) })
          Screen.AddNetwork -> AddNetworkScreen(vm, onBack = back, onNext = { open(Screen.PickDuration(LockType.NETWORK)) })
          is Screen.PickDuration -> PickDurationScreen(
            vm,
            type = screen.type,
            apps = screen.apps,
            treeUri = screen.treeUri,
            onBack = back,
            onDone = {
              // Leave the whole "add lock" flow, not just the last screen.
              while (stack.size > 1) stack.removeAt(stack.lastIndex)
            },
          )
        }
      }
    }
  }
}

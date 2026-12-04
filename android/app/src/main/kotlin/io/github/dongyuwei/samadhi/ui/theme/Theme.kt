package io.github.dongyuwei.samadhi.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Deep indigo primary with a saffron accent, matching the launcher icon.
private val Indigo = Color(0xFF393870)
private val IndigoDark = Color(0xFFC3C1FF)
private val Saffron = Color(0xFF7A5A00)
private val SaffronDark = Color(0xFFF4C95D)

private val DarkColorScheme = darkColorScheme(
  primary = IndigoDark,
  secondary = SaffronDark,
)

private val LightColorScheme = lightColorScheme(
  primary = Indigo,
  secondary = Saffron,
)

@Composable
fun SamadhiTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  // Dynamic color is available on Android 12+
  dynamicColor: Boolean = true,
  content: @Composable () -> Unit
) {
  val colorScheme = when {
    dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
      val context = LocalContext.current
      if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    }
    darkTheme -> DarkColorScheme
    else -> LightColorScheme
  }

  MaterialTheme(
    colorScheme = colorScheme,
    content = content
  )
}

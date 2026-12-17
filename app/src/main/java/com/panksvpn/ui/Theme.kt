package com.panksvpn.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import com.wdtt.plus.WDTTTypography

/** One look for both apps. */
val Violet = Color(0xFFB453F7)
val Indigo = Color(0xFF5524F5)
val Good = Color(0xFF55D6A0)
val Warn = Color(0xFFFFB75E)
private val Scheme = darkColorScheme(
    primary = Color(0xFFC88BFF), onPrimary = Color(0xFF24004A), primaryContainer = Color(0xFF3A1A78), onPrimaryContainer = Color(0xFFEBDCFF),
    secondary = Color(0xFFB7A6F5), secondaryContainer = Color(0xFF2B1D57), onSecondaryContainer = Color(0xFFE6DEFF),
    background = Color(0xFF07040F), onBackground = Color(0xFFF1EDF9), surface = Color(0xFF120C22), onSurface = Color(0xFFF1EDF9),
    surfaceVariant = Color(0xFF1C1433), onSurfaceVariant = Color(0xFFB5AACB), outline = Color(0xFF5A4C7C), outlineVariant = Color(0xFF2B2145),
    error = Color(0xFFFF9C93), errorContainer = Color(0xFF5A1712), onErrorContainer = Color(0xFFFFDAD5),
)

@Composable
fun PanksTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = Scheme, typography = WDTTTypography, content = content)

package com.anurag.jack.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val JackColors = darkColorScheme(
    primary = ElectricBlue,
    onPrimary = Midnight,
    background = Midnight,
    onBackground = Color(0xFFECF4FF),
    surface = Panel,
    onSurface = Color(0xFFECF4FF),
    onSurfaceVariant = Muted,
    outline = Color(0xFF293A50)
)

@Composable
fun JACKTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = JackColors, typography = Typography, content = content)
}

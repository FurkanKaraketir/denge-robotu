package com.dengerobotu.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val Green = Color(0xFF1E7D4F)
val GreenLight = Color(0xFF4CC38A)
val Red = Color(0xFFB3261E)
val RedLight = Color(0xFFFF6B5E)
val Amber = Color(0xFFE0A100)
val Blue = Color(0xFF2F6FD0)

private val Light = lightColorScheme(
    primary = Color(0xFF1E6F5C),
    secondary = Color(0xFF3D6373),
    tertiary = Color(0xFF7A5900),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF7FD6BB),
    secondary = Color(0xFFA5CDDE),
    tertiary = Color(0xFFF2C14E),
    background = Color(0xFF101418),
    surface = Color(0xFF101418),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

@Composable
fun okColor() = if (isSystemInDarkTheme()) GreenLight else Green

@Composable
fun badColor() = if (isSystemInDarkTheme()) RedLight else Red

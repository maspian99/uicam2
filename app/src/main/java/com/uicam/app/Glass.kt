package com.uicam.app

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Varian "plain": kaca gradasi tanpa library (toolchain lama, minSdk 21). */
@Stable
class GlassState {
    var real by mutableStateOf(true)
}

@Composable
fun rememberGlassState(): GlassState = remember { GlassState() }

val LocalGlass = staticCompositionLocalOf { GlassState() }

const val GLASS_ENGINE = "gradasi (varian plain, tanpa library)"

/** Tidak ada sampling di varian ini. */
fun Modifier.glassSource(state: GlassState): Modifier = this

@Composable
fun Modifier.glass(corner: Dp = 24.dp, tint: Color = Color(0xFF1C1C1E).copy(alpha = 0.45f)): Modifier =
    fallbackGlass(corner, tint)

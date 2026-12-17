package com.uicam.app

import android.os.Build
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.fletchmckee.liquid.LiquidState
import io.github.fletchmckee.liquid.liquefiable
import io.github.fletchmckee.liquid.liquid
import io.github.fletchmckee.liquid.rememberLiquidState

/**
 * Varian "liquid": library io.github.fletchmckee.liquid 1.1.1 (AGSL RuntimeShader).
 * - Preview kamera ditandai liquefiable -> disampel real-time oleh semua kapsul kaca.
 * - Android 13+ : refraksi + dispersi + frost penuh. Android 12 (API 31-32): frost + edge saja.
 * - Android 11 ke bawah, atau saklar "Kaca nyata" mati: kaca gradasi cadangan.
 */
@Stable
class GlassState(val liquid: LiquidState) {
    var real by mutableStateOf(true)
}

@Composable
fun rememberGlassState(): GlassState {
    val l = rememberLiquidState()
    return remember(l) { GlassState(l) }
}

val LocalGlass = staticCompositionLocalOf<GlassState> { error("GlassState belum disediakan") }

const val GLASS_ENGINE = "Liquid 1.1.1 (AGSL RuntimeShader)"

/** Tandai sumber yang disampel. JANGAN pasang pada induk dari node yang memakai glass(). */
fun Modifier.glassSource(state: GlassState): Modifier = this.liquefiable(state.liquid)

@Composable
fun Modifier.glass(corner: Dp = 24.dp, tint: Color = Color(0xFF1C1C1E).copy(alpha = 0.45f)): Modifier {
    val gs = LocalGlass.current
    return if (Build.VERSION.SDK_INT >= 31 && gs.real) {
        val glassShape = if (corner >= 100.dp) CircleShape else RoundedCornerShape(corner)
        val tintColor = tint
        this
            .shadow(12.dp, glassShape, clip = false, ambientColor = Color(0x40000000), spotColor = Color(0x55000000))
            .liquid(gs.liquid) {
                this.frost = 10.dp
                this.shape = glassShape
                this.refraction = 0.35f
                this.curve = 0.4f
                this.edge = 0.05f
                this.tint = tintColor
                this.saturation = 1.3f
                this.dispersion = 0.2f
            }
            .glassRim(corner)
    } else fallbackGlass(corner, tint)
}

package com.uicam.app

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Rim spekular 1.2.dp (putih 0.75 kiri-atas -> transparan -> 0.35 kanan-bawah) + garis tepi dalam.
 * ARAH gradasi bergeser mengikuti kemiringan HP (GlassTilt dibaca di fase draw saja).
 */
fun Modifier.glassRim(corner: Dp): Modifier = this.drawWithContent {
    drawContent()
    val r = minOf(corner.toPx(), size.minDimension / 2f)
    val tx = GlassTilt.x * 0.35f
    val ty = GlassTilt.y * 0.2f
    val rim = Brush.linearGradient(
        0f to Color.White.copy(0.75f), 0.5f to Color.White.copy(0.04f), 1f to Color.White.copy(0.35f),
        start = Offset(size.width * tx, size.height * ty),
        end = Offset(size.width * (1f + tx), size.height * (1f + ty))
    )
    drawRoundRect(brush = rim, cornerRadius = CornerRadius(r), style = Stroke(1.2.dp.toPx()))
    val i = 2.dp.toPx()
    drawRoundRect(
        color = Color.White.copy(0.07f), topLeft = Offset(i, i),
        size = Size(size.width - 2 * i, size.height - 2 * i),
        cornerRadius = CornerRadius((r - i).coerceAtLeast(0f)), style = Stroke(1.dp.toPx())
    )
}

/** Kaca cadangan (API < 31 atau varian tanpa library): tint + inner glow + kilau bergeser + rim. */
fun Modifier.fallbackGlass(corner: Dp, tint: Color): Modifier {
    val shape = RoundedCornerShape(corner)
    return this
        .shadow(12.dp, shape, clip = false, ambientColor = Color(0x40000000), spotColor = Color(0x55000000))
        .clip(shape)
        .background(tint)
        .background(
            Brush.verticalGradient(
                listOf(Color.White.copy(0.18f), Color.White.copy(0.03f), Color.Transparent, Color.Black.copy(0.14f))
            )
        )
        .drawBehind {
            val cx = size.width * (0.5f + GlassTilt.x * 0.8f)
            val w = size.width * 0.5f
            drawRect(
                Brush.linearGradient(
                    colors = listOf(Color.Transparent, Color.White.copy(0.12f), Color.Transparent),
                    start = Offset(cx - w, 0f), end = Offset(cx + w, size.height)
                )
            )
        }
        .glassRim(corner)
}

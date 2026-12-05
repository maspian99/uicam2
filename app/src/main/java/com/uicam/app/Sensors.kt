package com.uicam.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import kotlin.math.atan2

/** Kemiringan HP (-1..1) untuk kilau specular kaca yang bereaksi terhadap gyroscope. */
object GlassTilt {
    var x by mutableFloatStateOf(0f)
    var y by mutableFloatStateOf(0f)   // ~1 saat HP rebah (menghadap atas)
}

/** Level horizon virtual dari TYPE_ROTATION_VECTOR. roll = derajat kemiringan kiri/kanan. */
class LevelSensor(ctx: Context) : SensorEventListener {
    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rv: Sensor? = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val r = FloatArray(9)

    var roll by mutableFloatStateOf(0f)
    val available get() = rv != null

    fun start() { rv?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) } }
    fun stop() { sm.unregisterListener(this) }

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(r, e.values)
        val gx = r[6]; val gy = r[7]; val gz = r[8]
        val deg = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
        roll += (deg - roll) * 0.35f
        GlassTilt.x += (gx.coerceIn(-1f, 1f) - GlassTilt.x) * 0.2f
        GlassTilt.y += (gz.coerceIn(-1f, 1f) - GlassTilt.y) * 0.2f
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}
}

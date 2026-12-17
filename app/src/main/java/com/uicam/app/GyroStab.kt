package com.uicam.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// =====================================================================================
//  1. SENSOR: Hybrid Gyro-EIS
// =====================================================================================

/**
 * Mesin gyro ala Photon/Smoothcam. DUA sensor dibaca pada SENSOR_DELAY_FASTEST:
 *  - TYPE_GAME_ROTATION_VECTOR : orientasi tanpa drift magnetik. Dihitung sebagai kuaternion;
 *    kuaternion "mulus" mengikutinya lewat pegas teredam kritis (low-pass + spring damping) di
 *    ruang SO(3). Guncangan = rotasi relatif (kuaternion terhaluskan -> mentah) dalam sumbu badan
 *    HP: [0]=X (pitch), [1]=Y (yaw), [2]=Z (roll), radian.
 *  - TYPE_GYROSCOPE : kecepatan sudut mentah. Dipakai untuk mendeteksi PANNING sengaja
 *    (kompensasi dipudarkan agar gambar tidak "menempel" di batas crop) dan sebagai sumber
 *    cadangan penuh (integrasi + pegas) kalau HP tidak punya game rotation vector.
 * Riwayat 512 sampel (timestamp, guncangan, gain) diinterpolasi pada timestamp tiap frame kamera,
 * sehingga kompensasi sinkron dengan gambar yang dikompensasi.
 */
class GyroStab(ctx: Context) : SensorEventListener {
    companion object {
        /** Virtual crop 15%: sisa margin tempat gambar bergeser mengompensasi guncangan. */
        const val OVERSCAN = 1.15f
        private const val N = 512
    }

    private val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rvSensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val gySensor: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

    @Volatile var invert = false
    @Volatile var invertProvider: () -> Boolean = { false }
    @Volatile var rateHz = 0

    val available get() = rvSensor != null || gySensor != null
    val hasRotationVector get() = rvSensor != null

    // ---- riwayat ----
    private val tsBuf = LongArray(N)
    private val bx = FloatArray(N)
    private val by = FloatArray(N)
    private val bz = FloatArray(N)
    private val bg = FloatArray(N)
    private var head = 0
    private var count = 0

    // ---- kuaternion (w,x,y,z) ----
    private val qr = FloatArray(4)         // mentah
    private val qs = floatArrayOf(1f, 0f, 0f, 0f)   // terhaluskan
    private val qa = FloatArray(4)
    private val qb = FloatArray(4)
    private val qc = FloatArray(4)
    private val rv3 = FloatArray(3)
    private val vS = FloatArray(3)         // kecepatan sudut pegas (badan HP)
    private var primed = false
    private var qPrev = floatArrayOf(1f, 0f, 0f, 0f)
    private var tPrev = 0L

    // ---- cadangan: integrasi gyroscope ----
    private val theta = FloatArray(3)
    private val smooth = FloatArray(3)
    private val vel = FloatArray(3)
    private var lastGy = 0L

    @Volatile private var wMag = 0f        // kecepatan sudut (rad/s), diperhalus
    @Volatile private var lastGain = 1f

    private var running = false
    private var rateN = 0
    private var rateT0 = 0L

    // frekuensi alami pegas peredam (rad/s) ~ 2.9 Hz
    private val omega = 18f

    fun start() {
        if (running) return
        running = true
        primed = false; tPrev = 0L; lastGy = 0L; rateN = 0; rateT0 = 0L
        vS.fill(0f); theta.fill(0f); smooth.fill(0f); vel.fill(0f)
        qs[0] = 1f; qs[1] = 0f; qs[2] = 0f; qs[3] = 0f
        wMag = 0f
        synchronized(this) { head = 0; count = 0 }
        rvSensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
        gySensor?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST) }
    }

    fun stop() {
        if (!running) return
        running = false
        sm.unregisterListener(this)
        rateHz = 0
    }

    // ---------------- kuaternion ----------------

    private fun qmul(a: FloatArray, b: FloatArray, o: FloatArray) {
        val aw = a[0]; val ax = a[1]; val ay = a[2]; val az = a[3]
        val bw = b[0]; val bx2 = b[1]; val by2 = b[2]; val bz2 = b[3]
        o[0] = aw * bw - ax * bx2 - ay * by2 - az * bz2
        o[1] = aw * bx2 + ax * bw + ay * bz2 - az * by2
        o[2] = aw * by2 - ax * bz2 + ay * bw + az * bx2
        o[3] = aw * bz2 + ax * by2 - ay * bx2 + az * bw
    }

    private fun qconj(a: FloatArray, o: FloatArray) { o[0] = a[0]; o[1] = -a[1]; o[2] = -a[2]; o[3] = -a[3] }

    private fun qnorm(q: FloatArray) {
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (n > 1e-9f) { q[0] /= n; q[1] /= n; q[2] /= n; q[3] /= n }
    }

    /** Vektor rotasi (sumbu * sudut) dari kuaternion satuan. */
    private fun qlog(q: FloatArray, r: FloatArray) {
        var w = q[0]; var x = q[1]; var y = q[2]; var z = q[3]
        if (w < 0f) { w = -w; x = -x; y = -y; z = -z }
        val s = sqrt(x * x + y * y + z * z)
        if (s < 1e-6f) { r[0] = 2f * x; r[1] = 2f * y; r[2] = 2f * z }
        else {
            val k = 2f * atan2(s, w) / s
            r[0] = x * k; r[1] = y * k; r[2] = z * k
        }
    }

    /** Kuaternion dari vektor rotasi v dikali dt. */
    private fun qexp(v: FloatArray, dt: Float, o: FloatArray) {
        val m = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2])
        val angle = m * dt
        if (angle < 1e-8f) {
            o[0] = 1f; o[1] = 0.5f * v[0] * dt; o[2] = 0.5f * v[1] * dt; o[3] = 0.5f * v[2] * dt
        } else {
            val half = angle / 2f
            val k = sin(half) / m
            o[0] = cos(half); o[1] = v[0] * k; o[2] = v[1] * k; o[3] = v[2] * k
        }
    }

    /** Hitung r = log(conj(a) * b): rotasi relatif a -> b di sumbu badan a. */
    private fun relRot(a: FloatArray, b: FloatArray, r: FloatArray) {
        qconj(a, qa)
        qmul(qa, b, qb)
        qlog(qb, r)
    }

    // ---------------- sensor ----------------

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> onGyro(e)
            Sensor.TYPE_GAME_ROTATION_VECTOR -> onRotationVector(e)
        }
    }

    private fun gainFor(w: Float) = ((1.4f - w) / 0.9f).coerceIn(0f, 1f)

    private fun push(ts: Long, sx: Float, sy: Float, sz: Float, gain: Float) {
        synchronized(this) {
            tsBuf[head] = ts; bx[head] = sx; by[head] = sy; bz[head] = sz; bg[head] = gain
            head = (head + 1) % N
            if (count < N) count++
        }
        lastGain = gain
        if (rateT0 == 0L) rateT0 = ts
        rateN++
        if (ts - rateT0 >= 1_000_000_000L) { rateHz = rateN; rateN = 0; rateT0 = ts }
    }

    private fun onGyro(e: SensorEvent) {
        val w = sqrt(e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2])
        wMag += (w - wMag) * 0.25f
        if (rvSensor != null) return                  // sumber utama = rotation vector

        // cadangan penuh: integrasi gyroscope + pegas
        val dt = if (lastGy == 0L) 0.005f else ((e.timestamp - lastGy) / 1_000_000_000f).coerceIn(0.0005f, 0.05f)
        lastGy = e.timestamp
        for (i in 0..2) {
            theta[i] += e.values[i] * dt
            val err = theta[i] - smooth[i]
            val acc = omega * omega * err - 2f * omega * vel[i]
            vel[i] += acc * dt
            smooth[i] += vel[i] * dt
        }
        push(e.timestamp, theta[0] - smooth[0], theta[1] - smooth[1], theta[2] - smooth[2], gainFor(wMag))
    }

    private fun onRotationVector(e: SensorEvent) {
        SensorManager.getQuaternionFromVector(qr, e.values)   // w, x, y, z
        qnorm(qr)
        if (!primed) {
            for (i in 0..3) { qs[i] = qr[i]; qPrev[i] = qr[i] }
            tPrev = e.timestamp; primed = true
        }
        val dt = ((e.timestamp - tPrev) / 1_000_000_000f).coerceIn(0.0005f, 0.05f)

        // kecepatan sudut turunan (dipakai bila gyroscope tidak ada)
        if (gySensor == null) {
            relRot(qPrev, qr, rv3)
            val w = sqrt(rv3[0] * rv3[0] + rv3[1] * rv3[1] + rv3[2] * rv3[2]) / dt
            wMag += (w - wMag) * 0.25f
        }
        for (i in 0..3) qPrev[i] = qr[i]
        tPrev = e.timestamp

        // pegas teredam kritis di SO(3): kuaternion mulus mengejar yang mentah
        relRot(qs, qr, rv3)
        for (i in 0..2) {
            val acc = omega * omega * rv3[i] - 2f * omega * vS[i]
            vS[i] += acc * dt
        }
        qexp(vS, dt, qc)
        qmul(qs, qc, qa)
        qnorm(qa)
        for (i in 0..3) qs[i] = qa[i]

        // guncangan = rotasi relatif (mulus -> mentah)
        relRot(qs, qr, rv3)
        push(e.timestamp, rv3[0], rv3[1], rv3[2], gainFor(wMag))
    }

    override fun onAccuracyChanged(s: Sensor?, a: Int) {}

    /**
     * Guncangan (rad) pada waktu tsNs, diinterpolasi lalu dikali gain anti-panning.
     * tsNs <= 0 atau di luar riwayat = sampel terbaru.
     */
    @Synchronized
    fun at(tsNs: Long, out: FloatArray) {
        if (count == 0) { out.fill(0f); return }
        val latest = (head - 1 + N) % N
        var i0 = latest
        var i1 = latest
        var t = 0f
        if (tsNs > 0L && tsNs <= tsBuf[latest] + 200_000_000L) {
            var steps = 0
            while (steps < count - 1 && tsBuf[i0] > tsNs) { i1 = i0; i0 = (i0 - 1 + N) % N; steps++ }
            if (i1 != i0 && tsBuf[i1] > tsBuf[i0]) t = ((tsNs - tsBuf[i0]).toFloat() / (tsBuf[i1] - tsBuf[i0]).toFloat()).coerceIn(0f, 1f)
        }
        val g = bg[i0] + (bg[i1] - bg[i0]) * t
        out[0] = (bx[i0] + (bx[i1] - bx[i0]) * t) * g
        out[1] = (by[i0] + (by[i1] - by[i0]) * t) * g
        out[2] = (bz[i0] + (bz[i1] - bz[i0]) * t) * g
    }

    @Synchronized
    fun debug(): String {
        val src = when { rvSensor != null && gySensor != null -> "rotation vector + gyro"; rvSensor != null -> "rotation vector"; gySensor != null -> "gyro"; else -> "TIDAK ada sensor" }
        if (count == 0) return "gyro ($src): belum ada data"
        val l = (head - 1 + N) % N
        return String.format(
            java.util.Locale.US, "gyro ($src) %d Hz · X=%.2f° Y=%.2f° Z=%.2f° · ω=%.2f rad/s · gain=%.2f",
            rateHz, Math.toDegrees(bx[l].toDouble()), Math.toDegrees(by[l].toDouble()),
            Math.toDegrees(bz[l].toDouble()), wMag, lastGain
        )
    }
}

// =====================================================================================
//  2. PIPELINE OPENGL: dynamic crop/translate/rotate + bokeh, sebelum Preview & Recorder
// =====================================================================================

/** CameraEffect yang menyambungkan [GyroSurfaceProcessor] ke Preview dan/atau VideoCapture. */
class GyroEffect(targets: Int, val proc: GyroSurfaceProcessor) :
    CameraEffect(targets, proc.executor, proc, androidx.core.util.Consumer<Throwable> { })

/**
 * SurfaceProcessor OpenGL ES 2.0.
 * - 1 input (SurfaceTexture OES dari kamera) -> N output (Preview dan/atau VideoCapture).
 * - Matriks stabilisasi (overscan 1.12 + translasi + rotasi dari [GyroStab]) dihitung PER FRAME
 *   dan dipakai untuk semua output, jadi hasil .mp4 ikut stabil.
 * - Bokeh software: mask segmentasi orang (ML Kit) + blur latar di fragment shader.
 * - Snapshot: satu frame hasil render preview dibaca (glReadPixels) untuk foto Potret fallback.
 *
 * @param rotationOverride -1 = otomatis (SurfaceOutput.getRotationDegrees bila ada), 0/90/180/270 = paksa.
 */
class GyroSurfaceProcessor(
    private val gyro: GyroStab,
    private val front: Boolean,
    @Volatile var stab: Boolean,
    @Volatile var bokeh: Boolean,
    private val rotationOverride: Int,
    private val focalEq: Float,
    private val tsRealtime: Boolean,
    private val zoomProvider: () -> Float
) : SurfaceProcessor {
    @Volatile var frames = 0L
    @Volatile var outCount = 0
    private val sh3 = FloatArray(3)

    private class Out(val surface: EGLSurface, val w: Int, val h: Int, val isPreview: Boolean, val rot: Int)

    private val thread = HandlerThread("uicam-gl").also { it.start() }
    private val handler = Handler(thread.looper)
    val executor: Executor = Executor { handler.post(it) }

    @Volatile private var released = false
    @Volatile private var maskBytes: ByteArray? = null
    @Volatile private var maskW = 0
    @Volatile private var maskH = 0
    @Volatile private var maskDirty = false
    @Volatile private var snapshotCb: ((Bitmap?) -> Unit)? = null
    @Volatile var blurRadius = 0.018f
    @Volatile var lutMix = 1f
    @Volatile var vignette = 0f
    @Volatile var grain = 0f
    @Volatile var peaking = false
    @Volatile var zebra = false
    @Volatile private var lutRgba: ByteArray? = null
    @Volatile private var lutN = 0
    @Volatile private var lutDirty = false
    private var lutTex = 0
    private var lutOn = false
    private var uSLut = 0
    private var uLutSize = 0
    private var uLutOn = 0
    private var uLutMix = 0
    private var uVig = 0
    private var uGrain = 0
    private var uSeed = 0
    private var uPeak = 0
    private var uZebra = 0
    private var uOverlay = 0
    private var uTexel = 0
    private var seedCount = 0
    @Volatile private var colorMat: FloatArray? = null

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var glReady = false

    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTexMat = 0
    private var uStab = 0
    private var uMaskMat = 0
    private var uSTex = 0
    private var uSMask = 0
    private var uBokeh = 0
    private var uFlipX = 0
    private var uRadius = 0
    private var uColorMat = 0
    private var uColorOff = 0
    private var oesTex = 0
    private var maskTex = 0
    private var maskReady = false

    private var surfaceTexture: SurfaceTexture? = null
    private val outputs = LinkedHashMap<SurfaceOutput, Out>()

    private val texM = FloatArray(16)
    private val fin = FloatArray(16)
    private val finalM = FloatArray(16)
    private val stabM = FloatArray(16)
    private val maskM = FloatArray(16)
    private val cm4 = FloatArray(16)
    private val co4 = FloatArray(4)

    private val vbuf: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private val tbuf: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        .apply { put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)); position(0) }

    // ---------------- API publik ----------------

    /** Mask orang 0..255 (upright, sesuai orientasi layar). Aman dipanggil dari thread mana pun. */
    fun setMask(bytes: ByteArray, w: Int, h: Int) {
        maskBytes = bytes; maskW = w; maskH = h; maskDirty = true
    }

    /** Minta satu frame hasil render preview (bokeh + stabilisasi) sebagai Bitmap upright. */
    /** Matriks warna 4x5 (ColorMatrix, offset 0..255) atau null untuk standar. */
    fun setStyle(arr: FloatArray?) { colorMat = arr?.copyOf() }

    /** LUT 3D sebagai tekstur RGBA (lebar n*n, tinggi n); null/0 = matikan. */
    fun setLut(n: Int, rgba: ByteArray?) {
        lutRgba = rgba; lutN = n; lutDirty = true
    }

    fun requestSnapshot(cb: (Bitmap?) -> Unit) { snapshotCb = cb }

    fun release() {
        handler.post {
            if (released) return@post
            released = true
            try {
                outputs.values.forEach { EGL14.eglDestroySurface(eglDisplay, it.surface) }
                outputs.clear()
                if (glReady) {
                    GLES20.glDeleteProgram(program)
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(eglDisplay, pbuffer)
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            } catch (_: Throwable) {}
            thread.quitSafely()
        }
    }

    // ---------------- SurfaceProcessor ----------------

    override fun onInputSurface(request: SurfaceRequest) {
        handler.post {
            if (released) { request.willNotProvideSurface(); return@post }
            if (!ensureGl()) { request.willNotProvideSurface(); return@post }
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            val tex = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            oesTex = tex
            val st = SurfaceTexture(tex)
            st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val surface = Surface(st)
            surfaceTexture = st
            st.setOnFrameAvailableListener({ drawFrame() }, handler)
            request.provideSurface(surface, executor) {
                st.setOnFrameAvailableListener(null)
                surface.release()
                st.release()
                if (surfaceTexture === st) surfaceTexture = null
                try { GLES20.glDeleteTextures(1, intArrayOf(tex), 0) } catch (_: Throwable) {}
            }
        }
    }

    override fun onOutputSurface(output: SurfaceOutput) {
        handler.post {
            if (released || !ensureGl()) { output.close(); return@post }
            val surface = output.getSurface(executor) {
                val o = outputs.remove(output)
                if (o != null) try { EGL14.eglDestroySurface(eglDisplay, o.surface) } catch (_: Throwable) {}
                outCount = outputs.size
                output.close()
            }
            val es = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
            val isPreview = (output.targets and CameraEffect.PREVIEW) != 0
            val rot = if (rotationOverride >= 0) rotationOverride else rotationOf(output)
            outputs[output] = Out(es, output.size.width, output.size.height, isPreview, rot)
            outCount = outputs.size
        }
    }

    /** SurfaceOutput.getRotationDegrees (jika versi CameraX menyediakan), lewat refleksi. */
    private fun rotationOf(o: SurfaceOutput): Int = try {
        ((o.javaClass.getMethod("getRotationDegrees").invoke(o) as Int) % 360 + 360) % 360
    } catch (_: Throwable) { 0 }

    // ---------------- EGL / GL ----------------

    private fun ensureGl(): Boolean {
        if (glReady) return true
        return try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val v = IntArray(2)
            EGL14.eglInitialize(eglDisplay, v, 0, v, 1)
            val attribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, num, 0)
            eglConfig = configs[0]
            eglContext = EGL14.eglCreateContext(
                eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
            )
            pbuffer = EGL14.eglCreatePbufferSurface(
                eglDisplay, eglConfig, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
            )
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)

            program = buildProgram(VERT, FRAG)
            aPos = GLES20.glGetAttribLocation(program, "aPosition")
            aTex = GLES20.glGetAttribLocation(program, "aTexCoord")
            uTexMat = GLES20.glGetUniformLocation(program, "uTexMatrix")
            uStab = GLES20.glGetUniformLocation(program, "uStab")
            uMaskMat = GLES20.glGetUniformLocation(program, "uMaskMat")
            uSTex = GLES20.glGetUniformLocation(program, "sTex")
            uSMask = GLES20.glGetUniformLocation(program, "sMask")
            uBokeh = GLES20.glGetUniformLocation(program, "uBokeh")
            uFlipX = GLES20.glGetUniformLocation(program, "uFlipX")
            uRadius = GLES20.glGetUniformLocation(program, "uRadius")
            uColorMat = GLES20.glGetUniformLocation(program, "uColorMat")
            uColorOff = GLES20.glGetUniformLocation(program, "uColorOff")
            uSLut = GLES20.glGetUniformLocation(program, "sLut")
            uLutSize = GLES20.glGetUniformLocation(program, "uLutSize")
            uLutOn = GLES20.glGetUniformLocation(program, "uLutOn")
            uLutMix = GLES20.glGetUniformLocation(program, "uLutMix")
            uVig = GLES20.glGetUniformLocation(program, "uVig")
            uGrain = GLES20.glGetUniformLocation(program, "uGrain")
            uSeed = GLES20.glGetUniformLocation(program, "uSeed")
            uPeak = GLES20.glGetUniformLocation(program, "uPeak")
            uZebra = GLES20.glGetUniformLocation(program, "uZebra")
            uOverlay = GLES20.glGetUniformLocation(program, "uOverlay")
            uTexel = GLES20.glGetUniformLocation(program, "uTexel")

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            maskTex = ids[0]
            val ids2 = IntArray(1)
            GLES20.glGenTextures(1, ids2, 0)
            lutTex = ids2[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            glReady = true
            true
        } catch (e: Throwable) { false }
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun sh(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s))
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, sh(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("link: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun uploadLutIfNeeded() {
        if (!lutDirty) return
        lutDirty = false
        val data = lutRgba
        val n = lutN
        if (data == null || n < 2 || data.size < n * n * n * 4) { lutOn = false; return }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, n * n, n, 0,
            GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(data, 0, n * n * n * 4)
        )
        lutOn = true
    }

    private fun uploadMaskIfNeeded() {
        if (!maskDirty) return
        val b = maskBytes ?: return
        val w = maskW; val h = maskH
        if (w <= 0 || h <= 0 || b.size < w * h) return
        maskDirty = false
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, w, h, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.wrap(b, 0, w * h)
        )
        maskReady = true
    }

    /**
     * Matriks stabilisasi di ruang UV output (kolom-mayor, 4x4).
     * Fisika EIS: pergeseran piksel = -f * sudut guncangan, f = (fokus ekuivalen / 24mm) * lebar * zoom.
     *  - back : yaw(Y) > 0 = kamera menoleh kiri -> gambar bergeser kanan -> kompensasi ke kiri
     *           pitch(X) > 0 = kamera menengadah -> gambar turun -> kompensasi ke atas
     *           roll(Z) > 0 = HP berputar CCW -> gambar berputar CW -> kompensasi CCW
     *  - depan: ketiga arah dibalik (kamera menghadap pengguna, tampilan cermin).
     * Guncangan diambil pada waktu frame (timestamp) dari riwayat gyro.
     */
    private fun buildStab(w: Int, h: Int, rot: Int, ts: Long) {
        Matrix.setIdentityM(stabM, 0)
        if (!stab || !gyro.available) return
        gyro.at(if (tsRealtime) ts else -1L, sh3)
        val sg = if (gyro.invert != gyro.invertProvider()) -1f else 1f
        val fr = if (front) -1f else 1f
        val swap = rot == 90 || rot == 270
        val sw = (if (swap) h else w).toFloat()
        val shh = (if (swap) w else h).toFloat()
        val fpx = (focalEq / 24f) * zoomProvider().coerceAtLeast(0.5f) * sw
        val lim = (GyroStab.OVERSCAN - 1f) / 2f - 0.01f
        val sx = (-fpx * sh3[1] * sg * fr).coerceIn(-lim * sw, lim * sw)      // + = kanan
        val sy = (-fpx * sh3[0] * sg * fr).coerceIn(-lim * shh, lim * shh)    // + = bawah
        val rollCw = (-Math.toDegrees(sh3[2].toDouble()).toFloat() * sg * fr).coerceIn(-4f, 4f)
        val r = Math.toRadians(rot.toDouble())
        val c = cos(r).toFloat(); val s = sin(r).toFloat()
        val ox = c * sx + s * sy              // putar vektor ke ruang buffer output
        val oy = -s * sx + c * sy
        val tx = -ox / w                      // sampling bergeser berlawanan arah konten
        val ty = oy / h
        val roll = if (swap || rot == 180) -rollCw else rollCw
        Matrix.translateM(stabM, 0, 0.5f + tx, 0.5f + ty, 0f)
        Matrix.scaleM(stabM, 0, 1f / GyroStab.OVERSCAN, 1f / GyroStab.OVERSCAN, 1f)
        Matrix.scaleM(stabM, 0, 1f / w, 1f / h, 1f)
        Matrix.rotateM(stabM, 0, roll, 0f, 0f, 1f)
        Matrix.scaleM(stabM, 0, w.toFloat(), h.toFloat(), 1f)
        Matrix.translateM(stabM, 0, -0.5f, -0.5f, 0f)
    }

    /** UV output -> UV mask upright: putar balik sebesar rotasi output. */
    private fun buildMaskMat(rot: Int) {
        Matrix.setIdentityM(maskM, 0)
        if (rot == 0) return
        Matrix.translateM(maskM, 0, 0.5f, 0.5f, 0f)
        Matrix.rotateM(maskM, 0, -rot.toFloat(), 0f, 0f, 1f)
        Matrix.translateM(maskM, 0, -0.5f, -0.5f, 0f)
    }

    private fun drawFrame() {
        val st = surfaceTexture ?: return
        if (released || !glReady) return
        try { st.updateTexImage() } catch (_: Throwable) { return }
        st.getTransformMatrix(texM)
        val ts = st.timestamp
        frames++
        for ((out, info) in outputs) {
            EGL14.eglMakeCurrent(eglDisplay, info.surface, info.surface, eglContext)
            uploadMaskIfNeeded()
            uploadLutIfNeeded()
            GLES20.glViewport(0, 0, info.w, info.h)
            out.updateTransformMatrix(fin, texM)
            buildStab(info.w, info.h, info.rot, ts)
            buildMaskMat(info.rot)
            Matrix.multiplyMM(finalM, 0, fin, 0, stabM, 0)
            draw(info.isPreview, info.w, info.h)
            if (info.isPreview) snapshotCb?.let { cb ->
                snapshotCb = null
                cb(readSnapshot(info.w, info.h, info.rot))
            }
            EGLExt.eglPresentationTimeANDROID(eglDisplay, info.surface, ts)
            EGL14.eglSwapBuffers(eglDisplay, info.surface)
        }
    }

    private fun draw(isPreview: Boolean, w: Int, h: Int) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(uSTex, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, maskTex)
        GLES20.glUniform1i(uSMask, 1)
        GLES20.glUniformMatrix4fv(uTexMat, 1, false, finalM, 0)
        GLES20.glUniformMatrix4fv(uStab, 1, false, stabM, 0)
        GLES20.glUniformMatrix4fv(uMaskMat, 1, false, maskM, 0)
        GLES20.glUniform1f(uBokeh, if (bokeh && maskReady) 1f else 0f)
        GLES20.glUniform1f(uFlipX, if (front) 1f else 0f)
        GLES20.glUniform1f(uRadius, blurRadius)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
        GLES20.glUniform1i(uSLut, 2)
        GLES20.glUniform1f(uLutSize, lutN.toFloat())
        GLES20.glUniform1f(uLutOn, if (lutOn) 1f else 0f)
        GLES20.glUniform1f(uLutMix, lutMix)
        GLES20.glUniform1f(uVig, vignette)
        GLES20.glUniform1f(uGrain, grain)
        seedCount = (seedCount + 1) % 997
        GLES20.glUniform1f(uSeed, seedCount.toFloat() * 0.37f)
        GLES20.glUniform1f(uPeak, if (peaking) 1f else 0f)
        GLES20.glUniform1f(uZebra, if (zebra) 1f else 0f)
        GLES20.glUniform1f(uOverlay, if (isPreview) 1f else 0f)
        GLES20.glUniform2f(uTexel, 1.5f / w.coerceAtLeast(1), 1.5f / h.coerceAtLeast(1))
        val a = colorMat
        if (a == null) {
            Matrix.setIdentityM(cm4, 0)
            co4.fill(0f)
        } else {
            for (c in 0..3) for (r in 0..3) cm4[c * 4 + r] = a[r * 5 + c]
            co4[0] = a[4] / 255f; co4[1] = a[9] / 255f; co4[2] = a[14] / 255f; co4[3] = 0f
        }
        GLES20.glUniformMatrix4fv(uColorMat, 1, false, cm4, 0)
        GLES20.glUniform4fv(uColorOff, 1, co4, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, vbuf)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, tbuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
    }

    private fun readSnapshot(w: Int, h: Int, rot: Int): Bitmap? = try {
        val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(buf)
        val m = android.graphics.Matrix()
        m.preScale(1f, -1f)                    // GL berorientasi bawah-ke-atas
        m.postRotate(rot.toFloat())            // jadikan upright
        Bitmap.createBitmap(bmp, 0, 0, w, h, m, false)
    } catch (_: Throwable) { null }

    private companion object {
        const val VERT = """
            uniform mat4 uTexMatrix;
            uniform mat4 uStab;
            attribute vec4 aPosition;
            attribute vec4 aTexCoord;
            varying vec2 vTex;
            varying vec2 vStab;
            varying vec2 vUv;
            void main() {
                gl_Position = aPosition;
                vTex = (uTexMatrix * aTexCoord).xy;
                vStab = (uStab * aTexCoord).xy;
                vUv = aTexCoord.xy;
            }
        """
        const val FRAG = """
            #extension GL_OES_EGL_image_external : require
            #ifdef GL_FRAGMENT_PRECISION_HIGH
            precision highp float;
            #else
            precision mediump float;
            #endif
            varying vec2 vTex;
            varying vec2 vStab;
            varying vec2 vUv;
            uniform samplerExternalOES sTex;
            uniform sampler2D sMask;
            uniform sampler2D sLut;
            uniform mat4 uMaskMat;
            uniform mat4 uColorMat;
            uniform vec4 uColorOff;
            uniform float uBokeh;
            uniform float uFlipX;
            uniform float uRadius;
            uniform float uLutSize;
            uniform float uLutOn;
            uniform float uLutMix;
            uniform float uVig;
            uniform float uGrain;
            uniform float uSeed;
            uniform float uPeak;
            uniform float uZebra;
            uniform float uOverlay;
            uniform vec2 uTexel;

            vec2 lutUv(vec2 rg, float b, float n) {
                float x = (b * n + rg.x * (n - 1.0) + 0.5) / (n * n);
                float y = (rg.y * (n - 1.0) + 0.5) / n;
                return vec2(x, y);
            }
            vec3 applyLut(vec3 c) {
                float n = uLutSize;
                float bs = clamp(c.b, 0.0, 1.0) * (n - 1.0);
                float b0 = floor(bs);
                float b1 = min(b0 + 1.0, n - 1.0);
                float bf = bs - b0;
                vec3 c0 = texture2D(sLut, lutUv(clamp(c.rg, 0.0, 1.0), b0, n)).rgb;
                vec3 c1 = texture2D(sLut, lutUv(clamp(c.rg, 0.0, 1.0), b1, n)).rgb;
                return mix(c0, c1, bf);
            }
            float luma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }

            void main() {
                vec4 sharp = texture2D(sTex, vTex);
                vec3 col = sharp.rgb;
                if (uBokeh > 0.5) {
                    vec2 mc = (uMaskMat * vec4(vStab, 0.0, 1.0)).xy;
                    float mx = mix(mc.x, 1.0 - mc.x, uFlipX);
                    float m = texture2D(sMask, vec2(mx, 1.0 - mc.y)).r;
                    vec3 acc = vec3(0.0);
                    for (int i = 0; i < 14; i++) {
                        float fi = float(i);
                        float a = fi * 2.39996;
                        float r = sqrt((fi + 0.5) / 14.0) * uRadius;
                        acc += texture2D(sTex, vTex + vec2(cos(a), sin(a)) * r).rgb;
                    }
                    vec3 blur = acc / 14.0;
                    col = mix(blur, sharp.rgb, smoothstep(0.3, 0.7, m));
                }
                vec3 outc = (uColorMat * vec4(col, 1.0)).rgb + uColorOff.rgb;
                outc = clamp(outc, 0.0, 1.0);
                if (uLutOn > 0.5) outc = mix(outc, applyLut(outc), uLutMix);
                if (uVig > 0.0) {
                    float d = length(vUv - vec2(0.5)) * 1.4142;
                    outc *= 1.0 - uVig * smoothstep(0.4, 1.0, d);
                }
                if (uGrain > 0.0) {
                    float gn = fract(sin(dot(vUv * vec2(1280.0, 720.0) + uSeed, vec2(12.9898, 78.233))) * 43758.5453) - 0.5;
                    outc += gn * uGrain * 0.25;
                }
                if (uOverlay > 0.5) {
                    float l = luma(sharp.rgb);
                    if (uPeak > 0.5) {
                        float lx = luma(texture2D(sTex, vTex + vec2(uTexel.x, 0.0)).rgb) - luma(texture2D(sTex, vTex - vec2(uTexel.x, 0.0)).rgb);
                        float ly = luma(texture2D(sTex, vTex + vec2(0.0, uTexel.y)).rgb) - luma(texture2D(sTex, vTex - vec2(0.0, uTexel.y)).rgb);
                        if (abs(lx) + abs(ly) > 0.2) outc = mix(outc, vec3(1.0, 0.2, 0.25), 0.85);
                    }
                    if (uZebra > 0.5 && l > 0.94) {
                        float s = step(0.5, fract((gl_FragCoord.x + gl_FragCoord.y) / 16.0));
                        outc = mix(outc, vec3(1.0), 0.55 * s);
                    }
                }
                gl_FragColor = vec4(clamp(outc, 0.0, 1.0), 1.0);
            }
        """
    }
}

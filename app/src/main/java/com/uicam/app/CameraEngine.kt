@file:OptIn(ExperimentalCamera2Interop::class, ExperimentalGetImage::class)

package com.uicam.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.provider.OpenableColumns
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Range
import android.util.Rational
import android.view.Surface
import android.view.TextureView
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageProxy
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

enum class Mode(val label: String) {
    CINEMATIC("CINEMATIC"), VIDEO("VIDEO"), PHOTO("PHOTO"), PORTRAIT("PORTRAIT"), RAW("RAW");

    val isVideo: Boolean get() = this == VIDEO || this == CINEMATIC
}

/** Satu "look": matriks warna 4x5 dan/atau LUT 3D. */
class Look(val name: String, val matrix: FloatArray?, val lut: Lut?, val custom: Boolean = false) {
    val gl: Pair<Int, ByteArray>? by lazy { lut?.rgbaForGl() }
}

enum class FlashMode { OFF, AUTO, ON }

enum class Ratio(val label: String, val w: Int, val h: Int) {
    FULL("Penuh", 0, 0), R9_16("16:9", 9, 16), R3_4("4:3", 3, 4), R1_1("1:1", 1, 1)
}

/** Stabilizer: mati / EIS hardware / GYRO+ (hardware bila ada + gyro OpenGL pada preview & rekaman). */
enum class StabLevel(val label: String) { OFF("Mati"), EIS("EIS"), GYRO("GYRO+") }

data class UltraInfo(val id: String, val openable: Boolean, val ratio: Float)

/**
 * Mesin kamera ringkas. Aturan yang tidak boleh dilanggar:
 *  - PHOTO  : Preview + ImageCapture saja.
 *  - VIDEO  : Preview + VideoCapture saja.
 *  - Efek OpenGL (gyro) hanya dipasang bila stabilizer GYRO+ aktif; kalau gagal, otomatis tanpa efek.
 */
class CameraEngine(private val ctx: Context) {

    val previewView = PreviewView(ctx).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FILL_CENTER
    }
    val gyro = GyroStab(ctx)
    val directView = TextureView(ctx)

    private val main = ContextCompat.getMainExecutor(ctx)
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = ctx.getSharedPreferences("uicam_core", Context.MODE_PRIVATE)

    private var provider: ProcessCameraProvider? = null
    private var owner: LifecycleOwner? = null
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var fxProc: GyroSurfaceProcessor? = null
    private var direct: DirectCamera? = null
    private var swNow = false
    private var fxFocalEq = 26f
    private var fxTsRealtime = true
    private var torchError: String? = null
    private var resumeDirect = false
    private var segmenter: Segmenter? = null
    private val analysisExec = Executors.newSingleThreadExecutor()

    // ---------- state UI ----------
    var facing by mutableIntStateOf(CameraSelector.LENS_FACING_BACK)
    var activeCamId by mutableStateOf<String?>(null)
    var directActive by mutableStateOf(false)
    var lensSwitching by mutableStateOf(false)
    var mode by mutableStateOf(Mode.PHOTO)
    var flash by mutableStateOf(FlashMode.OFF)
    var stabLevel by mutableStateOf(StabLevel.OFF)
    var gyroInvert by mutableStateOf(false)
    var fxRotation by mutableIntStateOf(-1)
    var grid by mutableStateOf(true)
    var levelOn by mutableStateOf(true)
    var timer by mutableIntStateOf(0)
    var ratio by mutableStateOf(Ratio.FULL)
    var mirrorFront by mutableStateOf(true)
    var videoQuality by mutableIntStateOf(1)     // 0=HD 1=FHD 2=4K
    var videoFps by mutableIntStateOf(30)
    var zoom by mutableFloatStateOf(1f)
    var minZ by mutableFloatStateOf(1f)
    var maxZ by mutableFloatStateOf(1f)
    var defMinZ by mutableFloatStateOf(1f)
    var defMaxZ by mutableFloatStateOf(1f)
    var exposureIndex by mutableIntStateOf(0)
    var expMin by mutableIntStateOf(0)
    var expMax by mutableIntStateOf(0)
    var expStep by mutableFloatStateOf(0f)
    var countdown by mutableIntStateOf(0)
    var screenFlash by mutableStateOf(false)
    var recordingNow by mutableStateOf(false)
    var lastUri by mutableStateOf<Uri?>(null)
    var message by mutableStateOf<String?>(null)
    var styleIdx by mutableIntStateOf(0)         // 0 standar ... 5 dramatis
    var bokehLevel by mutableIntStateOf(2)       // 0 f/1.4 ... 5 f/16
    var bokehSource by mutableStateOf("-")       // "ML Kit" bila aktif

    // ---- look / film ----
    val looks = mutableStateListOf<Look>()
    var lookStrength by mutableFloatStateOf(1f)
    var vignette by mutableFloatStateOf(0f)
    var grain by mutableFloatStateOf(0f)
    var dateStamp by mutableStateOf(false)
    var onImportLut: (() -> Unit)? = null

    // ---- alat bantu bidik ----
    var histOn by mutableStateOf(false)
    var peaking by mutableStateOf(false)
    var zebra by mutableStateOf(false)
    var histogram by mutableStateOf(IntArray(0))
    private var lastHist = 0L

    // ---- kontrol manual (Pro) ----
    var manualOn by mutableStateOf(false)
    var iso by mutableIntStateOf(200)
    var shutterNs by mutableStateOf(16_666_666L)
    var manualFocus by mutableStateOf(false)
    var focusDiopter by mutableFloatStateOf(0f)
    var awb by mutableIntStateOf(0)              // 0 auto, 1 siang, 2 mendung, 3 pijar, 4 neon
    var isoMin by mutableIntStateOf(50)
    var isoMax by mutableIntStateOf(3200)
    var shMinNs by mutableStateOf(125_000L)
    var shMaxNs by mutableStateOf(1_000_000_000L)
    var minFocusDiopter by mutableFloatStateOf(0f)
    private var defBackId: String = "0"

    // ---------- kemampuan HP ----------
    var hasOis by mutableStateOf(false)
    var hasEis by mutableStateOf(false)
    var hasFlash by mutableStateOf(false)
    var stabModes by mutableStateOf<List<Int>>(emptyList())
    var stabDiag by mutableStateOf("-")
    var stabActive by mutableStateOf(false)
    var stabPipeline by mutableStateOf("-")
    var bindCount by mutableIntStateOf(0)
    var ultra by mutableStateOf<UltraInfo?>(null)
    var lensDump by mutableStateOf("")

    val hardwareStab get() = hasOis || hasEis
    val stabOn get() = stabLevel != StabLevel.OFF
    val gyroOn get() = swNow
    val onUltra: Boolean
        get() = directActive || (activeCamId != null && activeCamId == ultra?.id) ||
            (activeCamId == null && zoom < 0.95f)

    companion object {
        val basicStyleNames = listOf("Standar", "Vivid", "Hangat", "Dingin", "Mono", "Dramatis")
        val apertureNames = listOf("f/1.4", "f/2", "f/2.8", "f/4", "f/8", "f/16")
        fun radiusFor(level: Int) = floatArrayOf(0.036f, 0.027f, 0.019f, 0.013f, 0.007f, 0.003f)[level.coerceIn(0, 5)]
    }

    init {
        load()
        initLooks()
        gyro.invertProvider = { gyroInvert }
        directView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> direct?.applyTransform(directView) }
    }

    // ---------- setelan tersimpan ----------
    private fun load() {
        ratio = Ratio.values().getOrElse(prefs.getInt("ratio", 0)) { Ratio.FULL }
        stabLevel = StabLevel.values().getOrElse(prefs.getInt("stab", 0)) { StabLevel.OFF }
        gyroInvert = prefs.getBoolean("invert", false)
        fxRotation = prefs.getInt("fxRot", -1)
        grid = prefs.getBoolean("grid", true)
        levelOn = prefs.getBoolean("level", true)
        mirrorFront = prefs.getBoolean("mirror", true)
        timer = prefs.getInt("timer", 0)
        videoQuality = prefs.getInt("vq", 1)
        videoFps = prefs.getInt("fps", 30)
        styleIdx = prefs.getInt("style", 0)
        lookStrength = prefs.getFloat("lookStrength", 1f)
        vignette = prefs.getFloat("vignette", 0f)
        grain = prefs.getFloat("grain", 0f)
        dateStamp = prefs.getBoolean("dateStamp", false)
        histOn = prefs.getBoolean("hist", false)
        peaking = prefs.getBoolean("peaking", false)
        zebra = prefs.getBoolean("zebra", false)
        bokehLevel = prefs.getInt("bokeh", 2).coerceIn(0, 5)
    }

    fun save() {
        prefs.edit()
            .putInt("ratio", ratio.ordinal).putInt("stab", stabLevel.ordinal)
            .putBoolean("invert", gyroInvert).putInt("fxRot", fxRotation)
            .putBoolean("grid", grid).putBoolean("level", levelOn).putBoolean("mirror", mirrorFront)
            .putInt("timer", timer).putInt("vq", videoQuality).putInt("fps", videoFps)
            .putInt("style", styleIdx).putInt("bokeh", bokehLevel)
            .putFloat("lookStrength", lookStrength).putFloat("vignette", vignette).putFloat("grain", grain)
            .putBoolean("dateStamp", dateStamp).putBoolean("hist", histOn)
            .putBoolean("peaking", peaking).putBoolean("zebra", zebra)
            .apply()
    }

    fun start(o: LifecycleOwner) {
        owner = o
        val f = ProcessCameraProvider.getInstance(ctx)
        f.addListener({
            provider = f.get()
            bind()
        }, main)
    }

    fun onPause() {
        gyro.stop()
        if (directActive) { resumeDirect = true; closeDirect() }
    }

    fun onResume() {
        if (resumeDirect) { resumeDirect = false; bind() }
        else if (swNow) gyro.start()
    }

    // ---------- pemindaian kamera ----------
    private fun chars(cm: CameraManager, id: String) = cm.getCameraCharacteristics(id)

    private fun focalOf(c: CameraCharacteristics): Float? =
        c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()

    private fun eqOf(c: CameraCharacteristics): Float? {
        val fl = focalOf(c)
        val w = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width
        return if (fl != null && w != null && w > 0f) fl * 36f / w else null
    }

    private class Lens(val id: String, val openable: Boolean, val focal: Float?, val eq: Float?, val hidden: Boolean)

    /** Semua sensor belakang: cameraIdList + probe ID tersembunyi 0..31. Focal terpendek = ultrawide. */
    private fun scanBack(cm: CameraManager, defId: String) {
        val xIds: Set<String> = try {
            provider?.availableCameraInfos?.mapNotNull {
                try { Camera2CameraInfo.from(it).cameraId } catch (e: Exception) { null }
            }?.toSet() ?: emptySet()
        } catch (e: Exception) { emptySet() }

        val map = LinkedHashMap<String, Lens>()
        val listed = cm.cameraIdList.toList()
        for (id in listed) {
            try {
                val c = chars(cm, id)
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK)
                    map[id] = Lens(id, xIds.isEmpty() || id in xIds, focalOf(c), eqOf(c), false)
            } catch (_: Exception) {}
        }
        for (n in 0..31) {
            val id = n.toString()
            if (id in map || id in listed) continue
            try {
                val c = chars(cm, id)
                if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK)
                    map[id] = Lens(id, false, focalOf(c), eqOf(c), true)
            } catch (_: Exception) {}
        }
        lensDump = map.values.joinToString("\n") {
            "ID ${it.id}: ${it.focal?.let { f -> String.format(Locale.US, "%.2f", f) } ?: "?"}mm" +
                (it.eq?.let { e -> " (eq ${e.roundToInt()}mm)" } ?: "") +
                (if (it.hidden) " [tersembunyi]" else if (!it.openable) " [tidak bisa di-bind]" else "")
        }
        val mainL = map[defId]
        val mainFocal = mainL?.focal
        val cand = map.values.filter { it.id != defId && it.focal != null }.minByOrNull { it.focal!! }
        ultra = null
        if (cand != null && (mainFocal == null || cand.focal!! < mainFocal * 0.85f)) {
            val ce = cand.eq
            val me = mainL?.eq
            val r = if (ce != null && me != null) (ce / me).coerceIn(0.4f, 0.9f) else 0.6f
            ultra = UltraInfo(cand.id, cand.openable, r)
        }
    }

    private fun detect() {
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val want = if (facing == CameraSelector.LENS_FACING_BACK)
            CameraCharacteristics.LENS_FACING_BACK else CameraCharacteristics.LENS_FACING_FRONT
        val defId = cm.cameraIdList.firstOrNull {
            chars(cm, it).get(CameraCharacteristics.LENS_FACING) == want
        } ?: return
        val ch = chars(cm, activeCamId ?: defId)
        fxFocalEq = eqOf(ch) ?: 26f
        fxTsRealtime = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        stabModes = ch.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)?.toList() ?: emptyList()
        hasEis = 1 in stabModes
        hasOis = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(1) == true
        hasFlash = chars(cm, defId).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        if (want == CameraCharacteristics.LENS_FACING_BACK) defBackId = defId
        ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { isoMin = it.lower; isoMax = it.upper }
        ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
            shMinNs = it.lower; shMaxNs = minOf(it.upper, 1_000_000_000L)
        }
        minFocusDiopter = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (want == CameraCharacteristics.LENS_FACING_BACK) {
            try { scanBack(cm, defId) } catch (_: Exception) {}
        } else { ultra = null; lensDump = "" }
    }

    // ---------- stabilizer hardware ----------
    private val diagCb = object : CameraCaptureSession.CaptureCallback() {
        private var n = 0
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
            if (++n % 20 != 0) return
            val eis = res.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE)
            val ois = res.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE)
            val t = "EIS=${eis ?: "-"} OIS=${ois ?: "-"}"
            val act = (eis ?: 0) in 1..2 || ois == 1
            handler.post {
                if (t != stabDiag) stabDiag = t
                if (act != stabActive) stabActive = act
            }
        }
    }

    fun stabHint(): String = when {
        videoQuality == 2 -> "Resolusi 4K sering membatasi EIS di hardware HP; coba FHD."
        videoFps > 30 -> "Frame rate ${videoFps}fps bisa membatasi EIS; coba 30fps."
        else -> "EIS hardware HP ini hanya bekerja saat merekam video; untuk preview/foto pakai GYRO+."
    }

    private fun applyStab(pb: Preview.Builder, previewStab: Boolean) {
        val ext = Camera2Interop.Extender(pb)
        ext.setSessionCaptureCallback(diagCb)
        if (!stabOn) return
        if (!previewStab && hasEis) ext.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, 1)
        if (hasOis) ext.setCaptureRequestOption(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, 1)
    }

    // ---------- bind ----------
    private fun selector(): CameraSelector {
        val b = CameraSelector.Builder().requireLensFacing(facing)
        activeCamId?.let { id ->
            b.addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == id } }
        }
        return b.build()
    }

    private fun viewPort(): ViewPort {
        val rot = previewView.display?.rotation ?: Surface.ROTATION_0
        val r = if (ratio == Ratio.FULL) {
            val w = previewView.width
            val h = previewView.height
            if (w > 0 && h > 0) Rational(w, h) else Rational(9, 16)
        } else Rational(ratio.w, ratio.h)
        return ViewPort.Builder(r, rot).setScaleType(ViewPort.FILL_CENTER).build()
    }

    private fun bindGroup(
        p: ProcessCameraProvider, o: LifecycleOwner, s: CameraSelector, vp: ViewPort,
        effect: CameraEffect?, vararg uc: UseCase
    ): Camera {
        val g = UseCaseGroup.Builder().setViewPort(vp)
        uc.forEach { g.addUseCase(it) }
        effect?.let { g.addEffect(it) }
        return p.bindToLifecycle(o, s, g.build())
    }

    private fun qualitySelector(): QualitySelector {
        val order = when (videoQuality) {
            0 -> listOf(Quality.HD, Quality.SD)
            2 -> listOf(Quality.UHD, Quality.FHD, Quality.HD)
            else -> listOf(Quality.FHD, Quality.HD)
        }
        return QualitySelector.fromOrderedList(order, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD))
    }

    private fun releaseFx() {
        fxProc?.release(); fxProc = null
        try { segmenter?.close() } catch (_: Exception) {}
        segmenter = null
    }

    /**
     * degrade 0: flag stabilisasi CameraX + efek gyro | 1: satu jenis flag + efek | 2: efek saja
     * | 3: kamera polos (tanpa efek). true bila berhasil.
     */
    fun bind(degrade: Int = 0): Boolean {
        val p = provider ?: return false
        val o = owner ?: return false
        if (mode == Mode.RAW) mode = Mode.PHOTO
        save()
        closeDirect()
        detect()
        p.unbindAll()
        releaseFx()
        stabActive = false
        bindCount++
        imageCapture = null
        videoCapture = null
        stabPipeline = "-"
        bokehSource = "-"
        swNow = false

        val sel = selector()
        val sensorAr = if (ratio == Ratio.R9_16 || ratio == Ratio.FULL) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
        val front = facing == CameraSelector.LENS_FACING_FRONT

        val hw = stabOn
        val prevOk = Build.VERSION.SDK_INT >= 33 && 2 in stabModes
        val usePrevStab = degrade <= 1 && hw && prevOk
        val useVidStab = mode.isVideo && degrade <= 1 && hw && hasEis && !prevOk
        val swStab = degrade <= 2 && gyro.available &&
            (stabLevel == StabLevel.GYRO || (stabLevel == StabLevel.EIS && !hardwareStab))

        val softBokeh = degrade <= 2 && (mode == Mode.CINEMATIC || mode == Mode.PORTRAIT)
        val needFx = swStab || softBokeh || lookActive() || vignette > 0f || grain > 0f || peaking || zebra
        val needHist = histOn && degrade <= 1

        val pb = Preview.Builder().setTargetAspectRatio(sensorAr)
        applyStab(pb, usePrevStab)
        if (usePrevStab) pb.setPreviewStabilizationEnabled(true)
        val preview = pb.build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        val vp = viewPort()

        fun makeFx(withVideo: Boolean): GyroEffect? {
            if (!needFx) return null
            fxProc?.release()
            val proc = GyroSurfaceProcessor(gyro, front, swStab, softBokeh, fxRotation, fxFocalEq, fxTsRealtime) { zoom }
            fxProc = proc
            proc.blurRadius = radiusFor(bokehLevel)
            applyLookTo(proc)
            val targets = CameraEffect.PREVIEW or (if (withVideo) CameraEffect.VIDEO_CAPTURE else 0)
            return GyroEffect(targets, proc)
        }

        fun makeAnalysis(withSeg: Boolean, withHist: Boolean): ImageAnalysis {
            val ia = ImageAnalysis.Builder()
                .setTargetAspectRatio(sensorAr)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            val seg = if (withSeg) Segmentation.getClient(
                SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                    .enableRawSizeMask().build()
            ).also { segmenter = it } else null
            ia.setAnalyzer(analysisExec) { proxy ->
                if (withHist) { try { computeHist(proxy) } catch (_: Exception) {} }
                val mi = proxy.image
                if (seg == null || mi == null) proxy.close()
                else {
                    val img = InputImage.fromMediaImage(mi, proxy.imageInfo.rotationDegrees)
                    seg.process(img)
                        .addOnSuccessListener { mask ->
                            try {
                                val w = mask.width
                                val h = mask.height
                                val buf = mask.buffer
                                buf.rewind()
                                val fb = buf.asFloatBuffer()
                                val bytes = ByteArray(w * h)
                                for (i in 0 until w * h) bytes[i] = (fb.get(i) * 255f).toInt().coerceIn(0, 255).toByte()
                                fxProc?.setMask(bytes, w, h)
                            } catch (_: Exception) {}
                        }
                        .addOnCompleteListener { proxy.close() }
                }
            }
            return ia
        }

        try {
            if (mode.isVideo) {
                val rec = Recorder.Builder().setQualitySelector(qualitySelector()).build()
                val vb = VideoCapture.Builder(rec)
                if (useVidStab) vb.setVideoStabilizationEnabled(true)
                if (degrade == 0 && videoFps > 30) vb.setTargetFrameRate(Range(videoFps, videoFps))
                val vc = vb.build()
                camera = if (softBokeh || needHist) bindGroup(p, o, sel, vp, makeFx(true), preview, vc, makeAnalysis(softBokeh, needHist))
                else bindGroup(p, o, sel, vp, makeFx(true), preview, vc)
                videoCapture = vc
            } else if (mode == Mode.PORTRAIT && softBokeh) {
                // bokeh ML Kit: foto diambil dari frame hasil render OpenGL (snapshot)
                camera = bindGroup(p, o, sel, vp, makeFx(false), preview, makeAnalysis(true, needHist))
            } else {
                val ic = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetAspectRatio(sensorAr).build()
                camera = if (needHist) bindGroup(p, o, sel, vp, makeFx(false), preview, ic, makeAnalysis(false, true))
                else bindGroup(p, o, sel, vp, makeFx(false), preview, ic)
                imageCapture = ic
            }
            camera?.cameraInfo?.zoomState?.observe(o) { zs ->
                minZ = zs.minZoomRatio; maxZ = zs.maxZoomRatio; zoom = zs.zoomRatio
                if (activeCamId == null) { defMinZ = zs.minZoomRatio; defMaxZ = zs.maxZoomRatio }
            }
            camera?.cameraInfo?.exposureState?.let { es ->
                expMin = es.exposureCompensationRange.lower
                expMax = es.exposureCompensationRange.upper
                expStep = es.exposureCompensationStep.toFloat()
                if (es.isExposureCompensationSupported)
                    camera?.cameraControl?.setExposureCompensationIndex(exposureIndex.coerceIn(expMin, expMax))
            }
            camera?.cameraInfo?.let { hasFlash = it.hasFlashUnit() }
            applyManual()

            swNow = swStab && fxProc != null
            bokehSource = if (softBokeh && fxProc != null) "ML Kit" else "-"
            if (swNow) gyro.start() else gyro.stop()
            stabPipeline = buildString {
                if (usePrevStab || useVidStab || (hw && hardwareStab)) append("hardware")
                if (swNow) { if (isNotEmpty()) append(" + "); append("OpenGL gyro (preview & rekaman)") }
                if (isEmpty()) append("-")
            }
            if (stabLevel == StabLevel.EIS && !mode.isVideo && !prevOk && !swStab && hardwareStab && message == null)
                message = "EIS hardware HP ini hanya bekerja saat MEREKAM VIDEO. Untuk preview dan foto pakai GYRO+."
            if (degrade > 0 && message == null)
                message = "Pengaturan dibatasi hardware HP (tingkat $degrade): stabilisasi/fps disederhanakan."
            return true
        } catch (e: Exception) {
            releaseFx()
            return when {
                activeCamId != null -> { message = "Kamera pilihan ditolak sistem: ${e.message?.take(90)}"; false }
                degrade < 3 -> bind(degrade + 1)
                else -> { message = "Gagal membuka kamera: ${e.message?.take(120)}"; false }
            }
        }
    }

    // ---------- lensa: Jalur A (zoom) / B (Camera ID) / D (Camera2 langsung) ----------
    private suspend fun awaitStreaming(timeoutMs: Long = 2500): Boolean {
        delay(300)
        var w = 300L
        while (w < timeoutMs) {
            if (previewView.previewStreamState.value == PreviewView.StreamState.STREAMING) return true
            delay(100); w += 100
        }
        return false
    }

    fun switchToMain() {
        if (directActive || activeCamId != null) {
            lensSwitching = true
            closeDirect()
            activeCamId = null
            bind()
            handler.postDelayed({ lensSwitching = false }, 250)
        }
    }

    suspend fun switchToUltrawide() {
        lensSwitching = true
        try { switchToUltrawideInner() } finally { delay(120); lensSwitching = false }
    }

    private suspend fun switchToUltrawideInner() {
        // Jalur A: zoom logis di bawah 1x
        if (!directActive && activeCamId == null && defMinZ < 0.99f) { smoothZoomTo(defMinZ); return }
        if (directActive || activeCamId != null) {
            closeDirect(); activeCamId = null; bind(); delay(350)
            if (defMinZ < 0.99f) { smoothZoomTo(defMinZ); return }
        }
        val u = ultra
        if (u == null) { message = "Ultrawide tidak terdeteksi. Kamera yang terbaca:\n$lensDump"; return }
        // Jalur B: bind ke Camera ID lewat CameraX (diverifikasi: gambar harus mengalir)
        if (u.openable) {
            activeCamId = u.id
            if (bind() && awaitStreaming()) { zoom = 1f; return }
            activeCamId = null; bind()
        }
        // Jalur D: buka ID langsung lewat Camera2 (hanya foto)
        openDirect(u.id)
    }

    fun closeDirect() {
        if (!directActive) return
        direct?.close()
        directActive = false
    }

    suspend fun openDirect(id: String, raw: Boolean = false): Boolean {
        val p = provider ?: return false
        p.unbindAll()
        releaseFx()
        gyro.stop()
        swNow = false
        activeCamId = null
        directActive = true
        var waited = 0
        while (!directView.isAvailable && waited < 2500) { delay(50); waited += 50 }
        if (!directView.isAvailable) {
            directActive = false; bind()
            message = "TextureView ultrawide tidak siap."
            return false
        }
        val dc = direct ?: DirectCamera(ctx).also { direct = it }
        dc.manualHook = manualHook()
        val res = suspendCancellableCoroutine<Pair<Boolean, String>> { c ->
            dc.open(id, directView, facing == CameraSelector.LENS_FACING_FRONT, raw) { ok, msg ->
                handler.post { if (c.isActive) c.resume(ok to msg) }
            }
        }
        if (!res.first) {
            dc.close()
            directActive = false
            bind()
            message = "Camera2 langsung ID $id ditolak: ${res.second}\nKamera terbaca:\n$lensDump"
            return false
        }
        dc.applyTransform(directView)
        zoom = 1f
        return true
    }

    private suspend fun directPhoto() {
        val dc = direct ?: return
        if (mode == Mode.RAW) { rawPhoto(dc); return }
        if (mode.isVideo) { message = "Video belum didukung di jalur ultrawide langsung; pakai mode PHOTO."; return }
        if (timer > 0) { for (i in timer downTo 1) { countdown = i; delay(1000) }; countdown = 0 }
        val uri = suspendCancellableCoroutine<Uri?> { c -> dc.capture { u -> handler.post { if (c.isActive) c.resume(u) } } }
        if (uri != null) lastUri = uri else message = "Gagal menyimpan foto ultrawide"
    }

    fun flip() {
        facing = if (facing == CameraSelector.LENS_FACING_BACK)
            CameraSelector.LENS_FACING_FRONT else CameraSelector.LENS_FACING_BACK
        closeDirect()
        activeCamId = null
        bind()
    }

    fun selectMode(m: Mode) {
        if (m == Mode.RAW) return   // RAW lewat selectModeAsync (Camera2 langsung)
        if (recordingNow || m == mode) return
        mode = m
        bind()
    }

    fun cycleStab() {
        stabLevel = StabLevel.values()[(stabLevel.ordinal + 1) % StabLevel.values().size]
        bind()
    }

    fun setStab(level: StabLevel) { stabLevel = level; bind() }

    fun cycleFxRotation() {
        fxRotation = when (fxRotation) { -1 -> 0; 0 -> 90; 90 -> 180; 180 -> 270; else -> -1 }
        bind()
    }

    /** HD30, HD60, FHD30, FHD60, 4K30, 4K60. */
    fun cycleVideoFormat() {
        val cur = videoQuality * 2 + (if (videoFps >= 60) 1 else 0)
        val n = (cur + 1) % 6
        videoQuality = n / 2
        videoFps = if (n % 2 == 1) 60 else 30
        bind()
    }

    fun fxStats(): String {
        val pr = fxProc
        return if (pr == null) "GL: tidak aktif · ${gyro.debug()}"
        else "GL: aktif, frame=${pr.frames}, output=${pr.outCount} · ${gyro.debug()}"
    }

    // ---------- zoom, fokus, eksposur ----------
    suspend fun smoothZoomTo(t: Float) {
        val target = t.coerceIn(minZ, maxZ)
        Animatable(ln(zoom.coerceAtLeast(0.01f))).animateTo(
            ln(target),
            spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow)
        ) {
            try { camera?.cameraControl?.setZoomRatio(exp(value).coerceIn(minZ, maxZ)) } catch (_: Exception) {}
        }
    }

    fun pinch(factor: Float) {
        camera?.cameraControl?.setZoomRatio((zoom * factor).coerceIn(minZ, maxZ))
    }

    fun focus(x: Float, y: Float) {
        val pt = previewView.meteringPointFactory.createPoint(x, y)
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
    }

    fun setExposure(i: Int) {
        exposureIndex = i.coerceIn(expMin, expMax)
        try { camera?.cameraControl?.setExposureCompensationIndex(exposureIndex) } catch (_: Exception) {}
    }

    fun expLabel(): String {
        val v = exposureIndex * expStep
        return (if (v > 0.04f) "+" else "") + String.format(Locale.US, "%.1f", if (abs(v) < 0.04f) 0f else v)
    }

    // ---------- bokeh, gaya warna ----------
    fun cycleBokeh() {
        bokehLevel = (bokehLevel + 1) % apertureNames.size
        fxProc?.blurRadius = radiusFor(bokehLevel)
        save()
        if (bokehSource != "ML Kit") message = "Aperture berlaku di mode PORTRAIT / CINEMATIC."
    }

    /** Matriks warna 4x5 (ColorMatrix) per gaya; null = standar. */
    fun styleMatrix(i: Int): FloatArray? {
        fun contrast(c: Float): ColorMatrix {
            val t = (-0.5f * c + 0.5f) * 255f
            return ColorMatrix(floatArrayOf(c, 0f, 0f, 0f, t, 0f, c, 0f, 0f, t, 0f, 0f, c, 0f, t, 0f, 0f, 0f, 1f, 0f))
        }
        return when (i) {
            1 -> ColorMatrix().apply { setSaturation(1.35f); postConcat(contrast(1.08f)) }.array
            2 -> ColorMatrix(floatArrayOf(1.08f, 0f, 0f, 0f, 6f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0.9f, 0f, -6f, 0f, 0f, 0f, 1f, 0f)).array
            3 -> ColorMatrix(floatArrayOf(0.92f, 0f, 0f, 0f, -4f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1.08f, 0f, 8f, 0f, 0f, 0f, 1f, 0f)).array
            4 -> ColorMatrix().apply { setSaturation(0f) }.array
            5 -> ColorMatrix().apply { setSaturation(0.7f); postConcat(contrast(1.25f)) }.array
            else -> null
        }
    }

    // ---------- look: matriks warna + LUT ----------
    private fun initLooks() {
        looks.clear()
        for (i in basicStyleNames.indices) looks.add(Look(basicStyleNames[i], styleMatrix(i), null))
        for ((n, l) in Luts.presets()) looks.add(Look(n, null, l))
        try {
            File(ctx.filesDir, "luts").listFiles()?.sortedBy { it.name }?.forEach { f ->
                if (f.extension == "cube") Luts.parseCube(f.readText())?.let { looks.add(Look(f.nameWithoutExtension, null, it, true)) }
            }
        } catch (_: Exception) {}
        styleIdx = styleIdx.coerceIn(0, looks.size - 1)
    }

    private fun lookActive(): Boolean {
        val lk = looks.getOrNull(styleIdx) ?: return false
        return lk.matrix != null || lk.lut != null
    }

    private fun applyLookTo(proc: GyroSurfaceProcessor) {
        val lk = looks.getOrNull(styleIdx)
        proc.setStyle(lk?.matrix)
        val g = lk?.gl
        if (g != null) proc.setLut(g.first, g.second) else proc.setLut(0, null)
        proc.lutMix = lookStrength
        proc.vignette = vignette
        proc.grain = grain
        proc.peaking = peaking
        proc.zebra = zebra
    }

    /** Dipanggil setiap setelan look/overlay berubah: perbarui efek GL atau bind ulang bila efek belum ada. */
    fun refreshFx() {
        save()
        val pr = fxProc
        if (pr != null) applyLookTo(pr)
        else if (lookActive() || vignette > 0f || grain > 0f || peaking || zebra) bind()
    }

    fun setStyle(i: Int) {
        if (looks.isEmpty()) return
        styleIdx = ((i % looks.size) + looks.size) % looks.size
        refreshFx()
    }

    fun setHist(on: Boolean) {
        histOn = on
        if (!on) histogram = IntArray(0)
        save()
        bind()
    }

    /** Impor LUT .cube (hanya LUT 3D) dan simpan permanen di penyimpanan aplikasi. */
    fun importLut(uri: Uri) {
        Thread {
            try {
                var name = "LUT"
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) name = c.getString(0) ?: "LUT"
                }
                val text = ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } ?: ""
                val lut = Luts.parseCube(text)
                val base = name.removeSuffix(".cube").replace(Regex("[^A-Za-z0-9 _-]"), "_")
                if (lut == null) {
                    handler.post { message = "File bukan LUT .cube 3D yang valid." }
                } else {
                    val dir = File(ctx.filesDir, "luts").apply { mkdirs() }
                    File(dir, "$base.cube").writeText(text)
                    handler.post {
                        looks.removeAll { it.custom && it.name == base }
                        looks.add(Look(base, null, lut, true))
                        message = "LUT \"$base\" ditambahkan (${lut.size}³)."
                        setStyle(looks.size - 1)
                    }
                }
            } catch (e: Exception) {
                handler.post { message = "Gagal membaca LUT: ${e.message?.take(80)}" }
            }
        }.start()
    }

    fun deleteLook(idx: Int) {
        val lk = looks.getOrNull(idx) ?: return
        if (!lk.custom) return
        try { File(File(ctx.filesDir, "luts"), lk.name + ".cube").delete() } catch (_: Exception) {}
        looks.removeAt(idx)
        if (styleIdx >= looks.size || styleIdx == idx) styleIdx = 0
        refreshFx()
    }

    // ---------- pasca-proses foto JPEG (LUT, warna, vinyet, butiran, cap tanggal) ----------
    private fun needsPostProcess() = lookActive() || vignette > 0f || grain > 0f || dateStamp

    private suspend fun postProcessJpeg(uri: Uri) = withContext(Dispatchers.IO) {
        try {
            val src = decodeBitmap(ctx, uri, 4096) ?: return@withContext
            val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
            val c = Canvas(out)
            val lk = looks.getOrNull(styleIdx)
            val paint = Paint()
            lk?.matrix?.let { paint.colorFilter = ColorMatrixColorFilter(ColorMatrix(it)) }
            c.drawBitmap(src, 0f, 0f, paint)
            src.recycle()
            Luts.processBitmap(out, lk?.lut, lookStrength, grain)
            if (vignette > 0f) drawVignette(c, out.width, out.height, vignette)
            if (dateStamp) drawDateStamp(c, out.width, out.height)
            ctx.contentResolver.openOutputStream(uri, "wt")?.use { out.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            out.recycle()
        } catch (_: Throwable) {}
    }

    private fun drawVignette(c: Canvas, w: Int, h: Int, strength: Float) {
        val r = kotlin.math.hypot(w / 2f, h / 2f)
        val a = (strength * 0.75f * 255f).toInt().coerceIn(0, 255)
        val paint = Paint().apply {
            shader = RadialGradient(
                w / 2f, h / 2f, r, intArrayOf(0x00000000, 0x00000000, a shl 24),
                floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP
            )
        }
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
    }

    private fun drawDateStamp(c: Canvas, w: Int, h: Int) {
        val text = SimpleDateFormat("''yy  MM  dd", Locale.US).format(Date())
        val paint = Paint().apply {
            color = 0xFFFF9A2E.toInt()
            textSize = h * 0.028f
            typeface = Typeface.MONOSPACE
            isAntiAlias = true
            setShadowLayer(4f, 0f, 0f, 0xAA000000.toInt())
        }
        val margin = h * 0.035f
        c.drawText(text, w - margin - paint.measureText(text), h - margin, paint)
    }

    // ---------- histogram (dari bidang Y ImageAnalysis) ----------
    private fun computeHist(proxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastHist < 120) return
        lastHist = now
        val pl = proxy.planes[0]
        val buf = pl.buffer
        val rs = pl.rowStride
        val ps = pl.pixelStride
        val w = proxy.width
        val h = proxy.height
        val bins = IntArray(64)
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val idx = y * rs + x * ps
                if (idx < buf.limit()) bins[(buf.get(idx).toInt() and 0xFF) shr 2]++
                x += 4
            }
            y += 4
        }
        handler.post { histogram = bins }
    }

    // ---------- kontrol manual (ISO, shutter, fokus, white balance) ----------
    private val awbModes = intArrayOf(1, 5, 6, 2, 3)   // auto, siang, mendung, pijar, neon

    fun applyManual() {
        val cc = camera?.cameraControl
        if (cc != null) {
            try {
                val b = CaptureRequestOptions.Builder()
                if (manualOn) {
                    b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoMin, isoMax))
                    val sh = shutterNs.coerceIn(shMinNs, shMaxNs)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, sh)
                    b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(sh, 33_333_333L))
                    if (manualFocus) {
                        b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopter.coerceIn(0f, minFocusDiopter))
                    }
                }
                if (awb != 0) b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, awbModes[awb.coerceIn(0, 4)])
                Camera2CameraControl.from(cc).setCaptureRequestOptions(b.build())
            } catch (_: Exception) {}
        }
        direct?.let { it.manualHook = manualHook(); it.refreshPreview() }
    }

    /** Hook yang sama untuk jalur Camera2 langsung (RAW dan ultrawide). */
    private fun manualHook(): (CaptureRequest.Builder) -> Unit = { b ->
        if (manualOn) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoMin, isoMax))
            val sh = shutterNs.coerceIn(shMinNs, shMaxNs)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, sh)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(sh, 33_333_333L))
            if (manualFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focusDiopter.coerceIn(0f, minFocusDiopter))
            }
        }
        if (awb != 0) b.set(CaptureRequest.CONTROL_AWB_MODE, awbModes[awb.coerceIn(0, 4)])
    }

    // ---------- RAW (DNG) lewat Camera2 langsung ----------
    suspend fun selectModeAsync(m: Mode) {
        if (recordingNow || m == mode) return
        if (m == Mode.RAW) {
            mode = Mode.RAW
            lensSwitching = true
            val ok = openDirect(defBackId, raw = true)
            lensSwitching = false
            if (!ok) { mode = Mode.PHOTO; bind() }
        } else selectMode(m)
    }

    private suspend fun rawPhoto(dc: DirectCamera) {
        if (timer > 0) { for (i in timer downTo 1) { countdown = i; delay(1000) }; countdown = 0 }
        val uri = suspendCancellableCoroutine<Uri?> { c -> dc.captureRaw { u -> handler.post { if (c.isActive) c.resume(u) } } }
        if (uri != null) { lastUri = uri; message = "RAW (DNG) tersimpan" } else message = "Gagal menyimpan RAW"
    }

    /** Foto Potret: ambil satu frame hasil render OpenGL (bokeh ML Kit), simpan sebagai JPEG. */
    private suspend fun portraitSnapshot() {
        val proc = fxProc ?: run { message = "Bokeh belum siap, coba lagi."; return }
        val bmp = withTimeoutOrNull(2500) {
            suspendCancellableCoroutine<Bitmap?> { c -> proc.requestSnapshot { b -> if (c.isActive) c.resume(b) } }
        }
        if (bmp == null) { message = "Gagal mengambil foto bokeh"; return }
        val uri = withContext(Dispatchers.IO) { saveBitmap(bmp, "IMG_" + stamp()) }
        if (uri != null) lastUri = uri else message = "Gagal menyimpan foto"
    }

    private fun saveBitmap(bmp: Bitmap, name: String): Uri? {
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/uiCam")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
        ctx.contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        return uri
    }

    // ---------- flash ----------
    private fun torch(on: Boolean) {
        val f = camera?.cameraControl?.enableTorch(on) ?: return
        f.addListener({
            try { f.get(); torchError = null }
            catch (e: Exception) { torchError = (e.cause?.message ?: e.message ?: "gagal") }
        }, main)
    }

    /** Nyalakan torch 1,5 detik dan laporkan hasilnya. */
    suspend fun testFlash() {
        val c = camera
        if (c == null) { message = "Kamera belum siap"; return }
        val unit = c.cameraInfo.hasFlashUnit()
        torchError = null
        torch(true)
        delay(1500)
        val st = c.cameraInfo.torchState.value
        torch(false)
        delay(300)
        message = "Uji flash: unit=${if (unit) "ada" else "TIDAK ada"}, torchState=$st" +
            (torchError?.let { ", error=$it" } ?: "")
    }

    private suspend fun preBlink() {
        val back = facing == CameraSelector.LENS_FACING_BACK
        if (back && hasFlash) {
            torchError = null
            repeat(2) { torch(true); delay(220); torch(false); delay(170) }
            torchError?.let { message = "Torch gagal menyala: $it" }
        } else {
            repeat(2) { screenFlash = true; delay(120); screenFlash = false; delay(120) }
        }
    }

    // ---------- shutter ----------
    suspend fun shutter() {
        if (recordingNow) { stopVideo(); return }
        if (directActive) { directPhoto(); return }
        if (mode.isVideo) {
            if (videoCapture == null) {
                message = "Video tidak bisa dibuka di kamera ini. Coba format HD/FHD 30fps."
                return
            }
            startVideo(); return
        }
        if (timer > 0) {
            for (i in timer downTo 1) { countdown = i; delay(1000) }
            countdown = 0
        }
        if (imageCapture == null && mode == Mode.PORTRAIT) portraitSnapshot() else photo()
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private suspend fun photo() {
        val ic = imageCapture ?: run { message = "Kamera foto belum siap"; return }
        val back = facing == CameraSelector.LENS_FACING_BACK
        if (flash == FlashMode.ON) preBlink()
        ic.flashMode = when {
            !back || !hasFlash -> ImageCapture.FLASH_MODE_OFF
            flash == FlashMode.ON -> ImageCapture.FLASH_MODE_ON
            flash == FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            else -> ImageCapture.FLASH_MODE_OFF
        }
        if (!back && flash == FlashMode.ON) screenFlash = true
        val uri = takeJpeg("IMG_" + stamp())
        if (uri != null && needsPostProcess()) postProcessJpeg(uri)
        screenFlash = false
        if (uri != null) lastUri = uri else message = "Gagal menyimpan foto"
    }

    private suspend fun takeJpeg(name: String): Uri? = suspendCancellableCoroutine { c ->
        val ic = imageCapture
        if (ic == null) { c.resume(null); return@suspendCancellableCoroutine }
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/uiCam")
        }
        val meta = ImageCapture.Metadata().apply {
            isReversedHorizontal = facing == CameraSelector.LENS_FACING_FRONT && mirrorFront
        }
        val opts = ImageCapture.OutputFileOptions.Builder(
            ctx.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv
        ).setMetadata(meta).build()
        ic.takePicture(opts, main, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(r: ImageCapture.OutputFileResults) { c.resume(r.savedUri) }
            override fun onError(e: ImageCaptureException) { c.resume(null) }
        })
    }

    // ---------- video ----------
    @SuppressLint("MissingPermission")
    private fun startVideo() {
        val vc = videoCapture ?: return
        val cv = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "VID_${stamp()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/uiCam")
        }
        val out = MediaStoreOutputOptions.Builder(ctx.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(cv).build()
        try {
            var pr = vc.output.prepareRecording(ctx, out)
            val micOk = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (micOk) pr = pr.withAudioEnabled()
            recording = pr.start(main) { ev ->
                if (ev is VideoRecordEvent.Finalize) {
                    if (ev.hasError()) {
                        recordingNow = false
                        message = "Rekaman berhenti (kode ${ev.error}). Coba HD/FHD 30fps."
                    } else lastUri = ev.outputResults.outputUri
                }
            }
            recordingNow = true
            if (flash == FlashMode.ON && facing == CameraSelector.LENS_FACING_BACK && hasFlash) torch(true)
        } catch (e: Exception) {
            message = "Gagal memulai rekaman: ${e.message?.take(100)}"
        }
    }

    private fun stopVideo() {
        recording?.stop(); recording = null; recordingNow = false
        torch(false)
    }
}

package com.uicam.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Surface
import android.view.TextureView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Jalur Camera2 langsung (tanpa CameraX):
 *  - ultrawide tersembunyi vendor: preview + foto JPEG
 *  - mode RAW: preview + RAW_SENSOR -> file DNG (DngCreator)
 * Tanpa video, stabilizer OpenGL, atau bokeh. Kontrol manual ikut lewat [manualHook].
 */
class DirectCamera(private val ctx: Context) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("uicam-direct").also { it.start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null        // JPEG atau RAW_SENSOR
    private var chars: CameraCharacteristics? = null
    private var previewReq: CaptureRequest.Builder? = null
    private var sensorOrientation = 90
    private var previewSize = Size(1920, 1080)
    private var rawMode = false

    /** Dipanggil untuk memodifikasi request preview dan foto (ISO/shutter/fokus/WB). */
    @Volatile var manualHook: ((CaptureRequest.Builder) -> Unit)? = null

    // pasangan gambar RAW + hasil capture untuk DngCreator
    private var rawImage: Image? = null
    private var rawResult: TotalCaptureResult? = null
    private var rawCb: ((Uri?) -> Unit)? = null

    private fun chooseSize(sizes: Array<Size>, maxArea: Int): Size {
        val ok = sizes.filter { it.width * it.height <= maxArea }
        val wide = ok.filter { abs(it.width.toFloat() / it.height - 16f / 9f) < 0.05f }
        return (wide.ifEmpty { ok }).maxByOrNull { it.width * it.height } ?: sizes.first()
    }

    private fun errName(e: Int) = when (e) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "kamera sedang dipakai"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "terlalu banyak kamera terbuka"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "kamera dinonaktifkan kebijakan/vendor"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "kesalahan perangkat kamera"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "kesalahan layanan kamera"
        else -> "tidak diketahui"
    }

    /** onResult dipanggil tepat sekali (di thread kamera). */
    @SuppressLint("MissingPermission")
    fun open(id: String, view: TextureView, front: Boolean, raw: Boolean = false, onResult: (Boolean, String) -> Unit) {
        val done = AtomicBoolean(false)
        fun finish(ok: Boolean, msg: String) { if (done.compareAndSet(false, true)) onResult(ok, msg) }
        rawMode = raw
        try {
            val ch = cm.getCameraCharacteristics(id)
            chars = ch
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) { finish(false, "Tidak ada daftar resolusi untuk ID $id"); return }
            previewSize = chooseSize(map.getOutputSizes(SurfaceTexture::class.java), 1920 * 1080)
            if (raw) {
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                val rawOk = caps?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
                val rs = map.getOutputSizes(ImageFormat.RAW_SENSOR)
                if (!rawOk || rs == null || rs.isEmpty()) {
                    finish(false, "HP tidak mendukung output RAW untuk ID $id (capability RAW tidak ada)"); return
                }
                val big = rs.maxByOrNull { it.width * it.height }!!
                reader = ImageReader.newInstance(big.width, big.height, ImageFormat.RAW_SENSOR, 2)
            } else {
                val jpeg = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
                if (jpeg == null) { finish(false, "ID $id tidak mendukung JPEG"); return }
                reader = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 2)
            }

            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(d: CameraDevice) {
                    device = d
                    try {
                        val st = view.surfaceTexture
                        if (st == null) { finish(false, "TextureView belum siap"); return }
                        st.setDefaultBufferSize(previewSize.width, previewSize.height)
                        val surface = Surface(st)
                        val req = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(surface)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            manualHook?.invoke(this)
                        }
                        previewReq = req
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(surface, reader!!.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try { s.setRepeatingRequest(req.build(), null, handler); finish(true, "OK") }
                                catch (e: Exception) { finish(false, "Preview gagal: ${e.message}") }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                finish(false, "Konfigurasi sesi ditolak sistem" + if (raw) " (kombinasi preview + RAW tidak didukung)" else "")
                            }
                        }, handler)
                    } catch (e: Exception) { finish(false, "Sesi gagal: ${e.javaClass.simpleName} ${e.message}") }
                }
                override fun onDisconnected(d: CameraDevice) { d.close(); device = null; finish(false, "Kamera terputus") }
                override fun onError(d: CameraDevice, error: Int) {
                    d.close(); device = null
                    finish(false, "Error kode $error (${errName(error)})")
                }
            }, handler)
        } catch (e: CameraAccessException) {
            finish(false, "CameraAccessException: ${e.message}")
        } catch (e: SecurityException) {
            finish(false, "SecurityException: ${e.message}")
        } catch (e: Exception) {
            finish(false, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Terapkan ulang kontrol manual pada preview yang sedang berjalan. */
    fun refreshPreview() {
        val s = session ?: return
        val req = previewReq ?: return
        try {
            manualHook?.invoke(req)
            s.setRepeatingRequest(req.build(), null, handler)
        } catch (_: Exception) {}
    }

    /** Skala center-crop agar preview tidak melar di layar. */
    fun applyTransform(view: TextureView) {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val upright = if (sensorOrientation == 90 || sensorOrientation == 270)
            previewSize.height.toFloat() / previewSize.width else previewSize.width.toFloat() / previewSize.height
        val v = vw / vh
        val kx: Float
        val ky: Float
        if (upright > v) { kx = upright / v; ky = 1f } else { kx = 1f; ky = v / upright }
        view.setTransform(Matrix().apply { setScale(kx, ky, vw / 2f, vh / 2f) })
    }

    /** Foto JPEG resolusi penuh; callback di thread kamera. */
    fun capture(onSaved: (Uri?) -> Unit) {
        val d = device
        val s = session
        val r = reader
        if (d == null || s == null || r == null || rawMode) { onSaved(null); return }
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (e: Exception) { null }
            if (img == null) { onSaved(null); return@setOnImageAvailableListener }
            val bytes = try {
                val buf = img.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            } finally { img.close() }
            onSaved(saveJpeg(bytes))
        }, handler)
        try {
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface)
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                manualHook?.invoke(this)
            }
            s.capture(req.build(), null, handler)
        } catch (e: Exception) { onSaved(null) }
    }

    /** Foto RAW -> DNG; callback di thread kamera. */
    fun captureRaw(onSaved: (Uri?) -> Unit) {
        val d = device
        val s = session
        val r = reader
        if (d == null || s == null || r == null || !rawMode) { onSaved(null); return }
        synchronized(this) { rawImage?.close(); rawImage = null; rawResult = null; rawCb = onSaved }
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireNextImage() } catch (e: Exception) { null }
            if (img != null) synchronized(this) { rawImage?.close(); rawImage = img; tryWriteDng() }
        }, handler)
        try {
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                manualHook?.invoke(this)
            }
            s.capture(req.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(ss: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) {
                    synchronized(this@DirectCamera) { rawResult = res; tryWriteDng() }
                }
            }, handler)
        } catch (e: Exception) { onSaved(null) }
    }

    private fun exifOrientation() = when (sensorOrientation) {
        90 -> 6; 180 -> 3; 270 -> 8; else -> 1
    }

    /** Dipanggil saat gambar RAW dan hasil capture sama-sama tersedia. */
    private fun tryWriteDng() {
        val img = rawImage ?: return
        val res = rawResult ?: return
        val ch = chars ?: return
        val cb = rawCb
        rawImage = null; rawResult = null; rawCb = null
        var uri: Uri? = null
        try {
            val name = "IMG_RAW_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val cv = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "$name.dng")
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/uiCam")
            }
            uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
            if (uri != null) {
                ctx.contentResolver.openOutputStream(uri)?.use { out ->
                    val dng = DngCreator(ch, res)
                    dng.setOrientation(exifOrientation())
                    dng.writeImage(out, img)
                    dng.close()
                }
            }
        } catch (e: Exception) {
            uri = null
        } finally {
            try { img.close() } catch (_: Exception) {}
        }
        cb?.invoke(uri)
    }

    private fun saveJpeg(bytes: ByteArray): Uri? = try {
        val name = "IMG_UW_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val cv = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/uiCam")
        }
        val uri = ctx.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
        if (uri != null) ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        uri
    } catch (e: Exception) { null }

    fun close() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        synchronized(this) { try { rawImage?.close() } catch (_: Exception) {}; rawImage = null; rawResult = null; rawCb = null }
        session = null; device = null; reader = null; previewReq = null
    }
}

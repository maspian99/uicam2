package com.uicam.app

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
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
 * Jalur D untuk lensa yang disembunyikan vendor: buka Camera ID langsung lewat Camera2
 * (tanpa CameraX). Hanya preview + foto JPEG; tanpa video/stabilizer/bokeh.
 * Kalau sistem menolak, alasan persisnya dikembalikan lewat callback.
 */
class DirectCamera(private val ctx: Context) {
    private val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("uicam-direct").also { it.start() }
    private val handler = Handler(thread.looper)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var sensorOrientation = 90
    private var previewSize = Size(1920, 1080)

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

    /** Dipanggil di thread kamera; onResult dipanggil tepat sekali. */
    @SuppressLint("MissingPermission")
    fun open(id: String, view: TextureView, front: Boolean, onResult: (Boolean, String) -> Unit) {
        val done = AtomicBoolean(false)
        fun finish(ok: Boolean, msg: String) { if (done.compareAndSet(false, true)) onResult(ok, msg) }
        try {
            val ch = cm.getCameraCharacteristics(id)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) { finish(false, "Tidak ada daftar resolusi untuk ID $id"); return }
            previewSize = chooseSize(map.getOutputSizes(android.graphics.SurfaceTexture::class.java), 1920 * 1080)
            val jpeg = map.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
            if (jpeg == null) { finish(false, "ID $id tidak mendukung JPEG"); return }
            reader = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 2)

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
                        }
                        @Suppress("DEPRECATION")
                        d.createCaptureSession(listOf(surface, reader!!.surface), object : CameraCaptureSession.StateCallback() {
                            override fun onConfigured(s: CameraCaptureSession) {
                                session = s
                                try { s.setRepeatingRequest(req.build(), null, handler); finish(true, "OK") }
                                catch (e: Exception) { finish(false, "Preview gagal: ${e.message}") }
                            }
                            override fun onConfigureFailed(s: CameraCaptureSession) {
                                finish(false, "Konfigurasi sesi ditolak sistem")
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

    /** Ambil JPEG resolusi penuh; callback dipanggil di thread kamera. */
    fun capture(onSaved: (Uri?) -> Unit) {
        val d = device
        val s = session
        val r = reader
        if (d == null || s == null || r == null) { onSaved(null); return }
        r.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (e: Exception) { null }
            if (img == null) { onSaved(null); return@setOnImageAvailableListener }
            val bytes = try {
                val buf = img.planes[0].buffer
                ByteArray(buf.remaining()).also { buf.get(it) }
            } finally { img.close() }
            onSaved(save(bytes))
        }, handler)
        try {
            val req = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface)
                set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            s.capture(req.build(), null, handler)
        } catch (e: Exception) { onSaved(null) }
    }

    private fun save(bytes: ByteArray): Uri? = try {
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
        session = null; device = null; reader = null
    }
}

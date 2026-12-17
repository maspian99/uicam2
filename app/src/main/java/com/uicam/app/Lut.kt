package com.uicam.app

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** LUT 3D: data = size^3 * 3 float (0..1), indeks (b*N*N + g*N + r) * 3. */
class Lut(val size: Int, val data: FloatArray) {

    /** RGBA lebar N*N tinggi N (x = b*N + r, y = g) untuk tekstur OpenGL, N <= 33. */
    fun rgbaForGl(): Pair<Int, ByteArray> {
        val src = if (size > 33) Luts.resample(this, 33) else this
        val n = src.size
        val out = ByteArray(n * n * n * 4)
        for (g in 0 until n) for (b in 0 until n) for (r in 0 until n) {
            val i = ((b * n + g) * n + r) * 3
            val o = (g * n * n + b * n + r) * 4
            out[o] = (src.data[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            out[o + 1] = (src.data[i + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            out[o + 2] = (src.data[i + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
            out[o + 3] = 255.toByte()
        }
        return n to out
    }

    /** Interpolasi trilinear; hasil ditulis ke out[0..2]. */
    fun lookup(r: Float, g: Float, b: Float, out: FloatArray) {
        val n = size
        val fr = r.coerceIn(0f, 1f) * (n - 1)
        val fg = g.coerceIn(0f, 1f) * (n - 1)
        val fb = b.coerceIn(0f, 1f) * (n - 1)
        val r0 = fr.toInt(); val g0 = fg.toInt(); val b0 = fb.toInt()
        val r1 = min(r0 + 1, n - 1); val g1 = min(g0 + 1, n - 1); val b1 = min(b0 + 1, n - 1)
        val dr = fr - r0; val dg = fg - g0; val db = fb - b0
        for (c in 0..2) {
            val c00 = at(r0, g0, b0, c) * (1 - dr) + at(r1, g0, b0, c) * dr
            val c10 = at(r0, g1, b0, c) * (1 - dr) + at(r1, g1, b0, c) * dr
            val c01 = at(r0, g0, b1, c) * (1 - dr) + at(r1, g0, b1, c) * dr
            val c11 = at(r0, g1, b1, c) * (1 - dr) + at(r1, g1, b1, c) * dr
            val c0 = c00 * (1 - dg) + c10 * dg
            val c1 = c01 * (1 - dg) + c11 * dg
            out[c] = c0 * (1 - db) + c1 * db
        }
    }

    private fun at(ri: Int, gi: Int, bi: Int, c: Int): Float = data[((bi * size + gi) * size + ri) * 3 + c]
}

object Luts {

    /** Parser .cube (LUT_3D_SIZE). null bila format tidak didukung. */
    fun parseCube(text: String): Lut? {
        var n = 0
        val vals = ArrayList<Float>()
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("LUT_3D_SIZE")) { n = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0; continue }
            if (line.startsWith("LUT_1D_SIZE")) return null
            if (line[0].isLetter()) continue
            val p = line.split(Regex("\\s+"))
            if (p.size >= 3) {
                val a = p[0].toFloatOrNull(); val b = p[1].toFloatOrNull(); val d = p[2].toFloatOrNull()
                if (a != null && b != null && d != null) { vals.add(a); vals.add(b); vals.add(d) }
            }
        }
        if (n < 2 || vals.size != n * n * n * 3) return null
        return Lut(n, vals.toFloatArray())
    }

    fun resample(l: Lut, target: Int): Lut {
        val out = FloatArray(target * target * target * 3)
        val tmp = FloatArray(3)
        for (b in 0 until target) for (g in 0 until target) for (r in 0 until target) {
            l.lookup(r / (target - 1f), g / (target - 1f), b / (target - 1f), tmp)
            val i = ((b * target + g) * target + r) * 3
            out[i] = tmp[0]; out[i + 1] = tmp[1]; out[i + 2] = tmp[2]
        }
        return Lut(target, out)
    }

    private fun build(n: Int, f: (Float, Float, Float, FloatArray) -> Unit): Lut {
        val d = FloatArray(n * n * n * 3)
        val o = FloatArray(3)
        for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
            f(r / (n - 1f), g / (n - 1f), b / (n - 1f), o)
            val i = ((b * n + g) * n + r) * 3
            d[i] = o[0].coerceIn(0f, 1f); d[i + 1] = o[1].coerceIn(0f, 1f); d[i + 2] = o[2].coerceIn(0f, 1f)
        }
        return Lut(n, d)
    }

    private fun scurve(x: Float, k: Float): Float {
        val s = x * x * (3f - 2f * x)
        return x * (1f - k) + s * k
    }

    private fun luma(r: Float, g: Float, b: Float) = 0.299f * r + 0.587f * g + 0.114f * b

    private fun sat(r: Float, g: Float, b: Float, s: Float, o: FloatArray) {
        val l = luma(r, g, b)
        o[0] = l + (r - l) * s; o[1] = l + (g - l) * s; o[2] = l + (b - l) * s
    }

    /** Preset look film dibuat secara prosedural (tanpa aset). */
    fun presets(): List<Pair<String, Lut>> = listOf(
        "Film Hangat" to build(17) { r, g, b, o ->
            o[0] = scurve(r, 0.35f) * 1.06f + 0.02f
            o[1] = scurve(g, 0.35f) * 1.00f + 0.012f
            o[2] = scurve(b, 0.35f) * 0.90f + 0.005f
        },
        "Teal & Orange" to build(17) { r, g, b, o ->
            val l = luma(r, g, b)
            val sh = (0.5f - l) * 0.14f
            o[0] = scurve(r, 0.3f) - sh * 0.9f + (l - 0.5f) * 0.10f
            o[1] = scurve(g, 0.3f) + sh * 0.25f
            o[2] = scurve(b, 0.3f) + sh * 1.1f - (l - 0.5f) * 0.10f
        },
        "Pudar" to build(17) { r, g, b, o ->
            sat(r, g, b, 0.82f, o)
            o[0] = 0.07f + o[0] * 0.86f; o[1] = 0.07f + o[1] * 0.86f; o[2] = 0.09f + o[2] * 0.86f
        },
        "Noir" to build(17) { r, g, b, o ->
            val l = scurve(luma(r, g, b), 0.55f).pow(1.1f)
            o[0] = l; o[1] = l; o[2] = l
        },
        "Sinematik" to build(17) { r, g, b, o ->
            sat(r, g, b, 0.88f, o)
            val l = luma(r, g, b)
            val sh = (0.5f - l) * 0.08f
            o[0] = scurve(o[0], 0.4f) - sh * 0.6f
            o[1] = scurve(o[1], 0.4f)
            o[2] = scurve(o[2], 0.4f) + sh
        },
        "Vivid Kota" to build(17) { r, g, b, o ->
            sat(r, g, b, 1.28f, o)
            o[0] = scurve(o[0], 0.3f); o[1] = scurve(o[1], 0.3f); o[2] = scurve(o[2], 0.3f)
        }
    )

    /** Proses bitmap di tempat: LUT (campuran mix) + butiran film, per potongan baris agar hemat memori. */
    fun processBitmap(bmp: Bitmap, lut: Lut?, mix: Float, grain: Float) {
        if (lut == null && grain <= 0f) return
        val w = bmp.width
        val h = bmp.height
        val rows = max(1, min(h, 400000 / max(w, 1)))
        val px = IntArray(w * rows)
        val tmp = FloatArray(3)
        var seed = 0x2545F491
        var y = 0
        while (y < h) {
            val hh = min(rows, h - y)
            bmp.getPixels(px, 0, w, 0, y, w, hh)
            for (i in 0 until w * hh) {
                val p = px[i]
                var r = ((p shr 16) and 0xFF) / 255f
                var g = ((p shr 8) and 0xFF) / 255f
                var b = (p and 0xFF) / 255f
                if (lut != null) {
                    lut.lookup(r, g, b, tmp)
                    r += (tmp[0] - r) * mix; g += (tmp[1] - g) * mix; b += (tmp[2] - b) * mix
                }
                if (grain > 0f) {
                    seed = seed xor (seed shl 13); seed = seed xor (seed ushr 17); seed = seed xor (seed shl 5)
                    val n = ((seed and 0xFFFF) / 65535f - 0.5f) * grain * 0.25f
                    r += n; g += n; b += n
                }
                val ri = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val gi = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val bi = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                px[i] = (p and 0xFF000000.toInt()) or (ri shl 16) or (gi shl 8) or bi
            }
            bmp.setPixels(px, 0, w, 0, y, w, hh)
            y += hh
        }
    }
}

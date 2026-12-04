package com.prompt3d.app

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * v10: prepara a imagem antes de mandar para o SF3D na nuvem: recorte (no celular ou pelo fundo
 * liso), ampliação de imagens pequenas e ajuste leve de contraste. Nada aqui inventa detalhes.
 */
object ImagePrep {
    class Result(val bitmap: Bitmap, val notes: List<String>)

    fun prepare(src: Bitmap, cfg: CloudSettings, mask: (Bitmap) -> FloatArray?): Result {
        val notes = ArrayList<String>()
        var b = src.copy(Bitmap.Config.ARGB_8888, true) ?: src
        if (cfg.prepare) {
            val side = max(b.width, b.height)
            if (side < 768) {
                val s = 1024f / side
                b = Bitmap.createScaledBitmap(b, max(1, (b.width * s).toInt()), max(1, (b.height * s).toInt()), true)
                notes.add("imagem pequena ($side px) ampliada para ${max(b.width, b.height)} px")
            }
        }
        when (cfg.bgMode) {
            1 -> {
                val m = mask(b)
                if (m != null && m.size == b.width * b.height) {
                    applyAlpha(b, m)
                    notes.add("fundo removido no celular (U²-Net)")
                } else notes.add("U²-Net indisponível: o servidor vai recortar")
            }
            2 -> if (!hasTransparency(b)) {
                val m = plainBackground(b)
                if (m != null) {
                    applyAlpha(b, m)
                    notes.add("fundo liso recortado pela cor da borda")
                } else notes.add("o fundo não é liso: o servidor vai recortar")
            }
        }
        if (cfg.prepare) {
            val g = contrast(b)
            if (g != null) notes.add(g)
        }
        return Result(b, notes)
    }

    fun hasTransparency(b: Bitmap): Boolean {
        if (!b.hasAlpha()) return false
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return px.any { (it ushr 24) < 250 }
    }

    private fun applyAlpha(b: Bitmap, m: FloatArray) {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        for (i in px.indices) {
            val a = (m[i].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            px[i] = (a shl 24) or (px[i] and 0xFFFFFF)
        }
        b.setHasAlpha(true)
        b.setPixels(px, 0, w, 0, 0, w, h)
    }

    /** Fundo liso: enche a partir das bordas tudo que tem a cor da borda (com tolerância). */
    fun plainBackground(b: Bitmap): FloatArray? {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        // cor da borda: mediana por canal
        val border = ArrayList<Int>()
        for (x in 0 until w) { border.add(px[x]); border.add(px[(h - 1) * w + x]) }
        for (y in 0 until h) { border.add(px[y * w]); border.add(px[y * w + w - 1]) }
        fun med(sh: Int) = border.map { (it shr sh) and 255 }.sorted()[border.size / 2]
        val br = med(16); val bg = med(8); val bb = med(0)
        fun dist(c: Int): Float {
            val dr = ((c shr 16) and 255) - br
            val dg = ((c shr 8) and 255) - bg
            val db = (c and 255) - bb
            return sqrt((dr * dr + dg * dg + db * db).toFloat()) / 441f
        }
        // a borda precisa ser quase toda dessa cor
        if (border.count { dist(it) < 0.08f } < 0.85f * border.size) return null
        val tol = 0.1f
        val bgMask = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var sp = 0
        fun push(i: Int) {
            if (!bgMask[i] && dist(px[i]) < tol) { bgMask[i] = true; stack[sp++] = i }
        }
        for (x in 0 until w) { push(x); push((h - 1) * w + x) }
        for (y in 0 until h) { push(y * w); push(y * w + w - 1) }
        while (sp > 0) {
            val i = stack[--sp]
            val x = i % w
            val y = i / w
            if (x > 0) push(i - 1)
            if (x < w - 1) push(i + 1)
            if (y > 0) push(i - w)
            if (y < h - 1) push(i + w)
        }
        val fg = bgMask.count { !it }
        if (fg < 0.02f * w * h || fg > 0.95f * w * h) return null
        // borda suave: 1 pixel de transição
        val out = FloatArray(w * h) { if (bgMask[it]) 0f else 1f }
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            if (!bgMask[i] && (bgMask[i - 1] || bgMask[i + 1] || bgMask[i - w] || bgMask[i + w])) out[i] = 0.6f
        }
        return out
    }

    /** Contraste leve (só no objeto): estica de 0,5% a 99,5% com ganho de no máximo 1,35. */
    private fun contrast(b: Bitmap): String? {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val hist = IntArray(256)
        var n = 0
        for (c in px) {
            if ((c ushr 24) < 128) continue
            val l = (0.299f * ((c shr 16) and 255) + 0.587f * ((c shr 8) and 255) + 0.114f * (c and 255)).toInt().coerceIn(0, 255)
            hist[l]++
            n++
        }
        if (n < 100) return null
        var acc = 0
        var lo = 0
        while (lo < 255 && acc + hist[lo] < 0.005f * n) { acc += hist[lo]; lo++ }
        acc = 0
        var hi = 255
        while (hi > 0 && acc + hist[hi] < 0.005f * n) { acc += hist[hi]; hi-- }
        val range = hi - lo
        if (range <= 0 || range > 215) return null
        val gain = min(1.35f, 235f / range)
        if (abs(gain - 1f) < 0.05f) return null
        val mid = (lo + hi) / 2f
        for (i in px.indices) {
            val c = px[i]
            if ((c ushr 24) < 8) continue
            fun ch(v: Int) = ((v - mid) * gain + mid).toInt().coerceIn(0, 255)
            px[i] = (c and 0xFF000000.toInt()) or (ch((c shr 16) and 255) shl 16) or (ch((c shr 8) and 255) shl 8) or ch(c and 255)
        }
        b.setPixels(px, 0, w, 0, 0, w, h)
        return String.format(java.util.Locale.US, "contraste ajustado (x%.2f)", gain)
    }
}

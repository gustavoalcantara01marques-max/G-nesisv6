package com.prompt3d.app

import android.content.Context
import android.graphics.Bitmap
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** v10: cor exata no ponto mais próximo da superfície (textura da nuvem ou cor dos vértices). */
object SurfaceColor {
    fun colors(m: MeshData, points: FloatArray): FloatArray {
        if (points.isEmpty()) return FloatArray(0)
        val tex = if (m.hasTexture) m.texture else null
        return NativeMesh.sampleSurface(m.positions, m.indices, if (tex != null) m.uvs else null, tex,
            if (tex != null) m.texSize else 0, m.colors, points) ?: NearestColor(m).colors(points)
    }
}

/** v10: suavização que preserva quinas (filtro bilateral das normais, núcleo em C++). */
object MeshSmooth {
    val LABELS = listOf("Desligada", "Leve", "Média", "Forte")

    private fun params(level: Int): Triple<Int, Int, Float> = when (level) {
        1 -> Triple(3, 6, 0.25f)
        2 -> Triple(5, 10, 0.3f)
        else -> Triple(8, 16, 0.4f)
    }

    /** Novas posições e normais (os mesmos vértices e índices) ou null. */
    fun positions(pos: FloatArray, idx: IntArray, level: Int): Pair<FloatArray, FloatArray>? {
        if (level <= 0 || idx.size < 3) return null
        val (ni, vi, sg) = params(level)
        val r = NativeMesh.smoothMesh(pos, idx, ni, vi, sg) ?: return null
        return Pair(r[0] as FloatArray, r[1] as FloatArray)
    }

    /** A malha suavizada; UV e textura continuam valendo (só as posições mudam). */
    fun mesh(m: MeshData, level: Int): MeshData {
        val (p, n) = positions(m.positions, m.indices, level) ?: return m
        return if (m.hasTexture) MeshData(p, n, m.colors, m.indices, m.uvs, m.texture, m.texSize) else MeshData(p, n, m.colors, m.indices)
    }
}

/** v10: escolhas da visão explodida. */
data class PartOptions(
    /** 0 automático, 1 peça única, 2..12 peças. */
    val count: Int,
    /** 0 automático, 1 por forma, 2 por cor. */
    val mode: Int,
    val minFrac: Float,
) {
    companion object {
        val COUNT_LABELS = listOf("Automático", "Peça única") + (2..12).map { "$it peças" }
        val MODE_LABELS = listOf("Automático", "Por forma (onde afina)", "Por cor")
        val MIN_VALUES = listOf(0.003f, 0.008f, 0.02f, 0.05f, 0.10f)
        val MIN_LABELS = listOf("0,3% (deixa lascas)", "0,8% (padrão)", "2%", "5%", "10% (só peças grandes)")

        fun load(ctx: Context): PartOptions {
            val p = Settings.prefs(ctx)
            return PartOptions(p.getInt("partCount", 0).coerceIn(0, 12), p.getInt("partMode", 0).coerceIn(0, 2),
                p.getFloat("partMin", 0.008f).coerceIn(0.001f, 0.25f))
        }

        fun save(ctx: Context, o: PartOptions) {
            Settings.prefs(ctx).edit().putInt("partCount", o.count).putInt("partMode", o.mode).putFloat("partMin", o.minFrac).apply()
        }
    }

    fun describe(): String = COUNT_LABELS[count.coerceIn(0, COUNT_LABELS.size - 1)].lowercase(Locale.ROOT) + ", " +
        MODE_LABELS[mode].lowercase(Locale.ROOT) + String.format(Locale.US, ", menor peça %.1f%%", minFrac * 100)
}

/** v10: juntar e dividir peças à mão. */
object PartEdit {
    /** Junta as peças a e b (índices) numa só; o nome e o tipo ficam os da maior. */
    fun merge(parts: List<PartMesh>, a: Int, b: Int): List<PartMesh> {
        if (a == b || a !in parts.indices || b !in parts.indices) return parts
        val pa = parts[a]
        val pb = parts[b]
        val big = if (pa.fraction >= pb.fraction) pa else pb
        val m = concat(listOf(pa.mesh, pb.mesh))
        val info = big.info.copyOf()
        val fa = max(pa.fraction, 1e-6f)
        val fb = max(pb.fraction, 1e-6f)
        info[PartMesh.FRACTION] = pa.fraction + pb.fraction
        for (d in 0 until 3) {
            info[PartMesh.CENTER + d] = (pa.info[PartMesh.CENTER + d] * fa + pb.info[PartMesh.CENTER + d] * fb) / (fa + fb)
            info[PartMesh.MIN + d] = min(pa.info[PartMesh.MIN + d], pb.info[PartMesh.MIN + d])
            info[PartMesh.MAX + d] = max(pa.info[PartMesh.MAX + d], pb.info[PartMesh.MAX + d])
        }
        info[PartMesh.THICKNESS] = max(pa.thickness, pb.thickness)
        val merged = PartMesh(big.name, m, info)
        val out = ArrayList<PartMesh>()
        for ((i, p) in parts.withIndex()) {
            if (i == a) out.add(merged) else if (i != b) out.add(p)
        }
        // a principal (maior) continua primeiro
        out.sortByDescending { it.fraction }
        return out
    }

    /** Divide a peça i em duas pelo lugar onde ela mais afina (ou ao meio). */
    fun split(parts: List<PartMesh>, i: Int, full: MeshData, colorsAt: ((FloatArray) -> FloatArray)?, log: (String) -> Unit): List<PartMesh>? {
        val p = parts.getOrNull(i) ?: return null
        val r = 112
        val f = NativeMesh.voxelize(p.mesh.positions, p.mesh.indices, r) ?: return null
        val seg = ByteArray(r * r * r)
        val info = NativeMesh.segmentParts(f, null, r, seg, 2, 1, 0.02f, null, null) ?: return null
        if (info[0].toInt() < 2) {
            log("dividir: não achei onde cortar ${p.name}")
            return null
        }
        val tmp = FloatArray(r * r * r)
        val news = ArrayList<PartMesh>()
        val colors = colorsAt ?: { pts: FloatArray -> SurfaceColor.colors(full, pts) }
        for (k in 1..2) {
            NativeMesh.partField(f, seg, r, k, tmp)
            val raw = NativeMesh.surfaceNets(tmp, r, 0f) ?: continue
            var pos = raw[0] as FloatArray
            var nor = raw[1] as FloatArray
            var idx = raw[2] as IntArray
            if (idx.size < 30) continue
            NativeMesh.cleanMesh(pos, nor, idx, true, 0, 0)?.let { c ->
                if ((c[2] as IntArray).isNotEmpty()) { pos = c[0] as FloatArray; nor = c[1] as FloatArray; idx = c[2] as IntArray }
            }
            MeshSmooth.positions(pos, idx, 1)?.let { pos = it.first; nor = it.second }
            val o = 1 + (k - 1) * PartMesh.INFO
            val pi = info.copyOfRange(o, o + PartMesh.INFO)
            pi[PartMesh.FRACTION] = pi[PartMesh.FRACTION] * p.fraction
            pi[PartMesh.KIND] = if (k == 1) p.info[PartMesh.KIND] else PartMesh.KIND_LIMB.toFloat()
            news.add(PartMesh(p.name + if (k == 1) " A" else " B", MeshData(pos, nor, colors(pos), idx), pi))
        }
        if (news.size < 2) return null
        val out = ArrayList<PartMesh>()
        for ((j, q) in parts.withIndex()) if (j == i) out.addAll(news) else out.add(q)
        out.sortByDescending { it.fraction }
        return out
    }

    fun concat(ms: List<MeshData>): MeshData {
        val nv = ms.sumOf { it.vertexCount }
        val ni = ms.sumOf { it.indices.size }
        val pos = FloatArray(3 * nv)
        val nor = FloatArray(3 * nv)
        val col = FloatArray(3 * nv)
        val idx = IntArray(ni)
        // textura: só se todas tiverem a mesma (mesmo atlas)
        val tex = ms.first().texture
        val sameTex = tex != null && ms.all { it.texture === tex && it.uvs != null }
        val uv = if (sameTex) FloatArray(2 * nv) else null
        var v0 = 0
        var i0 = 0
        for (m in ms) {
            m.positions.copyInto(pos, 3 * v0)
            m.normals.copyInto(nor, 3 * v0)
            m.colors.copyInto(col, 3 * v0)
            if (uv != null) m.uvs!!.copyInto(uv, 2 * v0)
            for (t in m.indices.indices) idx[i0 + t] = m.indices[t] + v0
            v0 += m.vertexCount
            i0 += m.indices.size
        }
        return if (uv != null) MeshData(pos, nor, col, idx, uv, tex, ms.first().texSize) else MeshData(pos, nor, col, idx)
    }
}

/**
 * v10: reconhece imagens de holograma, wireframe ou raio-X (linhas brilhantes em fundo escuro, sem
 * superfície sólida). O SF3D precisa de superfícies opacas; nesses casos a IA recria o objeto sólido.
 */
object Hologram {
    class Check(val likely: Boolean, val score: Float, val reasons: List<String>)

    fun check(src: Bitmap): Check {
        val s = 128
        val b = Bitmap.createScaledBitmap(src, s, s, true)
        val px = IntArray(s * s)
        b.getPixels(px, 0, s, 0, 0, s, s)
        val lum = FloatArray(s * s)
        var dark = 0
        var bright = 0
        var cool = 0
        var satSum = 0f
        for (i in px.indices) {
            val c = px[i]
            val r = ((c shr 16) and 255) / 255f
            val g = ((c shr 8) and 255) / 255f
            val bl = (c and 255) / 255f
            val a = ((c ushr 24) and 255) / 255f
            val l = (0.299f * r + 0.587f * g + 0.114f * bl) * a
            lum[i] = l
            if (l < 0.13f) dark++
            if (l > 0.35f) {
                bright++
                val mx = max(r, max(g, bl))
                val mn = min(r, min(g, bl))
                satSum += if (mx > 0) (mx - mn) / mx else 0f
                // azul/ciano/verde-água ou branco-azulado: o "brilho de holograma"
                if (bl >= r && (bl > 0.55f || g > 0.55f) && bl + g > 1.6f * r) cool++
            }
        }
        var border = 0
        var borderDark = 0
        for (i in 0 until s) for (j in listOf(0, 1, s - 2, s - 1)) {
            for (q in listOf(i * s + j, j * s + i)) {
                border++
                if (lum[q] < 0.13f) borderDark++
            }
        }
        // linhas finas: pixels claros com vizinho escuro (bordas de linha) em relação a todos os claros
        var edge = 0
        for (y in 1 until s - 1) for (x in 1 until s - 1) {
            val q = y * s + x
            if (lum[q] <= 0.35f) continue
            if (lum[q - 1] < 0.18f || lum[q + 1] < 0.18f || lum[q - s] < 0.18f || lum[q + s] < 0.18f) edge++
        }
        val n = (s * s).toFloat()
        val darkFrac = dark / n
        val borderFrac = borderDark / border.toFloat()
        val lineFrac = if (bright > 0) edge / bright.toFloat() else 0f
        val coolFrac = if (bright > 0) cool / bright.toFloat() else 0f
        val reasons = ArrayList<String>()
        var score = 0f
        if (borderFrac > 0.7f) { score += 0.3f; reasons.add("fundo escuro") }
        if (darkFrac > 0.45f) { score += 0.2f; reasons.add("imagem quase toda escura") }
        if (lineFrac > 0.4f) { score += 0.3f; reasons.add("objeto feito de linhas finas") }
        if (coolFrac > 0.45f) { score += 0.2f; reasons.add("brilho azulado de holograma") }
        if (bright < 0.02f * n) score -= 0.3f
        return Check(score >= 0.7f, score, reasons)
    }

    const val SYSTEM = "You turn holographic, wireframe, x-ray or neon line renders into a description of the REAL, SOLID " +
        "object they depict, so an image generator can draw it as an opaque physical object for 3D reconstruction. " +
        "Keep the same object, pose, proportions and viewpoint. Choose plausible real materials and colors (for example " +
        "painted metal, plastic, fabric, skin), not glowing lines. Answer ONLY with JSON: " +
        "{\"object\": \"short name in Brazilian Portuguese\", \"prompt\": \"English prompt, at most 60 words: the solid object, " +
        "its materials and colors, same pose and view, full object in frame, centered, plain white background, soft studio light, " +
        "no glow, no wireframe, no transparency, no text\", \"view\": \"front|side|three-quarter|top\"}"

    fun user(label: String?): String = "This image is a hologram/wireframe render" +
        (if (!label.isNullOrBlank()) " (the user called it \"$label\")" else "") +
        ". Describe the real solid object as asked."
}

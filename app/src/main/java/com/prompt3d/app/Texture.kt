package com.prompt3d.app

import kotlin.math.max
import kotlin.math.min

/** Cor do vértice mais próximo de uma malha (para modelos da galeria, que não têm o triplano). */
class NearestColor(private val m: MeshData) {
    private val g = 48
    private val cells = HashMap<Int, IntArray>()

    init {
        val lists = HashMap<Int, ArrayList<Int>>()
        for (v in 0 until m.vertexCount) lists.getOrPut(cell(m.positions[3 * v], m.positions[3 * v + 1], m.positions[3 * v + 2])) { ArrayList() }.add(v)
        for ((k, l) in lists) cells[k] = l.toIntArray()
    }

    private fun c(x: Float) = ((x + 1f) * 0.5f * g).toInt().coerceIn(0, g - 1)
    private fun cell(x: Float, y: Float, z: Float) = (c(x) * g + c(y)) * g + c(z)

    fun colors(points: FloatArray): FloatArray {
        val n = points.size / 3
        val out = FloatArray(n * 3) { 0.72f }
        for (q in 0 until n) {
            val x = points[3 * q]; val y = points[3 * q + 1]; val z = points[3 * q + 2]
            val ci = c(x); val cj = c(y); val ck = c(z)
            var best = -1
            var bd = Float.MAX_VALUE
            for (ring in 0..3) {
                for (i in max(0, ci - ring)..min(g - 1, ci + ring)) for (j in max(0, cj - ring)..min(g - 1, cj + ring))
                    for (k in max(0, ck - ring)..min(g - 1, ck + ring)) {
                        val list = cells[(i * g + j) * g + k] ?: continue
                        for (v in list) {
                            val dx = m.positions[3 * v] - x; val dy = m.positions[3 * v + 1] - y; val dz = m.positions[3 * v + 2] - z
                            val d = dx * dx + dy * dy + dz * dz
                            if (d < bd) { bd = d; best = v }
                        }
                    }
                if (best >= 0) break
            }
            if (best >= 0) for (ch in 0 until 3) out[3 * q + ch] = m.colors[3 * best + ch]
        }
        return out
    }
}

/**
 * Textura: cada par de triângulos ganha uma célula do atlas e cada texel recebe a cor da rede
 * (SF3D) no ponto 3D correspondente, então a textura tem mais detalhe que a cor por vértice.
 */
object Texture {
    private const val CHUNK = 262_144

    /** Malha com textura (vértices separados por triângulo) ou null se não couber. */
    fun bake(m: MeshData, wanted: Int, colorsAt: (FloatArray) -> FloatArray, log: (String) -> Unit,
             checkCancel: () -> Unit): MeshData? {
        var size = wanted
        var atlas: Array<Any>? = null
        while (size <= 2048) {
            atlas = NativeMesh.textureAtlas(m.positions, m.indices, size)
            if (atlas != null) break
            size *= 2
        }
        if (atlas == null) {
            log("textura: malha densa demais (${m.triangleCount} triângulos). Ative \"Simplificar malha\" ou use resolução menor.")
            return null
        }
        if (size != wanted) log("textura: $wanted px não cabe para ${m.triangleCount} triângulos; usando $size px")
        val uv = atlas[0] as FloatArray
        val pts = atlas[1] as FloatArray
        val pix = atlas[2] as IntArray
        val tex = IntArray(size * size) { 0xFF808080.toInt() }
        var start = 0
        val n = pix.size
        while (start < n) {
            checkCancel()
            val cnt = min(CHUNK, n - start)
            val col = colorsAt(pts.copyOfRange(3 * start, 3 * (start + cnt)))
            for (q in 0 until cnt) {
                val r = (col[3 * q].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val g = (col[3 * q + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val b = (col[3 * q + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                tex[pix[start + q]] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            start += cnt
        }
        val t = m.triangleCount
        val pos = FloatArray(9 * t)
        val nor = FloatArray(9 * t)
        val col = FloatArray(9 * t)
        for (tri in 0 until t) for (k in 0 until 3) {
            val v = m.indices[3 * tri + k]
            for (d in 0 until 3) {
                pos[9 * tri + 3 * k + d] = m.positions[3 * v + d]
                nor[9 * tri + 3 * k + d] = m.normals[3 * v + d]
                col[9 * tri + 3 * k + d] = m.colors[3 * v + d]
            }
        }
        log("textura: ${size}x$size px, ${n / 1000} mil texels coloridos pela rede")
        return MeshData(pos, nor, col, IntArray(3 * t) { it }, uv, tex, size)
    }
}

package com.prompt3d.app

import kotlin.math.max
import kotlin.math.min

/**
 * Grade adaptativa (v9): a rede calcula primeiro uma grade grossa (1 ponto a cada "step"); depois
 * só os pontos perto da superfície (e perto de quase-superfícies, para não perder partes finas)
 * são calculados na resolução cheia. O resto é interpolado da grade grossa: longe da superfície o
 * valor exato não muda a malha.
 */
class AdaptiveGrid(val res: Int, val step: Int) {
    /** Índices finos dos pontos da grade grossa, por eixo. */
    val axis: IntArray = run {
        val l = ArrayList<Int>()
        var i = 0
        while (i < res - 1) { l.add(i); i += step }
        l.add(res - 1)
        l.toIntArray()
    }
    val nc = axis.size
    /** Margem usada no último refine (para o registro). */
    var lastBand = 0f

    /** Ids lineares (finos) dos pontos grossos, na ordem (a, b, c). */
    fun coarseIds(): IntArray {
        val out = IntArray(nc * nc * nc)
        var q = 0
        for (a in 0 until nc) for (b in 0 until nc) for (c in 0 until nc) out[q++] = (axis[a] * res + axis[b]) * res + axis[c]
        return out
    }

    /** Célula grossa que contém o índice fino i (0..nc-2). */
    private val cellOf = IntArray(res).also { arr ->
        var c = 0
        for (i in 0 until res) {
            while (c < nc - 2 && axis[c + 1] <= i) c++
            arr[i] = c
        }
    }

    /**
     * Com os valores grossos: devolve o campo cheio já interpolado e os ids finos que ainda precisam
     * da rede (perto da superfície). band = margem em torno do limiar que conta como "perto"
     * (<= 0: automática, 1,5x a variação média da densidade entre dois pontos grossos na superfície).
     */
    fun refine(coarse: FloatArray, thr: Float, band0: Float = 0f): Pair<FloatArray, IntArray> {
        val n = res * res * res
        val field = FloatArray(n)
        val m = nc - 1
        val active = BooleanArray(m * m * m)
        fun cv(a: Int, b: Int, c: Int) = coarse[(a * nc + b) * nc + c]
        var band = band0
        if (band <= 0f) {
            var sum = 0.0
            var cnt = 0
            for (a in 0 until nc) for (b in 0 until nc) for (c in 0 until nc) {
                val v = cv(a, b, c)
                if (a + 1 < nc) { val w = cv(a + 1, b, c); if ((v > thr) != (w > thr)) { sum += kotlin.math.abs(v - w); cnt++ } }
                if (b + 1 < nc) { val w = cv(a, b + 1, c); if ((v > thr) != (w > thr)) { sum += kotlin.math.abs(v - w); cnt++ } }
                if (c + 1 < nc) { val w = cv(a, b, c + 1); if ((v > thr) != (w > thr)) { sum += kotlin.math.abs(v - w); cnt++ } }
            }
            band = if (cnt > 0) (1.5 * sum / cnt).toFloat() else 1e30f
        }
        lastBand = band
        for (a in 0 until m) for (b in 0 until m) for (c in 0 until m) {
            var lo = Float.MAX_VALUE
            var hi = -Float.MAX_VALUE
            for (da in 0..1) for (db in 0..1) for (dc in 0..1) {
                val v = cv(a + da, b + db, c + dc)
                lo = min(lo, v)
                hi = max(hi, v)
            }
            if (hi > thr - band && lo < thr + band) active[(a * m + b) * m + c] = true
        }
        // dilata 1 célula (a superfície pode passar entre dois pontos grossos)
        val dil = active.copyOf()
        for (a in 0 until m) for (b in 0 until m) for (c in 0 until m) {
            if (!active[(a * m + b) * m + c]) continue
            for (da in -1..1) for (db in -1..1) for (dc in -1..1) {
                val x = a + da; val y = b + db; val z = c + dc
                if (x in 0 until m && y in 0 until m && z in 0 until m) dil[(x * m + y) * m + z] = true
            }
        }
        val isCoarse = BooleanArray(res).also { arr -> for (i in axis) arr[i] = true }
        val ids = IntArray(n)
        var cnt = 0
        for (i in 0 until res) {
            val a = cellOf[i]
            val ta = (i - axis[a]).toFloat() / (axis[a + 1] - axis[a])
            for (j in 0 until res) {
                val b = cellOf[j]
                val tb = (j - axis[b]).toFloat() / (axis[b + 1] - axis[b])
                for (k in 0 until res) {
                    val c = cellOf[k]
                    val tc = (k - axis[c]).toFloat() / (axis[c + 1] - axis[c])
                    val q = (i * res + j) * res + k
                    // trilinear dentro da célula grossa
                    val c00 = cv(a, b, c) * (1 - tc) + cv(a, b, c + 1) * tc
                    val c01 = cv(a, b + 1, c) * (1 - tc) + cv(a, b + 1, c + 1) * tc
                    val c10 = cv(a + 1, b, c) * (1 - tc) + cv(a + 1, b, c + 1) * tc
                    val c11 = cv(a + 1, b + 1, c) * (1 - tc) + cv(a + 1, b + 1, c + 1) * tc
                    field[q] = (c00 * (1 - tb) + c01 * tb) * (1 - ta) + (c10 * (1 - tb) + c11 * tb) * ta
                    if (isCoarse[i] && isCoarse[j] && isCoarse[k]) continue
                    if (dil[(a * m + b) * m + c]) ids[cnt++] = q
                }
            }
        }
        return Pair(field, ids.copyOf(cnt))
    }

    /** Grade grossa como campo nc^3 (para a prévia rápida). */
    fun coarseField(coarse: FloatArray): FloatArray = coarse.copyOf()
}

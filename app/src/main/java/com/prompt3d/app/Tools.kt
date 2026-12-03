package com.prompt3d.app

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/** Malha a partir do resultado do C++: [posições, normais, cores, índices(, texto)]. */
internal fun meshFromNative(r: Array<Any>): MeshData =
    MeshData(r[0] as FloatArray, r[1] as FloatArray, r[2] as FloatArray, r[3] as IntArray)

/** v9: malha "fechada" para as ferramentas (a com textura vem com vértices separados por triângulo). */
fun baseMesh(m: MeshData): MeshData {
    if (!m.hasTexture) return m
    val r = NativeMesh.weldMesh(m.positions, m.colors, m.indices) ?: return m
    return meshFromNative(r)
}

// ───────────────────────── Inspetor de qualidade ─────────────────────────

/** Um problema achado pelo inspetor. severity: 0 info, 1 leve, 2 médio, 3 grave. */
class Issue(val title: String, val count: Int, val severity: Int, val fix: String, val autoFix: Boolean)

class InspectionReport(val v: FloatArray, val issues: List<Issue>, val score: Int, val thin: FloatArray?) {
    val tris get() = v[0].toInt()
    fun lines(): List<String> {
        val out = ArrayList<String>()
        out.add("Nota de qualidade: $score/100 · ${tris} triângulos · ${v[8].toInt()} parte(s)")
        if (issues.isEmpty()) out.add("✓ nenhum problema de malha encontrado")
        for (i in issues) {
            val g = when (i.severity) { 3 -> "GRAVE"; 2 -> "médio"; 1 -> "leve"; else -> "info" }
            out.add("• [$g] ${i.title}" + (if (i.count > 1) " (${i.count})" else "") + " → ${i.fix}" + if (i.autoFix) " (corrige sozinho)" else "")
        }
        return out
    }
}

object Inspector {
    // índices do C++ (tools.h, INS_*)
    private const val BORDER = 2; private const val NONMANIFOLD = 3; private const val HOLES = 4; private const val DEGEN = 5
    private const val DUPV = 6; private const val DUPF = 7; private const val COMPS = 8; private const val FLIPPED = 9
    private const val INVERTED = 10; private const val INTER = 11; private const val CAPPED = 12; private const val SMALL = 18

    fun inspect(m: MeshData, checkThickness: Float = 0f): InspectionReport {
        val b = baseMesh(m)
        val v = NativeMesh.inspectMesh(b.positions, b.indices, 3_000_000L) ?: FloatArray(19)
        val issues = ArrayList<Issue>()
        var score = 100
        fun add(cond: Boolean, i: Issue, penalty: Int) { if (cond) { issues.add(i); score -= penalty } }
        val holes = v[HOLES].toInt()
        add(holes > 0, Issue("buracos na malha", holes, 3, "fechar os buracos", true), min(30, 10 + 5 * holes))
        val nm = v[NONMANIFOLD].toInt()
        add(nm > 0, Issue("arestas não-manifold (3+ faces na mesma aresta)", nm, 2, "reparar a malha", false), min(20, 5 + nm / 10))
        val fl = v[FLIPPED].toInt()
        add(fl > 0, Issue("faces com orientação trocada", fl, 2, "reorientar as faces", true), min(15, 5 + fl / 20))
        val inv = v[INVERTED].toInt()
        add(inv > 0, Issue("partes com as normais para dentro (do avesso)", inv, 3, "desvirar", true), 15)
        val dg = v[DEGEN].toInt()
        add(dg > 0, Issue("faces degeneradas (área zero)", dg, 1, "remover", true), min(8, 2 + dg / 50))
        val df = v[DUPF].toInt()
        add(df > 0, Issue("faces duplicadas", df, 1, "remover", true), min(8, 2 + df / 20))
        val dv = v[DUPV].toInt()
        add(dv > 0, Issue("vértices duplicados", dv, 0, "juntar", true), min(5, 1 + dv / 500))
        val sm = v[SMALL].toInt()
        add(sm > 0, Issue("pedaços soltos pequenos", sm, 1, "remover os pedaços pequenos", true), min(10, 3 * sm))
        val it = v[INTER].toInt()
        add(it > 0, Issue("faces que se atravessam" + if (v[CAPPED] > 0) " (contagem parcial)" else "", it, 1,
            "normal em peças unidas; a maioria dos fatiadores aceita. Para remover: Corrigir (refaz pelo volume)", false), min(10, 2 + it / 50))
        var thin: FloatArray? = null
        if (checkThickness > 0f) {
            val r = NativeMesh.thickness(b.positions, b.normals, b.indices, checkThickness)
            if (r != null) {
                val st = r[1] as FloatArray
                thin = st
                add(st[2] > 0.02f, Issue(String.format(Locale.US, "paredes finas (%.0f%% da superfície)", 100 * st[2]), 0, 2,
                    "Refinar > engrossar paredes", false), min(15, (100 * st[2]).toInt()))
            }
        }
        return InspectionReport(v, issues, score.coerceIn(0, 100), thin)
    }

    /** Reparo automático (STL repair) em cima da malha base. Devolve (malha, texto). */
    fun repair(m: MeshData, removeSmall: Boolean): Pair<MeshData, String> {
        val b = baseMesh(m)
        val r = NativeMesh.repairMesh(b.positions, b.colors, b.indices, 200, removeSmall) ?: error("reparo falhou")
        return Pair(meshFromNative(r), r[4] as String)
    }
}

// ───────────────────────── Otimizador de malha ─────────────────────────

enum class OptLevel(val label: String, val keep: Float) {
    LOW("Leve (mantém 70%)", 0.7f),
    BALANCED("Equilibrado (mantém 40%)", 0.4f),
    EXTREME("Extremo (mantém 12%)", 0.12f),
}

object Optimizer {
    /** Simplifica por erro quadrático; a malha continua fechada e sem arestas defeituosas. */
    fun optimize(m: MeshData, level: OptLevel): Pair<MeshData, String> {
        val b = baseMesh(m)
        val target = max(200, (b.triangleCount * level.keep).toInt())
        val r = NativeMesh.decimateMesh(b.positions, b.colors, b.indices, target) ?: error("simplificação falhou")
        return Pair(meshFromNative(r), r[4] as String)
    }
}

// ───────────────────────── Impressão 3D ─────────────────────────

object PrintTools {
    /** Medidas do modelo (unidades da cena): x, y (altura), z. */
    fun size(m: MeshData): FloatArray {
        val lo = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        val hi = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (v in 0 until m.vertexCount) for (d in 0 until 3) {
            lo[d] = min(lo[d], m.positions[3 * v + d])
            hi[d] = max(hi[d], m.positions[3 * v + d])
        }
        return FloatArray(3) { max(1e-6f, hi[it] - lo[it]) }
    }

    fun bounds(m: MeshData): Pair<FloatArray, FloatArray> {
        val lo = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        val hi = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (v in 0 until m.vertexCount) for (d in 0 until 3) {
            lo[d] = min(lo[d], m.positions[3 * v + d])
            hi[d] = max(hi[d], m.positions[3 * v + d])
        }
        return Pair(lo, hi)
    }

    /** mm por unidade da cena, pela altura escolhida (Escala). */
    fun mmPerUnit(m: MeshData, heightMm: Float) = heightMm / size(m)[1]

    /** Cópia da malha pintada por um valor por vértice (mapa de calor para ver no visualizador). */
    fun heat(b: MeshData, color: (Int) -> FloatArray): MeshData {
        val col = FloatArray(b.colors.size)
        for (v in 0 until b.vertexCount) {
            val c = color(v)
            col[3 * v] = c[0]; col[3 * v + 1] = c[1]; col[3 * v + 2] = c[2]
        }
        return MeshData(b.positions, b.normals, col, b.indices)
    }

    /** Áreas suspensas em vermelho (precisam de suporte). Devolve (malha pintada, texto). */
    fun overhangMap(m: MeshData, deg: Float, mmPerUnit: Float): Pair<MeshData, String> {
        val b = baseMesh(m)
        val r = NativeMesh.overhangs(b.positions, b.indices, deg) ?: error("análise falhou")
        val per = r[0] as FloatArray
        val st = r[1] as FloatArray
        val mm2 = mmPerUnit * mmPerUnit
        val total = FloatArray(1)
        val mesh = heat(b) { v -> if (per[v] > 0.5f) floatArrayOf(1f, 0.25f, 0.2f) else floatArrayOf(0.62f, 0.66f, 0.72f) }
        total[0] = st[0]
        val text = String.format(Locale.US, "Suspenso a mais de %.0f°: %.0f cm² de superfície; suporte embaixo de ~%.0f cm² (vermelho no modelo).",
            deg, st[0] * mm2 / 100f, st[1] * mm2 / 100f) + if (st[0] * mm2 < 50f) " Quase nada: deve imprimir sem suporte." else ""
        return Pair(mesh, text)
    }

    /** Espessura das paredes: vermelho abaixo do mínimo, amarelo até 2x, verde acima. */
    fun thicknessMap(m: MeshData, minMm: Float, mmPerUnit: Float): Pair<MeshData, String> {
        val b = baseMesh(m)
        val minUnits = minMm / mmPerUnit
        val r = NativeMesh.thickness(b.positions, b.normals, b.indices, minUnits) ?: error("análise falhou")
        val per = r[0] as FloatArray
        val st = r[1] as FloatArray
        val mesh = heat(b) { v ->
            val t = per[v]
            when {
                t < 0f -> floatArrayOf(0.5f, 0.5f, 0.55f)
                t < minUnits -> floatArrayOf(1f, 0.2f, 0.2f)
                t < 2 * minUnits -> floatArrayOf(1f, 0.85f, 0.2f)
                else -> floatArrayOf(0.25f, 0.85f, 0.4f)
            }
        }
        val text = String.format(Locale.US, "Espessura: mínima %.1f mm, média %.1f mm; %.0f%% abaixo de %.1f mm (vermelho). Amarelo = até %.1f mm.",
            st[0] * mmPerUnit, st[1] * mmPerUnit, 100 * st[2], minMm, 2 * minMm)
        return Pair(mesh, text)
    }

    /** Quantas peças em cada eixo para caber na mesa (x, y = altura, z), com margem de 5%. */
    fun splitGrid(sizeMm: FloatArray, o: GenOptions): IntArray {
        val bed = floatArrayOf(o.bedX.toFloat(), o.bedZ.toFloat(), o.bedY.toFloat())
        return IntArray(3) { max(1, ceil(sizeMm[it] / (bed[it] * 0.95f)).toInt()) }
    }
}

// ───────────────────────── Exportação: conferir e glTF ─────────────────────────

object ExportCheck {
    /** Problemas que impedem exportar (null = tudo certo). */
    fun validate(meshes: List<MeshData>): String? {
        if (meshes.isEmpty()) return "nada para exportar"
        for ((i, m) in meshes.withIndex()) {
            if (m.vertexCount == 0 || m.triangleCount == 0) return "peça ${i + 1} vazia"
            if (m.positions.any { it.isNaN() || it.isInfinite() }) return "peça ${i + 1} tem coordenadas inválidas"
            val n = m.vertexCount
            if (m.indices.any { it < 0 || it >= n }) return "peça ${i + 1} tem índices fora da malha"
            if (m.hasTexture && (m.uvs!!.size != 2 * n || m.texture!!.size != m.texSize * m.texSize)) return "peça ${i + 1}: textura inconsistente"
        }
        return null
    }

    /** Aviso para STL: malha aberta não imprime bem; STL não leva cor nem textura. */
    fun stlNotes(meshes: List<MeshData>): String {
        var open = 0
        for (m in meshes) {
            val v = NativeMesh.inspectMesh(baseMesh(m).positions, baseMesh(m).indices, 0L) ?: continue
            if (v[2] > 0) open++
        }
        return (if (open > 0) "Atenção: $open peça(s) com buracos (use Inspecionar > Reparar antes de imprimir). " else "Malha fechada. ") +
            "STL leva só a forma (sem cor nem textura)."
    }
}

object Gltf {
    /**
     * glTF "separado": o .gltf (texto) aponta para o .bin com a geometria e a textura. Feito a
     * partir do GLB (mesmo conteúdo), trocando só onde fica o buffer.
     */
    fun write(meshes: List<Pair<String, MeshData>>, dir: File, base: String, scale: Float): List<File> {
        val bytes = ByteArrayOutputStream().also { MeshData.writeGlbMeshes(meshes, it, scale) }.toByteArray()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bb.getInt(0) == 0x46546C67) { "GLB inválido" }
        val jsonLen = bb.getInt(12)
        val json = JSONObject(String(bytes, 20, jsonLen, Charsets.UTF_8))
        val binStart = 20 + jsonLen + 8
        val binLen = bb.getInt(20 + jsonLen)
        val buffers = json.optJSONArray("buffers") ?: JSONArray()
        if (buffers.length() > 0) buffers.getJSONObject(0).put("uri", "$base.bin")
        val gltf = File(dir, "$base.gltf")
        val bin = File(dir, "$base.bin")
        gltf.writeText(json.toString())
        bin.outputStream().use { it.write(bytes, binStart, binLen) }
        return listOf(gltf, bin)
    }

    fun writeTo(meshes: List<Pair<String, MeshData>>, base: String, scale: Float, outGltf: OutputStream, outBin: OutputStream) {
        val tmp = File(System.getProperty("java.io.tmpdir") ?: "/data/local/tmp", "gltf_${System.nanoTime()}").apply { mkdirs() }
        try {
            val files = write(meshes, tmp, base, scale)
            files[0].inputStream().use { it.copyTo(outGltf) }
            files[1].inputStream().use { it.copyTo(outBin) }
        } finally {
            tmp.deleteRecursively()
        }
    }
}

package com.prompt3d.app

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Uma peça do modelo, para a visão explodida. A malha fica nas mesmas coordenadas da malha
 * inteira (cena em [-1, 1]); info tem os 16 valores de segment.h (tipo, centro, caixa, contatos...).
 */
class PartMesh(var name: String, val mesh: MeshData, val info: FloatArray) {
    val kind get() = info[KIND].toInt()
    val fraction get() = info[FRACTION]
    val center get() = floatArrayOf(info[CENTER], info[CENTER + 1], info[CENTER + 2])
    val contacts get() = info[CONTACTS].toInt()
    val thickness get() = info[THICKNESS]

    companion object {
        const val SCENE_LABEL = 0
        const val KIND = 1
        const val FRACTION = 2
        const val CENTER = 3
        const val MIN = 6
        const val MAX = 9
        const val CONTACTS = 12
        const val THICKNESS = 14
        const val INFO = 16

        const val KIND_MAIN = 0
        const val KIND_APPENDAGE = 1
        const val KIND_SEGMENT = 2
        const val KIND_LOOSE = 3
        const val KIND_SCENE = 4
        const val KIND_LIMB = 5
    }
}

/** Separa o modelo em peças (núcleo em C++, segment.cpp) e dá nomes a elas. */
object Parts {
    /** Resolução usada para separar modelos que só têm a malha (galeria). */
    private const val MESH_RES = 112

    /** Modelo gerado nesta sessão: usa o volume da cena (e os rótulos, se foi gerado por partes). */
    fun fromScene(sc: Scene, full: MeshData, log: (String) -> Unit, opt: PartOptions? = null): List<PartMesh> {
        // v10: com escolha do usuário (número/modo) os rótulos das peças planejadas só valem no automático
        val useLabels = sc.composed && (opt == null || (opt.count == 0 && opt.mode == 0))
        return build(sc.field, if (useLabels) sc.labels else null, sc.res, if (useLabels) sc.labelNames else emptyMap(), full, log, opt)
    }

    /** Modelo da galeria (só malha): voxeliza primeiro. */
    fun fromMesh(full: MeshData, log: (String) -> Unit, opt: PartOptions? = null): List<PartMesh> {
        val f = NativeMesh.voxelize(full.positions, full.indices, MESH_RES) ?: return emptyList()
        return build(f, null, MESH_RES, emptyMap(), full, log, opt)
    }

    private fun build(field: FloatArray, sceneLabels: ByteArray?, r: Int, names: Map<Int, String>, full: MeshData,
                      log: (String) -> Unit, opt: PartOptions?): List<PartMesh> {
        val t0 = System.nanoTime()
        val seg = ByteArray(r * r * r)
        val o = opt ?: PartOptions(0, 0, 0.008f)
        if (opt != null) log("peças: " + o.describe())
        // corte por cor: pontos densos com a cor da textura (os vértices da nuvem são poucos)
        val cs = if (o.mode == 2) (if (full.hasTexture) GlbReader.colorCloud(full, 120_000) else full) else null
        val info = NativeMesh.segmentParts(field, sceneLabels, r, seg, o.count, o.mode, o.minFrac, cs?.positions, cs?.colors)
            ?: return emptyList()
        val k = info[0].toInt()
        if (k <= 1) {
            log("peças: o modelo ficou como uma peça só")
            return emptyList()
        }
        val tmp = FloatArray(r * r * r)
        val colors = ColorLookup(full)
        val out = ArrayList<PartMesh>()
        for (p in 1..k) {
            val o = 1 + (p - 1) * PartMesh.INFO
            NativeMesh.partField(field, seg, r, p, tmp)
            val raw = NativeMesh.surfaceNets(tmp, r, 0f) ?: continue
            var pos = raw[0] as FloatArray
            var nor = raw[1] as FloatArray
            var idx = raw[2] as IntArray
            if (idx.size < 30) continue
            val cleaned = NativeMesh.cleanMesh(pos, nor, idx, true, 6, 0)
            if (cleaned != null && (cleaned[2] as IntArray).isNotEmpty()) {
                pos = cleaned[0] as FloatArray
                nor = cleaned[1] as FloatArray
                idx = cleaned[2] as IntArray
            }
            out.add(PartMesh("", MeshData(pos, nor, colors.sample(pos), idx), info.copyOfRange(o, o + PartMesh.INFO)))
        }
        if (out.size < 2) return emptyList()
        nameParts(out, names)
        log(String.format(Locale.US, "peças: %d (%s) em %.1f s", out.size, out.joinToString { it.name },
            (System.nanoTime() - t0) / 1e9))
        return out
    }

    // ───────────────────────── nomes ─────────────────────────

    /** Nomes pela forma e posição (a IA pode melhorar depois). Frente do objeto = -z, esquerda da foto = +x. */
    fun nameParts(parts: List<PartMesh>, sceneNames: Map<Int, String>) {
        val main = parts.first()
        val mc = main.center
        for ((i, p) in parts.withIndex()) {
            val label = p.info[PartMesh.SCENE_LABEL].toInt()
            val fromScene = sceneNames[label]
            if (p.kind == PartMesh.KIND_SCENE && !fromScene.isNullOrBlank()) {
                p.name = fromScene.replaceFirstChar { it.uppercase() }
                continue
            }
            if (i == 0) {
                p.name = "Corpo"
                continue
            }
            val c = p.center
            val dx = c[0] - mc[0]
            val dy = c[1] - mc[1]
            val dz = c[2] - mc[2]
            val up = dy > 0
            val vertical = abs(dy) >= max(abs(dx), abs(dz))
            p.name = when (p.kind) {
                PartMesh.KIND_APPENDAGE -> when {
                    p.contacts >= 2 -> "Alça"
                    vertical -> if (up) "Topo" else "Pé"
                    else -> "Peça lateral"
                }
                PartMesh.KIND_SEGMENT -> when {
                    width(p) < 0.35f * width(main) -> "Haste"
                    up -> "Topo"
                    else -> "Base"
                }
                PartMesh.KIND_LOOSE -> "Peça solta"
                else -> when {
                    vertical -> if (up) "Parte de cima" else "Parte de baixo"
                    abs(dx) >= abs(dz) -> if (dx > 0) "Lado esquerdo" else "Lado direito"
                    else -> if (dz < 0) "Frente" else "Trás"
                }
            }
        }
        dedupe(parts)
    }

    /** Meia largura horizontal da caixa da peça. */
    private fun width(p: PartMesh) = 0.5f * max(p.info[PartMesh.MAX] - p.info[PartMesh.MIN], p.info[PartMesh.MAX + 2] - p.info[PartMesh.MIN + 2])

    private fun dedupe(parts: List<PartMesh>) {
        val seen = HashMap<String, Int>()
        for (p in parts) {
            val n = (seen[p.name] ?: 0) + 1
            seen[p.name] = n
        }
        val counter = HashMap<String, Int>()
        for (p in parts) {
            if ((seen[p.name] ?: 0) <= 1) continue
            val n = (counter[p.name] ?: 0) + 1
            counter[p.name] = n
            p.name = "${p.name} $n"
        }
    }

    private val PALETTE = listOf(
        "red" to floatArrayOf(0.95f, 0.2f, 0.2f), "green" to floatArrayOf(0.2f, 0.85f, 0.3f),
        "blue" to floatArrayOf(0.25f, 0.4f, 1f), "yellow" to floatArrayOf(1f, 0.9f, 0.2f),
        "magenta" to floatArrayOf(0.95f, 0.25f, 0.9f), "cyan" to floatArrayOf(0.2f, 0.9f, 0.95f),
        "orange" to floatArrayOf(1f, 0.55f, 0.1f), "purple" to floatArrayOf(0.55f, 0.25f, 0.85f),
        "white" to floatArrayOf(0.95f, 0.95f, 0.95f), "brown" to floatArrayOf(0.55f, 0.35f, 0.2f),
        "pink" to floatArrayOf(1f, 0.6f, 0.7f), "lime" to floatArrayOf(0.7f, 1f, 0.3f),
        "teal" to floatArrayOf(0.1f, 0.55f, 0.5f), "gray" to floatArrayOf(0.5f, 0.5f, 0.5f),
        "navy" to floatArrayOf(0.1f, 0.15f, 0.45f), "olive" to floatArrayOf(0.5f, 0.5f, 0.1f),
    )

    /** Junta as peças numa malha só, cada uma com uma cor (para a IA ver quem é quem). */
    fun coloredMesh(parts: List<PartMesh>): MeshData {
        val nv = parts.sumOf { it.mesh.vertexCount }
        val ni = parts.sumOf { it.mesh.indices.size }
        val pos = FloatArray(3 * nv)
        val nor = FloatArray(3 * nv)
        val col = FloatArray(3 * nv)
        val idx = IntArray(ni)
        var v0 = 0
        var i0 = 0
        for ((pi, p) in parts.withIndex()) {
            val m = p.mesh
            m.positions.copyInto(pos, 3 * v0)
            m.normals.copyInto(nor, 3 * v0)
            val c = PALETTE[pi % PALETTE.size].second
            for (v in 0 until m.vertexCount) for (ch in 0 until 3) col[3 * (v0 + v) + ch] = c[ch]
            for (t in m.indices.indices) idx[i0 + t] = m.indices[t] + v0
            v0 += m.vertexCount
            i0 += m.indices.size
        }
        return MeshData(pos, nor, col, idx)
    }

    /** Pede ao Groq nomes melhores, mostrando as peças coloridas e a foto de referência. */
    fun nameWithAi(client: GroqClient, parts: List<PartMesh>, reference: Bitmap?, request: String?, log: (String) -> Unit) {
        val render = Quality.renders(coloredMesh(parts))
        val list = JSONArray()
        for ((i, p) in parts.withIndex()) {
            val c = p.center
            list.put(JSONObject()
                .put("id", i + 1)
                .put("color", PALETTE[i % PALETTE.size].first)
                .put("guess", p.name)
                .put("volume_percent", Math.round(p.fraction * 1000) / 10.0)
                .put("center", JSONArray().put(r2(c[0])).put(r2(c[1])).put(r2(c[2])))
                .put("touches_main_part_in", p.contacts))
        }
        val images = listOfNotNull(reference, render)
        val json = client.chatJson(AiPrompts.PARTS_SYSTEM, AiPrompts.partsUser(request, list.toString(), reference != null), images, 0.2)
        val arr = json.optJSONArray("parts") ?: return
        var changed = 0
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optInt("id", -1)
            val name = o.optString("name", "").trim().trim('"', '.', ' ')
            if (id !in 1..parts.size || name.isBlank() || name.length > 40) continue
            parts[id - 1].name = name.replaceFirstChar { it.uppercase() }
            changed++
        }
        if (changed > 0) {
            dedupe(parts)
            log("IA nomeou as peças: " + parts.joinToString { it.name })
        }
    }

    private fun r2(v: Float) = Math.round(v * 100) / 100.0

    /** Cor de cada vértice da peça = cor do vértice mais próximo da malha inteira. */
    private class ColorLookup(private val m: MeshData) {
        private val g = 48
        private val start = IntArray(g * g * g + 1)
        private val items = IntArray(m.vertexCount)

        private fun cell(v: Float) = (((v + 1f) * 0.5f) * g).toInt().coerceIn(0, g - 1)
        private fun key(i: Int, j: Int, k: Int) = (i * g + j) * g + k

        init {
            val p = m.positions
            val cnt = IntArray(g * g * g)
            for (v in 0 until m.vertexCount) cnt[key(cell(p[3 * v]), cell(p[3 * v + 1]), cell(p[3 * v + 2]))]++
            for (c in cnt.indices) start[c + 1] = start[c] + cnt[c]
            val fill = start.copyOf(cnt.size)
            for (v in 0 until m.vertexCount) items[fill[key(cell(p[3 * v]), cell(p[3 * v + 1]), cell(p[3 * v + 2]))]++] = v
        }

        fun sample(pos: FloatArray): FloatArray {
            val n = pos.size / 3
            val out = FloatArray(3 * n) { 0.72f }
            val p = m.positions
            for (v in 0 until n) {
                val x = pos[3 * v]
                val y = pos[3 * v + 1]
                val z = pos[3 * v + 2]
                val ci = cell(x)
                val cj = cell(y)
                val ck = cell(z)
                var best = -1
                var bestD = Float.MAX_VALUE
                var radius = 1
                while (best < 0 && radius <= 3) {
                    for (i in max(0, ci - radius)..min(g - 1, ci + radius))
                        for (j in max(0, cj - radius)..min(g - 1, cj + radius))
                            for (k in max(0, ck - radius)..min(g - 1, ck + radius)) {
                                val c = key(i, j, k)
                                for (s in start[c] until start[c + 1]) {
                                    val w = items[s]
                                    val dx = p[3 * w] - x
                                    val dy = p[3 * w + 1] - y
                                    val dz = p[3 * w + 2] - z
                                    val d = dx * dx + dy * dy + dz * dz
                                    if (d < bestD) { bestD = d; best = w }
                                }
                            }
                    radius++
                }
                if (best >= 0) for (ch in 0 until 3) out[3 * v + ch] = m.colors[3 * best + ch]
            }
            return out
        }
    }
}

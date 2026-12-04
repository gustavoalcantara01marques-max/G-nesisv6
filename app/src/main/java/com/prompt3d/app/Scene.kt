package com.prompt3d.app

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Uma peça gerada pela rede (SF3D). Na geração normal ela ocupa a cena inteira;
 * na geração por partes é encaixada na caixa (centro, tamanho, rotação) que a IA planejou.
 */
class NeuralPart(
    /** Triplano do SF3D local (versões antigas); null nas peças que vieram da nuvem. */
    val triplane: Triplane?,
    val name: String,
    val fit: Boolean = false,
    val center: FloatArray = floatArrayOf(0f, 0f, 0f),
    val size: FloatArray = floatArrayOf(1f, 1f, 1f),
    val rotation: FloatArray = floatArrayOf(0f, 0f, 0f),
    val subtract: Boolean = false,
    /** v10: malha da nuvem (SF3D no Hugging Face) desta peça, nas coordenadas da grade local. */
    val mesh: MeshData? = null,
) {
    /** cena -> local (3x4, linha a linha); identidade quando fit = false */
    var matrix = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f)
    var valueScale = 1f
    /** Arquivo onde este triplano já foi salvo (v8: o próximo item da galeria só liga a ele). */
    var savedFile: java.io.File? = null
}

/**
 * A cena é um volume R^3 (f > 0 = dentro) montado a partir das peças, mais o histórico de
 * operações (reparo, correções da IA). Guardar o histórico permite refazer tudo em
 * resolução maior ("Refinar malha") sem rodar o encoder de novo.
 */
class Scene(private val pipeline: Pipeline, private val log: (String) -> Unit) {
    val neural = ArrayList<NeuralPart>()
    val primitives = ArrayList<PartSpec>()
    val history = ArrayList<VolumeOpCall>()
    private val colorTable = ArrayList<FloatArray>()
    /** Nome de cada rótulo do volume (peças planejadas pela IA), usado na visão explodida. */
    val labelNames = HashMap<Int, String>()

    /** A cena foi montada a partir de várias peças (geração por partes). */
    val composed get() = neural.size > 1 || primitives.isNotEmpty() || neural.any { it.fit }

    var res = 0
        private set
    var field = FloatArray(0)
        private set
    var labels = ByteArray(0)
        private set
    var mesh: MeshData? = null
        private set
    var reference: Reconstruction? = null

    /** Modelo da galeria (sem o triplano): o volume vem da malha voxelizada e as cores dela. */
    var sourceMesh: MeshData? = null
        set(v) {
            field = v
            nearest = null
        }
    private var nearest: NearestColor? = null
    /** v8.1: pontos coloridos tirados da textura (modelo da nuvem); se null, usa os vértices da malha. */
    var colorSource: MeshData? = null
        set(v) {
            field = v
            nearest = null
        }
    /** v8.1: a malha original que veio da nuvem (com a textura do SF3D) e o histórico quando ela chegou. */
    var cloudMesh: MeshData? = null
    var cloudOps = -1
    /** A malha original da nuvem, se o volume ainda não foi editado depois dela. */
    val cloudOriginal get() = cloudMesh?.takeIf { history.size == cloudOps }

    val hasVolume get() = res > 0 && field.isNotEmpty()
    /** v10: a cena veio de malhas com textura (nuvem): depois de editar, a textura é refeita a partir delas. */
    val texturedSource get() = (neural.isEmpty() && sourceMesh?.hasTexture == true) || neural.any { it.mesh?.hasTexture == true }
    val sourceTexSize get() = max(sourceMesh?.texSize ?: 0, neural.maxOfOrNull { it.mesh?.texSize ?: 0 } ?: 0)

    private fun rotationMatrix(deg: FloatArray): FloatArray {
        val d2r = Math.PI.toFloat() / 180f
        val cx = cos(deg[0] * d2r); val sx = sin(deg[0] * d2r)
        val cy = cos(deg[1] * d2r); val sy = sin(deg[1] * d2r)
        val cz = cos(deg[2] * d2r); val sz = sin(deg[2] * d2r)
        // R = Rz * Ry * Rx (igual ao C++)
        return floatArrayOf(
            cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx,
            sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx,
            -sy, cy * sx, cy * cx,
        )
    }

    private fun addColor(c: FloatArray?): Int {
        if (c == null || colorTable.size >= 150) return 0
        colorTable.add(c.copyOf(3))
        return 100 + colorTable.size - 1
    }

    /** Monta o volume a partir das peças e refaz o histórico. */
    fun build(r: Int, p0: Float, p1: Float) {
        res = r
        val n = r * r * r
        field = FloatArray(n) { -8f }
        labels = ByteArray(n)
        colorTable.clear()
        labelNames.clear()
        val src = sourceMesh
        if (neural.isEmpty() && src != null) {
            val v = pipeline.stage("voxelizar a malha ${r}³") { NativeMesh.voxelize(src.positions, src.indices, r) }
                ?: error("não consegui transformar a malha em volume")
            System.arraycopy(v, 0, field, 0, n)
        }
        val total = max(1, neural.size)
        neural.forEachIndexed { i, part ->
            val a = p0 + (p1 - p0) * i / total
            val b = p0 + (p1 - p0) * (i + 0.9f) / total
            val pm = part.mesh
            val tp = part.triplane
            val local = if (pm != null) {
                pipeline.stage("voxelizar ${part.name} ${r}³") { NativeMesh.voxelize(pm.positions, pm.indices, r) }
                    ?: error("não consegui transformar a peça ${part.name} em volume")
            } else {
                tp ?: error("peça ${part.name} sem malha nem triplano")
                pipeline.stage("densidade ${part.name} ${r}³") { pipeline.densityGrid(tp, r, a, b) }.also {
                    NativeMesh.normalizeField(it, r, pipeline.threshold)
                }
            }
            if (!part.fit) {
                part.matrix = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f)
                part.valueScale = 1f
            } else {
                fitPart(part, local, r)
            }
            val op = when {
                part.subtract -> 1
                neural.size == 1 && !part.fit -> 3
                else -> 0
            }
            NativeMesh.compose(field, labels, r, local, r, part.matrix, part.valueScale, op, i + 1)
            if (!part.subtract) labelNames[i + 1] = part.name
        }
        // formas geométricas planejadas pela IA (geração por partes): uniões antes, subtrações depois
        for (sub in listOf(false, true)) {
            for (p in primitives.filter { it.subtract == sub }) {
                val shape = listOf("sphere", "box", "cylinder", "capsule", "torus", "cone", "ellipsoid").indexOf(p.shape).coerceAtLeast(0)
                val label = if (sub) 0 else addColor(p.color)
                if (label != 0) labelNames[label] = p.name
                val params = floatArrayOf(shape.toFloat(), if (sub) 1f else 0f, p.center[0], p.center[1], p.center[2],
                    p.size[0], p.size[1], p.size[2], p.rotation[0], p.rotation[1], p.rotation[2], label.toFloat())
                log("peça ${p.name}: " + NativeMesh.volumeOp(field, labels, r, VolumeOpCall.PRIMITIVE, params))
            }
        }
        val replay = ArrayList(history)
        history.clear()
        if (replay.isNotEmpty()) log("refazendo ${replay.size} operação(ões) na resolução ${r}³")
        for (op in replay) apply(op)
    }

    /** Encaixa o objeto gerado (centralizado na grade local) na caixa planejada. */
    private fun fitPart(part: NeuralPart, local: FloatArray, r: Int) {
        val st = NativeMesh.volumeStats(local, r)
        val lc = FloatArray(3)
        val le = FloatArray(3)
        for (d in 0 until 3) {
            lc[d] = 0.5f * (st[1 + d] + st[4 + d])
            le[d] = max(0.5f * (st[4 + d] - st[1 + d]), 0.02f)
        }
        if (st[0] <= 0f) { lc.fill(0f); le.fill(0.5f) }
        val s = FloatArray(3) { max(part.size[it], 0.01f) / le[it] }
        val R = rotationMatrix(part.rotation)
        val m = FloatArray(12)
        for (i in 0 until 3) {
            var t = lc[i]
            for (j in 0 until 3) {
                val mij = R[3 * j + i] / s[i] // (R^T)_ij / s_i
                m[4 * i + j] = mij
                t -= mij * part.center[j]
            }
            m[4 * i + 3] = t
        }
        part.matrix = m
        part.valueScale = min(s[0], min(s[1], s[2]))
    }

    /** Aplica uma operação no volume e guarda no histórico. */
    fun apply(op: VolumeOpCall): String {
        if (!hasVolume) return "sem volume"
        val params = op.params.copyOf()
        if (op.code == VolumeOpCall.PRIMITIVE && params.size >= 12 && params[1] == 0f) {
            val label = addColor(op.color)
            params[11] = label.toFloat()
            if (label != 0) labelNames[label] = "Peça adicionada"
        }
        val msg = NativeMesh.volumeOp(field, labels, res, op.code, params)
        history.add(op)
        return msg
    }

    /** v8: o estado do volume para salvar (projeto, ponto de retomada). Não copia: grave logo. */
    fun exportState(): SceneState = SceneState(res, field, labels, ArrayList(history), HashMap(labelNames),
        colorTable.map { it.copyOf() })

    /** v8: volta a um estado salvo sem rodar a rede (reabrir projeto, retomar). */
    fun importState(s: SceneState, keepHistory: Boolean = true) {
        res = s.res
        field = s.field
        labels = s.labels
        history.clear()
        if (keepHistory) history.addAll(s.history)
        labelNames.clear()
        labelNames.putAll(s.labelNames)
        colorTable.clear()
        colorTable.addAll(s.colors.map { it.copyOf() })
        mesh = null
    }

    /** A malha (sem textura) que corresponde ao volume atual, quando ela já existe. */
    fun adoptMesh(m: MeshData) {
        if (!m.hasTexture) mesh = m
    }

    fun snapshot(): Triple<FloatArray, ByteArray, Int> = Triple(field.copyOf(), labels.copyOf(), history.size)

    fun restore(s: Triple<FloatArray, ByteArray, Int>) {
        field = s.first
        labels = s.second
        while (history.size > s.third) history.removeAt(history.size - 1)
    }

    fun stats(): FloatArray = NativeMesh.volumeStats(field, res)

    /** Valor do campo num ponto da cena (vizinho mais próximo). */
    fun valueAt(x: Float, y: Float, z: Float): Float {
        fun idx(v: Float) = ((v + 1f) * (res - 1) / 2f + 0.5f).toInt().coerceIn(0, res - 1)
        return field[(idx(x) * res + idx(y)) * res + idx(z)]
    }

    // ───────────────────────── volume -> malha colorida ─────────────────────────

    fun buildMesh(o: GenOptions): MeshData {
        // v8: "Simplificar" extrai a malha numa grade 2x mais grossa (continua fechada e sem arestas
        // não-manifold, ao contrário do agrupamento de vértices das versões antigas)
        val raw = pipeline.stage(if (o.simplify) "malha simplificada (C++)" else "malha (surface nets C++)") {
            if (o.simplify && res >= 96) NativeMesh.surfaceNetsLod(field, res, 0f, 2) else NativeMesh.surfaceNets(field, res, 0f)
        } ?: error("Falha ao extrair a malha")
        var pos = raw[0] as FloatArray
        var nor = raw[1] as FloatArray
        var idx = raw[2] as IntArray
        if (idx.isEmpty()) error("Nenhuma superfície encontrada. Tente outra imagem.")
        if (o.keepLargest || o.smooth > 0 || o.simplify) {
            val cleaned = pipeline.stage("limpar malha (C++)") {
                NativeMesh.cleanMesh(pos, nor, idx, o.keepLargest, o.smooth, 0)
            }
            if (cleaned != null && (cleaned[2] as IntArray).isNotEmpty()) {
                pos = cleaned[0] as FloatArray
                nor = cleaned[1] as FloatArray
                idx = cleaned[2] as IntArray
            }
        }
        if (o.edgeSmooth > 0) {
            // v10: suavização que preserva as quinas (tira os degraus da grade sem arredondar os cantos)
            pipeline.stage("suavizar preservando quinas (C++)") { MeshSmooth.positions(pos, idx, o.edgeSmooth) }?.let {
                pos = it.first
                nor = it.second
            }
        }
        val colors = pipeline.stage("cores dos vértices") { vertexColors(pos) }
        return MeshData(pos, nor, colors, idx).also { mesh = it }
    }

    private fun labelAt(x: Float, y: Float, z: Float): Int {
        val fx = ((x + 1f) * (res - 1) / 2f).coerceIn(0f, res - 1.001f)
        val fy = ((y + 1f) * (res - 1) / 2f).coerceIn(0f, res - 1.001f)
        val fz = ((z + 1f) * (res - 1) / 2f).coerceIn(0f, res - 1.001f)
        val i0 = fx.toInt(); val j0 = fy.toInt(); val k0 = fz.toInt()
        var best = 0
        var bestV = -Float.MAX_VALUE
        for (di in 0..1) for (dj in 0..1) for (dk in 0..1) {
            val i = min(i0 + di, res - 1); val j = min(j0 + dj, res - 1); val k = min(k0 + dk, res - 1)
            val q = (i * res + j) * res + k
            val l = labels[q].toInt() and 0xFF
            if (l != 0 && field[q] > bestV) { bestV = field[q]; best = l }
        }
        return best
    }

    /** Cor nos pontos dados (cena): usada pelos vértices e pela textura. */
    fun colorsAt(points: FloatArray): FloatArray = vertexColors(points)

    private fun vertexColors(pos: FloatArray): FloatArray {
        val src = sourceMesh
        if (neural.isEmpty() && src != null) {
            // v10: cor exata da superfície original (textura da nuvem); sem textura, a cor dos vértices
            colorSource?.let { cs -> return (nearest ?: NearestColor(cs).also { nearest = it }).colors(pos) }
            return SurfaceColor.colors(src, pos)
        }
        val nv = pos.size / 3
        val out = FloatArray(nv * 3) { 0.72f }
        val lab = IntArray(nv) { labelAt(pos[3 * it], pos[3 * it + 1], pos[3 * it + 2]) }
        // cores das peças da rede: consulta o decoder no espaço local de cada peça
        for ((pi, part) in neural.withIndex()) {
            if (part.subtract) continue
            val sel = (0 until nv).filter { lab[it] == pi + 1 || (lab[it] == 0 && pi == 0) }
            if (sel.isEmpty()) continue
            val m = part.matrix
            val local = FloatArray(sel.size * 3)
            for ((q, v) in sel.withIndex()) {
                val x = pos[3 * v]; val y = pos[3 * v + 1]; val z = pos[3 * v + 2]
                for (r in 0 until 3) local[3 * q + r] = m[4 * r] * x + m[4 * r + 1] * y + m[4 * r + 2] * z + m[4 * r + 3]
            }
            val pm = part.mesh
            val c = if (pm != null) SurfaceColor.colors(pm, local) else pipeline.colors(part.triplane ?: continue, local)
            for ((q, v) in sel.withIndex()) for (ch in 0 until 3) out[3 * v + ch] = c[3 * q + ch].coerceIn(0f, 1f)
        }
        for (v in 0 until nv) {
            val l = lab[v]
            if (l >= 100 && l - 100 < colorTable.size) {
                val c = colorTable[l - 100]
                for (ch in 0 until 3) out[3 * v + ch] = c[ch].coerceIn(0f, 1f)
            }
        }
        return out
    }
}

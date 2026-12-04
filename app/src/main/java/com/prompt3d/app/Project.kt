package com.prompt3d.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Half
import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/** Estado do volume de uma cena: o que muda quando o modelo é corrigido ou refinado. */
class SceneState(
    val res: Int,
    val field: FloatArray,
    val labels: ByteArray,
    val history: List<VolumeOpCall>,
    val labelNames: Map<Int, String>,
    val colors: List<FloatArray>,
)

/** Projeto aberto da galeria: o volume, as peças da rede e o plano das IAs (v8). */
class ProjectData(
    val state: SceneState,
    val spec: DesignSpec?,
    val request: String?,
    val neural: List<NeuralPart>,
    /** A rede gerou peças, mas o triplano não foi guardado: as cores vêm da malha salva. */
    val missingTriplanes: Boolean,
    val primitives: List<PartSpec>,
    val mask: ByteArray?,
    val maskSize: Int,
)

/**
 * Leitura e escrita do volume, do triplano e do plano das IAs. Usado pelos projetos da galeria
 * (reabrir e continuar refinando) e pelos pontos de retomada (Retomar).
 */
object ProjectIO {
    private const val MAGIC = 0x47565831 // "GVX1"

    // ───────────────────────── operações do histórico ─────────────────────────

    fun opJson(op: VolumeOpCall): JSONObject = JSONObject()
        .put("code", op.code)
        .put("params", JSONArray().also { a -> op.params.forEach { a.put(if (it.isNaN() || it.isInfinite()) "NaN" else it.toDouble()) } })
        .put("label", op.label)
        .also { o -> op.color?.let { c -> o.put("color", vec(c)) } }

    fun opFrom(o: JSONObject): VolumeOpCall {
        val pa = o.optJSONArray("params") ?: JSONArray()
        val params = FloatArray(pa.length()) {
            val v = pa.opt(it)
            if (v is String) Float.NaN else pa.optDouble(it, 0.0).toFloat()
        }
        val color = o.optJSONArray("color")?.let { c -> FloatArray(c.length()) { c.optDouble(it, 0.7).toFloat() } }
        return VolumeOpCall(o.optInt("code"), params, color, o.optString("label"))
    }

    private fun vec(a: FloatArray) = JSONArray().also { j -> a.forEach { j.put(if (it.isNaN() || it.isInfinite()) 0.0 else it.toDouble()) } }

    private fun vec(a: JSONArray?, n: Int, d: Float): FloatArray =
        FloatArray(n) { if (a != null && it < a.length()) a.optDouble(it, d.toDouble()).toFloat() else d }

    fun partJson(p: PartSpec): JSONObject = JSONObject().put("name", p.name).put("neural", p.neural).put("prompt", p.prompt)
        .put("shape", p.shape).put("center", vec(p.center)).put("size", vec(p.size)).put("rotation", vec(p.rotation))
        .put("color", vec(p.color)).put("subtract", p.subtract)

    fun partFrom(o: JSONObject) = PartSpec(o.optString("name"), o.optBoolean("neural"), o.optString("prompt"), o.optString("shape", "box"),
        vec(o.optJSONArray("center"), 3, 0f), vec(o.optJSONArray("size"), 3, 0.3f), vec(o.optJSONArray("rotation"), 3, 0f),
        vec(o.optJSONArray("color"), 3, 0.7f), o.optBoolean("subtract"))

    // ───────────────────────── volume ─────────────────────────

    /** volume.bin (campo e rótulos comprimidos) + estado.json (histórico, nomes, cores). */
    fun writeState(s: SceneState, dir: File) {
        dir.mkdirs()
        DataOutputStream(DeflaterOutputStream(File(dir, "volume.bin").outputStream().buffered(1 shl 16),
            Deflater(Deflater.BEST_SPEED), 1 shl 16)).use { o ->
            o.writeInt(MAGIC)
            o.writeInt(s.res)
            val bb = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < s.field.size) {
                bb.clear()
                val n = minOf(s.field.size - i, bb.capacity() / 4)
                for (q in 0 until n) bb.putFloat(s.field[i + q])
                o.write(bb.array(), 0, n * 4)
                i += n
            }
            o.write(s.labels)
        }
        val j = JSONObject()
            .put("res", s.res)
            .put("history", JSONArray(s.history.map { opJson(it) }))
            .put("labelNames", JSONObject().also { o -> s.labelNames.forEach { (k, v) -> o.put(k.toString(), v) } })
            .put("colors", JSONArray(s.colors.map { vec(it) }))
        File(dir, "estado.json").writeText(j.toString())
    }

    fun readState(dir: File): SceneState? = try {
        val j = JSONObject(File(dir, "estado.json").readText())
        DataInputStream(InflaterInputStream(File(dir, "volume.bin").inputStream().buffered(1 shl 16), java.util.zip.Inflater(), 1 shl 16)).use { inp ->
            require(inp.readInt() == MAGIC) { "volume inválido" }
            val res = inp.readInt()
            require(res in 16..512 && res == j.optInt("res")) { "resolução inválida" }
            val n = res * res * res
            val field = FloatArray(n)
            val buf = ByteArray(1 shl 16)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < n) {
                val k = minOf(n - i, buf.size / 4)
                inp.readFully(buf, 0, k * 4)
                bb.rewind()
                for (q in 0 until k) field[i + q] = bb.getFloat()
                i += k
            }
            val labels = ByteArray(n)
            inp.readFully(labels)
            val h = j.optJSONArray("history") ?: JSONArray()
            val names = HashMap<Int, String>()
            j.optJSONObject("labelNames")?.let { o -> o.keys().forEach { k -> k.toIntOrNull()?.let { names[it] = o.optString(k) } } }
            val cols = j.optJSONArray("colors") ?: JSONArray()
            SceneState(res, field, labels, (0 until h.length()).map { opFrom(h.getJSONObject(it)) }, names,
                (0 until cols.length()).map { vec(cols.optJSONArray(it), 3, 0.7f) })
        }
    } catch (_: Exception) {
        null
    }

    // ───────────────────────── triplano ─────────────────────────

    /** Triplano em FP16 (metade do tamanho; a diferença some na malha) ou FP32 (exato). */
    fun writeTriplane(tp: Triplane, f: File, half: Boolean) {
        val tmp = File(f.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered(1 shl 16)).use { o ->
            o.writeInt(if (half) 16 else 32)
            o.writeInt(tp.shape.size)
            for (d in tp.shape) o.writeLong(d)
            val src = tp.data.duplicate()
            src.rewind()
            val n = src.remaining()
            val bb = ByteBuffer.allocate(1 shl 16).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < n) {
                bb.clear()
                val k = minOf(n - i, bb.capacity() / (if (half) 2 else 4))
                for (q in 0 until k) {
                    val x = src.get(i + q)
                    if (half) bb.putShort(Half.toHalf(x)) else bb.putFloat(x)
                }
                o.write(bb.array(), 0, bb.position())
                i += k
            }
        }
        f.delete()
        tmp.renameTo(f)
    }

    fun readTriplane(f: File): Triplane? = try {
        DataInputStream(f.inputStream().buffered(1 shl 16)).use { inp ->
            val bits = inp.readInt()
            val nd = inp.readInt()
            val shape = LongArray(nd) { inp.readLong() }
            val n = shape.fold(1L) { a, d -> a * d }.toInt()
            val out: FloatBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val es = if (bits == 16) 2 else 4
            val buf = ByteArray(1 shl 16)
            val bb = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0
            while (i < n) {
                val k = minOf(n - i, buf.size / es)
                inp.readFully(buf, 0, k * es)
                bb.rewind()
                for (q in 0 until k) out.put(if (es == 2) Half.toFloat(bb.getShort()) else bb.getFloat())
                i += k
            }
            out.rewind()
            Triplane(out, shape)
        }
    } catch (_: Exception) {
        null
    }

    /** Liga o arquivo a um já salvo (mesmo triplano em vários itens da galeria não ocupa espaço de novo). */
    fun linkOrCopy(src: File, dst: File): Boolean = try {
        dst.delete()
        android.system.Os.link(src.absolutePath, dst.absolutePath)
        true
    } catch (_: Throwable) {
        try {
            src.copyTo(dst, overwrite = true)
            true
        } catch (_: Exception) {
            false
        }
    }

    // ───────────────────────── projeto completo ─────────────────────────

    /** Salva o projeto de uma cena em dir/projeto. */
    fun saveProject(dir: File, sc: Scene, spec: DesignSpec?, request: String?, saveTriplanes: Boolean) {
        val pd = File(dir, "projeto").apply { mkdirs() }
        writeState(sc.exportState(), pd)
        val neural = JSONArray()
        var allSaved = true
        sc.neural.forEachIndexed { i, p ->
            val name = "triplano$i.bin"
            val f = File(pd, name)
            var saved = false
            var meshName: String? = null
            val pm = p.mesh
            val tp = p.triplane
            if (pm != null) {
                // v10: peça da nuvem: a malha com textura (GLB) vai no projeto
                meshName = "peca$i.glb"
                saved = try {
                    java.io.FileOutputStream(File(pd, meshName)).use { pm.writeGlb(it) }
                    true
                } catch (_: Exception) {
                    false
                }
            } else if (saveTriplanes && tp != null) {
                val prev = p.savedFile
                saved = if (prev != null && prev.exists() && linkOrCopy(prev, f)) true else try {
                    writeTriplane(tp, f, true)
                    true
                } catch (_: Exception) {
                    false
                }
                if (saved) p.savedFile = f
            }
            if (!saved) allSaved = false
            neural.put(JSONObject().put("name", p.name).put("fit", p.fit).put("center", vec(p.center)).put("size", vec(p.size))
                .put("rotation", vec(p.rotation)).put("subtract", p.subtract).put("matrix", vec(p.matrix))
                .put("valueScale", p.valueScale.toDouble()).put("file", if (saved && meshName == null) name else JSONObject.NULL)
                .put("mesh", if (saved && meshName != null) meshName else JSONObject.NULL))
        }
        val ref = sc.reference
        if (ref != null) File(pd, "mascara.bin").writeBytes(ref.mask)
        val j = JSONObject()
            .put("version", 8)
            .put("request", request ?: JSONObject.NULL)
            .put("spec", spec?.json ?: JSONObject.NULL)
            .put("neural", neural)
            .put("primitives", JSONArray(sc.primitives.map { partJson(it) }))
            .put("maskSize", ref?.maskSize ?: 0)
            .put("triplanes", allSaved)
        File(pd, "projeto.json").writeText(j.toString())
    }

    fun hasProject(dir: File) = File(File(dir, "projeto"), "projeto.json").exists()

    fun loadProject(dir: File): ProjectData? = try {
        val pd = File(dir, "projeto")
        val j = JSONObject(File(pd, "projeto.json").readText())
        val state = readState(pd) ?: error("volume do projeto ilegível")
        val neural = ArrayList<NeuralPart>()
        var missing = false
        val na = j.optJSONArray("neural") ?: JSONArray()
        for (i in 0 until na.length()) {
            val o = na.getJSONObject(i)
            val file = if (o.isNull("file")) null else File(pd, o.optString("file"))
            val meshFile = if (!o.has("mesh") || o.isNull("mesh")) null else File(pd, o.optString("mesh"))
            val pm = meshFile?.takeIf { it.exists() }?.let { try { GlbReader.read(it.readBytes(), 2048, fit = false).mesh } catch (_: Exception) { null } }
            val tp = if (pm == null) file?.let { readTriplane(it) } else null
            if (tp == null && pm == null) {
                missing = true
                continue
            }
            val p = NeuralPart(tp, o.optString("name", "objeto"), o.optBoolean("fit"), vec(o.optJSONArray("center"), 3, 0f),
                vec(o.optJSONArray("size"), 3, 1f), vec(o.optJSONArray("rotation"), 3, 0f), o.optBoolean("subtract"), pm)
            o.optJSONArray("matrix")?.let { p.matrix = vec(it, 12, 0f) }
            p.valueScale = o.optDouble("valueScale", 1.0).toFloat()
            p.savedFile = file
            neural.add(p)
        }
        val pa = j.optJSONArray("primitives") ?: JSONArray()
        val maskFile = File(pd, "mascara.bin")
        ProjectData(
            state,
            j.optJSONObject("spec")?.let { DesignSpec(it) },
            if (j.isNull("request")) null else j.optString("request"),
            if (missing) emptyList() else neural,
            missing,
            (0 until pa.length()).map { partFrom(pa.getJSONObject(it)) },
            if (maskFile.exists()) maskFile.readBytes() else null,
            j.optInt("maskSize", 0),
        )
    } catch (_: Exception) {
        null
    }

    fun dirSize(d: File): Long = d.walkTopDown().filter { it.isFile }.sumOf { it.length() }
}

/**
 * Ponto de retomada (v8): cada etapa concluída de uma geração (imagem, triplano, volume) fica salva.
 * Se o app fechar no meio (falta de RAM, calor, você fechou), "Retomar" continua da última etapa.
 */
object Checkpoint {
    class Info(
        val kind: String,
        val label: String,
        val request: String?,
        val spec: DesignSpec?,
        val time: Long,
        val image: Bitmap?,
        val triplane: Triplane?,
        val preview: Bitmap?,
        val mask: ByteArray?,
        val maskSize: Int,
        val state: SceneState?,
    ) {
        val stageText
            get() = when {
                state != null -> "volume ${state.res}³ pronto"
                triplane != null -> "triplano pronto"
                image != null -> "imagem pronta"
                else -> "início"
            }
    }

    private fun dir(ctx: Context) = File(ctx.filesDir, "retomar")

    fun clear(ctx: Context) {
        dir(ctx).deleteRecursively()
    }

    fun start(ctx: Context, kind: String, label: String, request: String?, spec: DesignSpec?) {
        clear(ctx)
        val d = dir(ctx).apply { mkdirs() }
        File(d, "tarefa.json").writeText(JSONObject().put("kind", kind).put("label", label)
            .put("request", request ?: JSONObject.NULL).put("spec", spec?.json ?: JSONObject.NULL)
            .put("time", System.currentTimeMillis()).toString())
    }

    private fun active(ctx: Context) = File(dir(ctx), "tarefa.json").exists()

    fun saveImage(ctx: Context, b: Bitmap) {
        if (!active(ctx)) return
        File(dir(ctx), "entrada.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    fun saveRecon(ctx: Context, r: Reconstruction) {
        if (!active(ctx)) return
        val d = dir(ctx)
        ProjectIO.writeTriplane(r.triplane, File(d, "triplano.bin"), false)
        File(d, "previa.png").outputStream().use { r.preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(d, "mascara.bin").writeBytes(r.mask)
        File(d, "mascara.txt").writeText(r.maskSize.toString())
        File(d, "estado.json").delete()
    }

    fun saveVolume(ctx: Context, sc: Scene) {
        if (!active(ctx) || !sc.hasVolume) return
        ProjectIO.writeState(sc.exportState(), dir(ctx))
    }

    /** A geração interrompida, se houver (sem carregar o triplano: só o resumo). */
    fun peek(ctx: Context): Pair<String, String>? = try {
        val d = dir(ctx)
        val j = JSONObject(File(d, "tarefa.json").readText())
        val stage = when {
            File(d, "volume.bin").exists() && File(d, "estado.json").exists() -> "volume pronto"
            File(d, "triplano.bin").exists() -> "triplano pronto"
            File(d, "entrada.png").exists() -> "imagem pronta"
            else -> null
        }
        if (stage == null) null else Pair(j.optString("label"), stage)
    } catch (_: Exception) {
        null
    }

    fun load(ctx: Context): Info? = try {
        val d = dir(ctx)
        val j = JSONObject(File(d, "tarefa.json").readText())
        val tp = File(d, "triplano.bin").takeIf { it.exists() }?.let { ProjectIO.readTriplane(it) }
        Info(
            j.optString("kind", "imagem"),
            j.optString("label"),
            if (j.isNull("request")) null else j.optString("request"),
            j.optJSONObject("spec")?.let { DesignSpec(it) },
            j.optLong("time"),
            File(d, "entrada.png").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.absolutePath) },
            tp,
            File(d, "previa.png").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.absolutePath) },
            File(d, "mascara.bin").takeIf { it.exists() }?.readBytes(),
            File(d, "mascara.txt").takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: 0,
            if (tp != null && File(d, "estado.json").exists()) ProjectIO.readState(d) else null,
        )
    } catch (_: Exception) {
        null
    }
}

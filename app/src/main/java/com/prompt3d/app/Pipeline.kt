package com.prompt3d.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Debug
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.EnumSet
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.min

/** Triplano do SF3D guardado fora do heap do Java (cerca de 70 MB). */
class Triplane(val data: FloatBuffer, val shape: LongArray)

/** Resultado da reconstrução de uma imagem. */
class Reconstruction(val triplane: Triplane, val preview: Bitmap, val mask: ByteArray, val maskSize: Int)

/**
 * SF3D no celular: imagem -> (remover fundo) -> encoder (FP32/FP16/INT8/INT4) -> triplano.
 * O triplano é consultado pelo decoder para montar o campo de densidade e as cores (Scene.kt).
 */
class Pipeline(private val ctx: Context, private val log: (String) -> Unit) {

    companion object {
        const val RELEASE = "modelos-sf3d-v1"
        const val MANIFEST = "sf3d/sf3d_manifest.txt"
        const val DECODER = "sf3d/decoder.onnx"
        const val U2NET = "u2netp.onnx"
        const val CHUNK = 65536
        const val THREADS = 4 // núcleos grandes (Cortex-A715) do Dimensity 8300
        const val MIN_IOU = 0.93f
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    @Volatile private var cancelled = false
    @Volatile private var runOptions: OrtSession.RunOptions? = null
    var progressCb: (Float) -> Unit = {}

    val store = ModelStore(ctx, log) { cancelled }
    val manifest: ModelStore.Sf3dManifest? by lazy { store.sf3dManifest(MANIFEST) }

    private val img get() = manifest?.int("img", 512) ?: 512
    private val fgRatio get() = manifest?.float("fg_ratio", 0.85f) ?: 0.85f
    val threshold get() = manifest?.float("threshold", 10f) ?: 10f

    private var encoderSession: OrtSession? = null
    private var encoderKey: String? = null
    private var decoderSession: OrtSession? = null

    init {
        // modelos de versões antigas (TripoSR, GPU)
        listOf("encoder.onnx", "encoder.otimizado.onnx", "decoder.onnx", "encoder_int8.onnx").forEach { File(ctx.filesDir, it).delete() }
        File(ctx.filesDir, "extras").deleteRecursively()
    }

    fun cancel() {
        cancelled = true
        try { runOptions?.setTerminate(true) } catch (_: Exception) { }
    }

    fun resetCancel() { cancelled = false }

    val isCancelled get() = cancelled

    fun checkCancel() {
        if (cancelled) throw CancellationException("cancelado")
    }

    inline fun <T> stage(name: String, block: () -> T): T {
        checkCancel()
        val t0 = System.nanoTime()
        val r = block()
        val ms = (System.nanoTime() - t0) / 1e6
        logLine(String.format(Locale.US, "%-26s %7.0f ms | RAM %d MB", name, ms, Debug.getPss() / 1024))
        return r
    }

    fun logLine(s: String) = log(s)

    private fun progress(p: Float) = progressCb(p.coerceIn(0f, 1f))

    /** Roda uma sessão ONNX de forma cancelável. */
    fun runOrt(s: OrtSession, inputs: Map<String, OnnxTensor>, outputs: Set<String>? = null): OrtSession.Result {
        val ro = OrtSession.RunOptions()
        runOptions = ro
        try {
            checkCancel()
            return if (outputs == null) s.run(inputs, ro) else s.run(inputs, outputs, ro)
        } catch (e: Exception) {
            if (cancelled) throw CancellationException("cancelado")
            throw e
        } finally {
            runOptions = null
            ro.close()
        }
    }

    private fun cpuOptions(): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(THREADS)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }

    /** Copia um modelo do APK para o armazenamento interno (só na primeira vez). */
    private fun assetPath(name: String): String? {
        val expected: Long = try {
            ctx.assets.openFd(name).use { it.length }
        } catch (e: Exception) {
            try { ctx.assets.open(name).close(); -1L } catch (e2: Exception) { return null }
        }
        val out = File(ctx.filesDir, name.replace('/', '_'))
        if (out.exists() && (expected < 0 || out.length() == expected)) return out.absolutePath
        stage("copiar $name") {
            ctx.assets.open(name).use { i -> out.outputStream().use { o -> i.copyTo(o, 1 shl 20) } }
        }
        return out.absolutePath
    }

    fun releaseEncoders() {
        encoderSession?.close()
        encoderSession = null
        encoderKey = null
    }

    fun releaseAll() {
        releaseEncoders()
        decoderSession?.close()
        decoderSession = null
    }

    // ───────────────────────── escolha da precisão ─────────────────────────

    fun chooseVariant(o: GenOptions): ModelStore.Variant {
        val m = manifest ?: error("este APK foi compilado sem o SF3D (veja o log do GitHub e o segredo HF_TOKEN)")
        if (m.variants.isEmpty()) error("nenhuma precisão do SF3D foi publicada")
        if (o.precision != Precision.AUTO) {
            m.variant(o.precision.key)?.let { return it }
            log("precisão ${o.precision.key} não foi publicada; usando o modo automático")
        }
        val good = m.variants.filter { it.iou >= MIN_IOU }.ifEmpty { m.variants }
        val measured = good.mapNotNull { v ->
            val t = Settings.measured(ctx, v.name, o.processor)
            if (t > 0) Pair(v, t) else null
        }
        if (measured.isNotEmpty()) {
            val best = measured.minByOrNull { it.second }!!
            log(String.format(Locale.US, "automático: %s (a mais rápida medida aqui, %.0f s)", best.first.name, best.second))
            return best.first
        }
        val rec = m.variant(m.recommended) ?: good.first()
        log("automático: ${rec.name} (recomendada pelo teste do GitHub; use \"Testar precisões\" para medir no aparelho)")
        return rec
    }

    fun ensureVariant(v: ModelStore.Variant, p0: Float = 0f, p1: Float = 0f) {
        val m = manifest ?: return
        val dir = store.dir("sf3d")
        if (!store.isReady(m, v, dir)) {
            if (encoderKey != null) releaseEncoders()
            stage("baixar encoder ${v.name}") { store.ensure(RELEASE, m, v, dir) { progress(p0 + (p1 - p0) * it) } }
        }
    }

    private fun openEncoder(v: ModelStore.Variant, o: GenOptions): OrtSession {
        val dir = store.dir("sf3d")
        val path = File(dir, "encoder_${v.name}.onnx").absolutePath
        if (o.processor == Processor.NNAPI) {
            try {
                val opts = cpuOptions()
                opts.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
                return stage("carregar encoder ${v.name} (NNAPI)") { env.createSession(path, opts) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("NNAPI não aceitou o modelo (${e.message?.take(120)}); usando a CPU")
            }
        }
        // 1a vez: otimiza o grafo e salva. Depois: carrega o grafo já otimizado (não vale para FP32 > 2 GB).
        val cache = File(dir, "encoder_${v.name}.otimizado.onnx")
        if (v.name != "fp32") {
            if (cache.exists() && cache.length() > 0 && cache.lastModified() >= File(path).lastModified()) {
                try {
                    val opts = cpuOptions()
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                    return stage("carregar encoder ${v.name}") { env.createSession(cache.absolutePath, opts) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("cache do grafo inválido, recriando")
                    cache.delete()
                }
            }
            try {
                val opts = cpuOptions()
                opts.setOptimizedModelFilePath(cache.absolutePath)
                return stage("otimizar encoder ${v.name} (1ª vez)") { env.createSession(path, opts) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                cache.delete()
                log("não deu para salvar o grafo otimizado (${e.message?.take(80)})")
            }
        }
        return stage("carregar encoder ${v.name}") { env.createSession(path, cpuOptions()) }
    }

    /** Imagem (CHW, já pré-processada) -> triplano. Mede o tempo para o modo automático. */
    fun encode(chw: FloatArray, o: GenOptions, p0: Float, p1: Float): Triplane {
        val v = chooseVariant(o)
        ensureVariant(v, p0, p0 + 0.6f * (p1 - p0))
        val key = v.name + "/" + o.processor.name
        if (encoderKey != key) releaseEncoders()
        val enc = encoderSession ?: openEncoder(v, o)
        encoderSession = null
        encoderKey = null
        try {
            val t0 = System.nanoTime()
            val tp = stage("encoder SF3D ${v.name} (imagem→triplano)") {
                OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), longArrayOf(1, 3, img.toLong(), img.toLong())).use { t ->
                    runOrt(enc, mapOf(enc.inputNames.first() to t)).use { out ->
                        val ot = out.get(0) as OnnxTensor
                        val src = ot.floatBuffer
                        val direct = ByteBuffer.allocateDirect(src.remaining() * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                        direct.put(src)
                        direct.rewind()
                        Triplane(direct, ot.info.shape)
                    }
                }
            }
            Settings.saveMeasured(ctx, v.name, o.processor, (System.nanoTime() - t0) / 1e9f)
            progress(p1)
            return tp
        } finally {
            if (o.keepLoaded && !cancelled) {
                encoderSession = enc
                encoderKey = key
            } else {
                enc.close()
            }
        }
    }

    /** Mede todas as precisões publicadas neste aparelho (para o modo automático). */
    fun benchmark(o: GenOptions) {
        val m = manifest ?: error("SF3D ausente neste APK")
        val chw = FloatArray(3 * img * img) { 0.5f }
        val list = m.variants.filter { it.iou >= MIN_IOU }
        list.forEachIndexed { i, v ->
            log("── testando ${v.name} (${i + 1}/${list.size}) ──")
            val p0 = i.toFloat() / list.size
            val p1 = (i + 1f) / list.size
            val oo = o.copy(precision = Precision.values().first { it.key == v.name }, keepLoaded = false)
            try {
                encode(chw, oo, p0, p0 + 0.5f * (p1 - p0)) // 1ª execução: aquecimento
                encode(chw, oo, p0 + 0.5f * (p1 - p0), p1)
                log(String.format(Locale.US, "%s: %.1f s por imagem", v.name, Settings.measured(ctx, v.name, o.processor)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("${v.name} falhou: ${e.message}")
            }
        }
        val best = list.mapNotNull { v -> Settings.measured(ctx, v.name, o.processor).takeIf { it > 0 }?.let { Pair(v.name, it) } }
            .minByOrNull { it.second }
        if (best != null) log("mais rápida neste aparelho: ${best.first}. O modo automático vai usá-la.")
    }

    // ───────────────────────── imagem -> triplano ─────────────────────────

    fun reconstruct(src: Bitmap, o: GenOptions, p0: Float, p1: Float): Reconstruction {
        progress(p0)
        val alpha = if (o.removeBg) removeBackground(src) else null
        val prep = stage("pré-processar") { preprocess(src, alpha) }
        val tp = encode(prep.chw, o, p0 + 0.05f * (p1 - p0), p1)
        return Reconstruction(tp, prep.preview, prep.mask, img)
    }

    // ───────────────────────── decoder ─────────────────────────

    private fun decoder(): OrtSession {
        decoderSession?.let { return it }
        val path = assetPath(DECODER) ?: error("decoder do SF3D não está no APK")
        return stage("carregar decoder") { env.createSession(path, cpuOptions()) }.also { decoderSession = it }
    }

    fun <T> withTriplane(tp: Triplane, block: (OnnxTensor) -> T): T {
        tp.data.rewind()
        return OnnxTensor.createTensor(env, tp.data, tp.shape).use(block)
    }

    /**
     * Densidade numa grade res^3 no espaço local (y para cima, [-1,1]).
     * O SF3D usa z para cima: local (a,b,c) -> SF3D (-c, -a, b).
     */
    fun densityGrid(tp: Triplane, res: Int, p0: Float, p1: Float): FloatArray {
        val dec = decoder()
        val total = res * res * res
        val density = FloatArray(total)
        val lin = FloatArray(res) { -1f + 2f * it / (res - 1) }
        val rr = res * res
        withTriplane(tp) { t ->
            var start = 0
            while (start < total) {
                checkCancel()
                val cnt = min(CHUNK, total - start)
                val pts = FloatArray(cnt * 3)
                for (q in 0 until cnt) {
                    val id = start + q
                    val a = lin[id / rr]
                    val b = lin[(id / res) % res]
                    val c = lin[id % res]
                    pts[3 * q] = -c
                    pts[3 * q + 1] = -a
                    pts[3 * q + 2] = b
                }
                OnnxTensor.createTensor(env, FloatBuffer.wrap(pts), longArrayOf(cnt.toLong(), 3)).use { pt ->
                    runOrt(dec, mapOf("triplane" to t, "points" to pt), setOf("density")).use { out ->
                        (out.get(0) as OnnxTensor).floatBuffer.get(density, start, cnt)
                    }
                }
                start += cnt
                progress(p0 + (p1 - p0) * start / total)
            }
        }
        return density
    }

    /** Cor (0..1) nos pontos dados em coordenadas locais y-para-cima. */
    fun colors(tp: Triplane, local: FloatArray): FloatArray {
        val dec = decoder()
        val total = local.size / 3
        val colors = FloatArray(total * 3)
        withTriplane(tp) { t ->
            var start = 0
            while (start < total) {
                checkCancel()
                val cnt = min(CHUNK, total - start)
                val pts = FloatArray(cnt * 3)
                for (q in 0 until cnt) {
                    val a = local[3 * (start + q)].coerceIn(-1f, 1f)
                    val b = local[3 * (start + q) + 1].coerceIn(-1f, 1f)
                    val c = local[3 * (start + q) + 2].coerceIn(-1f, 1f)
                    pts[3 * q] = -c
                    pts[3 * q + 1] = -a
                    pts[3 * q + 2] = b
                }
                OnnxTensor.createTensor(env, FloatBuffer.wrap(pts), longArrayOf(cnt.toLong(), 3)).use { pt ->
                    runOrt(dec, mapOf("triplane" to t, "points" to pt), setOf("color")).use { out ->
                        (out.get(0) as OnnxTensor).floatBuffer.get(colors, 3 * start, 3 * cnt)
                    }
                }
                start += cnt
            }
        }
        return colors
    }

    // ───────────────────────── remoção de fundo (U²-Net leve) ─────────────────────────

    private fun removeBackground(src: Bitmap): FloatArray? {
        val path = assetPath(U2NET)
        if (path == null) {
            log("u2netp ausente: seguindo sem remover o fundo")
            return null
        }
        val s = 320
        val small = Bitmap.createScaledBitmap(src, s, s, true)
        val px = IntArray(s * s)
        small.getPixels(px, 0, s, 0, 0, s, s)
        var mx = 1e-6f
        for (p in px) {
            mx = max(mx, max(((p shr 16) and 255).toFloat(), max(((p shr 8) and 255).toFloat(), (p and 255).toFloat())))
        }
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val n = s * s
        val inp = FloatArray(3 * n)
        for (q in 0 until n) {
            val p = px[q]
            inp[q] = (((p shr 16) and 255) / mx - mean[0]) / std[0]
            inp[n + q] = (((p shr 8) and 255) / mx - mean[1]) / std[1]
            inp[2 * n + q] = ((p and 255) / mx - mean[2]) / std[2]
        }
        val mask = stage("remover fundo (U²-Net)") {
            env.createSession(path, cpuOptions()).use { sess ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(inp), longArrayOf(1, 3, s.toLong(), s.toLong())).use { t ->
                    runOrt(sess, mapOf(sess.inputNames.first() to t)).use { out ->
                        val fb = (out.get(0) as OnnxTensor).floatBuffer
                        FloatArray(n).also { fb.get(it) }
                    }
                }
            }
        }
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (v in mask) { lo = min(lo, v); hi = max(hi, v) }
        val m8 = IntArray(n) {
            val v = ((mask[it] - lo) / (hi - lo + 1e-6f) * 255f).toInt().coerceIn(0, 255)
            Color.argb(255, v, v, v)
        }
        val up = Bitmap.createScaledBitmap(Bitmap.createBitmap(m8, s, s, Bitmap.Config.ARGB_8888), src.width, src.height, true)
        val upPx = IntArray(src.width * src.height)
        up.getPixels(upPx, 0, src.width, 0, 0, src.width, src.height)
        return FloatArray(upPx.size) { (upPx[it] and 255) / 255f }
    }

    // ───────────────────────── pré-processamento igual ao SF3D ─────────────────────────

    private class Prep(val chw: FloatArray, val preview: Bitmap, val mask: ByteArray)

    private fun preprocess(src: Bitmap, alpha: FloatArray?): Prep {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        var x0 = w; var y0 = h; var x1 = -1; var y1 = -1
        if (alpha != null) {
            for (y in 0 until h) for (x in 0 until w) {
                val q = y * w + x
                val a = alpha[q]
                px[q] = (px[q] and 0x00FFFFFF) or ((a * 255f).toInt().coerceIn(0, 255) shl 24)
                if (a > 0.5f) {
                    if (x < x0) x0 = x
                    if (x > x1) x1 = x
                    if (y < y0) y0 = y
                    if (y > y1) y1 = y
                }
            }
        }
        if (x1 < 0) { x0 = 0; y0 = 0; x1 = w - 1; y1 = h - 1 }

        val S = img
        // Centraliza o objeto ocupando 85% do quadro, como o SF3D espera
        val fg = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        val bw = x1 - x0 + 1
        val bh = y1 - y0 + 1
        val scale = S * fgRatio / max(bw, bh)
        val dw = bw * scale
        val dh = bh * scale
        val square = Bitmap.createBitmap(S, S, Bitmap.Config.ARGB_8888)
        Canvas(square).drawBitmap(
            fg, Rect(x0, y0, x1 + 1, y1 + 1),
            RectF((S - dw) / 2, (S - dh) / 2, (S + dw) / 2, (S + dh) / 2),
            Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG),
        )
        val op = IntArray(S * S)
        square.getPixels(op, 0, S, 0, 0, S, S)

        // Compõe sobre fundo cinza 0.5 e converte para CHW float
        val n = S * S
        val chw = FloatArray(3 * n)
        val prev = IntArray(n)
        val mask = ByteArray(n)
        for (q in 0 until n) {
            val p = op[q]
            val a = (p ushr 24) / 255f
            val r = ((p shr 16) and 255) / 255f * a + 0.5f * (1 - a)
            val g = ((p shr 8) and 255) / 255f * a + 0.5f * (1 - a)
            val b = (p and 255) / 255f * a + 0.5f * (1 - a)
            chw[q] = r; chw[n + q] = g; chw[2 * n + q] = b
            prev[q] = Color.rgb((r * 255).toInt(), (g * 255).toInt(), (b * 255).toInt())
            mask[q] = if (alpha == null || a > 0.5f) 1 else 0
        }
        return Prep(chw, Bitmap.createBitmap(prev, S, S, Bitmap.Config.ARGB_8888), mask)
    }
}

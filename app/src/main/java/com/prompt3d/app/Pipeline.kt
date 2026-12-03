package com.prompt3d.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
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
        const val THREADS = 4 // padrão: os 4 núcleos grandes (Cortex-A715) do Dimensity 8300
        const val MIN_IOU = 0.93f
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()

    /** Núcleos usados agora (pode cair para 2 com o celular quente) e a última precisão usada. */
    @Volatile var threadsInUse = THREADS
        private set
    @Volatile var lastVariant: String? = null
        private set
    @Volatile var hotNow = false
        private set
    /** Onde o último encoder rodou ("CPU" / "APU") e quantos MB de pesos vieram por mmap. */
    @Volatile var lastProcessor = "—"
        private set
    @Volatile var lastMappedMb = 0
        private set
    /** Pausa: pedida por você (Pausar) ou pelo calor. O texto aparece no HUD e na notificação. */
    @Volatile var paused = false
        private set
    @Volatile var pauseReason: String? = null
        private set
    @Volatile private var skipCool = false
    /** Avisado quando a pausa começa ou termina (o Engine atualiza a tela e a notificação). */
    var stateCb: () -> Unit = {}
    private var decoderThreads = 0
    private var lastHotLog = 0L
    private val warned = HashSet<String>()

    private fun warnOnce(key: String, msg: String) {
        if (warned.add(key)) log(msg)
    }

    /** Núcleos escolhidos nas Configurações, já com o limite por temperatura aplicado. */
    fun threads(): Int {
        val o = Settings.options(ctx)
        var n = o.threads
        hotNow = o.thermalLimit && Device.hot(ctx)
        if (hotNow && n > 2) {
            n = 2
            val now = System.currentTimeMillis()
            if (now - lastHotLog > 60_000) {
                lastHotLog = now
                log(String.format(Locale.US, "celular quente (%.0f °C, estado %s): usando 2 núcleos em vez de %d",
                    Device.batteryTemp(ctx), Device.thermalName(Device.thermalStatus(ctx)), o.threads))
            }
        }
        threadsInUse = n
        return n
    }

    /**
     * Se o celular estiver muito quente, pausa até esfriar (v8: sem o limite de 3 min; no máximo
     * 20 min, e "Continuar" no HUD ou na notificação segue na hora). O que já foi feito fica salvo
     * (Retomar), então nada se perde se o app fechar durante a pausa.
     */
    fun coolDown() {
        checkCancel()
        if (!Settings.options(ctx).thermalLimit || !Device.veryHot(ctx)) return
        skipCool = false
        log(String.format(Locale.US, "celular muito quente (%.0f °C): pausando até esfriar (o progresso fica salvo)", Device.batteryTemp(ctx)))
        val t0 = System.currentTimeMillis()
        var lastLog = t0
        pauseReason = String.format(Locale.US, "esfriando (%.0f °C)", Device.batteryTemp(ctx))
        stateCb()
        try {
            while (System.currentTimeMillis() - t0 < 20 * 60_000L) {
                if (cancelled) throw CancellationException("cancelado")
                if (skipCool) {
                    log("continuando agora, a seu pedido (ainda quente)")
                    break
                }
                Thread.sleep(2000)
                if (Device.cooled(ctx)) break
                if (System.currentTimeMillis() - lastLog > 60_000) {
                    lastLog = System.currentTimeMillis()
                    pauseReason = String.format(Locale.US, "esfriando (%.0f °C)", Device.batteryTemp(ctx))
                    log("  ainda quente: $pauseReason")
                    stateCb()
                }
            }
        } finally {
            pauseReason = null
            stateCb()
        }
        log(String.format(Locale.US, "retomando (%.0f °C, pausa de %d s)", Device.batteryTemp(ctx), (System.currentTimeMillis() - t0) / 1000))
    }

    /** Pausar: para no próximo ponto seguro (entre lotes) até "Continuar". */
    fun pause() {
        if (paused) return
        paused = true
        log("pausando no próximo ponto seguro...")
        stateCb()
    }

    /** Continuar: sai da pausa (e também da espera por esfriar). */
    fun unpause() {
        skipCool = true
        if (!paused) return
        paused = false
        stateCb()
    }

    private fun waitWhilePaused() {
        pauseReason = "pausado"
        stateCb()
        log("pausado. Toque em Continuar para seguir.")
        try {
            while (paused && !cancelled) Thread.sleep(300)
        } finally {
            pauseReason = null
            stateCb()
        }
        if (cancelled) throw CancellationException("cancelado")
        log("continuando")
    }

    @Volatile private var cancelled = false
    @Volatile private var runOptions: OrtSession.RunOptions? = null
    var progressCb: (Float) -> Unit = {}

    val store = ModelStore(ctx, log) { cancelled }
    val manifest: ModelStore.Sf3dManifest? by lazy { store.sf3dManifest(MANIFEST) }

    private val img get() = manifest?.int("img", 512) ?: 512
    private val fgRatio get() = manifest?.float("fg_ratio", 0.85f) ?: 0.85f
    val threshold get() = manifest?.float("threshold", 10f) ?: 10f

    private var encoderSession: LoadedSession? = null
    private var encoderKey: String? = null
    private var decoderSession: OrtSession? = null
    /** Decoder na APU (forma fixa de CHUNK pontos), quando o teste mostrou que compensa. */
    private var decoderNn: OrtSession? = null

    init {
        // modelos de versões antigas (TripoSR, GPU)
        listOf("encoder.onnx", "encoder.otimizado.onnx", "decoder.onnx", "encoder_int8.onnx").forEach { File(ctx.filesDir, it).delete() }
        File(ctx.filesDir, "extras").deleteRecursively()
    }

    fun cancel() {
        cancelled = true
        try { runOptions?.setTerminate(true) } catch (_: Exception) { }
    }

    fun resetCancel() {
        cancelled = false
        paused = false
        skipCool = false
    }

    val isCancelled get() = cancelled

    fun checkCancel() {
        if (cancelled) throw CancellationException("cancelado")
        if (paused) waitWhilePaused()
    }

    inline fun <T> stage(name: String, block: () -> T): T {
        checkCancel()
        val t0 = System.nanoTime()
        val r = block()
        val ms = (System.nanoTime() - t0) / 1e6
        val (anon, file) = Device.ramSplitMb()
        logLine(String.format(Locale.US, "%-26s %7.0f ms | RAM %d MB", name, ms, Debug.getPss() / 1024) +
            if (anon >= 0) " (própria $anon, arquivos $file)" else "")
        return r
    }

    fun logLine(s: String) = log(s)

    private fun progress(p: Float) = progressCb(p.coerceIn(0f, 1f))

    /** Roda uma sessão ONNX de forma cancelável (com vigia, se pedido). */
    fun runOrt(s: OrtSession, inputs: Map<String, OnnxTensor>, outputs: Set<String>? = null, watch: Watch? = null): OrtSession.Result {
        val ro = OrtSession.RunOptions()
        runOptions = ro
        watch?.start(ro)
        try {
            checkCancel()
            return if (outputs == null) s.run(inputs, ro) else s.run(inputs, outputs, ro)
        } catch (e: Exception) {
            if (cancelled) throw CancellationException("cancelado")
            watch?.reason?.let { throw Stalled(it) }
            throw e
        } finally {
            watch?.stop()
            runOptions = null
            ro.close()
        }
    }

    /** v9: o vigia parou o encoder (travado, lento demais ou sem RAM). */
    class Stalled(val why: String) : Exception(why)

    /** Avisado pelo Android quando a RAM está no limite (onTrimMemory). */
    @Volatile var memoryCritical = false

    /**
     * v9: vigia de uma conta longa (o encoder). A cada 2 s: mostra que está andando (tempo, RAM),
     * empurra a barra de progresso e para a conta se ela travar: tempo além do limite, quase sem
     * uso de CPU por 90 s (o celular só trocando memória) ou RAM livre no fim.
     */
    inner class Watch(private val label: String, private val expectSec: Float, private val limitSec: Float,
                      private val p0: Float, private val p1: Float) {
        @Volatile var reason: String? = null
        @Volatile private var running = false
        private var thread: Thread? = null

        fun start(ro: OrtSession.RunOptions) {
            running = true
            memoryCritical = false
            thread = Thread({ loop(ro) }, "genesis-vigia").apply { isDaemon = true; start() }
        }

        fun stop() {
            running = false
            thread?.interrupt()
            thread = null
        }

        private fun stopRun(ro: OrtSession.RunOptions, why: String) {
            reason = why
            log("vigia: $why — parando esta tentativa")
            try { ro.setTerminate(true) } catch (_: Exception) { }
        }

        private fun loop(ro: OrtSession.RunOptions) {
            val t0 = System.currentTimeMillis()
            var lastLog = t0
            val cpu = ArrayDeque<Pair<Long, Long>>()  // (hora, tempo de CPU em ms)
            var lowRam = 0
            try {
                while (running) {
                    Thread.sleep(2000)
                    if (!running) break
                    val now = System.currentTimeMillis()
                    val el = (now - t0) / 1000f
                    // barra andando: até 95% do trecho, pelo tempo esperado
                    val f = 1f - kotlin.math.exp(-el / max(10f, expectSec))
                    progress(p0 + (p1 - p0) * 0.95f * f)
                    val free = freeRam()
                    if (now - lastLog >= 15_000) {
                        lastLog = now
                        val (anon, file) = Device.ramSplitMb()
                        log(String.format(Locale.US, "  %s: %.0f s (esperado ~%.0f s) · RAM própria %d MB, arquivos %d MB, livre %.1f GB · %.0f °C",
                            label, el, expectSec, anon, file, free / 1e9, Device.batteryTemp(ctx)))
                    }
                    if (el > limitSec) { stopRun(ro, String.format(Locale.US, "passou de %.0f min sem terminar", limitSec / 60)); break }
                    lowRam = if (free < 220_000_000L || memoryCritical) lowRam + 1 else 0
                    if (lowRam >= 3) { stopRun(ro, String.format(Locale.US, "RAM livre no fim (%.0f MB)", free / 1e6)); break }
                    val c = Device.cpuTimeMs()
                    if (c >= 0) {
                        cpu.addLast(Pair(now, c))
                        while (cpu.size > 2 && now - cpu.first().first > 90_000) cpu.removeFirst()
                        val span = now - cpu.first().first
                        if (span >= 85_000 && el > 60) {
                            val cores = (c - cpu.first().second).toFloat() / span
                            if (cores < 0.12f) { stopRun(ro, String.format(Locale.US, "quase parado (%.2f núcleo em uso há 90 s: o celular está só trocando memória)", cores)); break }
                        }
                    }
                }
            } catch (_: InterruptedException) {
            }
        }
    }

    private fun cpuOptions(n: Int = threads()): OrtSession.SessionOptions = ModelLoader.cpuOptions(n)

    /** RAM que ainda dá para usar sem o Android matar outros apps (bytes). */
    private fun freeRam(): Long {
        val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        return mi.availMem
    }

    private fun weightsOf(m: ModelStore.Sf3dManifest, v: ModelStore.Variant) = v.files.sumOf { n -> m.files[n]?.size ?: 0L }

    /**
     * Estimativa de RAM para rodar o encoder: pesos (+ cópia na carga) + ativações do triplano.
     * Com mmap os pesos ficam no arquivo e o Android pode liberar pedaços: conta metade.
     */
    private fun needRam(m: ModelStore.Sf3dManifest, v: ModelStore.Variant): Long {
        val weights = weightsOf(m, v)
        val o = Settings.options(ctx)
        val factor = if (o.mmap && ModelLoader.mmapSupported && !Settings.mmapBad(ctx)) 0.5 else 1.5
        return (weights * factor).toLong() + 1_500_000_000L
    }

    /** Na APU o driver copia os pesos para a memória dele: precisa de bem mais RAM livre. */
    private fun needRamNnapi(m: ModelStore.Sf3dManifest, v: ModelStore.Variant): Long =
        (weightsOf(m, v) * 2.2).toLong() + 1_500_000_000L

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
        decoderNn?.close()
        decoderNn = null
        // devolve logo os pesos mapeados (o Java só desfaz o mmap quando o coletor passa)
        System.gc()
    }

    fun releaseAll() {
        releaseEncoders()
        decoderSession?.close()
        decoderSession = null
    }

    // ───────────────────────── escolha da precisão ─────────────────────────

    fun chooseVariant(o: GenOptions): ModelStore.Variant {
        val v = chooseVariantRaw(o)
        val m = manifest ?: return v
        val free = freeRam()
        if (needRam(m, v) <= free * 0.85) return v
        // não cabe na RAM livre: desce para a maior precisão que cabe (evita travar o celular)
        val fit = m.variants.filter { needRam(m, it) <= free * 0.85 }
            .maxByOrNull { needRam(m, it) }
            ?: m.variants.minByOrNull { needRam(m, it) }!!
        log(String.format(Locale.US, "RAM livre %.1f GB: %s precisa de ~%.1f GB; usando %s para não travar o celular",
            free / 1e9, v.name, needRam(m, v) / 1e9, fit.name))
        return fit
    }

    private fun chooseVariantRaw(o: GenOptions): ModelStore.Variant {
        val m = manifest ?: error("este APK foi compilado sem o SF3D (veja o log do GitHub e o segredo HF_TOKEN)")
        if (m.variants.isEmpty()) error("nenhuma precisão do SF3D foi publicada")
        if (o.precision != Precision.AUTO) {
            m.variant(o.precision.key)?.let { return it }
            log("precisão ${o.precision.key} não foi publicada; usando o modo automático")
        }
        val good = m.variants.filter { it.iou >= MIN_IOU }.ifEmpty { m.variants }
        val measured = good.mapNotNull { v ->
            val t = if (o.processor == Processor.AUTO) Settings.bestMeasured(ctx, v.name) else Settings.measured(ctx, v.name, o.processor)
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

    /**
     * APU (NNAPI) para esta precisão? Só FP32/FP16 (INT8 e INT4 usam operações que a APU não tem),
     * só se ela nunca falhou aqui, se cabe na RAM e, no modo automático, se foi mais rápida.
     */
    private fun wantNnapi(v: ModelStore.Variant, o: GenOptions): Boolean {
        if (o.processor == Processor.CPU) return false
        val key = "encoder_${v.name}"
        if (v.name != "fp32" && v.name != "fp16") {
            warnOnce("nn-q-${v.name}", "APU: ${v.name.uppercase()} roda só na CPU (a APU não tem as operações quantizadas); para usar a APU, escolha FP16")
            return false
        }
        if (Settings.nnapiBad(ctx, key)) {
            warnOnce("nn-bad-$key", "APU desligada para ${v.name} (falhou antes neste aparelho). Configurações > Testar a APU de novo.")
            return false
        }
        val m = manifest
        if (m != null && needRamNnapi(m, v) > freeRam() * 0.85) {
            log(String.format(Locale.US, "APU: precisa de ~%.1f GB livres e há %.1f GB; usando a CPU",
                needRamNnapi(m, v) / 1e9, freeRam() / 1e9))
            return false
        }
        if (o.processor == Processor.AUTO) {
            val tn = Settings.measured(ctx, v.name, Processor.NNAPI)
            val tc = Settings.measured(ctx, v.name, Processor.CPU)
            return when {
                tn <= 0 -> { log("automático: testando a APU com ${v.name} (uma vez só)"); true }
                tc <= 0 -> { log("automático: medindo a CPU com ${v.name} para comparar"); false }
                else -> {
                    val apu = tn < 0.9f * tc
                    log(String.format(Locale.US, "automático: APU %.0f s x CPU %.0f s → %s", tn, tc, if (apu) "APU" else "CPU"))
                    apu
                }
            }
        }
        return true
    }

    private fun openEncoder(v: ModelStore.Variant, o: GenOptions, nnapi: Boolean): LoadedSession {
        val dir = store.dir("sf3d")
        val file = File(dir, "encoder_${v.name}.onnx")
        // v7: sem a cópia "otimizada" do grafo (ela guardava os pesos dentro do .onnx e ocupava o dobro de RAM)
        File(dir, "encoder_${v.name}.otimizado.onnx").delete()
        val key = "encoder_${v.name}"
        if (nnapi) {
            try {
                return stage("carregar encoder ${v.name} (APU)") {
                    ModelLoader.open(ctx, env, file, cpuOptions(), o.mmap, key, log, ModelLoader.nnapiFlags(v.name == "fp32"))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("a APU não aceitou o modelo (${e.message?.take(120)}); usando a CPU")
                Settings.setNnapiBad(ctx, key, true)
            }
        }
        return stage("carregar encoder ${v.name}") { ModelLoader.open(ctx, env, file, cpuOptions(), o.mmap, key, log) }
    }

    /** Triplano com números válidos? (a APU, em FP16, às vezes estoura e devolve NaN/infinito) */
    private fun sane(tp: Triplane): Boolean {
        val b = tp.data
        b.rewind()
        val n = b.remaining()
        var i = 0
        while (i < n) {
            val x = b.get(i)
            if (x.isNaN() || x.isInfinite() || kotlin.math.abs(x) > 1e5f) return false
            i += 1
        }
        return true
    }

    /** Precisão mais leve que v (para tentar de novo quando trava), ou null. */
    private fun lighterThan(v: ModelStore.Variant): ModelStore.Variant? {
        val m = manifest ?: return null
        val cur = weightsOf(m, v)
        return m.variants.filter { weightsOf(m, it) < cur * 0.9 }.maxByOrNull { weightsOf(m, it) }
    }

    /** Imagem (CHW, já pré-processada) -> triplano. Mede o tempo para o modo automático. */
    fun encode(chw: FloatArray, o: GenOptions, p0: Float, p1: Float): Triplane {
        var v = chooseVariant(o)
        // v9: precisão que já travou neste aparelho: o automático começa pela mais leve
        if (o.precision == Precision.AUTO && Settings.stalled(ctx, v.name)) {
            lighterThan(v)?.let {
                log("${v.name} travou antes neste aparelho; começando por ${it.name}")
                v = it
            }
        }
        return encodeWith(v, chw, o, p0, p1, 0)
    }

    private fun encodeWith(v: ModelStore.Variant, chw: FloatArray, o: GenOptions, p0: Float, p1: Float, attempt: Int): Triplane {
        ensureVariant(v, p0, p0 + 0.6f * (p1 - p0))
        val nnapi = wantNnapi(v, o)
        val key = v.name + "/" + (if (nnapi) "NNAPI" else "CPU")
        if (encoderKey != key) releaseEncoders()
        coolDown()
        // antes da conta mais pesada: devolve o que der de RAM
        decoderSession?.close()
        decoderSession = null
        System.gc()
        log(String.format(Locale.US, "RAM livre antes do encoder: %.1f GB", freeRam() / 1e9))
        val enc = encoderSession ?: openEncoder(v, o, nnapi)
        lastVariant = v.name
        lastProcessor = if (enc.nnapi) "APU (NNAPI)" else "CPU"
        lastMappedMb = (enc.mappedBytes / 1_000_000).toInt()
        encoderSession = null
        encoderKey = null
        var keep = true
        try {
            val t0 = System.nanoTime()
            if (enc.nnapi) Guard.beginStep(ctx, "nnapi:encoder_${v.name}")
            val tp = try {
                val measuredSec = Settings.measured(ctx, v.name, if (enc.nnapi) Processor.NNAPI else Processor.CPU)
                val expect = if (measuredSec > 0) measuredSec else (manifest?.let { weightsOf(it, v) / 1e9f * 70f + 30f } ?: 120f)
                val limit = if (measuredSec > 0) max(4f * measuredSec, 240f) else max(6f * expect, 900f)
                val watch = Watch("encoder ${v.name}", expect, limit, p0 + 0.1f * (p1 - p0), p1)
                stage("encoder SF3D ${v.name} ${if (enc.nnapi) "APU" else "CPU"} (imagem→triplano)") {
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(chw), longArrayOf(1, 3, img.toLong(), img.toLong())).use { t ->
                        runOrt(enc.session, mapOf(enc.session.inputNames.first() to t), null, watch).use { out ->
                            val ot = out.get(0) as OnnxTensor
                            val src = ot.floatBuffer
                            val direct = ByteBuffer.allocateDirect(src.remaining() * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                            direct.put(src)
                            direct.rewind()
                            Triplane(direct, ot.info.shape)
                        }
                    }
                }
            } catch (e: Stalled) {
                // v9: travou: tenta de novo numa precisão mais leve, só na CPU
                keep = false
                enc.close()
                System.gc()
                Settings.setStalled(ctx, v.name, true)
                val next = lighterThan(v)
                if (next == null || attempt >= 2) error("o encoder travou (${e.why}) e não há precisão mais leve. Tente resolução 128 e menos núcleos.")
                log("tentando de novo com ${next.name} (mais leve)")
                ensureVariant(next, p0, p0 + 0.3f * (p1 - p0))
                return encodeWith(next, chw, o.copy(processor = Processor.CPU), p0, p1, attempt + 1)
            } catch (e: Exception) {
                if (!enc.nnapi || e is CancellationException || cancelled) throw e
                // a APU falhou no meio: desliga para este modelo e refaz na CPU
                log("a APU falhou com ${v.name} (${e.message?.take(100)}); refazendo na CPU (a APU fica desligada para ele)")
                Settings.setNnapiBad(ctx, "encoder_${v.name}", true)
                keep = false
                enc.close()
                return encodeWith(v, chw, o.copy(processor = Processor.CPU), p0, p1, attempt)
            } finally {
                if (enc.nnapi) Guard.endStep(ctx)
            }
            val secs = (System.nanoTime() - t0) / 1e9f
            if (enc.nnapi && !sane(tp)) {
                // a APU errou as contas: desliga para este modelo e refaz na CPU
                log("a APU devolveu números inválidos com ${v.name}; refazendo na CPU (a APU fica desligada para ele)")
                Settings.setNnapiBad(ctx, "encoder_${v.name}", true)
                keep = false
                enc.close()
                return encodeWith(v, chw, o.copy(processor = Processor.CPU), p0, p1, attempt)
            }
            if (Settings.stalled(ctx, v.name)) Settings.setStalled(ctx, v.name, false)
            Settings.saveMeasured(ctx, v.name, if (enc.nnapi) Processor.NNAPI else Processor.CPU, secs)
            progress(p1)
            return tp
        } finally {
            if (keep) {
                if (o.keepLoaded && !cancelled) {
                    encoderSession = enc
                    encoderKey = key
                } else {
                    enc.close()
                    System.gc()
                }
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
            val oo = o.copy(precision = Precision.values().first { it.key == v.name }, keepLoaded = false,
                processor = if (o.processor == Processor.AUTO) Processor.CPU else o.processor)
            try {
                encode(chw, oo, p0, p0 + 0.5f * (p1 - p0)) // 1ª execução: aquecimento
                encode(chw, oo, p0 + 0.5f * (p1 - p0), p1)
                log(String.format(Locale.US, "%s: %.1f s por imagem", v.name, Settings.measured(ctx, v.name, oo.processor)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("${v.name} falhou: ${e.message}")
            }
        }
        val best = list.mapNotNull { v -> Settings.bestMeasured(ctx, v.name).takeIf { it > 0 }?.let { Pair(v.name, it) } }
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
        val n = threads()
        decoderSession?.let { if (decoderThreads == n) return it }
        decoderSession?.close()
        decoderSession = null
        val path = assetPath(DECODER) ?: error("decoder do SF3D não está no APK")
        decoderThreads = n
        return stage("carregar decoder ($n núcleos)") { env.createSession(path, cpuOptions(n)) }.also { decoderSession = it }
    }

    /** Máscara do objeto (0..1 por pixel da foto) pela remoção de fundo, para checar a foto. */
    fun foregroundMask(src: Bitmap): FloatArray? = try { removeBackground(src) } catch (e: Exception) { null }

    fun <T> withTriplane(tp: Triplane, block: (OnnxTensor) -> T): T {
        tp.data.rewind()
        return OnnxTensor.createTensor(env, tp.data, tp.shape).use(block)
    }

    /** Pontos (SF3D) de um trecho da grade res^3: local (a,b,c) -> SF3D (-c, -a, b). */
    private fun gridPoints(start: Int, cnt: Int, res: Int, lin: FloatArray, size: Int): FloatArray {
        val rr = res * res
        val pts = FloatArray(size * 3)
        for (q in 0 until cnt) {
            val id = start + q
            pts[3 * q] = -lin[id % res]
            pts[3 * q + 1] = -lin[id / rr]
            pts[3 * q + 2] = lin[(id / res) % res]
        }
        return pts
    }

    private fun runDecoder(dec: OrtSession, t: OnnxTensor, pts: FloatArray, output: String, dst: FloatArray, dstOff: Int, count: Int) {
        val n = pts.size / 3
        OnnxTensor.createTensor(env, FloatBuffer.wrap(pts), longArrayOf(n.toLong(), 3)).use { pt ->
            runOrt(dec, mapOf("triplane" to t, "points" to pt), setOf(output)).use { out ->
                (out.get(0) as OnnxTensor).floatBuffer.get(dst, dstOff, count)
            }
        }
    }

    /**
     * Decoder na APU (v8): o MLP do decoder roda em lotes de forma fixa. Na primeira vez compara com
     * a CPU num trecho do meio do objeto: só usa a APU se der o mesmo resultado e for mais rápida.
     */
    private fun apuDecoder(tp: OnnxTensor, res: Int, lin: FloatArray, total: Int): OrtSession? {
        val o = Settings.options(ctx)
        if (o.processor == Processor.CPU || total < 4 * CHUNK) return null
        val state = Settings.decoderNnapi(ctx)
        if (state == 2 || Settings.nnapiBad(ctx, "decoder")) return null
        decoderNn?.let { if (state == 1) return it }
        if (decoderNn == null) {
            val path = assetPath(DECODER) ?: return null
            val opts = cpuOptions()
            if (!ModelLoader.fixDim(opts, "n", CHUNK.toLong())) {
                log("APU: esta versão do ONNX Runtime não fixa a forma do decoder; ele fica na CPU")
                Settings.setDecoderNnapi(ctx, 2)
                return null
            }
            Guard.beginStep(ctx, "nnapi:decoder")
            try {
                opts.addNnapi(ModelLoader.nnapiFlags(true))
                decoderNn = stage("carregar decoder na APU") { env.createSession(path, opts) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("a APU não aceitou o decoder (${e.message?.take(100)}); ele fica na CPU")
                Settings.setNnapiBad(ctx, "decoder", true)
                return null
            } finally {
                Guard.endStep(ctx)
            }
        }
        val nn = decoderNn ?: return null
        if (state == 1) return nn
        // teste: o mesmo trecho (do meio da grade, onde está o objeto) na CPU e na APU
        val start = (total / 2 / CHUNK) * CHUNK
        val pts = gridPoints(start, CHUNK, res, lin, CHUNK)
        val cpu = FloatArray(CHUNK)
        val apu = FloatArray(CHUNK)
        val dec = decoder()
        runDecoder(dec, tp, pts, "density", cpu, 0, CHUNK)
        val t0 = System.nanoTime()
        runDecoder(dec, tp, pts, "density", cpu, 0, CHUNK)
        val tc = (System.nanoTime() - t0) / 1e6
        var ok = true
        var ta = 0.0
        Guard.beginStep(ctx, "nnapi:decoder")
        try {
            runDecoder(nn, tp, pts, "density", apu, 0, CHUNK)
            val t1 = System.nanoTime()
            runDecoder(nn, tp, pts, "density", apu, 0, CHUNK)
            ta = (System.nanoTime() - t1) / 1e6
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("o decoder falhou na APU (${e.message?.take(100)})")
            ok = false
        } finally {
            Guard.endStep(ctx)
        }
        var differ = 0
        var bad = 0
        if (ok) for (q in 0 until CHUNK) {
            if (apu[q].isNaN() || apu[q].isInfinite()) bad++
            else if ((cpu[q] > threshold) != (apu[q] > threshold)) differ++
        }
        val frac = (differ + bad).toFloat() / CHUNK
        val use = ok && bad == 0 && frac < 0.002f && ta < 0.8 * tc
        log(String.format(Locale.US, "decoder: CPU %.0f ms x APU %.0f ms por lote, diferença %.2f%% → %s",
            tc, ta, 100f * frac, if (use) "usando a APU" else "fica na CPU"))
        Settings.setDecoderNnapi(ctx, if (use) 1 else 2)
        if (!use) {
            nn.close()
            decoderNn = null
            return null
        }
        return nn
    }

    /**
     * Densidade numa grade res^3 no espaço local (y para cima, [-1,1]).
     * O SF3D usa z para cima: local (a,b,c) -> SF3D (-c, -a, b).
     */
    /** v9: prévia rápida (grade grossa da densidade, nc^3), chamada logo que ela fica pronta. */
    var previewCb: ((FloatArray, Int) -> Unit)? = null

    /** Pontos (SF3D) de uma lista de ids da grade res^3. */
    private fun idPoints(ids: IntArray, from: Int, cnt: Int, res: Int, lin: FloatArray, size: Int): FloatArray {
        val rr = res * res
        val pts = FloatArray(size * 3)
        for (q in 0 until cnt) {
            val id = ids[from + q]
            pts[3 * q] = -lin[id % res]
            pts[3 * q + 1] = -lin[id / rr]
            pts[3 * q + 2] = lin[(id / res) % res]
        }
        return pts
    }

    /** Densidade nos ids pedidos (em lotes; APU com forma fixa, se ela estiver em uso). */
    private fun evalIds(dec: OrtSession, nn: OrtSession?, t: OnnxTensor, ids: IntArray, res: Int, lin: FloatArray,
                        p0: Float, p1: Float): FloatArray {
        val out = FloatArray(ids.size)
        var start = 0
        while (start < ids.size) {
            checkCancel()
            if ((start / CHUNK) % 8 == 0) coolDown()
            val cnt = min(CHUNK, ids.size - start)
            if (nn != null) runDecoder(nn, t, idPoints(ids, start, cnt, res, lin, CHUNK), "density", out, start, cnt)
            else runDecoder(dec, t, idPoints(ids, start, cnt, res, lin, cnt), "density", out, start, cnt)
            start += cnt
            progress(p0 + (p1 - p0) * start / max(1, ids.size))
        }
        return out
    }

    fun densityGrid(tp: Triplane, res: Int, p0: Float, p1: Float): FloatArray {
        val dec = decoder()
        val total = res * res * res
        val lin = FloatArray(res) { -1f + 2f * it / (res - 1) }
        val adaptive = Settings.options(ctx).adaptiveGrid && res >= 64
        return withTriplane(tp) { t ->
            val nn = apuDecoder(t, res, lin, total)
            if (!adaptive) {
                val density = FloatArray(total)
                var start = 0
                while (start < total) {
                    checkCancel()
                    if ((start / CHUNK) % 8 == 0) coolDown()
                    val cnt = min(CHUNK, total - start)
                    if (nn != null) {
                        // forma fixa: o último lote é completado com zeros
                        runDecoder(nn, t, gridPoints(start, cnt, res, lin, CHUNK), "density", density, start, cnt)
                    } else {
                        runDecoder(dec, t, gridPoints(start, cnt, res, lin, cnt), "density", density, start, cnt)
                    }
                    start += cnt
                    progress(p0 + (p1 - p0) * start / total)
                }
                density
            } else {
                // v9: grade adaptativa: grossa primeiro (vira a prévia), depois só perto da superfície
                val g = AdaptiveGrid(res, 2)
                val cids = g.coarseIds()
                val pm = p0 + 0.25f * (p1 - p0)
                val coarse = evalIds(dec, nn, t, cids, res, lin, p0, pm)
                try { previewCb?.invoke(coarse, g.nc) } catch (_: Exception) { }
                val (field, ids) = g.refine(coarse, threshold)
                val fine = evalIds(dec, nn, t, ids, res, lin, pm, p1)
                for (q in ids.indices) field[ids[q]] = fine[q]
                log(String.format(Locale.US, "  grade adaptativa: %d de %d pontos calculados (%.1fx menos)",
                    cids.size + ids.size, total, total.toFloat() / (cids.size + ids.size)))
                field
            }
        }
    }

    /** Cor (0..1) nos pontos dados em coordenadas locais y-para-cima. */
    fun colors(tp: Triplane, local: FloatArray): FloatArray {
        val dec = decoder()
        val total = local.size / 3
        val colors = FloatArray(total * 3)
        val nn = if (Settings.decoderNnapi(ctx) == 1 && total >= 2 * CHUNK) decoderNn else null
        withTriplane(tp) { t ->
            var start = 0
            while (start < total) {
                checkCancel()
                val cnt = min(CHUNK, total - start)
                val pts = FloatArray((if (nn != null) CHUNK else cnt) * 3)
                for (q in 0 until cnt) {
                    val a = local[3 * (start + q)].coerceIn(-1f, 1f)
                    val b = local[3 * (start + q) + 1].coerceIn(-1f, 1f)
                    val c = local[3 * (start + q) + 2].coerceIn(-1f, 1f)
                    pts[3 * q] = -c
                    pts[3 * q + 1] = -a
                    pts[3 * q + 2] = b
                }
                runDecoder(nn ?: dec, t, pts, "color", colors, 3 * start, 3 * cnt)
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

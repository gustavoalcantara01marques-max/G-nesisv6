package com.prompt3d.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.max
import kotlin.math.min

/**
 * O "motor" do Gênesis. Vive enquanto o processo do app existir (não depende da tela),
 * então a geração continua se você minimizar o app: um serviço em primeiro plano
 * (GenerationService) mantém o processo vivo e mostra o progresso na notificação.
 */
object Engine {
    const val STAGE_PROMPT = 0
    const val STAGE_IMAGE = 1
    const val STAGE_3D = 2
    const val STAGE_REFINE = 3
    const val STAGE_PARTS = 4
    val STAGE_NAMES = arrayOf("Prompt", "Imagem", "Reconstrução", "Refinamento", "Peças")
    /** Rótulos curtos, embaixo dos pontos do HUD de progresso. */
    val STAGE_SHORT = arrayOf("Prompt", "Imagem", "3D", "Ajuste", "Peças")

    interface Listener {
        fun onLog(line: String)
        fun onProgress(p: Float)
        fun onState()
        /** Uma tarefa terminou (pronto, cancelado ou erro). Usado pela notificação. */
        fun onJobDone(title: String, outcome: String) {}
    }

    private lateinit var app: Context
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val logLines = ArrayDeque<String>()

    @Volatile var progress = 0f
        private set
    @Volatile var busy = false
        private set
    @Volatile var title = ""
        private set
    @Volatile var activityVisible = false
    @Volatile var lastOutcome: String? = null
        private set

    @Volatile var mesh: MeshData? = null
        private set
    /** v9: mapa de análise (suspensos, espessura) mostrado por cima do modelo; null = o modelo. */
    @Volatile var overlay: MeshData? = null
        private set
    @Volatile var overlayText: String? = null
        private set
    /** v9: último relatório do inspetor e da crítica da IA (a tela mostra quando a tarefa termina). */
    @Volatile var lastInspection: InspectionReport? = null
        private set
    @Volatile var lastCritique: List<String>? = null
        private set
    @Volatile var lastAnalysis: List<String>? = null
        private set
    /** Peças do modelo atual: null = ainda não separadas; vazia = o modelo é uma peça só. */
    @Volatile var parts: List<PartMesh>? = null
        private set
    @Volatile var separating = false
        private set
    /** Etapa atual e etapas desta tarefa (para o HUD de progresso). */
    @Volatile var stage = STAGE_3D
        private set
    @Volatile var stages: IntArray = intArrayOf()
        private set
    @Volatile var jobStart = 0L
        private set
    /** Item da galeria do modelo atual (para guardar as peças separadas depois). */
    @Volatile var currentEntry: Gallery.Entry? = null
        private set
    /** Rótulo de origem do modelo atual (pedido de texto, "imagem", "escaneamento"...). */
    @Volatile var modelLabel: String = ""
        private set
    @Volatile var preview: Bitmap? = null
        private set
    @Volatile var input: Bitmap? = null
    @Volatile var scene: Scene? = null
        private set
    @Volatile var spec: DesignSpec? = null
    @Volatile var request: String? = null
    /** Prompt gerado pela IA esperando para aparecer no campo de texto. */
    @Volatile var promptForField: String? = null

    lateinit var pipeline: Pipeline
        private set
    private lateinit var textToImage: TextToImage
    lateinit var gallery: Gallery
        private set

    /** O serviço em primeiro plano está ativo (v8: a fila roda inteira com a tela apagada). */
    @Volatile var serviceRunning = false
    /** Esta tarefa salva pontos de retomada (imagem, triplano, volume). */
    @Volatile private var ckpt = false
    /** Item da galeria com projeto, cuja cena ainda não foi aberta (abre só quando precisar). */
    @Volatile private var projectEntry: Gallery.Entry? = null

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        openPersistentLog()
        pipeline = Pipeline(app) { log(it) }
        textToImage = TextToImage(app, pipeline) { log(it) }
        gallery = Gallery(app)
        pipeline.progressCb = { setProgress(it) }
        pipeline.stateCb = { stateChanged() }
        pipeline.previewCb = { f, n -> showPreview(f, n) }
        checkLastSession()
    }

    /** v8: o app fechou sozinho da última vez? Aprende com isso (APU, mmap) e oferece Retomar. */
    private fun checkLastSession() {
        val (step, job) = Guard.takeLeftover(app)
        if (step != null) {
            when {
                step.startsWith("nnapi:") -> {
                    val m = step.removePrefix("nnapi:")
                    Settings.setNnapiBad(app, m, true)
                    log("⚠ Da última vez o app fechou enquanto $m rodava na APU (NNAPI). A APU fica desligada para ele " +
                        "e ele roda na CPU (Configurações > Testar a APU de novo).")
                }
                step.startsWith("mmap:") -> {
                    Settings.setMmapBad(app, true)
                    log("⚠ Da última vez o app fechou ao carregar ${step.removePrefix("mmap:")} por mmap. O mmap fica desligado " +
                        "(ligue de novo em Configurações se quiser testar).")
                }
            }
        }
        if (job != null) {
            val ck = Checkpoint.peek(app)
            log("⚠ Da última vez o app fechou durante \"$job\" (provavelmente faltou memória). " +
                if (ck != null) "O que já estava pronto (${ck.second}) ficou salvo: toque em Retomar." else
                    "Se repetir, tente FP16/INT8, menos núcleos ou resolução menor.")
        }
    }

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    fun logSnapshot(): List<String> = synchronized(logLines) { logLines.toList() }

    private var logFile: java.io.File? = null

    private fun openPersistentLog() {
        try {
            val f = java.io.File(app.filesDir, "registro.txt")
            if (f.exists() && f.length() > 0) {
                val old = f.readLines().takeLast(150)
                synchronized(logLines) {
                    logLines.addLast("── registro da sessão anterior (se o app fechou sozinho, a causa está no fim) ──")
                    old.forEach { logLines.addLast(it) }
                    logLines.addLast("── nova sessão ──")
                }
            }
            f.writeText("")
            logFile = f
        } catch (e: Exception) {
        }
    }

    fun log(msg: String) {
        synchronized(logLines) {
            logLines.addLast(msg)
            while (logLines.size > 400) logLines.removeFirst()
        }
        try {
            logFile?.appendText(msg + "\n")
        } catch (e: Exception) {
        }
        listeners.forEach { it.onLog(msg) }
    }

    private fun setProgress(p: Float) {
        progress = p.coerceIn(0f, 1f)
        listeners.forEach { it.onProgress(progress) }
    }

    private fun stateChanged() = listeners.forEach { it.onState() }

    fun cancel() {
        if (!busy) return
        pipeline.cancel()
        log("cancelando...")
    }

    // ───────────────────────── pausar e continuar (v8) ─────────────────────────

    /** Para no próximo ponto seguro até "Continuar". */
    fun pause() {
        if (busy) pipeline.pause()
    }

    /** Sai da pausa (também pula a espera para esfriar). */
    fun unpause() = pipeline.unpause()

    val paused get() = pipeline.paused
    /** "pausado" ou "esfriando (45 °C)"; null quando está rodando. */
    val pauseReason get() = pipeline.pauseReason

    fun showMesh(m: MeshData, prev: Bitmap?, newParts: List<PartMesh>? = null) {
        mesh = m
        parts = newParts
        if (prev != null) preview = prev
        stateChanged()
    }

    private fun setStage(s: Int) {
        stage = s
    }

    // ───────────────────────── fila de gerações ─────────────────────────

    private class Pending(val name: String, val plan: IntArray, val kind: String, val job: () -> Unit)
    private val queue = ArrayDeque<Pending>()

    val queueSize get() = synchronized(this) { queue.size }
    fun queueTitles(): List<String> = synchronized(this) { queue.map { it.name } }

    fun clearQueue() {
        val n = synchronized(this) { queue.size.also { queue.clear() } }
        if (n > 0) log("fila limpa ($n pedido(s) removido(s))")
        stateChanged()
    }

    private fun startNext() {
        val next = synchronized(this) {
            if (busy || separating) null else queue.removeFirstOrNull()?.also { busy = true }
        } ?: return
        log("── próximo da fila: ${next.name} ──")
        runLoop(next)
    }

    /** Tipo e estimativa (s) da tarefa atual. */
    @Volatile var jobKind = ""
        private set
    @Volatile var jobEstimate = 0f
        private set

    /** "~3 min restantes", a partir da estimativa e do progresso. */
    fun remainingText(): String? {
        if (!busy || jobEstimate <= 0f) return null
        val el = (System.currentTimeMillis() - jobStart) / 1000f
        var rem = jobEstimate - el
        val p = progress
        if (p > 0.15f) rem = 0.5f * rem + 0.5f * el / p * (1f - p)
        if (rem < 20f) return "quase pronto"
        return "~" + (if (rem < 90f) "1 min" else "${Math.round(rem / 60f)} min") + " restantes"
    }

    /** Liga o serviço em primeiro plano (só se ainda não estiver ligado). */
    private fun ensureService() {
        if (serviceRunning) return
        try {
            app.startForegroundService(Intent(app, GenerationService::class.java))
        } catch (e: Exception) {
            log("aviso: sem serviço em segundo plano (${e.message})")
        }
    }

    /**
     * Roda um trabalho pesado numa linha de execução própria, com o serviço em primeiro plano.
     * v8: a mesma linha emenda os pedidos da fila, sem desligar o serviço entre eles (com a tela
     * apagada o Android não deixa ligar o serviço de novo).
     */
    private fun launchJob(name: String, plan: IntArray, kind: String = "", queueable: Boolean = false, job: () -> Unit): Boolean {
        var queued = 0
        synchronized(this) {
            if (busy || separating) {
                if (!queueable || queue.size >= 10) return false
                queue.addLast(Pending(name, plan, kind, job))
                queued = queue.size
            } else {
                busy = true
            }
        }
        if (queued > 0) {
            log("na fila: $name (posição $queued)")
            stateChanged()
            return true
        }
        runLoop(Pending(name, plan, kind, job))
        return true
    }

    private fun runLoop(first: Pending) {
        ensureService()
        Thread({
            var p: Pending? = first
            while (p != null) {
                runOne(p)
                p = synchronized(this) { queue.removeFirstOrNull().also { if (it == null) busy = false } }
                if (p != null) log("── próximo da fila: ${p.name} ──")
            }
            stateChanged()
        }, "genesis-job").start()
    }

    private fun runOne(p: Pending) {
        val opts = Settings.options(app)
        jobKind = p.kind
        jobEstimate = if (p.kind.isEmpty()) 0f else Estimate.seconds(app, p.kind, opts, Settings.groq(app).enabled)
        title = p.name
        stages = p.plan
        stage = p.plan.firstOrNull() ?: STAGE_3D
        jobStart = System.currentTimeMillis()
        lastOutcome = null
        ckpt = false
        wantPreview = false
        overlay = null
        overlayText = null
        pipeline.resetCancel()
        setProgress(0f)
        stateChanged()
        Guard.beginJob(app, p.name)
        var outcome: String
        try {
            p.job()
            outcome = "pronto"
            if (p.kind.isNotEmpty()) Estimate.record(app, p.kind, opts, (System.currentTimeMillis() - jobStart) / 1000f)
        } catch (c: CancellationException) {
            log("cancelado.")
            outcome = "cancelado"
            setProgress(0f)
            if (ckpt) Checkpoint.clear(app)
        } catch (t: Throwable) {
            log("ERRO: ${t.javaClass.simpleName}: ${t.message}")
            outcome = "erro: ${t.message?.take(80)}"
            if (ckpt && Checkpoint.peek(app) != null) log("o que já estava pronto ficou salvo: toque em Retomar para tentar de novo dali")
        } finally {
            Guard.endJob(app)
            ckpt = false
        }
        lastOutcome = outcome
        listeners.forEach { it.onJobDone(p.name, outcome) }
        stateChanged()
    }

    private fun groq(): GroqClient? {
        val g = Settings.groq(app)
        return if (g.enabled) GroqClient(g) { log(it) } else null
    }

    // ───────────────────────── Prompt Intelligence ─────────────────────────

    fun enhancePrompt(text: String): Boolean {
        val client = groq()
        if (client == null) {
            log("Para gerar prompts com IA, coloque sua chave do Groq em Opções.")
            return false
        }
        return launchJob("Gerando prompt com IA", intArrayOf(STAGE_PROMPT)) {
            setProgress(0.2f)
            val json = client.chatJson(AiPrompts.PROMPT_SYSTEM, AiPrompts.promptUser(text))
            val s = DesignSpec(json)
            if (s.imagePrompt.isBlank()) error("a IA não devolveu um prompt")
            spec = s
            request = text
            promptForField = s.imagePrompt
            log("── prompt gerado ──")
            log(s.describe())
            s.describePlan().forEach { log("IA planejadora: $it") }
            log("Edite o prompt se quiser e toque em Texto → 3D.")
            setProgress(1f)
        }
    }

    // ───────────────────────── geração ─────────────────────────

    fun generateFromImage(src: Bitmap, label: String = "imagem"): Boolean =
        launchJob(if (label == "escaneamento") "Escaneando em 3D" else "Gerando 3D da imagem",
            intArrayOf(STAGE_3D, STAGE_REFINE, STAGE_PARTS), "imagem", true) {
            val o = Settings.options(app)
            spec = null
            request = null
            input = src
            log("── $label → 3D: SF3D, ${o.res}³ ──")
            val t0 = System.nanoTime()
            // v8: cada etapa pronta fica salva (Retomar, se o app fechar no meio)
            ckpt = true
            Checkpoint.start(app, "imagem", label, null, null)
            Checkpoint.saveImage(app, src)
            wantPreview = true
            if (o.mode == OpMode.AUTO) Settings.autoMode = OpMode.QUALITY
            analyzeInput(src, o)
            val (sc, rep) = candidateFromImage(src, o, 0f, 0.8f, null)
            val finalScene = postProcess(sc, rep, o, null, null, null, 0.8f)
            if (o.autoRefine) runRefine(finalScene, o, o.refineGeometry, o.refineDetail, o.detailRaiseRes)
            finish(finalScene, label, t0, newModel = true)
        }

    /** v9: "Nova variação": ignora o cache e sorteia outra imagem para o mesmo pedido. */
    @Volatile private var newVariation = false

    fun generateFromText(fieldText: String, byParts: Boolean, variation: Boolean = false): Boolean {
        val specAtCall = spec
        return launchJob("Gerando 3D do texto", intArrayOf(STAGE_PROMPT, STAGE_IMAGE, STAGE_3D, STAGE_REFINE, STAGE_PARTS),
            "texto", true) {
            newVariation = variation
            wantPreview = true
            textJob(fieldText, byParts, specAtCall)
        }
    }

    private fun textJob(fieldText: String, byPartsAsked: Boolean, specAtCall: DesignSpec?) {
        if (Settings.rawOptions(app).mode == OpMode.AUTO) {
            Settings.autoMode = AiTools.guessMode(fieldText)
            log("modo automático: ${Settings.autoMode.label}")
        }
        val o = Settings.options(app)
        val t0 = System.nanoTime()
        // O texto do campo é o prompt que a IA gerou (talvez editado)? Senão, é um pedido novo.
        var s = specAtCall
        if (s != null && !(fieldText.trim() == s.imagePrompt.trim() || looksEdited(fieldText, s.imagePrompt))) s = null
        val usedSpec: DesignSpec?
        val imagePrompt: String
        val addSuffix: Boolean
        if (s != null) {
            usedSpec = s
            imagePrompt = fieldText.trim()
            addSuffix = false
        } else {
            request = fieldText
            spec = null
            var auto: DesignSpec? = null
            val client = groq()
            if (client != null) {
                setStage(STAGE_PROMPT)
                log("── IA preparando o pedido ──")
                try {
                    auto = DesignSpec(client.chatJson(AiPrompts.PROMPT_SYSTEM, AiPrompts.promptUser(fieldText)))
                    spec = auto
                    log(auto.describe())
                    if (o.planner) auto.describePlan().forEach { log("IA planejadora: $it") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("IA indisponível (${e.message}); seguindo sem ela")
                }
            }
            usedSpec = auto
            if (auto != null && auto.imagePrompt.isNotBlank()) {
                imagePrompt = auto.imagePrompt
                addSuffix = false
            } else {
                imagePrompt = if (o.translate) PromptTranslator.toEnglish(fieldText) { log(it) } else fieldText
                addSuffix = true
            }
        }
        log("prompt da imagem: $imagePrompt")
        setStage(STAGE_IMAGE)
        textToImage.ensureModels { setProgress(0.05f * it) }

        val label = request ?: fieldText
        val planParts = o.planner && usedSpec != null && usedSpec.engine == "parts" && usedSpec.parts.isNotEmpty()
        if (planParts && !byPartsAsked) log("IA planejadora: este objeto sai melhor por partes; gerando por partes")
        val byParts = byPartsAsked || planParts
        if (byParts) {
            val parts = usedSpec?.parts.orEmpty()
            if (parts.isEmpty()) {
                log("A geração por partes precisa do plano da IA (chave do Groq). Gerando o objeto inteiro.")
            } else {
                val sc = buildByParts(usedSpec!!, parts, o)
                val rep = Quality.evaluate(sc, usedSpec)
                log(rep.summary())
                val fin = postProcess(sc, rep, o, usedSpec, label, null, 0.85f)
                if (o.autoRefine) runRefine(fin, o, o.refineGeometry, o.refineDetail, o.detailRaiseRes)
                finish(fin, label, t0, newModel = true)
                return
            }
        }

        val n = o.candidates.coerceIn(1, 3)
        // v8: pontos de retomada na geração de um candidato (o caso comum)
        if (n == 1) {
            ckpt = true
            Checkpoint.start(app, "texto", label, request, usedSpec)
        }
        var best: Pair<Scene, QualityReport>? = null
        for (c in 0 until n) {
            if (n > 1) log("── candidato ${c + 1} de $n ──")
            val a = 0.05f + 0.8f * c / n
            val b = 0.05f + 0.8f * (c + 1) / n
            val cand = candidateFromText(imagePrompt, addSuffix, o, a, b, usedSpec, c.toLong())
            if (best == null || cand.second.score > best.second.score) best = cand
        }
        val (sc, rep) = best!!
        if (n > 1) log("melhor candidato: qualidade ${rep.score}/100")
        val regen: (String) -> Pair<Scene, QualityReport> = { p -> candidateFromText(p, false, o, 0.85f, 0.95f, usedSpec, -1L) }
        val fin = postProcess(sc, rep, o, usedSpec, label, regen, 0.85f)
        if (o.autoRefine) runRefine(fin, o, o.refineGeometry, o.refineDetail, o.detailRaiseRes)
        finish(fin, label, t0, newModel = true)
    }

    private fun looksEdited(field: String, original: String): Boolean {
        // considera "editado" se ainda compartilha boa parte das palavras com o prompt da IA
        val a = field.lowercase().split(Regex("\\W+")).filter { it.length > 2 }.toSet()
        val b = original.lowercase().split(Regex("\\W+")).filter { it.length > 2 }.toSet()
        if (a.isEmpty() || b.isEmpty()) return false
        return a.intersect(b).size >= 0.4 * b.size
    }

    private fun candidateFromText(prompt: String, addSuffix: Boolean, o: GenOptions, p0: Float, p1: Float,
                                  s: DesignSpec?, variant: Long): Pair<Scene, QualityReport> {
        // v9: semente fixa por pedido (o cache reaproveita a imagem); "variant" < 0 = sempre nova
        val seed = if (o.imageCache && variant >= 0 && !newVariation) (Math.floorMod(prompt.trim().lowercase().hashCode().toLong(), 1_000_000L) + variant * 7919L) % 1_000_000L
        else System.nanoTime() % 1_000_000
        setStage(STAGE_IMAGE)
        val img = textToImage.generate(prompt, seed, addSuffix) { setProgress(p0 + 0.25f * (p1 - p0) * it) }
        input = img
        preview = img
        if (ckpt) Checkpoint.saveImage(app, img)
        stateChanged()
        return candidateFromImage(img, o, p0 + 0.25f * (p1 - p0), p1, s)
    }

    private fun candidateFromImage(src: Bitmap, o: GenOptions, p0: Float, p1: Float, s: DesignSpec?): Pair<Scene, QualityReport> {
        setStage(STAGE_3D)
        val rec = pipeline.reconstruct(src, o, p0, p0 + 0.7f * (p1 - p0))
        if (ckpt) Checkpoint.saveRecon(app, rec)
        val sc = Scene(pipeline) { log(it) }
        sc.neural.add(NeuralPart(rec.triplane, "objeto"))
        sc.reference = rec
        sc.build(o.res, p0 + 0.7f * (p1 - p0), p0 + 0.9f * (p1 - p0))
        if (o.autoRepair) repair(sc)
        if (ckpt) Checkpoint.saveVolume(app, sc)
        showMesh(sc.buildMesh(o), rec.preview)
        val rep = Quality.evaluate(sc, s)
        log(rep.summary())
        setProgress(p1)
        return Pair(sc, rep)
    }

    /** Mesh Repair: correções geométricas seguras, sempre aplicadas. */
    private fun repair(sc: Scene) {
        log("reparo: " + sc.apply(VolumeOpCall(VolumeOpCall.REMOVE_SMALL, floatArrayOf(0.01f), null, "remover pedaços soltos")))
        log("reparo: " + sc.apply(VolumeOpCall(VolumeOpCall.FILL_VOIDS, floatArrayOf(), null, "preencher bolhas internas")))
    }

    private fun buildByParts(s: DesignSpec, parts: List<PartSpec>, o: GenOptions): Scene {
        val sc = Scene(pipeline) { log(it) }
        val neuralParts = parts.filter { it.neural }.take(4)
        log("── geração por partes: ${parts.size} peças (${neuralParts.size} pela rede) ──")
        neuralParts.forEachIndexed { i, p ->
            val a = 0.05f + 0.7f * i / max(1, neuralParts.size)
            val b = 0.05f + 0.7f * (i + 1) / max(1, neuralParts.size)
            log("peça \"${p.name}\": ${p.prompt}")
            setStage(STAGE_IMAGE)
            val img = textToImage.generate(p.prompt.ifBlank { s.objectName + " " + p.name }, System.nanoTime() % 1_000_000, true) {
                setProgress(a + 0.25f * (b - a) * it)
            }
            input = img
            preview = img
            stateChanged()
            setStage(STAGE_3D)
            val rec = pipeline.reconstruct(img, o, a + 0.25f * (b - a), b)
            sc.neural.add(NeuralPart(rec.triplane, plannedName(s, p.name), true, p.center, p.size, p.rotation, p.subtract))
        }
        sc.primitives.addAll(parts.filter { !it.neural }.map { p ->
            PartSpec(plannedName(s, p.name), p.neural, p.prompt, p.shape, p.center, p.size, p.rotation, p.color, p.subtract)
        })
        sc.build(o.res, 0.75f, 0.82f)
        if (o.autoRepair) repair(sc)
        showMesh(sc.buildMesh(o), preview)
        return sc
    }

    /** Nome da peça com a marca da IA planejadora (articulada). */
    private fun plannedName(s: DesignSpec, name: String): String {
        val c = s.components.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: return name
        return if (c.articulated) "$name (articulada)" else name
    }

    // ───────────────────────── Refinar: IAs de geometria e detalhamento ─────────────────────────

    private fun runRefine(sc: Scene, o: GenOptions, geometry: Boolean, detail: Boolean, raiseRes: Boolean) {
        if (!geometry && !detail) return
        val client = groq()
        val ref = sc.reference?.preview ?: input
        val r = Refiner(pipeline, { log(it) }) { showMesh(it, null) }
        setStage(STAGE_REFINE)
        if (geometry) {
            setProgress(0.1f)
            r.geometryPass(sc, o, spec, request, client, ref)
        }
        if (detail) {
            if (raiseRes && sc.res < 192) {
                val free = Device.memory(app).availMem
                if (free > 2_500_000_000L) {
                    log("── subindo para 192³ para os detalhes aparecerem ──")
                    setStage(STAGE_3D)
                    sc.build(192, 0.35f, 0.6f)
                    showMesh(sc.buildMesh(o), null)
                    setStage(STAGE_REFINE)
                } else {
                    log(String.format(Locale.US, "pouca RAM livre (%.1f GB): detalhando em ${sc.res}³", free / 1e9))
                }
            }
            setProgress(0.65f)
            r.detailPass(sc, o, spec, request, client, ref)
        }
    }

    /** O modelo atual pode ser corrigido/refinado no volume (gerado nesta sessão ou projeto salvo)? */
    val canEditVolume get() = scene?.hasVolume == true || projectEntry != null

    private fun refinedLabel(): String {
        val base = (request ?: modelLabel.ifBlank { "modelo" }).replace(" (refinado)", "").replace(" (corrigido)", "")
        return "$base (refinado)"
    }

    /**
     * A cena para editar: a da sessão, a do projeto salvo (v8: abre o volume, as peças da rede e o
     * plano das IAs) ou, sem projeto, a malha transformada em volume.
     */
    private fun sceneForEdit(o: GenOptions, m: MeshData): Scene {
        scene?.takeIf { it.hasVolume }?.let { return it }
        val e = projectEntry
        if (e != null) {
            val p = pipeline.stage("abrir projeto") { ProjectIO.loadProject(e.dir) }
            if (p != null) {
                val sc = Scene(pipeline) { log(it) }
                sc.neural.addAll(p.neural)
                sc.primitives.addAll(p.primitives)
                // sem o triplano, as cores (e o "Mais resolução") vêm da malha salva
                if (p.neural.isEmpty()) sc.sourceMesh = m
                sc.importState(p.state, keepHistory = p.neural.isNotEmpty())
                val first = p.neural.firstOrNull()
                val prev = preview
                if (first != null && p.mask != null && p.maskSize > 0 && prev != null) {
                    sc.reference = Reconstruction(first.triplane, prev, p.mask, p.maskSize)
                }
                p.spec?.let { spec = it }
                p.request?.let { request = it }
                log("projeto aberto: volume ${p.state.res}³" +
                    if (p.missingTriplanes || p.neural.isEmpty()) " (sem o triplano: cores da malha)" else ", ${p.neural.size} peça(s) da rede")
                if (p.spec != null) log("plano das IAs recuperado: ${p.spec.objectName}")
                scene = sc
                projectEntry = null
                return sc
            }
            log("o projeto deste modelo não pôde ser lido; usando a malha")
        }
        log("── modelo sem projeto: transformando a malha em volume ${o.res}³ ──")
        return Scene(pipeline) { log(it) }.also {
            it.sourceMesh = m
            it.build(o.res, 0f, 0.1f)
            scene = it
        }
    }

    /** Botão Refinar: geometria e/ou detalhamento no modelo atual (também nos da galeria). */
    fun refineAi(geometry: Boolean, detail: Boolean, raiseRes: Boolean): Boolean {
        val m = mesh ?: return false
        val before = currentEntry
        return launchJob("Refinando com IAs", intArrayOf(STAGE_REFINE, STAGE_PARTS), "refinar") {
            editing(before) {
                val o = Settings.options(app)
                val t0 = System.nanoTime()
                val sc = sceneForEdit(o, m)
                if (sc.mesh == null) showMesh(sc.buildMesh(o), null)
                runRefine(sc, o, geometry, detail, raiseRes)
                finish(sc, refinedLabel(), t0, editOf = before)
            }
        }
    }

    /**
     * Edição do modelo (refinar, corrigir, mais resolução): se parar no meio (cancelado ou erro),
     * o modelo volta a ser o de antes (o salvo na galeria), em vez de ficar pela metade.
     */
    private fun editing(before: Gallery.Entry?, body: () -> Unit) {
        try {
            body()
        } catch (t: Throwable) {
            if (before != null && before.dir.exists()) {
                try {
                    val l = gallery.load(before)
                    scene = null
                    currentEntry = before
                    projectEntry = if (before.hasProject) before else null
                    showMesh(l.mesh, l.preview, l.parts)
                    log("o modelo voltou a ser o de antes da edição")
                } catch (_: Throwable) {
                }
            }
            throw t
        }
    }

    // ───────────────────────── Smart Refinement ─────────────────────────

    /**
     * Controle de qualidade + refinamento: a IA (ou o planejador local) aponta problemas e
     * planeja operações; cada rodada só é mantida se não piorar a qualidade medida.
     */
    private fun postProcess(start: Scene, startReport: QualityReport, o: GenOptions, s: DesignSpec?, req: String?,
                            regenerate: ((String) -> Pair<Scene, QualityReport>)?, p0: Float, forceRounds: Int = 0): Scene {
        var sc = start
        var rep = startReport
        if (!o.autoQc && forceRounds == 0) return sc
        setStage(STAGE_REFINE)
        val client = groq()
        val rounds = max(forceRounds, o.smartRounds)
        var regenerated = false
        for (round in 1..rounds) {
            pipeline.checkCancel()
            setProgress(p0 + (1f - p0) * (round - 1) / rounds)
            if (client == null && rep.localPlan.isEmpty()) break
            if (client == null && rep.score >= 95) break
            log("── refinamento inteligente, rodada $round ──")
            var review: Review? = null
            if (client != null) {
                try {
                    review = aiReview(client, sc, rep, s, req)
                    log(String.format(Locale.US, "IA: nota %.0f/10%s", review.score, if (review.ok) " (aprovado)" else ""))
                    review.issues.forEach { log("  • $it") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("revisão da IA falhou (${e.message}); usando o planejador local")
                }
            }
            val actions = review?.actions?.takeIf { it.isNotEmpty() } ?: if (review == null) rep.localPlan else emptyList()
            if (review != null && review.ok && actions.isEmpty()) break
            val regenPrompt = review?.regeneratePrompt
            if (actions.isEmpty() && regenPrompt != null && regenerate != null && !regenerated) {
                regenerated = true
                log("a IA pediu uma nova imagem: $regenPrompt")
                val (sc2, rep2) = regenerate(regenPrompt)
                if (rep2.score >= rep.score) {
                    log("nova versão mantida (${rep2.score} ≥ ${rep.score})")
                    sc = sc2
                    rep = rep2
                } else {
                    log("nova versão ficou pior (${rep2.score} < ${rep.score}); mantendo a anterior")
                    showMesh(sc.mesh!!, sc.reference?.preview)
                }
                setStage(STAGE_REFINE)
                continue
            }
            if (actions.isEmpty()) break
            val snap = sc.snapshot()
            for (a in actions) log("  → ${a.label}: " + sc.apply(a))
            val m = sc.buildMesh(o)
            val newRep = Quality.evaluate(sc, s)
            log(newRep.summary())
            val tolerance = if (review != null) 15 else 3
            if (newRep.score + tolerance < rep.score) {
                log("as correções pioraram a qualidade (${newRep.score} < ${rep.score}); desfazendo")
                sc.restore(snap)
                showMesh(sc.buildMesh(o), null)
                break
            }
            showMesh(m, null)
            rep = newRep
        }
        log("qualidade final: ${rep.score}/100")
        return sc
    }

    private fun aiReview(client: GroqClient, sc: Scene, rep: QualityReport, s: DesignSpec?, req: String?): Review {
        val mesh = sc.mesh ?: error("sem malha")
        val images = ArrayList<Bitmap>()
        sc.reference?.preview?.let { images.add(it) } ?: input?.let { images.add(it) }
        images.add(Quality.renders(mesh))
        val metrics = rep.metrics.put("local_issues", org.json.JSONArray(rep.issues))
        val json = client.chatJson(AiPrompts.REVIEW_SYSTEM, AiPrompts.reviewUser(s, metrics.toString(), req), images, 0.2)
        val issues = json.optJSONArray("issues")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
        val regen = json.optJSONObject("regenerate")?.optString("image_prompt")?.takeIf { it.isNotBlank() }
        return Review(json.optDouble("score", 5.0).toFloat(), json.optBoolean("ok", false), issues,
            VolumeOpCall.parseList(json.optJSONArray("actions")), regen)
    }

    /**
     * Fim de uma geração ou edição: separa as peças, faz as texturas (do modelo e de cada peça),
     * salva na galeria com o projeto (v8) e atualiza o histórico de desfazer.
     * newModel = modelo novo (zera o histórico); editOf = item da galeria antes desta edição.
     */
    private fun finish(sc: Scene, label: String, t0: Long, newModel: Boolean = false, editOf: Gallery.Entry? = null) {
        val m = sc.mesh ?: error("sem malha")
        scene = sc
        modelLabel = label
        setStage(STAGE_PARTS)
        setProgress(0.97f)
        log("── separando as peças (visão explodida) ──")
        var ps = try {
            pipeline.stage("separar peças (C++)") { Parts.fromScene(sc, m) { log(it) } }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("não separou as peças: ${t.message}")
            emptyList()
        }
        nameWithAi(ps, sc.reference?.preview ?: preview)
        val o = Settings.options(app)
        // v9: supervisor: decide e faz só os acabamentos necessários (reparo, otimizar, checar impressão)
        val m2 = if (newModel) supervise(sc, m, o) else m
        var shown = m2
        if (o.textures) {
            setProgress(0.98f)
            log("── textura ──")
            try {
                val colorsAt = projectedColors(sc, m2, o) ?: { pts: FloatArray -> sc.colorsAt(pts) }
                Texture.bake(m2, o.texSize, colorsAt, { log(it) }, { pipeline.checkCancel() })?.let { shown = it }
                if (ps.size >= 2) ps = texturedParts(ps, o, colorsAt)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                log("textura falhou (${t.message}); fica a cor por vértice")
            }
        }
        showMesh(shown, sc.reference?.preview ?: preview, ps)
        setProgress(1f)
        log("malha final: ${shown.vertexCount} vértices, ${shown.triangleCount} triângulos" + if (shown.hasTexture) ", textura ${shown.texSize} px" else "")
        log(String.format(Locale.US, "TOTAL %.1f s", (System.nanoTime() - t0) / 1e9))
        val savedSpec = spec
        val savedRequest = request
        val entry = try {
            pipeline.stage("salvar na galeria (com o projeto)") {
                gallery.save(shown, preview, label, ps) { d -> ProjectIO.saveProject(d, sc, savedSpec, savedRequest, o.saveTriplane) }
            }
        } catch (e: Exception) {
            log("não salvou na galeria: ${e.message}")
            null
        }
        currentEntry = entry
        projectEntry = null
        if (entry != null && !entry.hasProject) log("aviso: o projeto não foi salvo (o modelo abre, mas sem continuar o refino)")
        synchronized(this) {
            if (newModel) {
                undoStack.clear()
                redoStack.clear()
            }
            if (editOf != null && entry != null) {
                undoStack.add(editOf)
                while (undoStack.size > 20) undoStack.removeAt(0)
                redoStack.clear()
            }
        }
        compareCache = null
        if (ckpt) Checkpoint.clear(app)
        if (!Settings.options(app).keepLoaded) pipeline.releaseEncoders()
    }

    /** v8: textura de cada peça, para a visão explodida e para exportar as peças coloridas. */
    private fun texturedParts(ps: List<PartMesh>, o: GenOptions, colorsAt: (FloatArray) -> FloatArray): List<PartMesh> {
        val size = max(256, o.texSize / 2)
        var n = 0
        val out = ps.map { p ->
            pipeline.checkCancel()
            val t = try { Texture.bake(p.mesh, size, colorsAt, { }, { pipeline.checkCancel() }) } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (t != null) n++
            if (t != null) PartMesh(p.name, t, p.info) else p
        }
        log("textura das peças: $n de ${ps.size} com textura ${size}px")
        return out
    }

    /** Nomes das peças pela IA (se houver chave do Groq). Falhas não atrapalham a geração. */
    private fun nameWithAi(ps: List<PartMesh>, reference: Bitmap?) {
        if (ps.size < 2) return
        val client = groq() ?: return
        try {
            Parts.nameWithAi(client, ps, reference, request ?: spec?.objectName ?: modelLabel) { log(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("IA não nomeou as peças (${e.message}); ficam os nomes automáticos")
        }
    }

    /**
     * Separa as peças do modelo atual quando ele veio da galeria sem elas (só a malha).
     * Leva poucos segundos; não usa o serviço em segundo plano.
     */
    fun separateParts(): Boolean {
        val m = mesh ?: return false
        synchronized(this) {
            if (busy || separating || parts != null) return false
            separating = true
        }
        stateChanged()
        Thread({
            try {
                log("── separando as peças ──")
                val sc = scene
                var ps = if (sc != null && sc.hasVolume && sc.mesh === m) Parts.fromScene(sc, m) { log(it) }
                else Parts.fromMesh(m) { log(it) }
                nameWithAi(ps, preview)
                val o = Settings.options(app)
                if (o.textures && m.hasTexture && ps.size >= 2) {
                    // modelo com textura: as peças ganham textura também (cores da rede ou da malha)
                    val colorsAt: (FloatArray) -> FloatArray =
                        if (sc != null && sc.neural.isNotEmpty() && sc.hasVolume) { pts -> sc.colorsAt(pts) } else NearestColor(m)::colors
                    ps = texturedParts(ps, o, colorsAt)
                }
                if (mesh === m) {
                    parts = ps
                    currentEntry?.let { e -> if (ps.isNotEmpty()) try { gallery.saveParts(e, ps) } catch (_: Exception) {} }
                }
            } catch (t: Throwable) {
                log("ERRO ao separar as peças: ${t.message}")
                if (mesh === m) parts = emptyList()
            }
            separating = false
            stateChanged()
            startNext()
        }, "genesis-pecas").start()
        return true
    }

    // ───────────────────────── ações sobre o modelo atual ─────────────────────────

    /** "Corrigir (IA)": inspeciona o modelo atual e aplica correções. */
    fun aiFix(): Boolean {
        val m = mesh ?: return false
        if (!canEditVolume) {
            log("Corrigir funciona com modelos gerados no Gênesis v8 (que salvam o projeto) ou nesta sessão.")
            return false
        }
        val before = currentEntry
        return launchJob("Corrigindo com IA", intArrayOf(STAGE_REFINE, STAGE_PARTS)) { editing(before) {
            val o = Settings.options(app)
            val t0 = System.nanoTime()
            val sc = sceneForEdit(o, m)
            if (sc.mesh == null) showMesh(sc.buildMesh(o), null)
            if (groq() == null) log("sem chave do Groq: usando só o controle de qualidade local")
            val rep = Quality.evaluate(sc, spec)
            log(rep.summary())
            val base = (request ?: modelLabel.ifBlank { "modelo" }).replace(" (corrigido)", "")
            finish(postProcess(sc, rep, o, spec, request, null, 0f, forceRounds = max(1, o.smartRounds)), "$base (corrigido)", t0,
                editOf = before)
        } }
    }

    /** "Refinar malha": refaz o volume em resolução maior (sem rodar o encoder de novo) e suaviza mais. */
    fun refineMesh(): Boolean {
        val m = mesh ?: return false
        if (!canEditVolume) {
            log("Mais resolução funciona com modelos gerados no Gênesis v8 (que salvam o projeto) ou nesta sessão.")
            return false
        }
        val before = currentEntry
        return launchJob("Refinando a malha", intArrayOf(STAGE_3D, STAGE_PARTS)) { editing(before) {
            val o = Settings.options(app)
            val t0 = System.nanoTime()
            val sc = sceneForEdit(o, m)
            val next = Settings.RESOLUTIONS.firstOrNull { it > sc.res } ?: sc.res
            if (next == sc.res) log("já está na resolução máxima (${sc.res}³); só suavizando")
            log("── refinando: ${sc.res}³ → ${next}³ ──")
            setStage(STAGE_3D)
            sc.build(next, 0.05f, 0.8f)
            showMesh(sc.buildMesh(o.copy(smooth = 14)), null)
            log(Quality.evaluate(sc, spec).summary())
            finish(sc, refinedLabel(), t0, editOf = before)
        } }
    }

    fun benchmark(): Boolean = launchJob("Testando precisões", intArrayOf(STAGE_3D)) {
        log("── testando as precisões do SF3D neste aparelho (baixa cada uma) ──")
        pipeline.benchmark(Settings.options(app))
    }

    fun openFromGallery(e: Gallery.Entry, keepHistory: Boolean = false) {
        if (busy) {
            log("Espere a tarefa atual terminar para abrir outro modelo.")
            return
        }
        val l = gallery.load(e)
        scene = null
        spec = null
        currentEntry = e
        // v8: o volume e o plano das IAs ficam no projeto; abrem só quando você refinar/corrigir
        projectEntry = if (e.hasProject) e else null
        modelLabel = e.label
        request = e.label.replace(" (refinado)", "").replace(" (corrigido)", "")
            .takeIf { it.isNotBlank() && it != "imagem" && it != "escaneamento" }
        if (!keepHistory) synchronized(this) {
            undoStack.clear()
            redoStack.clear()
        }
        compareCache = null
        showMesh(l.mesh, l.preview, l.parts)
        log("aberto da galeria: ${e.title}" + (if (l.parts != null) " (${l.parts.size} peças)" else "") +
            if (projectEntry != null) " · projeto editável" else "")
    }

    // ───────────────────────── desfazer, refazer e comparar (v8) ─────────────────────────

    private val undoStack = ArrayList<Gallery.Entry>()
    private val redoStack = ArrayList<Gallery.Entry>()
    @Volatile private var compareCache: Pair<String, MeshData>? = null

    val canUndo get() = synchronized(this) { undoStack.any { it.dir.exists() } }
    val canRedo get() = synchronized(this) { redoStack.any { it.dir.exists() } }

    /** Volta ao modelo de antes da última correção/refino (ele está salvo na galeria). */
    fun undo(): Boolean = step(undoStack, redoStack, "desfeito")

    fun redo(): Boolean = step(redoStack, undoStack, "refeito")

    private fun step(from: ArrayList<Gallery.Entry>, to: ArrayList<Gallery.Entry>, what: String): Boolean {
        if (busy) return false
        val target = synchronized(this) {
            var t: Gallery.Entry? = null
            while (from.isNotEmpty() && t == null) {
                val c = from.removeAt(from.size - 1)
                if (c.dir.exists()) t = c
            }
            t?.also { currentEntry?.let { cur -> to.add(cur) } }
        } ?: return false
        openFromGallery(target, keepHistory = true)
        log("$what: ${target.title}")
        stateChanged()
        return true
    }

    /** A malha de antes da última edição, para o "Comparar" (antes x depois). */
    fun beforeMesh(): MeshData? {
        val e = synchronized(this) { undoStack.lastOrNull { it.dir.exists() } } ?: return null
        compareCache?.let { if (it.first == e.dir.path) return it.second }
        return try {
            MeshData.withTexture(MeshData.load(java.io.File(e.dir, "malha.bin")), e.dir).also { compareCache = Pair(e.dir.path, it) }
        } catch (_: Exception) {
            null
        }
    }

    // ───────────────────────── retomar uma geração interrompida (v8) ─────────────────────────

    /** (rótulo, etapa pronta) da geração interrompida, se houver. */
    fun interrupted(): Pair<String, String>? = if (busy) null else Checkpoint.peek(app)

    fun discardInterrupted() {
        Checkpoint.clear(app)
        log("geração interrompida descartada")
        stateChanged()
    }

    fun resumeInterrupted(): Boolean {
        val peek = Checkpoint.peek(app) ?: return false
        return launchJob("Retomando: ${peek.first}", intArrayOf(STAGE_3D, STAGE_REFINE, STAGE_PARTS), "imagem", true) {
            val c = Checkpoint.load(app) ?: error("o ponto de retomada não pôde ser lido")
            ckpt = true
            wantPreview = true
            val o = Settings.options(app)
            val t0 = System.nanoTime()
            spec = c.spec
            request = c.request
            log("── retomando \"${c.label}\" a partir de: ${c.stageText} ──")
            val tp = c.triplane
            val sc: Scene
            if (tp != null) {
                val prev = c.preview ?: c.image
                sc = Scene(pipeline) { log(it) }
                sc.neural.add(NeuralPart(tp, "objeto"))
                val mask = c.mask
                if (prev != null && mask != null && c.maskSize > 0) sc.reference = Reconstruction(tp, prev, mask, c.maskSize)
                input = c.image ?: prev
                preview = prev
                val st = c.state
                if (st != null && st.res == o.res) {
                    sc.importState(st)
                    log("volume ${st.res}³ recuperado (sem rodar a rede de novo)")
                } else {
                    setStage(STAGE_3D)
                    sc.build(o.res, 0.05f, 0.7f)
                    if (o.autoRepair) repair(sc)
                    Checkpoint.saveVolume(app, sc)
                }
                showMesh(sc.buildMesh(o), prev)
            } else {
                val img = c.image ?: error("não há nada salvo para retomar")
                input = img
                preview = img
                stateChanged()
                sc = candidateFromImage(img, o, 0.05f, 0.8f, c.spec).first
            }
            val rep = Quality.evaluate(sc, spec)
            log(rep.summary())
            val fin = postProcess(sc, rep, o, spec, c.request ?: c.label, null, 0.85f)
            if (o.autoRefine) runRefine(fin, o, o.refineGeometry, o.refineDetail, o.detailRaiseRes)
            finish(fin, c.label, t0, newModel = true)
        }
    }

    // ───────────────────────── v9: prévia, memória, análise, supervisor ─────────────────────────

    @Volatile private var wantPreview = false

    /** Prévia rápida: a grade grossa da densidade vira uma malha na hora (cor do holograma). */
    private fun showPreview(coarse: FloatArray, n: Int) {
        if (!wantPreview || !Settings.options(app).quickPreview) return
        wantPreview = false
        try {
            val f = coarse.copyOf()
            NativeMesh.normalizeField(f, n, pipeline.threshold)
            val raw = NativeMesh.surfaceNets(f, n, 0f) ?: return
            val pos = raw[0] as FloatArray
            if (pos.size < 30) return
            val col = FloatArray(pos.size) { if (it % 3 == 0) 0.45f else if (it % 3 == 1) 0.78f else 1f }
            showMesh(MeshData(pos, raw[1] as FloatArray, col, raw[2] as IntArray), null)
            log("prévia rápida (${n}³) na tela; a versão final continua sendo calculada")
        } catch (_: Throwable) {
        }
    }

    /** Aviso do Android sobre memória (onTrimMemory). */
    fun onTrimMemory(level: Int) {
        if (!::app.isInitialized) return
        if (busy) {
            if (level == 15 || level >= 80) {
                pipeline.memoryCritical = true
                log("Android: RAM no limite (nível $level)")
            }
        } else if (level >= 10) {
            pipeline.releaseAll()
            compareCache = null
            System.gc()
        }
    }

    /** Analisador da imagem (IA com visão) antes de gerar. */
    private fun analyzeInput(img: Bitmap, o: GenOptions) {
        if (!o.visionAnalyzer) return
        val client = groq() ?: return
        try {
            val a = pipeline.stage("analisar a imagem (IA)") { AiTools.analyzeImage(client, img, request) }
            val lines = a.lines()
            lastAnalysis = lines
            log("── análise da imagem ──")
            lines.forEach { log("  $it") }
            if (request == null) a.objectName?.let { request = it }
            if (!a.suitable) log("  ⚠ a IA acha esta imagem ruim para 3D; o resultado pode sair estranho (veja as dicas acima)")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("análise da imagem indisponível (${e.message?.take(80)})")
        }
    }

    /** Textura projetada: a foto na frente do modelo (mais nítida), a cor da rede no resto. */
    private fun projectedColors(sc: Scene, m: MeshData, o: GenOptions): ((FloatArray) -> FloatArray)? {
        if (!o.projectTexture) return null
        val ref = sc.reference ?: return null
        if (sc.neural.size != 1 || ref.maskSize <= 0 || ref.mask.size < ref.maskSize * ref.maskSize) return null
        val w = ref.maskSize
        val bmp = if (ref.preview.width == w && ref.preview.height == w) ref.preview else Bitmap.createScaledBitmap(ref.preview, w, w, true)
        val argb = IntArray(w * w)
        bmp.getPixels(argb, 0, w, 0, 0, w, w)
        log("textura projetada da imagem: ligada")
        return { pts ->
            val net = sc.colorsAt(pts)
            val pr = NativeMesh.projectImage(m.positions, m.indices, argb, ref.mask, w, w, pts)
            if (pr != null) {
                for (q in 0 until pts.size / 3) {
                    val wt = pr[4 * q + 3]
                    if (wt <= 0f) continue
                    for (c in 0 until 3) net[3 * q + c] = net[3 * q + c] * (1 - wt) + pr[4 * q + c] * wt
                }
            }
            net
        }
    }

    /** Supervisor: inspeciona, decide os acabamentos e faz. Devolve a malha final (sem textura). */
    private fun supervise(sc: Scene, m: MeshData, o: GenOptions): MeshData {
        val raw = Settings.rawOptions(app)
        log("── inspeção ──")
        val rep = try { pipeline.stage("inspecionar a malha") { Inspector.inspect(m) } } catch (e: CancellationException) { throw e } catch (e: Exception) {
            log("inspeção falhou: ${e.message}")
            return m
        }
        lastInspection = rep
        rep.lines().forEach { log("  $it") }
        if (!o.supervisor) return m
        val client = groq()
        val plan = try {
            if (client != null) AiTools.aiPlan(client, raw.mode, rep, request ?: modelLabel, Quality.evaluate(sc, spec).summary())
            else AiTools.rulePlan(raw.mode, rep, request ?: modelLabel)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AiTools.rulePlan(raw.mode, rep, request ?: modelLabel)
        }
        if (raw.mode == OpMode.AUTO) Settings.autoMode = plan.mode
        log("supervisor (${plan.mode.label.substringBefore(" (")}): " + (if (plan.steps.isEmpty()) "nada a fazer" else plan.steps.joinToString()) + " — ${plan.reason}")
        var cur = m
        for (st in plan.steps) {
            pipeline.checkCancel()
            try {
                when (st) {
                    "thicken" -> {
                        log("  engrossar: " + sc.apply(VolumeOpCall(VolumeOpCall.THICKEN, floatArrayOf(0.03f), null, "engrossar paredes finas")))
                        cur = sc.buildMesh(o)
                    }
                    "repair", "remove_small" -> {
                        val (r, t) = Inspector.repair(cur, st == "remove_small")
                        log("  reparo: $t")
                        cur = r
                    }
                    "optimize_low", "optimize_balanced", "optimize_extreme" -> {
                        val lv = when (st) { "optimize_low" -> OptLevel.LOW; "optimize_balanced" -> OptLevel.BALANCED; else -> OptLevel.EXTREME }
                        val (r, t) = Optimizer.optimize(cur, lv)
                        log("  otimizar (${lv.label}): $t")
                        cur = r
                    }
                    "print_check" -> {
                        val mm = PrintTools.mmPerUnit(cur, Settings.prefs(app).getFloat("stlHeight", 100f))
                        log("  impressão: " + PrintTools.overhangMap(cur, o.overhangDeg.toFloat(), mm).second)
                        log("  impressão: " + PrintTools.thicknessMap(cur, o.minWallMm, mm).second)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("  $st falhou (${e.message?.take(80)}); seguindo")
            }
        }
        if (cur !== m) lastInspection = Inspector.inspect(cur).also { log("  depois: nota ${it.score}/100") }
        return cur
    }

    // ───────────────────────── v9: ferramentas (Inspecionar, Otimizar, Impressão 3D, Modificar) ─────────────────────────

    private fun current(): MeshData? = mesh

    /** Inspeção completa do modelo atual (com espessura das paredes no modo impressão). */
    fun inspectNow(): Boolean {
        val m = current() ?: return false
        return launchJob("Inspecionando", intArrayOf(STAGE_REFINE)) {
            val o = Settings.options(app)
            val mm = PrintTools.mmPerUnit(m, Settings.prefs(app).getFloat("stlHeight", 100f))
            val rep = pipeline.stage("inspecionar") { Inspector.inspect(m, o.minWallMm / mm) }
            lastInspection = rep
            log("── inspeção ──")
            rep.lines().forEach { log("  $it") }
        }
    }

    /** Salva uma malha editada (reparo, otimização, peças para impressão) como item novo, com desfazer. */
    private fun finishMesh(newMesh: MeshData, label: String, before: Gallery.Entry?, newParts: List<PartMesh>? = null) {
        val o = Settings.options(app)
        val old = mesh
        val sc = scene
        var shown = newMesh
        if (o.textures && old != null && old.hasTexture) {
            val colorsAt: (FloatArray) -> FloatArray =
                if (sc != null && sc.neural.isNotEmpty() && sc.hasVolume) { p -> sc.colorsAt(p) } else NearestColor(baseMesh(old))::colors
            Texture.bake(newMesh, o.texSize, colorsAt, { log(it) }, { pipeline.checkCancel() })?.let { shown = it }
        }
        showMesh(shown, preview, newParts)
        val entry = try {
            pipeline.stage("salvar na galeria") { gallery.save(shown, preview, label, newParts) }
        } catch (e: Exception) {
            log("não salvou na galeria: ${e.message}")
            null
        }
        // a malha mudou sem o volume: Refinar depois transforma esta malha em volume
        scene = null
        projectEntry = null
        currentEntry = entry
        modelLabel = label
        synchronized(this) {
            if (before != null && entry != null) {
                undoStack.add(before)
                redoStack.clear()
            }
        }
        compareCache = null
    }

    private fun baseLabel() = (request ?: modelLabel.ifBlank { "modelo" }).replace(Regex(" \\((refinado|corrigido|reparado|otimizado[^)]*|para imprimir|editado)\\)"), "")

    fun repairNow(removeSmall: Boolean): Boolean {
        val m = current() ?: return false
        val before = currentEntry
        return launchJob("Reparando a malha", intArrayOf(STAGE_REFINE, STAGE_PARTS)) {
            editing(before) {
                val (r, t) = pipeline.stage("reparar") { Inspector.repair(m, removeSmall) }
                log("reparo: $t")
                val rep = Inspector.inspect(r)
                lastInspection = rep
                log("depois do reparo: nota ${rep.score}/100")
                finishMesh(r, "${baseLabel()} (reparado)", before)
            }
        }
    }

    fun optimizeNow(level: OptLevel): Boolean {
        val m = current() ?: return false
        val before = currentEntry
        return launchJob("Otimizando a malha", intArrayOf(STAGE_REFINE, STAGE_PARTS)) {
            editing(before) {
                val (r, t) = pipeline.stage("otimizar ${level.name}") { Optimizer.optimize(m, level) }
                log("otimizar (${level.label}): $t")
                finishMesh(r, "${baseLabel()} (otimizado ${level.name.lowercase()})", before)
                log("Comparar mostra o antes e o depois; Desfazer volta ao original.")
            }
        }
    }

    /** Mapas de impressão: "suspensos" ou "espessura". */
    fun printMap(kind: String): Boolean {
        val m = current() ?: return false
        return launchJob(if (kind == "espessura") "Medindo as paredes" else "Procurando áreas suspensas", intArrayOf(STAGE_REFINE)) {
            val o = Settings.options(app)
            val mm = PrintTools.mmPerUnit(m, Settings.prefs(app).getFloat("stlHeight", 100f))
            val (heat, text) = if (kind == "espessura") pipeline.stage("espessura") { PrintTools.thicknessMap(m, o.minWallMm, mm) }
            else pipeline.stage("suspensos") { PrintTools.overhangMap(m, o.overhangDeg.toFloat(), mm) }
            log(text)
            overlay = heat
            overlayText = text
            stateChanged()
        }
    }

    fun clearOverlay() {
        overlay = null
        overlayText = null
        stateChanged()
    }

    /** Divide o modelo em peças que cabem na mesa, com pinos de encaixe e folga. */
    fun splitForPrint(): Boolean {
        val m = current() ?: return false
        val before = currentEntry
        return launchJob("Dividindo para a impressora", intArrayOf(STAGE_REFINE, STAGE_PARTS)) {
            editing(before) {
                val o = Settings.options(app)
                val heightMm = Settings.prefs(app).getFloat("stlHeight", 100f)
                val mmPer = PrintTools.mmPerUnit(m, heightMm)
                val size = PrintTools.size(m)
                val sizeMm = FloatArray(3) { size[it] * mmPer }
                val grid = PrintTools.splitGrid(sizeMm, o)
                log(String.format(Locale.US, "medidas: %.0f x %.0f x %.0f mm (L x A x P); mesa %d x %d x %d mm",
                    sizeMm[0], sizeMm[1], sizeMm[2], o.bedX, o.bedY, o.bedZ))
                if (grid.all { it == 1 }) {
                    log("cabe inteiro na mesa: não precisa dividir (mude a altura em Escala para testar outro tamanho)")
                    return@editing
                }
                val sc = sceneForEdit(o, m)
                val (lo, hi) = PrintTools.bounds(sc.mesh ?: baseMesh(m))
                val piece = FloatArray(3) { size[it] / grid[it] }
                val pinR = min(4f / mmPer, 0.15f * piece.minOrNull()!!)
                val tol = o.toleranceMm / mmPer
                log(String.format(Locale.US, "dividindo em %d x %d x %d peças, pinos de %.1f mm com folga de %.2f mm",
                    grid[0], grid[1], grid[2], 2 * pinR * mmPer, o.toleranceMm))
                val out = ArrayList<PartMesh>()
                var n = 0
                for (ix in 0 until grid[0]) for (iy in 0 until grid[1]) for (iz in 0 until grid[2]) {
                    pipeline.checkCancel()
                    n++
                    val f = NativeMesh.pieceField(sc.field, sc.res, lo, hi, grid[0], grid[1], grid[2], ix, iy, iz, pinR, tol) ?: continue
                    val raw = NativeMesh.surfaceNets(f, sc.res, 0f) ?: continue
                    var pos = raw[0] as FloatArray
                    var nor = raw[1] as FloatArray
                    var idx = raw[2] as IntArray
                    if (idx.size < 30) continue
                    NativeMesh.cleanMesh(pos, nor, idx, false, 4, 0)?.let { c ->
                        if ((c[2] as IntArray).isNotEmpty()) { pos = c[0] as FloatArray; nor = c[1] as FloatArray; idx = c[2] as IntArray }
                    }
                    val col = if (sc.neural.isNotEmpty()) sc.colorsAt(pos) else NearestColor(baseMesh(m)).colors(pos)
                    val pm = MeshData(pos, nor, col, idx)
                    val (plo, phi) = PrintTools.bounds(pm)
                    val info = FloatArray(PartMesh.INFO)
                    info[PartMesh.KIND] = PartMesh.KIND_SEGMENT.toFloat()
                    info[PartMesh.FRACTION] = 1f / (grid[0] * grid[1] * grid[2])
                    for (d in 0 until 3) {
                        info[PartMesh.CENTER + d] = 0.5f * (plo[d] + phi[d])
                        info[PartMesh.MIN + d] = plo[d]
                        info[PartMesh.MAX + d] = phi[d]
                    }
                    out.add(PartMesh("Peça $n", pm, info))
                }
                if (out.size < 2) error("não consegui dividir o modelo")
                log("${out.size} peças prontas: veja na visão explodida e exporte em STL (Exportar > STL das peças)")
                finishMesh(sc.mesh ?: baseMesh(m), "${baseLabel()} (para imprimir)", before, out)
            }
        }
    }

    /** Editar conversando: a IA transforma o pedido em operações no volume. */
    fun editByChat(instruction: String): Boolean {
        val m = current() ?: return false
        val client = groq()
        if (client == null) {
            log("Editar conversando precisa da chave do Groq (Configurações).")
            return false
        }
        val before = currentEntry
        return launchJob("Editando: ${instruction.take(30)}", intArrayOf(STAGE_REFINE, STAGE_PARTS)) {
            editing(before) {
                val o = Settings.options(app)
                val t0 = System.nanoTime()
                val sc = sceneForEdit(o, m)
                if (sc.mesh == null) showMesh(sc.buildMesh(o), null)
                val boxes = Refiner(pipeline, { log(it) }, { }).partsText(sc)
                val renders = Quality.renders(sc.mesh ?: m)
                val j = pipeline.stage("IA de edição") {
                    client.chatJson(AiTools.EDIT_SYSTEM, AiTools.editUser(request ?: modelLabel, instruction, boxes), listOf(renders), 0.2)
                }
                log("IA: " + j.optString("understood", "(sem resumo)"))
                if (j.optBoolean("visual_only")) log("é uma mudança só de aparência (cor), não de forma: a geometria fica igual")
                if (!j.isNull("not_supported") && j.optString("not_supported").isNotBlank()) log("não dá para fazer: " + j.optString("not_supported"))
                val actions = VolumeOpCall.parseList(j.optJSONArray("actions")).take(8)
                if (actions.isEmpty()) {
                    log("nenhuma operação para aplicar; o modelo não mudou")
                    return@editing
                }
                for (a in actions) log("  → ${a.label}: " + sc.apply(a))
                showMesh(sc.buildMesh(o), null)
                finish(sc, "${baseLabel()} (editado)", t0, editOf = before)
            }
        }
    }

    /** Crítica com visão: a IA olha o modelo de 4 ângulos, compara com o pedido e aponta o que corrigir. */
    fun critique(): Boolean {
        val m = current() ?: return false
        val client = groq()
        if (client == null) {
            log("A crítica da IA precisa da chave do Groq (Configurações).")
            return false
        }
        return launchJob("Crítica da IA", intArrayOf(STAGE_REFINE)) {
            val images = ArrayList<Bitmap>()
            (scene?.reference?.preview ?: preview)?.let { images.add(it) }
            images.add(Quality.renders(baseMesh(m)))
            val metrics = org.json.JSONObject().put("inspection", org.json.JSONArray(Inspector.inspect(m).lines()))
            val j = pipeline.stage("IA olhando o modelo") {
                client.chatJson(AiPrompts.REVIEW_SYSTEM, AiPrompts.reviewUser(spec, metrics.toString(), request ?: modelLabel), images, 0.2)
            }
            val out = ArrayList<String>()
            out.add("Nota da IA: ${j.optInt("score", -1)}/10" + if (j.optBoolean("ok")) " (está bom)" else "")
            val issues = j.optJSONArray("issues")
            if (issues != null) for (i in 0 until issues.length()) out.add("• " + issues.optString(i))
            val acts = VolumeOpCall.parseList(j.optJSONArray("actions"))
            if (acts.isNotEmpty()) out.add("Correções sugeridas: " + acts.joinToString { it.label } + " (toque em Corrigir para aplicar)")
            lastCritique = out
            log("── crítica da IA ──")
            out.forEach { log("  $it") }
        }
    }

    fun releaseIfIdle() {
        if (!busy) Thread { pipeline.releaseEncoders() }.start()
    }
}

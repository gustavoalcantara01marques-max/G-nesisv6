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
    /** v8.1: onde o 3D foi gerado na última tarefa ("nuvem" ou "celular: motivo"). */
    @Volatile var via = ""
        private set
    @Volatile var activityVisible = false
    @Volatile var lastOutcome: String? = null
        private set

    @Volatile var mesh: MeshData? = null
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
        checkLastSession()
        freeLocalSf3d()
    }

    /** v10: o 3D é só na nuvem; apaga os pesos do SF3D que as versões antigas baixaram (até alguns GB). */
    private fun freeLocalSf3d() {
        Thread({
            try {
                val dirs = listOf(java.io.File(app.filesDir, "sf3d"))
                val files = app.filesDir.listFiles { f -> f.name.startsWith("sf3d_") }.orEmpty().toList()
                var bytes = 0L
                for (d in dirs) if (d.exists()) { bytes += d.walkTopDown().filter { it.isFile }.sumOf { it.length() }; d.deleteRecursively() }
                for (f in files) { bytes += f.length(); f.delete() }
                if (bytes > 0) log(String.format(Locale.US, "v10: %.0f MB dos modelos SF3D locais apagados (o 3D agora é na nuvem)", bytes / 1e6))
            } catch (_: Exception) {
            }
        }, "genesis-limpeza").start()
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
        via = ""
        ckpt = false
        pipeline.resetCancel()
        setProgress(0f)
        stateChanged()
        Guard.beginJob(app, p.name)
        var outcome: String
        try {
            p.job()
            outcome = if (via.isNotEmpty()) "pronto ($via)" else "pronto"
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
            val (sc, rep) = candidateFromImage(src, o, 0f, 0.8f, null)
            val finalScene = postProcess(sc, rep, o, null, null, null, 0.8f)
            autoRefine(finalScene, o)
            finish(finalScene, label, t0, newModel = true)
        }

    /**
     * v10: holograma, wireframe ou raio-X. A IA de visão (Groq) descreve o objeto sólido, o SDXS
     * desenha esse objeto opaco e o SF3D na nuvem faz o 3D.
     */
    fun generateFromHologram(src: Bitmap, label: String = "holograma"): Boolean =
        launchJob("Recriando o holograma com IA", intArrayOf(STAGE_PROMPT, STAGE_IMAGE, STAGE_3D, STAGE_PARTS), "texto", true) {
            val o = Settings.options(app)
            val client = groq() ?: error("recriar um holograma precisa da chave do Groq (menu Nuvem > IA do Groq)")
            val t0 = System.nanoTime()
            spec = null
            input = src
            preview = src
            stateChanged()
            setStage(STAGE_PROMPT)
            log("── holograma: a IA está olhando o objeto ──")
            val j = client.chatJson(Hologram.SYSTEM, Hologram.user(label), listOf(src), 0.3)
            val prompt = j.optString("prompt", "").trim()
            if (prompt.isBlank()) error("a IA não conseguiu descrever o objeto do holograma")
            val obj = j.optString("object", "").trim().ifBlank { "objeto do holograma" }
            request = obj
            log("IA: o holograma mostra \"$obj\"")
            log("prompt da imagem sólida: $prompt")
            setStage(STAGE_IMAGE)
            textToImage.ensureModels { setProgress(0.05f * it) }
            val img = textToImage.generate(prompt, System.nanoTime() % 1_000_000, true) { setProgress(0.05f + 0.2f * it) }
            input = img
            preview = img
            stateChanged()
            val (sc, rep) = candidateFromImage(img, o, 0.25f, 0.85f, null)
            val fin = postProcess(sc, rep, o, null, obj, null, 0.85f)
            autoRefine(fin, o)
            finish(fin, "$obj (do holograma)", t0, newModel = true)
        }

    fun generateFromText(fieldText: String, byParts: Boolean): Boolean {
        val specAtCall = spec
        return launchJob("Gerando 3D do texto", intArrayOf(STAGE_PROMPT, STAGE_IMAGE, STAGE_3D, STAGE_REFINE, STAGE_PARTS),
            "texto", true) { textJob(fieldText, byParts, specAtCall) }
    }

    private fun textJob(fieldText: String, byPartsAsked: Boolean, specAtCall: DesignSpec?) {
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
                autoRefine(fin, o)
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
            val cand = candidateFromText(imagePrompt, addSuffix, o, a, b, usedSpec)
            if (best == null || cand.second.score > best.second.score) best = cand
        }
        val (sc, rep) = best!!
        if (n > 1) log("melhor candidato: qualidade ${rep.score}/100")
        val regen: (String) -> Pair<Scene, QualityReport> = { p -> candidateFromText(p, false, o, 0.85f, 0.95f, usedSpec) }
        val fin = postProcess(sc, rep, o, usedSpec, label, regen, 0.85f)
        autoRefine(fin, o)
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
                                  s: DesignSpec?): Pair<Scene, QualityReport> {
        val seed = System.nanoTime() % 1_000_000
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
        val cfg = CloudSettings.load(app)
        log("── 3D na nuvem: SF3D no Hugging Face ──")
        val prep = pipeline.stage("preparar a imagem") { ImagePrep.prepare(src, cfg) { pipeline.foregroundMask(it) } }
        prep.notes.forEach { log("imagem: $it") }
        val ratios = when (cfg.tries) {
            1 -> listOf(cfg.fgRatio)
            2 -> listOf(cfg.fgRatio, cfg.fgRatio - 0.1f)
            else -> listOf(cfg.fgRatio, cfg.fgRatio - 0.1f, cfg.fgRatio + 0.07f)
        }.map { it.coerceIn(0.5f, 1f) }.distinct()
        var best: Pair<Scene, QualityReport>? = null
        for ((i, fg) in ratios.withIndex()) {
            if (ratios.size > 1) log(String.format(Locale.US, "── tentativa %d de %d (proporção %.2f) ──", i + 1, ratios.size, fg))
            val a = p0 + (p1 - p0) * i / ratios.size
            val b = p0 + (p1 - p0) * (i + 1) / ratios.size
            val sc = try {
                cloudScene(prep.bitmap, src, o, cfg, fg, a, b)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (best != null) {
                    log("tentativa ${i + 1} falhou (${e.message}); fico com a anterior")
                    continue
                }
                throw IllegalStateException("nuvem: ${e.message}. Confira a internet ou tente de novo daqui a pouco.", e)
            }
            val rep = Quality.evaluate(sc, s)
            log(rep.summary())
            if (best == null || rep.score > best.second.score) best = Pair(sc, rep)
        }
        val r = best ?: error("a nuvem não devolveu nenhum modelo")
        if (ratios.size > 1) log("melhor tentativa: qualidade ${r.second.score}/100")
        via = "na nuvem"
        r.first.cloudMesh?.let { showMesh(it, src) } ?: showMesh(r.first.mesh ?: error("sem malha"), src)
        setProgress(p1)
        return r
    }

    /** Baixa o modelo da nuvem e lê o GLB (com a suavização escolhida). */
    private fun fetchCloudMesh(img: Bitmap, cfg: CloudSettings, fg: Float, p0: Float, p1: Float): MeshData {
        val client = CloudSf3d(cfg, { log(it) }, { setProgress(p0 + (p1 - p0) * it) }, { pipeline.isCancelled })
        val glb = client.generate(img, fg)
        val loaded = pipeline.stage("ler o GLB da nuvem") { GlbReader.read(glb, 2048) }
        loaded.notes.forEach { log("nuvem: $it") }
        var m = loaded.mesh
        if (cfg.smooth > 0) {
            m = pipeline.stage("suavizar a malha da nuvem (${MeshSmooth.LABELS[cfg.smooth].lowercase(Locale.ROOT)}, preserva quinas)") {
                MeshSmooth.mesh(m, cfg.smooth)
            }
        }
        log("modelo da nuvem: ${m.vertexCount} vértices, ${m.triangleCount} triângulos" +
            if (m.hasTexture) ", textura ${m.texSize} px" else ", sem textura")
        return m
    }

    /**
     * O SF3D roda no Space oficial (GPU na nuvem); o GLB com textura vira o volume da cena
     * (para Refinar, Corrigir, peças e projeto) e é mostrado como está enquanto não for editado.
     */
    private fun cloudScene(img: Bitmap, shownImage: Bitmap, o: GenOptions, cfg: CloudSettings, fg: Float, p0: Float, p1: Float): Scene {
        val m = fetchCloudMesh(img, cfg, fg, p0, p0 + 0.6f * (p1 - p0))
        showMesh(m, shownImage)
        val sc = Scene(pipeline) { log(it) }
        sc.sourceMesh = m
        sc.build(o.res, p0 + 0.6f * (p1 - p0), p0 + 0.8f * (p1 - p0))
        if (o.autoRepair) repair(sc)
        if (cfg.keepOriginal) {
            sc.cloudMesh = m
            sc.cloudOps = sc.history.size
        }
        sc.buildMesh(o)
        return sc
    }

    /**
     * Refino automático. O modelo da nuvem já sai em qualidade máxima: refinar refaz a malha pelo
     * volume (voxels) e perde a malha e a textura originais do SF3D, então ali ele fica só no botão Refinar.
     */
    private fun autoRefine(sc: Scene, o: GenOptions) {
        if (sc.cloudMesh != null) {
            log("modelo da nuvem: refino automático pulado para manter a malha e a textura originais do SF3D")
            return
        }
        runRefine(sc, o, o.refineGeometry, o.refineDetail, o.detailRaiseRes)
    }

    /** Mesh Repair: correções geométricas seguras, sempre aplicadas. */
    private fun repair(sc: Scene) {
        log("reparo: " + sc.apply(VolumeOpCall(VolumeOpCall.REMOVE_SMALL, floatArrayOf(0.01f), null, "remover pedaços soltos")))
        log("reparo: " + sc.apply(VolumeOpCall(VolumeOpCall.FILL_VOIDS, floatArrayOf(), null, "preencher bolhas internas")))
    }

    private fun buildByParts(s: DesignSpec, parts: List<PartSpec>, o: GenOptions): Scene {
        val sc = Scene(pipeline) { log(it) }
        val neuralParts = parts.filter { it.neural }.take(4)
        log("── geração por partes: ${parts.size} peças (${neuralParts.size} pelo SF3D na nuvem) ──")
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
            val cfg = CloudSettings.load(app)
            val prep = ImagePrep.prepare(img, cfg) { pipeline.foregroundMask(it) }
            val m = try {
                fetchCloudMesh(prep.bitmap, cfg, cfg.fgRatio, a + 0.25f * (b - a), b)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw IllegalStateException("nuvem (peça ${p.name}): ${e.message}", e)
            }
            sc.neural.add(NeuralPart(null, plannedName(s, p.name), true, p.center, p.size, p.rotation, p.subtract, mesh = m))
        }
        sc.primitives.addAll(parts.filter { !it.neural }.map { p ->
            PartSpec(plannedName(s, p.name), p.neural, p.prompt, p.shape, p.center, p.size, p.rotation, p.color, p.subtract)
        })
        sc.build(o.res, 0.75f, 0.82f)
        if (o.autoRepair) repair(sc)
        showMesh(sc.buildMesh(o), preview)
        via = "na nuvem"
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
                val tp = first?.triplane
                if (tp != null && p.mask != null && p.maskSize > 0 && prev != null) {
                    sc.reference = Reconstruction(tp, prev, p.mask, p.maskSize)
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
        if (start.cloudMesh != null && forceRounds == 0) {
            log("modelo da nuvem: refinamento automático pulado para manter a textura original (Refinar e Corrigir continuam disponíveis)")
            return sc
        }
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
            pipeline.stage("separar peças (C++)") { Parts.fromScene(sc, m, { log(it) }, PartOptions.load(app)) }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("não separou as peças: ${t.message}")
            emptyList()
        }
        nameWithAi(ps, sc.reference?.preview ?: preview)
        var shown = m
        val o = Settings.options(app)
        val fromCloud = sc.cloudOriginal
        if (fromCloud != null) {
            shown = fromCloud
            log("mostrando a malha original da nuvem" + if (fromCloud.hasTexture) " com a textura do SF3D" else "")
        }
        // v10: modelo da nuvem editado (Refinar, Corrigir, peças): a textura é refeita a partir da original
        val keepTexture = fromCloud == null && sc.texturedSource
        if (o.textures || keepTexture) {
            setProgress(0.98f)
            log(if (keepTexture) "── textura: transferindo a textura original para a malha editada ──" else "── textura ──")
            try {
                val size = if (keepTexture) min(2048, max(o.texSize, sc.sourceTexSize)) else o.texSize
                if (fromCloud == null) Texture.bake(m, size, { sc.colorsAt(it) }, { log(it) }, { pipeline.checkCancel() })?.let { shown = it }
                if (ps.size >= 2) ps = texturedParts(ps, o) { sc.colorsAt(it) }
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
    fun separateParts(force: Boolean = false): Boolean {
        val m = mesh ?: return false
        synchronized(this) {
            if (busy || separating || (parts != null && !force)) return false
            separating = true
        }
        if (force) parts = null
        stateChanged()
        Thread({
            try {
                log("── separando as peças ──")
                val sc = scene
                val po = PartOptions.load(app)
                val useScene = sc != null && sc.hasVolume && (sc.mesh === m || sc.cloudOriginal === m)
                var ps = if (useScene) Parts.fromScene(sc!!, sc.mesh ?: m, { log(it) }, po) else Parts.fromMesh(m, { log(it) }, po)
                nameWithAi(ps, preview)
                val o = Settings.options(app)
                if (m.hasTexture && ps.size >= 2) {
                    // modelo com textura: as peças ganham textura também (da textura original)
                    ps = texturedParts(ps, o, partColors(m))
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

    /** Cor das peças: a da cena (volume) ou a da superfície do modelo mostrado (textura). */
    private fun partColors(m: MeshData): (FloatArray) -> FloatArray {
        val sc = scene
        return if (sc != null && sc.hasVolume && (sc.mesh === m || sc.cloudOriginal === m)) { pts -> sc.colorsAt(pts) }
        else { pts -> SurfaceColor.colors(m, pts) }
    }

    /** v10: junta duas peças da visão explodida. */
    fun mergeParts(a: Int, b: Int): Boolean {
        val ps = parts ?: return false
        if (busy || separating || a !in ps.indices || b !in ps.indices || a == b) return false
        val names = "${ps[a].name} + ${ps[b].name}"
        parts = PartEdit.merge(ps, a, b)
        log("peças: juntei $names")
        savePartsNow()
        stateChanged()
        return true
    }

    /** v10: divide uma peça em duas (em segundo plano). */
    fun splitPart(i: Int): Boolean {
        val m = mesh ?: return false
        val ps = parts ?: return false
        synchronized(this) {
            if (busy || separating || i !in ps.indices) return false
            separating = true
        }
        stateChanged()
        Thread({
            try {
                val colors = partColors(m)
                var out = PartEdit.split(ps, i, m, colors) { log(it) }
                if (out != null) {
                    val o = Settings.options(app)
                    if (m.hasTexture) out = out.map { p ->
                        if (p.mesh.hasTexture) p else texturedParts(listOf(p), o, colors).first()
                    }
                    log("peças: dividi ${ps[i].name} em duas")
                    if (mesh === m && parts === ps) {
                        parts = out
                        savePartsNow()
                    }
                }
            } catch (t: Throwable) {
                log("ERRO ao dividir a peça: ${t.message}")
            }
            separating = false
            stateChanged()
            startNext()
        }, "genesis-dividir").start()
        return true
    }

    private fun savePartsNow() {
        val ps = parts ?: return
        currentEntry?.let { e -> if (ps.isNotEmpty()) try { gallery.saveParts(e, ps) } catch (_: Exception) {} }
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
            val o = Settings.options(app)
            val t0 = System.nanoTime()
            spec = c.spec
            request = c.request
            log("── retomando \"${c.label}\" a partir de: ${c.stageText} ──")
            // v10: o 3D é na nuvem: retoma a partir da imagem salva
            val img = c.image ?: c.preview ?: error("não há nada salvo para retomar")
            input = img
            preview = img
            stateChanged()
            val sc = candidateFromImage(img, o, 0.05f, 0.8f, c.spec).first
            val rep = Quality.evaluate(sc, spec)
            log(rep.summary())
            val fin = postProcess(sc, rep, o, spec, c.request ?: c.label, null, 0.85f)
            autoRefine(fin, o)
            finish(fin, c.label, t0, newModel = true)
        }
    }

    fun releaseIfIdle() {
        if (!busy) Thread { pipeline.releaseEncoders() }.start()
    }
}

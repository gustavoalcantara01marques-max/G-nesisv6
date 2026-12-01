package com.prompt3d.app

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.max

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

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        pipeline = Pipeline(app) { log(it) }
        textToImage = TextToImage(app, pipeline) { log(it) }
        gallery = Gallery(app)
        pipeline.progressCb = { setProgress(it) }
    }

    fun addListener(l: Listener) = listeners.add(l)
    fun removeListener(l: Listener) = listeners.remove(l)

    fun logSnapshot(): List<String> = synchronized(logLines) { logLines.toList() }

    fun log(msg: String) {
        synchronized(logLines) {
            logLines.addLast(msg)
            while (logLines.size > 400) logLines.removeFirst()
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

    fun showMesh(m: MeshData, prev: Bitmap?, newParts: List<PartMesh>? = null) {
        mesh = m
        parts = newParts
        if (prev != null) preview = prev
        stateChanged()
    }

    private fun setStage(s: Int) {
        stage = s
    }

    /** Roda um trabalho pesado numa linha de execução própria, com o serviço em primeiro plano. */
    private fun launchJob(name: String, plan: IntArray, job: () -> Unit): Boolean {
        synchronized(this) {
            if (busy || separating) return false
            busy = true
        }
        title = name
        stages = plan
        stage = plan.firstOrNull() ?: STAGE_3D
        jobStart = System.currentTimeMillis()
        lastOutcome = null
        pipeline.resetCancel()
        setProgress(0f)
        stateChanged()
        try {
            app.startForegroundService(Intent(app, GenerationService::class.java))
        } catch (e: Exception) {
            log("aviso: sem serviço em segundo plano (${e.message})")
        }
        Thread({
            var outcome: String
            try {
                job()
                outcome = "pronto"
            } catch (c: CancellationException) {
                log("cancelado.")
                outcome = "cancelado"
                setProgress(0f)
            } catch (t: Throwable) {
                log("ERRO: ${t.javaClass.simpleName}: ${t.message}")
                outcome = "erro: ${t.message?.take(80)}"
            }
            lastOutcome = outcome
            busy = false
            stateChanged()
        }, "genesis-job").start()
        return true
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
            log("Edite o prompt se quiser e toque em Texto → 3D.")
            setProgress(1f)
        }
    }

    // ───────────────────────── geração ─────────────────────────

    fun generateFromImage(src: Bitmap, label: String = "imagem"): Boolean =
        launchJob(if (label == "escaneamento") "Escaneando em 3D" else "Gerando 3D da imagem",
            intArrayOf(STAGE_3D, STAGE_REFINE, STAGE_PARTS)) {
            val o = Settings.options(app)
            spec = null
            request = null
            input = src
            log("── $label → 3D: SF3D, ${o.res}³ ──")
            val t0 = System.nanoTime()
            val (sc, rep) = candidateFromImage(src, o, 0f, 0.8f, null)
            val finalScene = postProcess(sc, rep, o, null, null, null, 0.8f)
            finish(finalScene, label, t0)
        }

    fun generateFromText(fieldText: String, byParts: Boolean): Boolean = launchJob("Gerando 3D do texto",
        intArrayOf(STAGE_PROMPT, STAGE_IMAGE, STAGE_3D, STAGE_REFINE, STAGE_PARTS)) {
        val o = Settings.options(app)
        val t0 = System.nanoTime()
        // O texto do campo é o prompt que a IA gerou (talvez editado)? Senão, é um pedido novo.
        var s = spec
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
        if (byParts) {
            val parts = usedSpec?.parts.orEmpty()
            if (parts.isEmpty()) {
                log("A geração por partes precisa do plano da IA (chave do Groq). Gerando o objeto inteiro.")
            } else {
                val sc = buildByParts(usedSpec!!, parts, o)
                val rep = Quality.evaluate(sc, usedSpec)
                log(rep.summary())
                finish(postProcess(sc, rep, o, usedSpec, label, null, 0.85f), label, t0)
                return@launchJob
            }
        }

        val n = o.candidates.coerceIn(1, 3)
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
        finish(postProcess(sc, rep, o, usedSpec, label, regen, 0.85f), label, t0)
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
        stateChanged()
        return candidateFromImage(img, o, p0 + 0.25f * (p1 - p0), p1, s)
    }

    private fun candidateFromImage(src: Bitmap, o: GenOptions, p0: Float, p1: Float, s: DesignSpec?): Pair<Scene, QualityReport> {
        setStage(STAGE_3D)
        val rec = pipeline.reconstruct(src, o, p0, p0 + 0.7f * (p1 - p0))
        val sc = Scene(pipeline) { log(it) }
        sc.neural.add(NeuralPart(rec.triplane, "objeto"))
        sc.reference = rec
        sc.build(o.res, p0 + 0.7f * (p1 - p0), p0 + 0.9f * (p1 - p0))
        if (o.autoRepair) repair(sc)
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
            sc.neural.add(NeuralPart(rec.triplane, p.name, true, p.center, p.size, p.rotation, p.subtract))
        }
        sc.primitives.addAll(parts.filter { !it.neural })
        sc.build(o.res, 0.75f, 0.82f)
        if (o.autoRepair) repair(sc)
        showMesh(sc.buildMesh(o), preview)
        return sc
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

    private fun finish(sc: Scene, label: String, t0: Long) {
        val m = sc.mesh ?: error("sem malha")
        scene = sc
        modelLabel = label
        setStage(STAGE_PARTS)
        setProgress(0.97f)
        log("── separando as peças (visão explodida) ──")
        val ps = try {
            pipeline.stage("separar peças (C++)") { Parts.fromScene(sc, m) { log(it) } }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            log("não separou as peças: ${t.message}")
            emptyList()
        }
        nameWithAi(ps, sc.reference?.preview ?: preview)
        showMesh(m, sc.reference?.preview ?: preview, ps)
        setProgress(1f)
        log("malha final: ${m.vertexCount} vértices, ${m.triangleCount} triângulos")
        log(String.format(Locale.US, "TOTAL %.1f s", (System.nanoTime() - t0) / 1e9))
        currentEntry = try {
            gallery.save(m, preview, label, ps)
        } catch (e: Exception) {
            log("não salvou na galeria: ${e.message}")
            null
        }
        if (!Settings.options(app).keepLoaded) pipeline.releaseEncoders()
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
                val ps = if (sc != null && sc.hasVolume && sc.mesh === m) Parts.fromScene(sc, m) { log(it) }
                else Parts.fromMesh(m) { log(it) }
                nameWithAi(ps, preview)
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
        }, "genesis-pecas").start()
        return true
    }

    // ───────────────────────── ações sobre o modelo atual ─────────────────────────

    /** "Corrigir (IA)": inspeciona o modelo atual e aplica correções. */
    fun aiFix(): Boolean {
        val sc = scene
        if (sc == null || !sc.hasVolume) {
            log("Corrigir funciona com o modelo gerado nesta sessão (os da galeria guardam só a malha).")
            return false
        }
        return launchJob("Corrigindo com IA", intArrayOf(STAGE_REFINE, STAGE_PARTS)) {
            val o = Settings.options(app)
            val t0 = System.nanoTime()
            if (groq() == null) log("sem chave do Groq: usando só o controle de qualidade local")
            val rep = Quality.evaluate(sc, spec)
            log(rep.summary())
            finish(postProcess(sc, rep, o, spec, request, null, 0f, forceRounds = max(1, o.smartRounds)), request ?: "corrigido", t0)
        }
    }

    /** "Refinar malha": refaz o volume em resolução maior (sem rodar o encoder de novo) e suaviza mais. */
    fun refineMesh(): Boolean {
        val sc = scene
        if (sc == null || !sc.hasVolume) {
            log("Refinar funciona com o modelo gerado nesta sessão.")
            return false
        }
        return launchJob("Refinando a malha", intArrayOf(STAGE_3D, STAGE_PARTS)) {
            val o = Settings.options(app)
            val t0 = System.nanoTime()
            val next = Settings.RESOLUTIONS.firstOrNull { it > sc.res } ?: sc.res
            if (next == sc.res) log("já está na resolução máxima (${sc.res}³); só suavizando")
            log("── refinando: ${sc.res}³ → ${next}³ ──")
            setStage(STAGE_3D)
            sc.build(next, 0.05f, 0.8f)
            showMesh(sc.buildMesh(o.copy(smooth = 14)), null)
            log(Quality.evaluate(sc, spec).summary())
            finish(sc, (request ?: "modelo") + " (refinado)", t0)
        }
    }

    fun benchmark(): Boolean = launchJob("Testando precisões", intArrayOf(STAGE_3D)) {
        log("── testando as precisões do SF3D neste aparelho (baixa cada uma) ──")
        pipeline.benchmark(Settings.options(app))
    }

    fun openFromGallery(e: Gallery.Entry) {
        if (busy) {
            log("Espere a tarefa atual terminar para abrir outro modelo.")
            return
        }
        val l = gallery.load(e)
        scene = null
        currentEntry = e
        modelLabel = e.label
        request = e.label.takeIf { it.isNotBlank() && it != "imagem" && it != "escaneamento" }
        showMesh(l.mesh, l.preview, l.parts)
        log("aberto da galeria: ${e.title}" + if (l.parts != null) " (${l.parts.size} peças)" else "")
    }

    fun releaseIfIdle() {
        if (!busy) Thread { pipeline.releaseEncoders() }.start()
    }
}

package com.prompt3d.app

import android.content.Context
import android.content.SharedPreferences

/** Precisão do encoder do SF3D. AUTO escolhe a mais rápida já medida no aparelho. */
enum class Precision(val key: String, val label: String) {
    AUTO("auto", "Automático (mede no seu aparelho)"),
    FP32("fp32", "FP32 (máxima qualidade, maior)"),
    FP16("fp16", "FP16 (metade do tamanho)"),
    INT8("int8", "INT8 (rápido em ARM)"),
    INT4("int4", "INT4 (o menor)"),
}

/** Onde o encoder roda. NNAPI usa a APU/GPU da MediaTek com contas em FP16. */
enum class Processor(val label: String) {
    CPU("CPU (ONNX Runtime, o mais estável)"),
    NNAPI("APU/GPU via NNAPI (FP32/FP16; com proteção e conferência)"),
    AUTO("Automático: testa a APU uma vez e usa o mais rápido"),
}

data class GenOptions(
    val precision: Precision = Precision.AUTO,
    val processor: Processor = Processor.CPU,
    val res: Int = 128,
    val removeBg: Boolean = true,
    val keepLoaded: Boolean = false,
    val keepLargest: Boolean = true,
    val smooth: Int = 8,
    val simplify: Boolean = false,
    val translate: Boolean = true,
    val autoRepair: Boolean = true,
    val autoQc: Boolean = true,
    val smartRounds: Int = 2,
    val candidates: Int = 1,
    /** Núcleos para a IA: 2, 4, 6 ou 8 (escolha manual). */
    val threads: Int = 4,
    /** Reduz para 2 núcleos ou pausa quando o celular esquenta. */
    val thermalLimit: Boolean = true,
    val textures: Boolean = false,
    val texSize: Int = 1024,
    /** IA planejadora: decide o motor (inteiro ou por partes) e as peças antes de gerar. */
    val planner: Boolean = true,
    /** Roda o Refinar (geometria + detalhamento) sozinho no fim de cada geração. */
    val autoRefine: Boolean = false,
    val refineGeometry: Boolean = true,
    val refineDetail: Boolean = true,
    /** 0 pouco, 1 médio, 2 muito */
    val detailDensity: Int = 1,
    /** Sobe para 192³ antes de detalhar (detalhes pequenos somem em 128³). */
    val detailRaiseRes: Boolean = true,
    val photoCheck: Boolean = true,
    /** v8: pesos lidos direto do arquivo (mmap): menos RAM e menos risco de o Android fechar o app. */
    val mmap: Boolean = true,
    /** v8: guarda o triplano no projeto (~35 MB): reabrir e refinar com as cores e a forma exatas da rede. */
    val saveTriplane: Boolean = true,
    /** v9: grade adaptativa (a rede só calcula perto da superfície; ~5x menos pontos). */
    val adaptiveGrid: Boolean = true,
    /** v9: prévia rápida durante a geração. */
    val quickPreview: Boolean = true,
    /** v9: textura projetada da imagem de referência (frente mais nítida). */
    val projectTexture: Boolean = true,
    /** v9: cache das imagens geradas por texto (mesmo pedido = mesma imagem, sem gerar de novo). */
    val imageCache: Boolean = true,
    /** v9: modo de operação (qualidade, desempenho, impressão 3D, ou automático pelo supervisor). */
    val mode: OpMode = OpMode.QUALITY,
    /** v9: supervisor (IA decide as etapas depois da geração). */
    val supervisor: Boolean = true,
    /** v9: analisador da imagem com IA antes de gerar. */
    val visionAnalyzer: Boolean = true,
    /** v9: impressão 3D: mesa (mm) e folga dos encaixes (mm). */
    val bedX: Int = 220,
    val bedY: Int = 220,
    val bedZ: Int = 250,
    val toleranceMm: Float = 0.2f,
    val overhangDeg: Int = 45,
    val minWallMm: Float = 1.2f,
)

/** v9: modos de operação. */
enum class OpMode(val label: String) {
    QUALITY("Qualidade (detalhes, inspeção completa)"),
    PERFORMANCE("Desempenho (rápido, menos memória)"),
    MANUFACTURING("Impressão 3D (integridade e medidas)"),
    AUTO("Automático (o supervisor escolhe)"),
}

data class GroqSettings(val key: String, val textModel: String, val visionModel: String) {
    val enabled get() = key.isNotBlank()
}

object Settings {
    val RESOLUTIONS = listOf(96, 128, 160, 192, 256)
    val THREAD_CHOICES = listOf(2, 4, 6, 8)
    val TEX_SIZES = listOf(512, 1024, 2048)

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("genesis", Context.MODE_PRIVATE)

    /** v9: modo escolhido pelo supervisor no modo Automático (vale para a tarefa atual). */
    @Volatile var autoMode: OpMode = OpMode.QUALITY

    /** Opções em vigor: as salvas, ajustadas pelo modo de operação. */
    fun options(ctx: Context): GenOptions = effective(rawOptions(ctx))

    /**
     * v9: modos. Desempenho: mais leve e rápido; Impressão 3D: sem textura (STL não usa), reparo
     * sempre e malha mais lisa; Qualidade: como você configurou.
     */
    fun effective(o: GenOptions): GenOptions {
        val m = if (o.mode == OpMode.AUTO) autoMode else o.mode
        return when (m) {
            OpMode.PERFORMANCE -> o.copy(res = minOf(o.res, 128), texSize = minOf(o.texSize, 512), candidates = 1,
                smartRounds = minOf(o.smartRounds, 1), autoRefine = false, detailRaiseRes = false)
            OpMode.MANUFACTURING -> o.copy(textures = false, autoRepair = true, keepLargest = true, smooth = maxOf(o.smooth, 10))
            else -> o
        }
    }

    /** Opções como salvas (tela de Configurações). */
    fun rawOptions(ctx: Context): GenOptions {
        val p = prefs(ctx)
        return GenOptions(
            precision = Precision.values().firstOrNull { it.key == p.getString("precision", "auto") } ?: Precision.AUTO,
            processor = Processor.values().firstOrNull { it.name == p.getString("processor", null) }
                ?: if (p.getBoolean("nnapi", false)) Processor.NNAPI else Processor.CPU,
            res = p.getInt("res", 128),
            removeBg = p.getBoolean("removeBg", true),
            keepLoaded = p.getBoolean("keepLoaded", false),
            keepLargest = p.getBoolean("keepLargest", true),
            smooth = if (p.getBoolean("smooth", true)) 8 else 0,
            simplify = p.getBoolean("simplify", false),
            translate = p.getBoolean("translate", true),
            autoRepair = p.getBoolean("autoRepair", true),
            autoQc = p.getBoolean("autoQc", true),
            smartRounds = p.getInt("smartRounds", 2),
            candidates = p.getInt("candidates", 1),
            threads = p.getInt("threads", 4).let { if (it in THREAD_CHOICES) it else 4 },
            thermalLimit = p.getBoolean("thermalLimit", true),
            textures = p.getBoolean("textures", false),
            texSize = p.getInt("texSize", 1024).let { if (it in TEX_SIZES) it else 1024 },
            planner = p.getBoolean("planner", true),
            autoRefine = p.getBoolean("autoRefine", false),
            refineGeometry = p.getBoolean("refineGeometry", true),
            refineDetail = p.getBoolean("refineDetail", true),
            detailDensity = p.getInt("detailDensity", 1).coerceIn(0, 2),
            detailRaiseRes = p.getBoolean("detailRaiseRes", true),
            photoCheck = p.getBoolean("photoCheck", true),
            mmap = p.getBoolean("mmap", true),
            saveTriplane = p.getBoolean("saveTriplane", true),
            adaptiveGrid = p.getBoolean("adaptiveGrid", true),
            quickPreview = p.getBoolean("quickPreview", true),
            projectTexture = p.getBoolean("projectTexture", true),
            imageCache = p.getBoolean("imageCache", true),
            mode = OpMode.values().firstOrNull { it.name == p.getString("mode", null) } ?: OpMode.QUALITY,
            supervisor = p.getBoolean("supervisor", true),
            visionAnalyzer = p.getBoolean("visionAnalyzer", true),
            bedX = p.getInt("bedX", 220),
            bedY = p.getInt("bedY", 220),
            bedZ = p.getInt("bedZ", 250),
            toleranceMm = p.getFloat("toleranceMm", 0.2f),
            overhangDeg = p.getInt("overhangDeg", 45),
            minWallMm = p.getFloat("minWallMm", 1.2f),
        )
    }

    fun save(ctx: Context, o: GenOptions) {
        prefs(ctx).edit()
            .putString("precision", o.precision.key)
            .putBoolean("nnapi", o.processor == Processor.NNAPI)
            .putString("processor", o.processor.name)
            .putInt("res", o.res)
            .putBoolean("removeBg", o.removeBg)
            .putBoolean("keepLoaded", o.keepLoaded)
            .putBoolean("keepLargest", o.keepLargest)
            .putBoolean("smooth", o.smooth > 0)
            .putBoolean("simplify", o.simplify)
            .putBoolean("translate", o.translate)
            .putBoolean("autoRepair", o.autoRepair)
            .putBoolean("autoQc", o.autoQc)
            .putInt("smartRounds", o.smartRounds)
            .putInt("candidates", o.candidates)
            .putInt("threads", o.threads)
            .putBoolean("thermalLimit", o.thermalLimit)
            .putBoolean("textures", o.textures)
            .putInt("texSize", o.texSize)
            .putBoolean("planner", o.planner)
            .putBoolean("autoRefine", o.autoRefine)
            .putBoolean("refineGeometry", o.refineGeometry)
            .putBoolean("refineDetail", o.refineDetail)
            .putInt("detailDensity", o.detailDensity)
            .putBoolean("detailRaiseRes", o.detailRaiseRes)
            .putBoolean("photoCheck", o.photoCheck)
            .putBoolean("mmap", o.mmap)
            .putBoolean("saveTriplane", o.saveTriplane)
            .putBoolean("adaptiveGrid", o.adaptiveGrid)
            .putBoolean("quickPreview", o.quickPreview)
            .putBoolean("projectTexture", o.projectTexture)
            .putBoolean("imageCache", o.imageCache)
            .putString("mode", o.mode.name)
            .putBoolean("supervisor", o.supervisor)
            .putBoolean("visionAnalyzer", o.visionAnalyzer)
            .putInt("bedX", o.bedX).putInt("bedY", o.bedY).putInt("bedZ", o.bedZ)
            .putFloat("toleranceMm", o.toleranceMm)
            .putInt("overhangDeg", o.overhangDeg)
            .putFloat("minWallMm", o.minWallMm)
            .apply()
    }

    fun groq(ctx: Context): GroqSettings {
        val p = prefs(ctx)
        return GroqSettings(
            p.getString("groqKey", "") ?: "",
            p.getString("groqText", "") ?: "",
            p.getString("groqVision", "") ?: "",
        )
    }

    fun saveGroq(ctx: Context, g: GroqSettings) {
        prefs(ctx).edit()
            .putString("groqKey", g.key.trim())
            .putString("groqText", g.textModel.trim())
            .putString("groqVision", g.visionModel.trim())
            .apply()
    }

    /** Tempo medido do encoder (s) por precisão neste aparelho, usado pelo modo automático. */
    fun measured(ctx: Context, variant: String, processor: Processor): Float =
        prefs(ctx).getFloat("time_${processor.name}_$variant", -1f)

    /** Menor tempo medido para a precisão (CPU ou APU), para o modo automático. */
    fun bestMeasured(ctx: Context, variant: String): Float =
        listOf(Processor.CPU, Processor.NNAPI).map { measured(ctx, variant, it) }.filter { it > 0 }.minOrNull() ?: -1f

    // ── proteções da v8 (veja Guard) ──

    /** A APU já derrubou ou errou neste modelo: não usar mais (até "Testar a APU de novo"). */
    fun nnapiBad(ctx: Context, model: String) = prefs(ctx).getBoolean("nnapi_bad_$model", false)

    fun setNnapiBad(ctx: Context, model: String, bad: Boolean) {
        prefs(ctx).edit().putBoolean("nnapi_bad_$model", bad).apply()
    }

    /** Decoder na APU: 0 ainda não testado, 1 mais rápido e igual à CPU, 2 não compensa. */
    fun decoderNnapi(ctx: Context) = prefs(ctx).getInt("dec_nnapi", 0)

    fun setDecoderNnapi(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt("dec_nnapi", v).apply()
    }

    /** v9: esta precisão travou o encoder neste aparelho (o automático evita). */
    fun stalled(ctx: Context, variant: String) = prefs(ctx).getBoolean("stall_$variant", false)

    fun setStalled(ctx: Context, variant: String, v: Boolean) {
        prefs(ctx).edit().putBoolean("stall_$variant", v).apply()
    }

    fun mmapBad(ctx: Context) = prefs(ctx).getBoolean("mmap_bad", false)

    fun setMmapBad(ctx: Context, bad: Boolean) {
        prefs(ctx).edit().putBoolean("mmap_bad", bad).apply()
    }

    /** Esquece o que a APU fez (falhas e tempos) para testar de novo. */
    fun resetNnapi(ctx: Context) {
        val p = prefs(ctx)
        val e = p.edit()
        for (k in p.all.keys) if (k.startsWith("nnapi_bad_") || k.startsWith("time_NNAPI_") || k.startsWith("stall_")) e.remove(k)
        e.remove("dec_nnapi").remove("mmap_bad").apply()
    }

    fun saveMeasured(ctx: Context, variant: String, processor: Processor, seconds: Float) {
        val old = measured(ctx, variant, processor)
        // media movel: a 1a execucao (graficos, cache) costuma ser mais lenta
        val v = if (old > 0) 0.5f * old + 0.5f * seconds else seconds
        prefs(ctx).edit().putFloat("time_${processor.name}_$variant", v).apply()
    }
}

/**
 * Estimativa de tempo: usa a média das últimas gerações com os mesmos ajustes; sem histórico,
 * uma conta aproximada a partir do tempo medido do encoder.
 */
object Estimate {
    private fun key(kind: String, o: GenOptions) =
        "dur_${kind}_${o.res}_${o.threads}_${if (o.textures) o.texSize else 0}_${if (o.autoRefine) 1 else 0}_${o.candidates}"

    fun seconds(ctx: Context, kind: String, o: GenOptions, hasGroq: Boolean): Float {
        val saved = Settings.prefs(ctx).getFloat(key(kind, o), -1f)
        if (saved > 0) return saved
        val enc = Precision.values().filter { it != Precision.AUTO }
            .map { Settings.bestMeasured(ctx, it.key) }.filter { it > 0 }.minOrNull() ?: 90f
        val r = o.res / 128f
        var t = enc + 25f * r * r * r + 10f
        if (kind == "texto") t = o.candidates * (t + 30f) + if (hasGroq) 10f else 0f
        if (o.autoQc && hasGroq) t += 15f * o.smartRounds
        if (o.autoRefine) t += 45f
        if (o.textures) t += 12f * (o.texSize / 1024f) * (o.texSize / 1024f)
        return t * 4f / o.threads.coerceIn(2, 4)
    }

    fun record(ctx: Context, kind: String, o: GenOptions, secs: Float) {
        val k = key(kind, o)
        val old = Settings.prefs(ctx).getFloat(k, -1f)
        Settings.prefs(ctx).edit().putFloat(k, if (old > 0) 0.5f * old + 0.5f * secs else secs).apply()
    }

    fun text(sec: Float): String = when {
        sec < 60 -> "menos de 1 min"
        sec < 90 -> "cerca de 1 min"
        else -> "cerca de ${Math.round(sec / 60f)} min"
    }
}

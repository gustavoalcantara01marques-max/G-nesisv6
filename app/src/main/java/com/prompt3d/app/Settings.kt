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
    /** v10: suavização que preserva quinas nas malhas refeitas pelo volume: 0 desligada, 1 leve, 2 média, 3 forte. */
    val edgeSmooth: Int = 2,
)

data class GroqSettings(val key: String, val textModel: String, val visionModel: String) {
    val enabled get() = key.isNotBlank()
}

object Settings {
    val RESOLUTIONS = listOf(96, 128, 160, 192, 256)
    val THREAD_CHOICES = listOf(2, 4, 6, 8)
    val TEX_SIZES = listOf(512, 1024, 2048)

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("genesis", Context.MODE_PRIVATE)

    fun options(ctx: Context): GenOptions {
        val p = prefs(ctx)
        return GenOptions(
            precision = Precision.values().firstOrNull { it.key == p.getString("precision", "auto") } ?: Precision.AUTO,
            processor = Processor.values().firstOrNull { it.name == p.getString("processor", null) }
                ?: if (p.getBoolean("nnapi", false)) Processor.NNAPI else Processor.CPU,
            res = p.getInt("res", 160),
            removeBg = p.getBoolean("removeBg", true),
            keepLoaded = p.getBoolean("keepLoaded", false),
            keepLargest = p.getBoolean("keepLargest", true),
            // v10: a suavização antiga (arredondava as quinas) deu lugar à que preserva quinas
            smooth = 0,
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
            edgeSmooth = p.getInt("edgeSmooth", 2).coerceIn(0, 3),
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
            .putInt("edgeSmooth", o.edgeSmooth)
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

    fun mmapBad(ctx: Context) = prefs(ctx).getBoolean("mmap_bad", false)

    fun setMmapBad(ctx: Context, bad: Boolean) {
        prefs(ctx).edit().putBoolean("mmap_bad", bad).apply()
    }

    /** Esquece o que a APU fez (falhas e tempos) para testar de novo. */
    fun resetNnapi(ctx: Context) {
        val p = prefs(ctx)
        val e = p.edit()
        for (k in p.all.keys) if (k.startsWith("nnapi_bad_") || k.startsWith("time_NNAPI_")) e.remove(k)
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
        "dur10_${kind}_${o.res}_${o.threads}_${if (o.textures) o.texSize else 0}_${if (o.autoRefine) 1 else 0}_${o.candidates}"

    fun seconds(ctx: Context, kind: String, o: GenOptions, hasGroq: Boolean): Float {
        val saved = Settings.prefs(ctx).getFloat(key(kind, o), -1f)
        if (saved > 0) return saved
        // v10: o SF3D roda na nuvem (~20-40 s com upload e fila curta); o volume de edição é no celular
        val cloud = CloudSettings.load(ctx)
        val r = o.res / 128f
        var t = (35f + 0.01f * cloud.texSize) * cloud.tries + 12f * r * r * r + 10f
        if (kind == "texto") t = o.candidates * (t + 30f * 4f / o.threads.coerceIn(2, 4)) + if (hasGroq) 10f else 0f
        if (o.autoQc && hasGroq) t += 15f * o.smartRounds
        if (o.autoRefine) t += 45f
        if (o.textures) t += 12f * (o.texSize / 1024f) * (o.texSize / 1024f)
        return t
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

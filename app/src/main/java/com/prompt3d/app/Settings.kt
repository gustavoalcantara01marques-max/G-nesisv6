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
    CPU("CPU (ONNX Runtime)"),
    NNAPI("APU/GPU via NNAPI, FP16 (experimental)"),
}

data class GenOptions(
    val precision: Precision = Precision.AUTO,
    val processor: Processor = Processor.CPU,
    val res: Int = 128,
    val removeBg: Boolean = true,
    val keepLoaded: Boolean = true,
    val keepLargest: Boolean = true,
    val smooth: Int = 8,
    val simplify: Boolean = false,
    val translate: Boolean = true,
    val autoRepair: Boolean = true,
    val autoQc: Boolean = true,
    val smartRounds: Int = 2,
    val candidates: Int = 1,
)

data class GroqSettings(val key: String, val textModel: String, val visionModel: String) {
    val enabled get() = key.isNotBlank()
}

object Settings {
    val RESOLUTIONS = listOf(96, 128, 160, 192, 256)

    fun prefs(ctx: Context): SharedPreferences = ctx.getSharedPreferences("genesis", Context.MODE_PRIVATE)

    fun options(ctx: Context): GenOptions {
        val p = prefs(ctx)
        return GenOptions(
            precision = Precision.values().firstOrNull { it.key == p.getString("precision", "auto") } ?: Precision.AUTO,
            processor = if (p.getBoolean("nnapi", false)) Processor.NNAPI else Processor.CPU,
            res = p.getInt("res", 128),
            removeBg = p.getBoolean("removeBg", true),
            keepLoaded = p.getBoolean("keepLoaded", true),
            keepLargest = p.getBoolean("keepLargest", true),
            smooth = if (p.getBoolean("smooth", true)) 8 else 0,
            simplify = p.getBoolean("simplify", false),
            translate = p.getBoolean("translate", true),
            autoRepair = p.getBoolean("autoRepair", true),
            autoQc = p.getBoolean("autoQc", true),
            smartRounds = p.getInt("smartRounds", 2),
            candidates = p.getInt("candidates", 1),
        )
    }

    fun save(ctx: Context, o: GenOptions) {
        prefs(ctx).edit()
            .putString("precision", o.precision.key)
            .putBoolean("nnapi", o.processor == Processor.NNAPI)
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

    fun saveMeasured(ctx: Context, variant: String, processor: Processor, seconds: Float) {
        val old = measured(ctx, variant, processor)
        // media movel: a 1a execucao (graficos, cache) costuma ser mais lenta
        val v = if (old > 0) 0.5f * old + 0.5f * seconds else seconds
        prefs(ctx).edit().putFloat("time_${processor.name}_$variant", v).apply()
    }
}

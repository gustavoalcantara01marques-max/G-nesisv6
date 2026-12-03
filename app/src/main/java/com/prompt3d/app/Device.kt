package com.prompt3d.app

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.BatteryManager
import android.os.PowerManager
import kotlin.math.max
import kotlin.math.min

/** Temperatura, bateria e memória do aparelho (para o limite por temperatura e o diagnóstico). */
object Device {
    fun thermalStatus(ctx: Context): Int = try {
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
    } catch (e: Exception) {
        0
    }

    fun thermalName(s: Int) = when (s) {
        0 -> "normal"
        1 -> "leve"
        2 -> "moderado"
        3 -> "grave"
        4 -> "crítico"
        5 -> "emergência"
        else -> "desligando"
    }

    private fun battery(ctx: Context): Intent? = try {
        ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    } catch (e: Exception) {
        null
    }

    /** Temperatura da bateria em °C (NaN se o aparelho não informar). */
    fun batteryTemp(ctx: Context): Float {
        val t = battery(ctx)?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1000) ?: -1000
        return if (t <= -1000) Float.NaN else t / 10f
    }

    fun batteryLevel(ctx: Context): Int = try {
        (ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    } catch (e: Exception) {
        -1
    }

    fun charging(ctx: Context): Boolean = (battery(ctx)?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0

    fun memory(ctx: Context): ActivityManager.MemoryInfo {
        val mi = ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(mi)
        return mi
    }

    val cpuCount get() = Runtime.getRuntime().availableProcessors()

    /**
     * RAM do app em MB: (própria, arquivos mapeados). A própria é o que pesa para o Android fechar
     * o app; a de arquivos (pesos por mmap) ele pode descartar e reler quando precisar.
     */
    /** Tempo de CPU usado pelo app (ms), para o vigia saber se a conta está andando. -1 = sem leitura. */
    fun cpuTimeMs(): Long = try {
        val f = java.io.File("/proc/self/stat").readText()
        val rest = f.substring(f.lastIndexOf(')') + 2).split(' ')
        // depois do ")": estado(0) ... utime = campo 14 do arquivo -> índice 11 aqui, stime -> 12
        (rest[11].toLong() + rest[12].toLong()) * 10L
    } catch (_: Exception) {
        -1L
    }

    fun ramSplitMb(): Pair<Int, Int> = try {
        var anon = -1
        var file = -1
        java.io.File("/proc/self/status").forEachLine { l ->
            fun kb() = l.substringAfter(':').trim().substringBefore(' ').toIntOrNull() ?: -1
            when {
                l.startsWith("RssAnon:") -> anon = kb() / 1024
                l.startsWith("RssFile:") -> file = kb() / 1024
            }
        }
        Pair(anon, file)
    } catch (_: Exception) {
        Pair(-1, -1)
    }

    /** Quente: vale baixar para 2 núcleos. */
    fun hot(ctx: Context): Boolean {
        val t = batteryTemp(ctx)
        return thermalStatus(ctx) >= PowerManager.THERMAL_STATUS_MODERATE || (!t.isNaN() && t >= 42f)
    }

    /** Muito quente: vale pausar até esfriar. */
    fun veryHot(ctx: Context): Boolean {
        val t = batteryTemp(ctx)
        return thermalStatus(ctx) >= PowerManager.THERMAL_STATUS_SEVERE || (!t.isNaN() && t >= 46f)
    }

    fun cooled(ctx: Context): Boolean {
        val t = batteryTemp(ctx)
        return thermalStatus(ctx) <= PowerManager.THERMAL_STATUS_MODERATE && (t.isNaN() || t <= 42f)
    }
}

/** Confere a foto antes de gerar: escura, estourada, tremida, objeto cortado ou pequeno demais. */
object PhotoCheck {
    fun analyze(src: Bitmap, alpha: FloatArray?): List<String> {
        val issues = ArrayList<String>()
        val s = 256f / max(src.width, src.height)
        val w = max(8, (src.width * min(1f, s)).toInt())
        val h = max(8, (src.height * min(1f, s)).toInt())
        val small = Bitmap.createScaledBitmap(src, w, h, true)
        val px = IntArray(w * h)
        small.getPixels(px, 0, w, 0, 0, w, h)
        val gray = FloatArray(w * h) {
            val p = px[it]
            0.299f * ((p shr 16) and 255) + 0.587f * ((p shr 8) and 255) + 0.114f * (p and 255)
        }

        // objeto (máscara da remoção de fundo, na resolução da foto)
        var x0 = 0; var y0 = 0; var x1 = w - 1; var y1 = h - 1
        if (alpha != null && alpha.size == src.width * src.height) {
            var cnt = 0
            var bx0 = w; var by0 = h; var bx1 = -1; var by1 = -1
            val side = IntArray(4)
            for (y in 0 until h) for (x in 0 until w) {
                val sx = min(src.width - 1, (x / s.coerceAtMost(1f)).toInt())
                val sy = min(src.height - 1, (y / s.coerceAtMost(1f)).toInt())
                if (alpha[sy * src.width + sx] <= 0.5f) continue
                cnt++
                if (x < bx0) bx0 = x
                if (x > bx1) bx1 = x
                if (y < by0) by0 = y
                if (y > by1) by1 = y
                if (y == 0) side[0]++
                if (y == h - 1) side[1]++
                if (x == 0) side[2]++
                if (x == w - 1) side[3]++
            }
            if (cnt < 0.005f * w * h) {
                issues.add("Não encontrei um objeto claro na foto.")
            } else {
                x0 = bx0; y0 = by0; x1 = bx1; y1 = by1
                val names = listOf("em cima", "embaixo", "à esquerda", "à direita")
                val cut = (0 until 4).filter { side[it] > 0.06f * (if (it < 2) w else h) }.map { names[it] }
                if (cut.isNotEmpty()) issues.add("O objeto parece cortado na borda (${cut.joinToString()}). Afaste um pouco a câmera.")
                if ((bx1 - bx0 + 1f) * (by1 - by0 + 1f) < 0.03f * w * h) issues.add("O objeto está pequeno demais na foto. Chegue mais perto.")
            }
        }

        // brilho e nitidez dentro da região do objeto
        var sum = 0.0
        var n = 0
        for (y in y0..y1) for (x in x0..x1) { sum += gray[y * w + x]; n++ }
        val mean = if (n > 0) sum / n / 255.0 else 0.5
        if (mean < 0.18) issues.add("A foto está escura. Acenda uma luz ou use mais claridade.")
        if (mean > 0.93) issues.add("A foto está clara demais (estourada).")
        var lsum = 0.0
        var lsq = 0.0
        var ln = 0
        for (y in max(1, y0) until min(h - 1, y1)) for (x in max(1, x0) until min(w - 1, x1)) {
            val q = y * w + x
            val l = 4 * gray[q] - gray[q - 1] - gray[q + 1] - gray[q - w] - gray[q + w]
            lsum += l
            lsq += l * l
            ln++
        }
        if (ln > 100) {
            val m = lsum / ln
            val variance = lsq / ln - m * m
            if (variance < 35.0) issues.add("A foto parece tremida ou fora de foco.")
        }
        return issues
    }
}

package com.prompt3d.app

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CancellationException
import kotlin.math.max

/** Relatório da IA de geometria: volume (C++) + malha. */
class GeometryReport(val v: FloatArray, val mesh: FloatArray) {
    val pieces get() = v[1].toInt()
    val largest get() = v[2]
    val smallPieces get() = v[3].toInt()
    val thin get() = v[4]
    val cracks get() = v[5]
    val voids get() = v[6].toInt()
    val overlapPairs get() = v[7].toInt()
    val maxOverlap get() = v[8]
    val minThick get() = v[12]
    val borderEdges get() = mesh.getOrElse(2) { 0f }.toInt()
    val nonManifold get() = mesh.getOrElse(3) { 0f }.toInt()
    val degenerate get() = mesh.getOrElse(9) { 0f }.toInt()

    val holes get() = borderEdges > 0 || cracks > 0.002f
    val defective get() = nonManifold > 0 || degenerate > 0
    val thinWalls get() = thin > 0.003f
    val disconnected get() = smallPieces > 0 || (pieces > 1 && largest > 0.97f)
    val overlapping get() = overlapPairs > 0

    fun lines(): List<String> {
        fun mark(bad: Boolean) = if (bad) "⚠" else "✓"
        return listOf(
            "${mark(holes)} Buracos na malha: ${borderEdges} arestas abertas, rachaduras ${pct(cracks)}",
            "${mark(defective)} Geometria defeituosa: ${nonManifold} arestas não-manifold, ${degenerate} triângulos degenerados",
            "${mark(overlapping)} Peças sobrepostas: ${overlapPairs} par(es)" + if (maxOverlap > 0f) " (máx. ${pct(maxOverlap)})" else "",
            "${mark(thinWalls)} Paredes finas (< ${String.format(Locale.US, "%.3f", minThick)}): ${pct(thin)} do volume",
            "${mark(disconnected)} Partes desconectadas: $pieces peça(s), $smallPieces pequena(s)" + if (voids > 0) ", $voids bolha(s) interna(s)" else "",
        )
    }

    private fun pct(x: Float) = String.format(Locale.US, "%.1f%%", 100f * x)

    fun json(): JSONObject = JSONObject()
        .put("mesh_border_edges", borderEdges).put("non_manifold_edges", nonManifold).put("degenerate_triangles", degenerate)
        .put("crack_fraction", cracks.toDouble()).put("thin_wall_fraction", thin.toDouble()).put("pieces", pieces)
        .put("small_pieces", smallPieces).put("internal_voids", voids).put("overlapping_part_pairs", overlapPairs)
        .put("bbox_size", JSONArray(listOf(v[9].toDouble(), v[10].toDouble(), v[11].toDouble())))
}

/**
 * As IAs do botão Refinar:
 *  • geometria: mede buracos, defeitos, sobreposições, paredes finas e partes soltas, corrige o que é seguro
 *    e pede à IA (Groq) uma revisão das proporções;
 *  • detalhamento: a IA escolhe parafusos, pistões, painéis, ranhuras, cabos, relevo e encaixes por peça,
 *    e o núcleo em C++ esculpe cada um no volume.
 */
class Refiner(
    private val pipeline: Pipeline,
    private val log: (String) -> Unit,
    private val show: (MeshData) -> Unit,
) {
    companion object {
        const val MIN_THICK = 0.03f
        private val KIND_NAMES = listOf("corpo", "apêndice", "segmento", "peça solta", "peça planejada", "parte")
        private val SIZE_FACTOR = mapOf("small" to 0.03f, "medium" to 0.05f, "large" to 0.08f)
        private val DENSITY = listOf("pouco" to 0.5f, "médio" to 1f, "muito" to 1.7f)
    }

    fun report(sc: Scene): GeometryReport {
        val v = NativeMesh.geometryReport(sc.field, sc.labels, sc.res, MIN_THICK) ?: FloatArray(13)
        val m = sc.mesh
        val ms = if (m != null) NativeMesh.meshStats(m.positions, m.indices) else FloatArray(10)
        return GeometryReport(v, ms)
    }

    private fun images(sc: Scene, reference: Bitmap?): List<Bitmap> {
        val out = ArrayList<Bitmap>()
        reference?.let { out.add(it) }
        sc.mesh?.let { out.add(Quality.renders(it)) }
        return out
    }

    // ───────────────────────── IA de geometria ─────────────────────────

    fun geometryPass(sc: Scene, o: GenOptions, spec: DesignSpec?, request: String?, client: GroqClient?, reference: Bitmap?) {
        log("── IA de geometria ──")
        val rep = pipeline.stage("análise de geometria (C++)") { report(sc) }
        rep.lines().forEach { log("  $it") }
        val fixes = ArrayList<VolumeOpCall>()
        val h = 2f / (sc.res - 1)
        if (rep.disconnected) fixes.add(VolumeOpCall(VolumeOpCall.REMOVE_SMALL, floatArrayOf(0.01f), null, "remover partes soltas"))
        if (rep.voids > 0) fixes.add(VolumeOpCall(VolumeOpCall.FILL_VOIDS, floatArrayOf(), null, "preencher bolhas internas"))
        if (rep.holes) fixes.add(VolumeOpCall(VolumeOpCall.CLOSE, floatArrayOf(1.5f * h), null, "fechar buracos e rachaduras"))
        if (rep.thinWalls) fixes.add(VolumeOpCall(VolumeOpCall.THICKEN, floatArrayOf(MIN_THICK), null, "engrossar paredes finas"))
        if (rep.defective) fixes.add(VolumeOpCall(VolumeOpCall.SMOOTH, floatArrayOf(1f), null, "suavizar defeitos da malha"))
        if (rep.overlapping) log("  peças sobrepostas ficam para a revisão da IA (pode ser intencional)")
        if (fixes.isNotEmpty()) {
            val before = Quality.evaluate(sc, spec)
            val snap = sc.snapshot()
            for (f in fixes) log("  → ${f.label}: " + sc.apply(f))
            show(sc.buildMesh(o))
            val after = Quality.evaluate(sc, spec)
            if (after.score + 5 < before.score) {
                log("  as correções pioraram a qualidade (${after.score} < ${before.score}); desfazendo")
                sc.restore(snap)
                show(sc.buildMesh(o))
            } else {
                val rep2 = report(sc)
                log("  depois: " + rep2.lines().count { it.startsWith("⚠") } + " alerta(s) (antes " +
                    rep.lines().count { it.startsWith("⚠") } + ")")
            }
        } else {
            log("  nada para corrigir automaticamente")
        }
        if (client == null) {
            log("  revisão de proporções precisa da chave do Groq (Nuvem)")
            return
        }
        try {
            val imgs = images(sc, reference)
            val json = client.chatJson(AiPrompts.GEOMETRY_SYSTEM,
                AiPrompts.geometryUser(spec, report(sc).json().toString(), request, reference != null), imgs, 0.2)
            val issues = json.optJSONArray("issues")?.let { a -> (0 until a.length()).map { a.optString(it) } }.orEmpty()
            val ok = json.optBoolean("proportion_ok", true)
            log("  IA: proporções " + if (ok) "ok" else "com problemas")
            issues.forEach { log("    • $it") }
            val actions = VolumeOpCall.parseList(json.optJSONArray("actions")).take(4)
            if (actions.isEmpty()) return
            val before = Quality.evaluate(sc, spec)
            val snap = sc.snapshot()
            for (a in actions) log("  → ${a.label}: " + sc.apply(a))
            show(sc.buildMesh(o))
            val after = Quality.evaluate(sc, spec)
            if (after.score + 15 < before.score) {
                log("  a correção da IA piorou a qualidade (${after.score} < ${before.score}); desfazendo")
                sc.restore(snap)
                show(sc.buildMesh(o))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("  revisão de proporções falhou: ${e.message}")
        }
    }

    // ───────────────────────── IA de detalhamento ─────────────────────────

    private class PartBox(val index: Int, val kind: Int, val fraction: Float, val center: FloatArray, val size: FloatArray) {
        val extent get() = max(size[0], max(size[1], size[2]))
    }

    private fun partBoxes(sc: Scene): List<PartBox> {
        val n = sc.res * sc.res * sc.res
        val out = ByteArray(n)
        val info = NativeMesh.segmentParts(sc.field, sc.labels, sc.res, out) ?: return emptyList()
        val k = info[0].toInt()
        return (0 until k).map { l ->
            val b = 1 + l * 16
            PartBox(l, info[b + 1].toInt(), info[b + 2],
                floatArrayOf(info[b + 3], info[b + 4], info[b + 5]),
                floatArrayOf(info[b + 9] - info[b + 6], info[b + 10] - info[b + 7], info[b + 11] - info[b + 8]))
        }
    }

    /** v9: lista das peças (índice, tipo, centro, meia-medida) para a edição por conversa. */
    fun partsText(sc: Scene): String {
        fun r2(v: Float) = Math.round(v * 100) / 100.0
        val a = JSONArray()
        for (b in partBoxes(sc)) a.put(JSONObject().put("index", b.index).put("kind", KIND_NAMES.getOrElse(b.kind) { "parte" })
            .put("volume_share", r2(b.fraction)).put("center", JSONArray(b.center.map { r2(it) }))
            .put("half_size", JSONArray(b.size.map { r2(it / 2f) })))
        return a.toString()
    }

    fun detailPass(sc: Scene, o: GenOptions, spec: DesignSpec?, request: String?, client: GroqClient?, reference: Bitmap?) {
        log("── IA de detalhamento ──")
        val boxes = pipeline.stage("peças para detalhar (C++)") { partBoxes(sc) }
        val st = sc.stats()
        val objSize = floatArrayOf(st[4] - st[1], st[5] - st[2], st[6] - st[3])
        val objExtent = max(objSize[0], max(objSize[1], objSize[2])).coerceAtLeast(0.2f)
        val (densityName, densityFactor) = DENSITY[o.detailDensity.coerceIn(0, 2)]
        fun r3(a: FloatArray) = JSONArray(a.map { Math.round(it * 100) / 100.0 })
        val partsJson = JSONArray()
        for (b in boxes) partsJson.put(JSONObject().put("index", b.index).put("kind", KIND_NAMES.getOrElse(b.kind) { "parte" })
            .put("volume_share", Math.round(b.fraction * 100) / 100.0).put("center", r3(b.center)).put("size", r3(b.size)))

        var directives: JSONArray? = null
        if (client != null) {
            try {
                val json = client.chatJson(AiPrompts.DETAIL_SYSTEM,
                    AiPrompts.detailUser(spec, request, partsJson.toString(), densityName, reference != null),
                    images(sc, reference), 0.4)
                json.optString("summary_pt").takeIf { it.isNotBlank() }?.let { log("  IA: $it") }
                directives = json.optJSONArray("details")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("  IA de detalhamento indisponível (${e.message})")
            }
        }
        if (directives == null) {
            directives = spec?.plannedDetails?.let { planned ->
                log("  usando os detalhes previstos pela IA planejadora")
                JSONArray().also { a -> for (i in 0 until planned.length()) planned.optJSONObject(i)?.let { a.put(JSONObject(it.toString()).put("part", -1)) } }
            }
        }
        if (directives == null) {
            log("  sem a chave do Groq: usando um conjunto básico (painéis, parafusos e ranhuras)")
            directives = JSONArray()
                .put(JSONObject().put("type", "panels").put("part", -1).put("region", "all").put("count", 4).put("size", "medium"))
                .put(JSONObject().put("type", "screws").put("part", -1).put("region", "all").put("count", 10).put("size", "small"))
                .put(JSONObject().put("type", "grooves").put("part", -1).put("region", "top").put("count", 2).put("size", "medium"))
        }
        val dirs: JSONArray = directives ?: return
        val list = (0 until dirs.length()).mapNotNull { dirs.optJSONObject(it) }.take(8)
        if (list.isEmpty()) {
            log("  a IA achou que este objeto não precisa de detalhes")
            return
        }
        val before = Quality.evaluate(sc, spec)
        val snap = sc.snapshot()
        var applied = 0
        for (d in list) {
            pipeline.checkCancel()
            val type = VolumeOpCall.DETAIL_TYPES.indexOf(d.optString("type").lowercase().trim())
            if (type < 0) continue
            val region = VolumeOpCall.REGIONS.indexOf(d.optString("region", "all").lowercase().trim()).coerceAtLeast(0)
            val count = max(1, Math.round(d.optInt("count", 6).coerceIn(1, 24) * densityFactor))
            val part = boxes.firstOrNull { it.index == d.optInt("part", -1) }
            val ext = part?.extent?.coerceAtLeast(0.5f * objExtent) ?: objExtent
            val size = ((SIZE_FACTOR[d.optString("size", "medium")] ?: 0.05f) * ext).coerceIn(0.015f, 0.09f)
            val c = part?.center
            val params = floatArrayOf(type.toFloat(), region.toFloat(), count.toFloat(), size,
                (System.nanoTime() % 100_000).toFloat(), c?.get(0) ?: Float.NaN, c?.get(1) ?: 0f, c?.get(2) ?: 0f)
            val label = VolumeOpCall.DETAIL_NAMES[type] + (if (part != null) " na peça ${part.index + 1}" else "")
            val msg = pipeline.stage("detalhe: $label (C++)") { sc.apply(VolumeOpCall(VolumeOpCall.DETAIL, params, null, label)) }
            log("  → $msg" + (d.optString("reason_pt").takeIf { it.isNotBlank() }?.let { " — $it" } ?: ""))
            applied++
        }
        if (applied == 0) return
        show(sc.buildMesh(o))
        val after = Quality.evaluate(sc, spec)
        if (after.score + 20 < before.score) {
            log("  os detalhes estragaram a forma (${after.score} < ${before.score}); desfazendo")
            sc.restore(snap)
            show(sc.buildMesh(o))
        } else {
            log("  $applied tipo(s) de detalhe aplicados")
        }
    }
}

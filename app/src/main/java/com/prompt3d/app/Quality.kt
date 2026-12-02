package com.prompt3d.app

import android.graphics.Bitmap
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Resultado do controle de qualidade automático. */
class QualityReport(
    val score: Int,
    val issues: List<String>,
    val metrics: JSONObject,
    val localPlan: List<VolumeOpCall>,
) {
    fun summary() = "qualidade $score/100" + if (issues.isEmpty()) " — sem problemas detectados" else ": " + issues.joinToString("; ")
}

/**
 * Automatic Quality Control: mede a malha (bordas abertas, pedaços, furos), o volume
 * (simetrias, bolhas) e compara a silhueta com a foto. Com o que a IA espera do objeto
 * (DesignSpec), também confere se tem abertura, se o corpo é redondo e se tem furo passante.
 */
object Quality {

    fun evaluate(scene: Scene, spec: DesignSpec?): QualityReport {
        val mesh = scene.mesh ?: error("sem malha")
        val ms = NativeMesh.meshStats(mesh.positions, mesh.indices)
        val vs = scene.stats()
        val issues = ArrayList<String>()
        val plan = ArrayList<VolumeOpCall>()
        var score = 100f

        val boundary = ms[2].toInt()
        val nonManifold = ms[3].toInt()
        val pieces = ms[4].toInt()
        val genus = ms[6]
        val voids = vs[12].toInt()
        val volPieces = vs[10].toInt()
        val largest = vs[11]
        val rotSym = vs[16]
        val symX = vs[13]
        val symZ = vs[15]

        val ref = scene.reference
        val iou = if (ref != null && scene.neural.size == 1 && !scene.neural[0].fit) {
            NativeMesh.silhouetteIoU(mesh.positions, mesh.indices, ref.mask, ref.maskSize, ref.maskSize)
        } else -1f

        if (volPieces > 1 && largest < 0.99f) {
            issues.add("$volPieces pedaços soltos")
            score -= min(30f, 10f * (volPieces - 1))
            plan.add(VolumeOpCall(VolumeOpCall.REMOVE_SMALL, floatArrayOf(0.02f), null, "remover pedaços soltos"))
        }
        if (voids > 0) {
            issues.add("$voids bolha(s) interna(s)")
            score -= min(15f, 5f * voids)
            plan.add(VolumeOpCall(VolumeOpCall.FILL_VOIDS, floatArrayOf(), null, "preencher bolhas internas"))
        }
        if (boundary > 0) {
            issues.add("$boundary arestas abertas (furos na superfície)")
            score -= min(20f, boundary / 40f)
            plan.add(VolumeOpCall(VolumeOpCall.CLOSE, floatArrayOf(0.02f), null, "fechar furinhos"))
        }
        if (nonManifold > 0) {
            issues.add("$nonManifold arestas não-manifold")
            score -= min(10f, nonManifold / 10f)
        }
        if (iou in 0f..0.85f) {
            issues.add(String.format(Locale.US, "silhueta difere da foto (IoU %.2f)", iou))
            score -= min(30f, (0.85f - iou) * 100f)
        }

        if (spec != null) {
            if (spec.hollow && spec.openSide != "none") {
                val open = hasOpening(scene, vs, spec.openSide)
                if (!open) {
                    issues.add("deveria ser oco e aberto (${spec.openSide}), mas está fechado/maciço")
                    score -= 25f
                    if (spec.rotationalBody && rotSym < 0.9f) {
                        plan.add(VolumeOpCall(VolumeOpCall.REVOLVE, floatArrayOf(1f, 1f), null, "tornar o corpo redondo"))
                    }
                    plan.add(VolumeOpCall.parse(JSONObject().put("op", "hollow").put("thickness", spec.wallThickness.toDouble())
                        .put("open", spec.openSide))!!)
                }
            }
            if (spec.rotationalBody && rotSym < 0.88f) {
                issues.add(String.format(Locale.US, "corpo deveria ser redondo (simetria de rotação %.2f)", rotSym))
                score -= min(20f, (0.88f - rotSym) * 100f)
                if (plan.none { it.code == VolumeOpCall.REVOLVE }) {
                    plan.add(0, VolumeOpCall(VolumeOpCall.REVOLVE, floatArrayOf(1f, 1f), null, "tornar o corpo redondo"))
                }
            }
            if (spec.throughHoles >= 1 && genus < 0.5f) {
                issues.add("deveria ter ${spec.throughHoles} furo(s) passante(s) (ex.: alça), mas não tem")
                score -= 15f
            }
            if (spec.mirrorAxis == "x" && symX < 0.85f) {
                issues.add(String.format(Locale.US, "assimétrico no eixo x (%.2f)", symX))
                score -= 8f
                plan.add(VolumeOpCall(VolumeOpCall.MIRROR, floatArrayOf(0f, Float.NaN, 0f), null, "espelhar em x"))
            }
            if (spec.mirrorAxis == "z" && symZ < 0.85f) {
                issues.add(String.format(Locale.US, "assimétrico no eixo z (%.2f)", symZ))
                score -= 8f
                plan.add(VolumeOpCall(VolumeOpCall.MIRROR, floatArrayOf(2f, Float.NaN, 0f), null, "espelhar em z"))
            }
        }

        val metrics = JSONObject()
            .put("vertices", ms[0].toInt()).put("triangles", ms[1].toInt())
            .put("open_edges", boundary).put("non_manifold_edges", nonManifold)
            .put("mesh_pieces", pieces).put("genus_through_holes", String.format(Locale.US, "%.1f", genus))
            .put("volume_fraction", r3(vs[0]))
            .put("bbox_min", arr(vs[1], vs[2], vs[3])).put("bbox_max", arr(vs[4], vs[5], vs[6]))
            .put("center_of_mass", arr(vs[7], vs[8], vs[9]))
            .put("internal_voids", voids)
            .put("mirror_symmetry_iou", JSONObject().put("x", r3(vs[13])).put("y", r3(vs[14])).put("z", r3(vs[15])))
            .put("rotational_symmetry_y_iou", r3(rotSym))
            .put("main_body_inscribed_radius", r3(vs[17]))
            .put("silhouette_iou_vs_photo", if (iou >= 0) r3(iou) else "n/a")
        return QualityReport(max(0, min(100, score.toInt())), issues, metrics, plan)
    }

    private fun r3(v: Float) = Math.round(v * 1000.0) / 1000.0

    private fun arr(a: Float, b: Float, c: Float) = org.json.JSONArray().put(r3(a)).put(r3(b)).put(r3(c))

    /** Lança um "raio" do lado aberto em direção ao centro: se atravessar vazio antes do fundo, tem abertura. */
    private fun hasOpening(scene: Scene, vs: FloatArray, side: String): Boolean {
        val axis = when (side.getOrNull(1)) { 'x' -> 0; 'z' -> 2; else -> 1 }
        val positive = side.startsWith("+")
        val lo = vs[1 + axis]
        val hi = vs[4 + axis]
        val len = hi - lo
        if (len <= 0f) return false
        val c = floatArrayOf(vs[7], vs[8], vs[9])
        // um pouco abaixo da borda, entre 10% e 40% da altura
        var emptyHits = 0
        for (t in listOf(0.12f, 0.2f, 0.3f)) {
            val p = c.copyOf()
            p[axis] = if (positive) hi - t * len else lo + t * len
            if (scene.valueAt(p[0], p[1], p[2]) < 0f) emptyHits++
        }
        return emptyHits >= 2
    }

    /** As 4 vistas usadas pela IA para inspecionar o modelo. */
    fun renders(mesh: MeshData, tile: Int = 256): Bitmap {
        // frente (como a foto: câmera em -z), lado, topo, três-quartos de cima
        val views = floatArrayOf(180f, 0f, 90f, 0f, 180f, 89f, 215f, 25f)
        val px = NativeMesh.renderViews(mesh.positions, mesh.normals, mesh.colors, mesh.indices, tile, views, 2)
            ?: IntArray(4 * tile * tile)
        return Bitmap.createBitmap(px, 2 * tile, 2 * tile, Bitmap.Config.ARGB_8888)
    }
}

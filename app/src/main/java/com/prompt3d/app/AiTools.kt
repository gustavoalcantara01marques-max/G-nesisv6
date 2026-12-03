package com.prompt3d.app

import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject

/**
 * v9: IAs novas do Gênesis (todas pelo Groq, com respostas em JSON validadas; nenhuma executa
 * código vindo de fora: só escolhem entre operações que o app já sabe fazer).
 */
object AiTools {
    private const val COORDS = """Coordinate system of the 3D model: y is up, the object fits inside [-1,1]^3 (usually about
[-0.85,0.85] on the largest axis), the front of the object faces -z, image right = -x. Sizes are half-extents."""

    // ───────────────────────── analisador da imagem ─────────────────────────

    const val VISION_SYSTEM = """You are the vision analyzer of Gênesis, an Android app that reconstructs a 3D model from ONE image
with Stable Fast 3D (single-view reconstruction: the back is guessed). Analyze the image BEFORE reconstruction.
Only state what can be seen or reasonably deduced from the image; never invent measurements.
Return ONLY JSON:
{"object": short Brazilian Portuguese name, "parts": [main visible parts, pt-BR], "proportions": "w:h:d estimate or short pt-BR text",
"complexity": 1-5, "hidden": [regions that are not visible and will be guessed, pt-BR], "suitable": bool,
"problems": [pt-BR problems for 3D reconstruction: cropped, several objects, transparent/reflective, too dark, blurry,
busy background, extreme perspective...], "tips": [short pt-BR tips to get a better 3D]}"""

    class ImageAnalysis(val json: JSONObject) {
        val objectName get() = json.optString("object").takeIf { it.isNotBlank() }
        val suitable get() = json.optBoolean("suitable", true)
        fun lines(): List<String> = buildList {
            add("Objeto: ${json.optString("object", "?")} · complexidade ${json.optInt("complexity", 0)}/5" +
                if (suitable) "" else " · ⚠ imagem ruim para 3D")
            list("parts")?.let { add("Partes: $it") }
            json.optString("proportions").takeIf { it.isNotBlank() }?.let { add("Proporções: $it") }
            list("hidden")?.let { add("Não aparece (será deduzido): $it") }
            list("problems")?.let { add("Problemas: $it") }
            list("tips")?.let { add("Dicas: $it") }
        }

        private fun list(k: String): String? {
            val a = json.optJSONArray(k) ?: return null
            val s = (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
            return if (s.isEmpty()) null else s.joinToString(", ")
        }
    }

    fun analyzeImage(client: GroqClient, img: Bitmap, request: String?): ImageAnalysis =
        ImageAnalysis(client.chatJson(VISION_SYSTEM, "Analyze this image for 3D reconstruction." +
            (request?.let { " The user asked for: $it" } ?: ""), listOf(img), 0.2))

    // ───────────────────────── editar conversando ─────────────────────────

    const val EDIT_SYSTEM = """You are the modelling assistant of Gênesis, a 3D app. The user asks for a change in Brazilian Portuguese
("rodas maiores", "tira a antena", "mais arredondado", "um furo no meio", "base mais grossa"). You receive renders of
the model (front, side, top, three-quarter) and the list of its parts (index, guessed kind, center, half-size).
""" + COORDS + """
Turn the request into operations on the voxel volume. Allowed operations (JSON objects in "actions"):
{"op":"scale_region","center":[x,y,z],"size":[a,b,c],"factor":[fx,fy,fz]}  (resize one part: use its center and a box a bit
 larger than its half-size; factor 1.3 = 30% bigger, 0.7 = smaller)
{"op":"subtract","shape":"box|sphere|cylinder|capsule|cone|ellipsoid|torus","center":[x,y,z],"size":[a,b,c],"rotation":[rx,ry,rz]}
 (remove material: delete a part with a box around it, drill a hole with a cylinder)
{"op":"add","shape":...,"center":...,"size":...,"rotation":...,"color":[r,g,b]}  (add new geometry)
{"op":"smooth","iterations":1-4} | {"op":"close","radius":0.02-0.08} | {"op":"open","radius":0.02-0.06}
{"op":"thicken","min_thickness":0.02-0.1} | {"op":"hollow","thickness":0.04-0.15,"open":"+y|-y|none"}
{"op":"mirror","axis":"x","plane":null,"mode":"average"} | {"op":"scale","axis":"x|y|z","factor":0.5-2}
Rules: use at most 8 operations; place shapes with the parts list; prefer the smallest change that does what was asked.
If the request is only about color or appearance (not shape), set "visual_only": true and no actions. If it cannot be
done with these operations, explain in "not_supported".
Return ONLY JSON: {"understood": short pt-BR sentence of what you will do, "actions": [...], "visual_only": bool,
"not_supported": null | pt-BR sentence}"""

    fun editUser(request: String?, instruction: String, parts: String) = buildString {
        append("Model: ${request ?: "unknown object"}.\nParts: $parts\nUser change request (pt-BR): $instruction")
    }

    // ───────────────────────── supervisor ─────────────────────────

    /** Etapas que o supervisor pode pedir (o app valida e ignora o resto). */
    val STEPS = listOf("repair", "remove_small", "optimize_low", "optimize_balanced", "optimize_extreme", "thicken", "print_check")

    const val SUPERVISOR_SYSTEM = """You are the supervisor of Gênesis, an app that makes 3D models with Stable Fast 3D on a phone.
The model is already generated. From the reports, decide which finishing steps are really needed (do not add steps that
are not needed). Allowed steps: "repair" (close holes, fix orientation), "remove_small" (floating bits), "optimize_low",
"optimize_balanced", "optimize_extreme" (fewer triangles; only when the user wants speed/small files or the mesh is huge),
"thicken" (thin walls, for 3D printing), "print_check" (overhangs and wall thickness report).
Modes: "quality" (keep detail), "performance" (fast, light), "manufacturing" (3D printing: closed mesh, walls, supports).
Return ONLY JSON: {"mode": "quality|performance|manufacturing", "steps": [...], "reason": short pt-BR sentence}"""

    class Plan(val mode: OpMode, val steps: List<String>, val reason: String)

    /** Plano por regras (sem IA ou se ela falhar). */
    fun rulePlan(mode: OpMode, report: InspectionReport, request: String?): Plan {
        val m = if (mode == OpMode.AUTO) guessMode(request) else mode
        val steps = ArrayList<String>()
        if (report.issues.any { it.autoFix && it.severity >= 2 }) steps.add("repair")
        if (report.v[18] > 0) steps.add("remove_small")
        when (m) {
            OpMode.PERFORMANCE -> if (report.tris > 60_000) steps.add("optimize_balanced") else if (report.tris > 25_000) steps.add("optimize_low")
            OpMode.MANUFACTURING -> { if ("repair" !in steps) steps.add("repair"); steps.add("print_check") }
            else -> if (report.tris > 400_000) steps.add("optimize_low")
        }
        return Plan(m, steps, "regras do app (modo ${m.label.substringBefore(" (")})")
    }

    fun guessMode(request: String?): OpMode {
        val r = request?.lowercase() ?: return OpMode.QUALITY
        return when {
            listOf("imprim", "impressão", "impressora", "stl", "3d print", "peça de reposição", "encaixe").any { it in r } -> OpMode.MANUFACTURING
            listOf("rápido", "leve", "jogo", "game", "low poly", "lowpoly").any { it in r } -> OpMode.PERFORMANCE
            else -> OpMode.QUALITY
        }
    }

    fun aiPlan(client: GroqClient, mode: OpMode, report: InspectionReport, request: String?, quality: String): Plan {
        val user = JSONObject()
            .put("request", request ?: JSONObject.NULL)
            .put("chosen_mode", if (mode == OpMode.AUTO) "auto" else mode.name.lowercase())
            .put("inspection", JSONArray(report.lines()))
            .put("triangles", report.tris)
            .put("quality", quality)
        val j = client.chatJson(SUPERVISOR_SYSTEM, user.toString(), emptyList(), 0.2)
        val m = when (j.optString("mode").lowercase()) {
            "performance" -> OpMode.PERFORMANCE
            "manufacturing" -> OpMode.MANUFACTURING
            else -> OpMode.QUALITY
        }
        val a = j.optJSONArray("steps") ?: JSONArray()
        val steps = (0 until a.length()).map { a.optString(it).lowercase().trim() }.filter { it in STEPS }.distinct().take(5)
        return Plan(if (mode == OpMode.AUTO) m else mode, steps, j.optString("reason").ifBlank { "plano da IA" })
    }
}

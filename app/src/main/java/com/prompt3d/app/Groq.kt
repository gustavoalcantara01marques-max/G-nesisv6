package com.prompt3d.app

import android.graphics.Bitmap
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Cliente da API do Groq (formato OpenAI). A chave fica só no aparelho (Opções).
 * Os modelos do Groq mudam com frequência, então o app consulta a lista e escolhe
 * pela ordem de preferência abaixo, a menos que você fixe um modelo nas Opções.
 */
class GroqClient(private val settings: GroqSettings, private val log: (String) -> Unit) {

    companion object {
        private const val BASE = "https://api.groq.com/openai/v1"
        val TEXT_PREFS = listOf(
            "openai/gpt-oss-120b", "qwen/qwen3.8-27b", "qwen/qwen3.6-27b", "moonshotai/kimi-k2-instruct-0905",
            "llama-3.3-70b-versatile", "openai/gpt-oss-20b",
        )
        val VISION_PREFS = listOf(
            "qwen/qwen3.8-27b", "qwen/qwen3.6-27b", "meta-llama/llama-4-maverick-17b-128e-instruct",
            "meta-llama/llama-4-scout-17b-16e-instruct",
        )
        @Volatile private var cachedModels: List<String>? = null
    }

    class GroqException(msg: String) : Exception(msg)

    private fun request(path: String, body: JSONObject?): JSONObject {
        val conn = URL(BASE + path).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        conn.setRequestProperty("Authorization", "Bearer ${settings.key.trim()}")
        conn.setRequestProperty("Content-Type", "application/json")
        try {
            if (body != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) {
                val msg = try { JSONObject(text).getJSONObject("error").optString("message", text) } catch (_: Exception) { text }
                throw GroqException("Groq HTTP $code: ${msg.take(300)}")
            }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    fun models(): List<String> {
        cachedModels?.let { return it }
        val data = request("/models", null).getJSONArray("data")
        val ids = (0 until data.length()).map { data.getJSONObject(it).getString("id") }.sorted()
        cachedModels = ids
        return ids
    }

    private fun pick(fixed: String, prefs: List<String>, what: String): String {
        if (fixed.isNotBlank()) return fixed
        val available = try { models() } catch (e: Exception) { log("lista de modelos do Groq indisponível: ${e.message}"); emptyList() }
        prefs.firstOrNull { it in available }?.let { return it }
        if (available.isEmpty()) return prefs.first()
        // nenhum preferido: tenta adivinhar
        val guess = available.firstOrNull { m -> if (what == "visão") "qwen" in m || "llama-4" in m || "vision" in m else "gpt-oss" in m || "70b" in m }
        return guess ?: available.first()
    }

    val textModel by lazy { pick(settings.textModel, TEXT_PREFS, "texto") }
    val visionModel by lazy { pick(settings.visionModel, VISION_PREFS, "visão") }

    private fun imagePart(b: Bitmap): JSONObject {
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.JPEG, 85, out)
        val url = "data:image/jpeg;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", url))
    }

    /** Conversa que devolve JSON. Tenta de novo sem parâmetros opcionais se o modelo recusar. */
    fun chatJson(system: String, user: String, images: List<Bitmap> = emptyList(), temperature: Double = 0.4): JSONObject {
        val model = if (images.isEmpty()) textModel else visionModel
        val userContent: Any = if (images.isEmpty()) user else JSONArray().apply {
            put(JSONObject().put("type", "text").put("text", user))
            images.forEach { put(imagePart(it)) }
        }
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", system))
            .put(JSONObject().put("role", "user").put("content", userContent))
        val t0 = System.nanoTime()
        for (attempt in 0..2) {
            val body = JSONObject().put("model", model).put("messages", messages)
                .put("temperature", temperature).put("max_completion_tokens", 4096)
            if (attempt == 0) body.put("response_format", JSONObject().put("type", "json_object"))
            if (attempt == 0 && model.startsWith("qwen/")) body.put("reasoning_effort", "none")
            try {
                val r = request("/chat/completions", body)
                val content = r.getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content", "")
                val json = extractJson(content) ?: throw GroqException("resposta sem JSON: ${content.take(200)}")
                log(String.format(java.util.Locale.US, "Groq (%s) respondeu em %.1f s", model, (System.nanoTime() - t0) / 1e9))
                return json
            } catch (e: GroqException) {
                val m = e.message ?: ""
                if (attempt < 2 && (m.contains("HTTP 400") || m.contains("sem JSON"))) continue
                throw e
            }
        }
        throw GroqException("o Groq não devolveu uma resposta válida")
    }

    private fun extractJson(s: String): JSONObject? {
        val text = s.replace(Regex("(?s)<think>.*?</think>"), "")
        val start = text.indexOf('{')
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until text.length) {
            val c = text[i]
            if (inStr) {
                if (esc) esc = false else if (c == '\\') esc = true else if (c == '"') inStr = false
                continue
            }
            when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return try { JSONObject(text.substring(start, i + 1)) } catch (_: Exception) { null }
                }
            }
        }
        return null
    }
}

// ───────────────────────── o que a IA planeja ─────────────────────────

/** Uma operação de modelagem no volume (veja volume.h). */
class VolumeOpCall(val code: Int, val params: FloatArray, val color: FloatArray? = null, val label: String) {
    companion object {
        const val KEEP_LARGEST = 1
        const val REMOVE_SMALL = 2
        const val FILL_VOIDS = 3
        const val CLOSE = 4
        const val OPEN = 5
        const val SMOOTH = 6
        const val REVOLVE = 7
        const val MIRROR = 8
        const val HOLLOW = 9
        const val PRIMITIVE = 10
        const val SCALE = 11
        const val THICKEN = 12
        const val DETAIL = 13
        const val SCALE_REGION = 14
        val DETAIL_TYPES = listOf("screws", "panels", "grooves", "pistons", "cables", "relief", "sockets")
        val DETAIL_NAMES = listOf("parafusos", "painéis", "ranhuras", "pistões", "cabos", "relevo", "encaixes")
        val REGIONS = listOf("all", "top", "bottom", "front", "back", "right", "left")

        private val SHAPES = listOf("sphere", "box", "cylinder", "capsule", "torus", "cone", "ellipsoid")
        private val SIDES = listOf("+x", "-x", "+y", "-y", "+z", "-z")

        private fun axis(s: String?) = when (s?.lowercase()?.trim()) { "x" -> 0; "z" -> 2; else -> 1 }

        private fun vec(o: JSONObject, key: String, def: FloatArray): FloatArray {
            val a = o.optJSONArray(key) ?: return def
            return FloatArray(def.size) { if (it < a.length()) a.optDouble(it, def[it].toDouble()).toFloat() else def[it] }
        }

        /** Converte uma ação em JSON (vinda do Groq ou do planejador local). Null se não reconhecer. */
        fun parse(o: JSONObject): VolumeOpCall? {
            val op = o.optString("op").lowercase().trim()
            return when (op) {
                "keep_largest" -> VolumeOpCall(KEEP_LARGEST, floatArrayOf(), null, "manter a maior peça")
                "remove_small" -> VolumeOpCall(REMOVE_SMALL, floatArrayOf(o.optDouble("min_fraction", 0.02).toFloat()), null, "remover peças pequenas")
                "fill_voids" -> VolumeOpCall(FILL_VOIDS, floatArrayOf(), null, "preencher bolhas internas")
                "close" -> VolumeOpCall(CLOSE, floatArrayOf(o.optDouble("radius", 0.03).toFloat().coerceIn(0.005f, 0.2f)), null, "fechar furinhos")
                "open" -> VolumeOpCall(OPEN, floatArrayOf(o.optDouble("radius", 0.03).toFloat().coerceIn(0.005f, 0.2f)), null, "remover pontas finas")
                "thicken" -> VolumeOpCall(THICKEN, floatArrayOf(o.optDouble("min_thickness", 0.03).toFloat().coerceIn(0.01f, 0.12f)), null, "engrossar paredes finas")
                "smooth" -> VolumeOpCall(SMOOTH, floatArrayOf(o.optDouble("iterations", 2.0).toFloat().coerceIn(1f, 6f)), null, "suavizar")
                "revolve" -> VolumeOpCall(REVOLVE, floatArrayOf(axis(o.optString("axis", "y")).toFloat(),
                    if (o.optBoolean("keep_details", true)) 1f else 0f), null, "tornar o corpo redondo (revolução)")
                "mirror" -> {
                    val plane = if (o.has("plane") && !o.isNull("plane")) o.optDouble("plane", Double.NaN).toFloat() else Float.NaN
                    val mode = if (o.optString("mode", "average") == "union") 1f else 0f
                    VolumeOpCall(MIRROR, floatArrayOf(axis(o.optString("axis", "x")).toFloat(), plane, mode), null, "espelhar (simetria)")
                }
                "hollow" -> {
                    val side = SIDES.indexOf(o.optString("open", "none").lowercase().trim())
                    VolumeOpCall(HOLLOW, floatArrayOf(o.optDouble("thickness", 0.06).toFloat().coerceIn(0.02f, 0.3f), side.toFloat()),
                        null, "deixar oco" + if (side >= 0) " e aberto em ${SIDES[side]}" else "")
                }
                "add", "subtract", "intersect" -> {
                    val shape = SHAPES.indexOf(o.optString("shape", "sphere").lowercase().trim()).coerceAtLeast(0)
                    val c = vec(o, "center", floatArrayOf(0f, 0f, 0f))
                    val s = vec(o, "size", floatArrayOf(0.2f, 0.2f, 0.2f))
                    val r = vec(o, "rotation", floatArrayOf(0f, 0f, 0f))
                    val opCode = when (op) { "add" -> 0f; "subtract" -> 1f; else -> 2f }
                    val color = o.optJSONArray("color")?.let { vec(o, "color", floatArrayOf(0.7f, 0.7f, 0.7f)) }
                        ?.let { cc -> if (cc.any { it > 1.5f }) FloatArray(3) { cc[it] / 255f } else cc }
                    VolumeOpCall(PRIMITIVE, floatArrayOf(shape.toFloat(), opCode, c[0], c[1], c[2], s[0], s[1], s[2], r[0], r[1], r[2], 0f),
                        color, "$op ${SHAPES[shape]}")
                }
                "scale_region", "scale_part" -> {
                    val c = vec(o, "center", floatArrayOf(0f, 0f, 0f))
                    val sz = vec(o, "size", floatArrayOf(0.2f, 0.2f, 0.2f))
                    val f = if (o.optJSONArray("factor") != null) vec(o, "factor", floatArrayOf(1f, 1f, 1f))
                    else o.optDouble("factor", 1.0).toFloat().let { floatArrayOf(it, it, it) }
                    VolumeOpCall(SCALE_REGION, floatArrayOf(c[0], c[1], c[2], sz[0], sz[1], sz[2],
                        f[0].coerceIn(0.3f, 3f), f[1].coerceIn(0.3f, 3f), f[2].coerceIn(0.3f, 3f)), null, "escalar uma parte")
                }
                "scale" -> VolumeOpCall(SCALE, floatArrayOf(axis(o.optString("axis", "y")).toFloat(),
                    o.optDouble("factor", 1.0).toFloat().coerceIn(0.3f, 3f)), null, "escalar")
                else -> null
            }
        }

        fun parseList(a: JSONArray?): List<VolumeOpCall> =
            if (a == null) emptyList() else (0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let { parse(it) } }
    }
}

/** Uma peça do objeto, para a geração por partes. */
class PartSpec(
    val name: String,
    val neural: Boolean,
    val prompt: String,
    val shape: String,
    val center: FloatArray,
    val size: FloatArray,
    val rotation: FloatArray,
    val color: FloatArray,
    val subtract: Boolean,
)

/** O que a IA entendeu do pedido: o prompt da imagem e como o objeto deve ser. */
class DesignSpec(val json: JSONObject) {
    val objectName get() = json.optString("object", "")
    val imagePrompt get() = json.optString("image_prompt", "")
    val summary get() = json.optString("summary_pt", objectName)
    private val geo get() = json.optJSONObject("geometry") ?: JSONObject()
    val hollow get() = geo.optBoolean("hollow", false)
    val openSide get() = geo.optString("open_side", "none")
    val wallThickness get() = geo.optDouble("wall_thickness", 0.06).toFloat()
    val rotationalBody get() = geo.optBoolean("rotational_body", false)
    val throughHoles get() = geo.optInt("through_holes", -1)
    val mirrorAxis get() = geo.optString("mirror_axis", "none")

    val parts: List<PartSpec>
        get() {
            val a = json.optJSONArray("parts") ?: return emptyList()
            return (0 until a.length()).mapNotNull { i ->
                val p = a.optJSONObject(i) ?: return@mapNotNull null
                fun v(k: String, d: FloatArray) = p.optJSONArray(k)?.let { arr ->
                    FloatArray(d.size) { if (it < arr.length()) arr.optDouble(it, d[it].toDouble()).toFloat() else d[it] }
                } ?: d
                val rawCol = v("color", floatArrayOf(0.7f, 0.7f, 0.7f))
                val col = if (rawCol.any { it > 1.5f }) FloatArray(3) { rawCol[it] / 255f } else rawCol
                PartSpec(
                    name = p.optString("name", "peça ${i + 1}"),
                    neural = p.optString("method", "neural") != "primitive",
                    prompt = p.optString("prompt", ""),
                    shape = p.optString("shape", "box"),
                    center = v("center", floatArrayOf(0f, 0f, 0f)),
                    size = v("size", floatArrayOf(0.3f, 0.3f, 0.3f)),
                    rotation = v("rotation", floatArrayOf(0f, 0f, 0f)),
                    color = col,
                    subtract = p.optString("op", "union") == "subtract",
                )
            }
        }

    // ── plano da IA planejadora ──
    private val plan get() = json.optJSONObject("plan") ?: JSONObject()
    val engine get() = plan.optString("engine", "single")
    val engineReason get() = plan.optString("engine_reason_pt", "")
    val complexity get() = plan.optInt("complexity", 0)

    class Component(val name: String, val articulated: Boolean, val joint: String, val separate: Boolean, val detailed: Boolean)

    val components: List<Component>
        get() {
            val a = plan.optJSONArray("components") ?: return emptyList()
            return (0 until a.length()).mapNotNull { i ->
                val c = a.optJSONObject(i) ?: return@mapNotNull null
                Component(c.optString("name", "peça ${i + 1}"), c.optBoolean("articulated", false), c.optString("joint", "none"),
                    c.optBoolean("separate", false), c.optBoolean("detailed", false))
            }
        }

    /** Detalhes sugeridos (mesmo formato do detalhamento). */
    val plannedDetails: JSONArray? get() = plan.optJSONArray("details")

    fun describePlan(): List<String> {
        val out = ArrayList<String>()
        if (!json.has("plan")) return out
        out.add("motor: " + (if (engine == "parts") "geração por partes" else "objeto inteiro (SF3D)") +
            (if (engineReason.isNotBlank()) " — $engineReason" else "") + (if (complexity > 0) " | complexidade $complexity/5" else ""))
        val comps = components
        if (comps.isNotEmpty()) out.add("${comps.size} componentes: " + comps.joinToString { c ->
            c.name + listOfNotNull(
                if (c.articulated) "articulada" + (if (c.joint != "none") " (${jointName(c.joint)})" else "") else null,
                if (c.separate) "separada" else null,
                if (c.detailed) "detalhe próprio" else null,
            ).let { if (it.isEmpty()) "" else " [" + it.joinToString() + "]" }
        })
        plannedDetails?.let { d ->
            val names = (0 until d.length()).mapNotNull { d.optJSONObject(it) }.map {
                val t = VolumeOpCall.DETAIL_TYPES.indexOf(it.optString("type"))
                (if (t >= 0) VolumeOpCall.DETAIL_NAMES[t] else it.optString("type")) + " em " + it.optString("part", "tudo")
            }
            if (names.isNotEmpty()) out.add("detalhes previstos: " + names.joinToString())
        }
        return out
    }

    private fun jointName(j: String) = when (j) { "hinge" -> "dobradiça"; "ball" -> "esfera"; "slide" -> "deslizante"; else -> j }

    fun describe(): String = buildString {
        append("objeto: ").append(summary)
        if (hollow) append(" | oco, aberto em ").append(openSide)
        if (rotationalBody) append(" | corpo redondo")
        if (throughHoles >= 0) append(" | furos passantes: ").append(throughHoles)
        val p = parts
        if (p.isNotEmpty()) append(" | ").append(p.size).append(" peças: ").append(p.joinToString { it.name })
    }
}

/** Respostas da IA usadas no refinamento inteligente. */
class Review(val score: Float, val ok: Boolean, val issues: List<String>, val actions: List<VolumeOpCall>,
             val regeneratePrompt: String?)

/** Os textos (em inglês, que os modelos seguem melhor) que pedem cada tarefa ao Groq. */
object AiPrompts {
    private const val COORDS = """Coordinate system of the 3D model: y is up, the object fits inside [-1,1]^3 and usually spans about
[-0.85,0.85] on its largest axis, the camera of the reference photo looks along +z (front of the object faces -z),
image right = -x. Sizes are half-extents in these units."""

    private const val OPS = """Available modelling operations (JSON objects in "actions"):
{"op":"keep_largest"} | {"op":"remove_small","min_fraction":0.02} | {"op":"fill_voids"}
{"op":"close","radius":0.03}  (fills small holes/cracks; careful: can close a handle hole if radius is large)
{"op":"open","radius":0.03}   (removes thin spikes and noise)
{"op":"smooth","iterations":2}
{"op":"revolve","axis":"y","keep_details":true}  (makes the main body perfectly round around the axis, keeps handles/spouts)
{"op":"mirror","axis":"x","plane":null,"mode":"average"}  (enforces mirror symmetry; plane null = automatic)
{"op":"hollow","thickness":0.06,"open":"+y"}  (makes it hollow with walls of that thickness, open on that side; open "none" = closed shell)
{"op":"add"|"subtract"|"intersect","shape":"sphere|box|cylinder|capsule|torus|cone|ellipsoid","center":[x,y,z],
 "size":[a,b,c],"rotation":[rx,ry,rz],"color":[r,g,b]}  (cylinder/capsule/cone: size[0]=radius, size[1]=half height,
 axis along local y; torus: size[0]=ring radius, size[1]=tube radius, ring in the local xz plane; cone: size[2]=top radius;
 rotation in degrees XYZ; color 0..1)
{"op":"scale","axis":"y","factor":1.1}
{"op":"thicken","min_thickness":0.03}  (thickens only walls thinner than that, e.g. for 3D printing)
{"op":"scale_region","center":[x,y,z],"size":[a,b,c],"factor":[fx,fy,fz]}  (scales only the material inside that box,
 around its center, e.g. a part: use the part's center and half-size from the parts list; factor 1.3 = 30% bigger)"""

    const val PROMPT_SYSTEM = """You are the prompt and design engine of Gênesis, an Android app that turns a request into a 3D model.
Pipeline: a one-step text-to-image model (SDXS, CLIP text encoder, max ~60 words) draws ONE image, then Stable Fast 3D
reconstructs the 3D object from that single image. Write the image prompt so the reconstruction works:
one complete object, centered, nothing cut off, plain white background, soft even studio light, no text, no people,
no extra objects, no busy patterns. Choose the viewpoint that reveals the shape: a three-quarter view from slightly
above (about 30 degrees) whenever the object has an opening, cavity or top surface (cups, bowls, boxes, vases), so the
opening is visible. Describe color, material and the key parts (e.g. the handle) explicitly.
""" + COORDS + """
Return ONLY a JSON object:
{"object": short English noun,
 "summary_pt": short Brazilian Portuguese description of what will be generated,
 "image_prompt": English prompt for the image model,
 "geometry": {"hollow": bool, "open_side": "+y"|"-y"|"+x"|"-x"|"+z"|"-z"|"none", "wall_thickness": number,
              "rotational_body": bool (main body is round around the vertical axis),
              "mirror_axis": "x"|"z"|"none", "through_holes": integer (e.g. a mug handle = 1)},
 "parts": [{"name": Portuguese name, "method": "neural"|"primitive",
            "prompt": English image prompt for this part alone (only for neural),
            "shape": primitive shape (only for primitive), "center": [x,y,z], "size": [a,b,c],
            "rotation": [rx,ry,rz], "color": [r,g,b], "op": "union"|"subtract"}],
 "plan": {"engine": "single"|"parts", "engine_reason_pt": short Brazilian Portuguese reason, "complexity": 1-5,
          "components": [{"name": Portuguese name, "articulated": bool, "joint": "hinge"|"ball"|"slide"|"none",
                          "separate": bool (should be a separate piece), "detailed": bool (needs its own fine detail)}],
          "details": [{"type": "screws"|"panels"|"grooves"|"pistons"|"cables"|"relief"|"sockets",
                       "part": component name or "all", "region": "all"|"top"|"bottom"|"front"|"back"|"right"|"left",
                       "count": 1-24, "size": "small"|"medium"|"large"}]}}
"parts" describes how to build the object piece by piece (used in part mode): use "neural" for complex organic
pieces and "primitive" for simple geometric ones (legs, rods, plates, holes). Keep 1 to 5 parts, consistent sizes.
"plan" is the planner: list every component the object needs (up to 12), mark which ones are articulated (joints),
which should be separate pieces and which need individual detail. Choose engine "parts" only when the object is an
assembly of clearly distinct pieces that one image would reconstruct badly (e.g. a chair with thin legs, a robot,
furniture, machines with arms); otherwise "single" (organic objects, single bodies, animals, vases, cups).
"details" lists mechanical/surface details that fit the object (empty for organic or smooth objects).
The user may write in Portuguese."""

    fun promptUser(request: String) = "User request: $request"

    const val REVIEW_SYSTEM = """You are the quality inspector of Gênesis, a 3D modelling app. You receive the reference image
(the input of the 3D reconstruction), 4 renders of the generated 3D model (front, side, top, three-quarter, shaded in
its colors on a dark background), measured metrics and, when available, the intended design.
Find concrete geometric errors compared to what the object should be (missing opening or cavity, square body that
should be round, asymmetric parts, wrong proportions, missing or filled holes, blobs, floating pieces, holes in the surface).
Then plan corrective operations that the app can execute on the voxel volume.
""" + COORDS + "\n" + OPS + """
Rules: use measured bounding box and center when placing shapes. Prefer few, safe operations. If the reconstruction is
so wrong that it cannot be fixed with these operations, set "regenerate" with an improved English image prompt
(e.g. a better viewpoint); otherwise null.
Return ONLY JSON: {"score": 0-10 (10 = perfect), "ok": bool, "issues": [short Brazilian Portuguese sentences],
"actions": [operations], "regenerate": null | {"image_prompt": string}}"""

    fun reviewUser(spec: DesignSpec?, metrics: String, request: String?): String = buildString {
        if (!request.isNullOrBlank()) append("User request: ").append(request).append('\n')
        if (spec != null) append("Intended design: ").append(spec.json.toString()).append('\n')
        append("Metrics: ").append(metrics).append('\n')
        append("Image 1 = reference image. Image 2 = renders of the 3D model (top-left front, top-right side, ")
        append("bottom-left top view, bottom-right three-quarter).")
    }

    const val GEOMETRY_SYSTEM = """You are the geometry specialist of Gênesis, a 3D modelling app. You receive the reference image
(when available), 4 renders of the 3D model (front, side, top, three-quarter), the intended design (when available)
and a geometry report measured on the voxel volume and on the mesh: holes in the mesh (border edges), defective
geometry (non-manifold edges, degenerate triangles), overlapping planned parts, thin walls, disconnected pieces and the
bounding box size. The obvious defects were already fixed automatically. Your job: judge the PROPORTIONS and the overall
shape against what the object should be (e.g. legs too short, body too wide, head too big, flattened, stretched), and
check whether any remaining defect needs action.
""" + COORDS + "\n" + OPS + """
Rules: only act on clear problems; prefer "scale" for proportions; never remove intended holes (handles, openings).
Return ONLY JSON: {"proportion_ok": bool, "issues": [short Brazilian Portuguese sentences], "actions": [operations]}"""

    fun geometryUser(spec: DesignSpec?, report: String, request: String?, hasReference: Boolean): String = buildString {
        if (!request.isNullOrBlank()) append("User request: ").append(request).append('\n')
        if (spec != null) append("Intended design: ").append(spec.json.toString()).append('\n')
        append("Geometry report: ").append(report).append('\n')
        append(if (hasReference) "Image 1 = reference image. Image 2 = renders." else "Image 1 = renders.")
        append(" Renders: top-left front, top-right side, bottom-left top view, bottom-right three-quarter.")
    }

    const val DETAIL_SYSTEM = """You are the detailing artist of Gênesis, a 3D modelling app. The 3D model is already generated; you add
fine surface details that the app sculpts into the voxel volume: "screws" (domed screw heads), "panels" (recessed panel
lines with rivets), "grooves" (parallel grooves), "pistons" (hydraulic pistons lying on the surface), "cables" (cables
along the surface with connectors), "relief" (grid of small bumps) and "sockets" (rectangular recesses).
You receive renders of the model, the list of its parts (index, guessed kind, center, size; y is up, the front faces
-z, right = -x) and the request. Choose details that make sense for this object (mechanical, sci-fi, armor, robots,
vehicles and tools get many; organic things like animals, food, plants and vases get few or none). Spread them over
the right parts and regions; do not cover everything. Respect the density the user asked for.
Return ONLY JSON: {"summary_pt": short Brazilian Portuguese sentence, "details": [{"type": one of the 7 types,
"part": part index or -1 for the whole object, "region": "all"|"top"|"bottom"|"front"|"back"|"right"|"left",
"count": 1-24, "size": "small"|"medium"|"large", "reason_pt": short reason}]} with at most 8 entries."""

    fun detailUser(spec: DesignSpec?, request: String?, parts: String, density: String, hasReference: Boolean): String = buildString {
        if (!request.isNullOrBlank()) append("Request: ").append(request).append('\n')
        if (spec != null) {
            append("Design: ").append(spec.summary).append('\n')
            spec.plannedDetails?.let { append("Details suggested by the planner: ").append(it.toString()).append('\n') }
        }
        append("Parts: ").append(parts).append('\n')
        append("Density asked by the user: ").append(density).append('\n')
        append(if (hasReference) "Image 1 = reference image. Image 2 = renders." else "Image 1 = renders.")
    }

    const val PARTS_SYSTEM = """You name the parts of a 3D model for the exploded view of Gênesis, a 3D modelling app.
You receive (optionally) the reference image of the object and 4 renders of the 3D model where each part has a
different flat color (top-left front, top-right side, bottom-left top view, bottom-right three-quarter).
For each part id you get its color, a first guess, its volume share, its center (y is up, the front of the object
faces -z, image left = +x) and in how many separate places it touches the main part (2 = like a handle).
Give each part a short, specific Brazilian Portuguese name (1 to 3 words) that a person would use, e.g. "Corpo",
"Alça", "Tampa", "Bico", "Asa esquerda", "Cabeça", "Perna dianteira". Keep the guess when you are not sure.
Return ONLY JSON: {"parts": [{"id": 1, "name": "..."}]}"""

    fun partsUser(request: String?, parts: String, hasReference: Boolean): String = buildString {
        if (!request.isNullOrBlank()) append("Object: ").append(request).append('\n')
        append("Parts: ").append(parts).append('\n')
        append(if (hasReference) "Image 1 = reference. Image 2 = colored renders." else "Image 1 = colored renders.")
    }
}

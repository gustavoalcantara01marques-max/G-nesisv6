package com.prompt3d.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.Random
import java.util.concurrent.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * v8.1 — Geração na nuvem: o SF3D roda no Space oficial da Stability no Hugging Face (GPU L4)
 * pela API do Gradio. O app só envia a foto e recebe o GLB com textura; nada de código remoto
 * é executado no celular. O endereço pode ser trocado (uma cópia do Space ou um servidor local).
 */
data class CloudSettings(
    val url: String,
    /** Token do Hugging Face (opcional; para Spaces privados ou com cota). */
    val token: String,
    /** "None", "Triangle" ou "Quad" (remalha do SF3D). */
    val remesh: String,
    val texSize: Int,
    /** v10: proporção do objeto na imagem que o SF3D recebe (0,5 a 1,0; padrão 0,85). */
    val fgRatio: Float = 0.85f,
    /** v10: vértices da malha final (-1 = automático; até 20000). */
    val vertexCount: Int = -1,
    /** v10: 0 = remover o fundo no servidor, 1 = no celular (U²-Net), 2 = a imagem já está recortada. */
    val bgMode: Int = 0,
    /** v10: tentativas com proporções diferentes (1 a 3); fica a de melhor qualidade. */
    val tries: Int = 1,
    /** v10: tentar de novo sozinho quando o Space estiver ocupado ou fora do ar (0 a 3 vezes). */
    val retries: Int = 2,
    /** v10: tempo limite de cada geração, em minutos. */
    val timeoutMin: Int = 8,
    /** v10: preparar a imagem (ampliar se for pequena, ajustar contraste, centralizar o objeto). */
    val prepare: Boolean = true,
    /** v10: suavização (preserva quinas) da malha que vem da nuvem: 0 a 3. */
    val smooth: Int = 0,
    /** v10: mostrar a malha original da nuvem (true) ou sempre refazer pelo volume (false). */
    val keepOriginal: Boolean = true,
) {
    val baseUrl get() = url.trim().trimEnd('/').ifBlank { CloudSf3d.OFFICIAL }

    companion object {
        val REMESH = listOf("None", "Triangle", "Quad")
        val REMESH_LABELS = listOf("Nenhuma (padrão do SF3D)", "Triângulos (mais regular)", "Quadrados (para editar em outros apps)")
        val FG_VALUES = listOf(0.6f, 0.7f, 0.75f, 0.8f, 0.85f, 0.9f, 0.95f, 1.0f)
        val VERTEX_VALUES = listOf(-1, 2000, 5000, 8000, 12000, 20000)
        val VERTEX_LABELS = listOf("Automático (padrão)", "2.000 (leve)", "5.000", "8.000", "12.000", "20.000 (máximo)")
        val BG_LABELS = listOf("No servidor (melhor recorte)", "No celular (U²-Net)", "Não remover (imagem já recortada)")
        val TIMEOUTS = listOf(3, 5, 8, 12, 20)

        fun load(ctx: Context): CloudSettings {
            val p = Settings.prefs(ctx)
            return CloudSettings(
                p.getString("cloudUrl", CloudSf3d.OFFICIAL) ?: CloudSf3d.OFFICIAL,
                p.getString("cloudToken", "") ?: "",
                (p.getString("cloudRemesh", "None") ?: "None").let { if (it in REMESH) it else "None" },
                p.getInt("cloudTex", 1024).let { if (it in Settings.TEX_SIZES) it else 1024 },
                p.getFloat("cloudFg", 0.85f).coerceIn(0.5f, 1f),
                p.getInt("cloudVerts", -1).let { if (it in VERTEX_VALUES) it else -1 },
                p.getInt("cloudBg", 0).coerceIn(0, 2),
                p.getInt("cloudTries", 1).coerceIn(1, 3),
                p.getInt("cloudRetries", 2).coerceIn(0, 3),
                p.getInt("cloudTimeout", 8).let { if (it in TIMEOUTS) it else 8 },
                p.getBoolean("cloudPrepare", true),
                p.getInt("cloudSmooth", 0).coerceIn(0, 3),
                p.getBoolean("cloudKeepOriginal", true),
            )
        }

        fun save(ctx: Context, c: CloudSettings) {
            Settings.prefs(ctx).edit()
                .putString("cloudUrl", c.url.trim())
                .putString("cloudToken", c.token.trim())
                .putString("cloudRemesh", c.remesh)
                .putInt("cloudTex", c.texSize)
                .putFloat("cloudFg", c.fgRatio)
                .putInt("cloudVerts", c.vertexCount)
                .putInt("cloudBg", c.bgMode)
                .putInt("cloudTries", c.tries)
                .putInt("cloudRetries", c.retries)
                .putInt("cloudTimeout", c.timeoutMin)
                .putBoolean("cloudPrepare", c.prepare)
                .putInt("cloudSmooth", c.smooth)
                .putBoolean("cloudKeepOriginal", c.keepOriginal)
                .apply()
        }
    }
}

/** Erro da nuvem (rede, fila, Space fora do ar). A mensagem já vem em português. */
class CloudException(msg: String, cause: Throwable? = null, val transient: Boolean = false) : Exception(msg, cause)

/** Cliente da API do Gradio (protocolo de fila) para o Space do SF3D. */
class CloudSf3d(
    private val cfg: CloudSettings,
    private val log: (String) -> Unit,
    private val progress: (Float) -> Unit,
    private val cancelled: () -> Boolean,
) {
    companion object {
        const val OFFICIAL = "https://stabilityai-stable-fast-3d.hf.space"
        private const val MAX_SIDE = 1024
        private const val UA = "Genesis-Android"
    }

    private val root = cfg.baseUrl
    private var prefix = ""
    private val session = java.lang.Long.toHexString(Random().nextLong()).padStart(16, '0').take(11)
    @Volatile private var live: HttpURLConnection? = null
    private var t0 = System.currentTimeMillis()

    private class Fn(val index: Int, val trigger: Int?, val inputs: Int)

    /** Gera o modelo 3D da imagem: devolve os bytes do GLB. */
    fun generate(src: Bitmap, fgRatio: Float = cfg.fgRatio): ByteArray {
        val watcher = Thread {
            while (true) {
                try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                if (cancelled()) { try { live?.disconnect() } catch (_: Exception) { }; break }
            }
        }.apply { isDaemon = true; start() }
        try {
            var attempt = 0
            while (true) {
                val err: CloudException = try {
                    return run(src, fgRatio)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: CloudException) {
                    if (cancelled()) throw CancellationException("cancelado")
                    e
                } catch (e: Exception) {
                    if (cancelled()) throw CancellationException("cancelado")
                    CloudException(friendly(e), e, transient = e is IOException)
                }
                if (!err.transient || attempt >= cfg.retries) throw err
                attempt++
                val wait = 10L * attempt
                log("nuvem: ${err.message}; tentando de novo em $wait s ($attempt de ${cfg.retries})")
                val until = System.currentTimeMillis() + wait * 1000
                while (System.currentTimeMillis() < until) {
                    if (cancelled()) throw CancellationException("cancelado")
                    Thread.sleep(200)
                }
                t0 = System.currentTimeMillis()
            }
        } finally {
            watcher.interrupt()
        }
    }

    /** Confere se o servidor responde e parece ser o SF3D (botão Testar). */
    fun probe(): String = try {
        val config = getJson("/config")
        val fn = findFn(config, "run_button", 7, 6)
        val ver = config.optString("version", "?")
        if (fn == null) "Respondeu (Gradio $ver), mas não parece ser o SF3D"
        else "Servidor ok: SF3D no Gradio $ver"
    } catch (e: CloudException) {
        "Falhou: ${e.message}"
    } catch (e: Exception) {
        "Falhou: ${friendly(e)}"
    }

    private fun friendly(e: Exception): String = when (e) {
        is java.net.UnknownHostException -> "sem internet ou endereço do servidor errado"
        is java.net.SocketTimeoutException -> "o servidor demorou demais para responder"
        is java.net.ConnectException -> "não conectou ao servidor"
        is javax.net.ssl.SSLException -> "falha na conexão segura (${e.message})"
        else -> e.message ?: e.javaClass.simpleName
    }

    private fun check() {
        if (cancelled()) throw CancellationException("cancelado")
        if (System.currentTimeMillis() - t0 > cfg.timeoutMin * 60_000L) throw CloudException("a nuvem passou de ${cfg.timeoutMin} minutos; desisti", transient = true)
    }

    private fun run(src: Bitmap, fg: Float): ByteArray {
        log("nuvem: conectando a $root")
        progress(0.02f)
        val config = getJson("/config")
        prefix = config.optString("api_prefix", "").trimEnd('/')
        val ver = config.optString("version", "?")
        log("nuvem: Gradio $ver" + if (prefix.isNotEmpty()) " ($prefix)" else "")
        val fn = findFn(config, "run_button", 7, 6) ?: throw CloudException("o servidor não parece ser o SF3D (função run_button não encontrada)")
        check()

        val png = encodeImage(src)
        log(String.format(Locale.US, "nuvem: enviando a imagem (%.0f KB)", png.size / 1024f))
        val path = upload(png)
        progress(0.08f)
        val file = JSONObject()
            .put("path", path)
            .put("orig_name", "genesis.png")
            .put("mime_type", "image/png")
            .put("size", png.size)
            .put("meta", JSONObject().put("_type", "gradio.FileData"))

        // 1) recorte: a imagem já recortada (com transparência) vai direto; senão o servidor remove o fundo
        var ready = false
        if (cfg.bgMode != 0 && src.hasAlpha()) {
            val prep = findFn(config, "requires_bg_remove", 2, 6)
            if (prep != null) {
                log("nuvem: usando o recorte feito no celular")
                val o = call(prep, JSONArray().put(file).put(fg.toDouble()), 0.08f, 0.2f)
                ready = buttonValue(o) == "Run"
                if (!ready) log("nuvem: o servidor não viu transparência na imagem; ele vai recortar")
            }
        }
        if (!ready) {
            log("nuvem: removendo o fundo no servidor")
            call(fn, args("Remove Background", file, fg), 0.08f, 0.25f)
        }
        // 2) gera o modelo (SF3D) a partir do estado da sessão
        log("nuvem: gerando o modelo 3D na GPU (SF3D, proporção ${"%.2f".format(Locale.US, fg)}, textura ${cfg.texSize}px" +
            (if (cfg.vertexCount > 0) ", ${cfg.vertexCount} vértices" else "") + (if (cfg.remesh != "None") ", remalha ${cfg.remesh}" else "") + ")")
        val out = call(fn, args("Run", file, fg), 0.25f, 0.85f)
        val glbUrl = findGlb(out) ?: throw CloudException("o servidor terminou sem devolver o GLB")
        check()
        log("nuvem: baixando o modelo")
        val glb = download(glbUrl)
        progress(0.95f)
        if (glb.size < 20 || ByteBuffer.wrap(glb).order(ByteOrder.LITTLE_ENDIAN).int != 0x46546C67) {
            throw CloudException("o arquivo recebido não é um GLB")
        }
        log(String.format(Locale.US, "nuvem: GLB de %.1f MB em %.1f s", glb.size / 1e6, (System.currentTimeMillis() - t0) / 1000f))
        return glb
    }

    /** O texto do botão devolvido pelo servidor ("Run" = imagem pronta, "Remove Background" = precisa recortar). */
    private fun buttonValue(out: JSONArray): String? {
        val first = out.opt(0)
        return when (first) {
            is JSONObject -> first.optString("value", "").ifBlank { null }
            is String -> first
            else -> null
        }
    }

    /** Entradas do run_button: botão, imagem, estado (servidor), proporção, remalha, vértices, textura. */
    private fun args(button: String, file: JSONObject, fg: Float): JSONArray = JSONArray()
        .put(button).put(file).put(JSONObject.NULL).put(fg.toDouble())
        .put(cfg.remesh).put(cfg.vertexCount).put(cfg.texSize)

    private fun findFn(config: JSONObject, name: String, nIn: Int, nOut: Int): Fn? {
        val deps = config.optJSONArray("dependencies") ?: return null
        var byName: Fn? = null
        var byShape: Fn? = null
        for (i in 0 until deps.length()) {
            val d = deps.optJSONObject(i) ?: continue
            val inputs = d.optJSONArray("inputs")?.length() ?: 0
            val outputs = d.optJSONArray("outputs")?.length() ?: 0
            val index = if (d.has("id")) d.optInt("id", i) else i
            val trig = d.optJSONArray("targets")?.optJSONArray(0)?.optInt(0, -1)?.takeIf { it >= 0 }
            val f = Fn(index, trig, inputs)
            val n = d.optString("api_name", "")
            if (n == name || n == "/$name") byName = f
            if (byShape == null && inputs == nIn && outputs == nOut) byShape = f
        }
        return byName ?: if (name == "run_button") byShape else null
    }

    // ───────────────────────── HTTP ─────────────────────────

    private fun open(path: String, method: String = "GET"): HttpURLConnection {
        check()
        val u = if (path.startsWith("http")) path else root + path
        val c = URL(u).openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = 20_000
        c.readTimeout = 60_000
        c.setRequestProperty("User-Agent", UA)
        if (cfg.token.isNotBlank()) c.setRequestProperty("Authorization", "Bearer ${cfg.token.trim()}")
        live = c
        return c
    }

    private fun readAll(s: InputStream): ByteArray = s.use { it.readBytes() }

    private fun body(c: HttpURLConnection, what: String): ByteArray {
        val code = c.responseCode
        if (code !in 200..299) {
            val err = try { c.errorStream?.let { String(readAll(it)).take(200) } } catch (_: Exception) { null }
            throw CloudException(when (code) {
                401, 403 -> "o servidor recusou o acesso ($code): confira o token"
                404 -> "$what não encontrado (404): o Space mudou ou o endereço está errado"
                429 -> "muitas requisições (429): tente mais tarde"
                502, 503, 504 -> "o Space está fora do ar ou dormindo ($code)"
                else -> "$what falhou ($code)" + if (err.isNullOrBlank()) "" else ": $err"
            }, transient = code == 429 || code >= 500)
        }
        return readAll(c.inputStream)
    }

    private fun getJson(path: String): JSONObject {
        val c = open(path)
        try {
            val text = String(body(c, "configuração"))
            return try { JSONObject(text) } catch (e: Exception) {
                throw CloudException("o servidor não respondeu como um app Gradio (o Space pode estar iniciando)", transient = true)
            }
        } finally { c.disconnect() }
    }

    private fun upload(data: ByteArray): String {
        val boundary = "----genesis" + System.nanoTime()
        val c = open("$prefix/upload", "POST")
        c.doOutput = true
        c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
        try {
            c.outputStream.use { os ->
                os.write(("--$boundary\r\nContent-Disposition: form-data; name=\"files\"; filename=\"genesis.png\"\r\n" +
                    "Content-Type: image/png\r\n\r\n").toByteArray())
                os.write(data)
                os.write("\r\n--$boundary--\r\n".toByteArray())
            }
            val arr = JSONArray(String(body(c, "envio da imagem")))
            return arr.optString(0).takeIf { it.isNotBlank() } ?: throw CloudException("o servidor não guardou a imagem")
        } finally { c.disconnect() }
    }

    /** Entra na fila do Gradio e acompanha os eventos até o resultado. */
    private fun call(fn: Fn, data: JSONArray, p0: Float, p1: Float): JSONArray {
        val c = open("$prefix/queue/join", "POST")
        c.doOutput = true
        c.setRequestProperty("Content-Type", "application/json")
        val req = JSONObject().put("data", data).put("event_data", JSONObject.NULL).put("fn_index", fn.index)
            .put("session_hash", session)
        if (fn.trigger != null) req.put("trigger_id", fn.trigger)
        val eventId = try {
            c.outputStream.use { it.write(req.toString().toByteArray()) }
            JSONObject(String(body(c, "fila"))).optString("event_id")
        } finally { c.disconnect() }
        if (eventId.isBlank()) throw CloudException("o servidor não aceitou o pedido na fila")

        val s = open("$prefix/queue/data?session_hash=" + URLEncoder.encode(session, "UTF-8"))
        s.setRequestProperty("Accept", "text/event-stream")
        try {
            val code = s.responseCode
            if (code !in 200..299) body(s, "fila")
            var lastRank = -1
            s.inputStream.bufferedReader().use { r ->
                while (true) {
                    check()
                    val line = r.readLine() ?: throw CloudException("a conexão com o servidor caiu antes do fim", transient = true)
                    if (!line.startsWith("data:")) continue
                    val m = try { JSONObject(line.substring(5).trim()) } catch (_: Exception) { continue }
                    val ev = m.optString("event_id", "")
                    if (ev.isNotEmpty() && ev != eventId) continue
                    when (m.optString("msg")) {
                        "estimation" -> {
                            val rank = m.optInt("rank", -1)
                            if (rank != lastRank && rank >= 0) {
                                lastRank = rank
                                val eta = m.optDouble("rank_eta", -1.0)
                                log("nuvem: na fila, posição ${rank + 1}" + if (eta > 0) String.format(Locale.US, " (~%.0f s)", eta) else "")
                            }
                        }
                        "process_starts" -> progress(p0 + 0.1f * (p1 - p0))
                        "progress" -> progress(p0 + 0.5f * (p1 - p0))
                        "queue_full" -> throw CloudException("a fila do Space está cheia", transient = true)
                        "unexpected_error" -> throw CloudException("erro no servidor: " + m.optString("message", "?"))
                        "process_completed" -> {
                            progress(p1)
                            val out = m.optJSONObject("output") ?: JSONObject()
                            if (!m.optBoolean("success", true) || out.has("error") && !out.isNull("error")) {
                                val msg = out.optString("error", "").ifBlank { m.optString("title", "") }
                                throw CloudException("o servidor deu erro" + if (msg.isNotBlank() && msg != "null") ": $msg" else
                                    " (o Space pode estar sobrecarregado ou ter mudado)")
                            }
                            return out.optJSONArray("data") ?: JSONArray()
                        }
                        "close_stream" -> throw CloudException("o servidor fechou a fila sem resultado")
                    }
                }
            }
        } finally { s.disconnect() }
    }

    /** Procura no resultado um arquivo .glb (FileData do Gradio) e monta o endereço para baixar. */
    private fun findGlb(v: Any?): String? {
        when (v) {
            is JSONObject -> {
                val path = v.optString("path", "")
                val url = v.optString("url", "")
                if (path.endsWith(".glb", true) || url.endsWith(".glb", true)) {
                    return when {
                        url.startsWith("http") -> url
                        url.startsWith("/") -> root + url
                        else -> "$root$prefix/file=$path"
                    }
                }
                val it = v.keys()
                while (it.hasNext()) findGlb(v.opt(it.next()))?.let { return it }
            }
            is JSONArray -> for (i in 0 until v.length()) findGlb(v.opt(i))?.let { return it }
        }
        return null
    }

    private fun download(url: String): ByteArray {
        val c = open(url)
        c.readTimeout = 90_000
        try {
            val len = c.contentLengthLong
            val code = c.responseCode
            if (code !in 200..299) body(c, "download do modelo")
            val out = ByteArrayOutputStream(if (len in 1..200_000_000) len.toInt() else 1 shl 20)
            c.inputStream.use { ins ->
                val buf = ByteArray(64 * 1024)
                var got = 0L
                while (true) {
                    check()
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    got += n
                    if (got > 300_000_000L) throw CloudException("o modelo recebido é grande demais")
                    if (len > 0) progress(0.85f + 0.1f * got / len)
                }
            }
            return out.toByteArray()
        } catch (e: IOException) {
            if (cancelled()) throw CancellationException("cancelado")
            throw e
        } finally { c.disconnect() }
    }

    private fun encodeImage(src: Bitmap): ByteArray {
        val s = min(1f, MAX_SIDE.toFloat() / max(src.width, src.height))
        val b = if (s < 1f) Bitmap.createScaledBitmap(src, max(1, (src.width * s).toInt()), max(1, (src.height * s).toInt()), true) else src
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }
}

/**
 * Leitor de GLB (glTF 2.0 binário) para o modelo que vem da nuvem: posições, normais, UV,
 * índices e a textura base (JPEG/PNG). Aplica as transformações dos nós, corrige a orientação
 * dos triângulos e encaixa o objeto no cubo [-1, 1] da cena (a grade do volume).
 */
object GlbReader {
    class Loaded(val mesh: MeshData, val notes: List<String>)

    private class Prim(val pos: FloatArray, val nor: FloatArray?, val uv: FloatArray?, val col: FloatArray?, val idx: IntArray,
                       val material: Int)

    fun read(bytes: ByteArray, maxTex: Int = 2048, fit: Boolean = true): Loaded {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 20 && b.int == 0x46546C67) { "não é um arquivo GLB" }
        b.int // versão
        val total = min(b.int, bytes.size)
        var json: JSONObject? = null
        var binOff = -1
        var binLen = 0
        var p = 12
        while (p + 8 <= total) {
            val len = b.getInt(p)
            val type = b.getInt(p + 4)
            if (len < 0 || p + 8 + len > total) break
            if (type == 0x4E4F534A) json = JSONObject(String(bytes, p + 8, len, Charsets.UTF_8))
            else if (type == 0x004E4942 && binOff < 0) { binOff = p + 8; binLen = len }
            p += 8 + len
        }
        val j = json ?: error("GLB sem JSON")
        val notes = ArrayList<String>()
        val views = j.optJSONArray("bufferViews") ?: JSONArray()
        val accessors = j.optJSONArray("accessors") ?: JSONArray()

        fun viewBytes(vi: Int): Triple<Int, Int, Int> { // offset, length, stride
            val v = views.getJSONObject(vi)
            require(v.optInt("buffer", 0) == 0 && binOff >= 0) { "GLB com buffer externo" }
            val off = binOff + v.optInt("byteOffset", 0)
            val len = v.getInt("byteLength")
            require(off + len <= binOff + binLen) { "GLB cortado" }
            return Triple(off, len, v.optInt("byteStride", 0))
        }

        fun accessor(ai: Int): Pair<FloatArray, Int> {
            val a = accessors.getJSONObject(ai)
            val comps = when (a.getString("type")) { "SCALAR" -> 1; "VEC2" -> 2; "VEC3" -> 3; "VEC4" -> 4; else -> error("tipo ${a.getString("type")}") }
            val count = a.getInt("count")
            val ct = a.getInt("componentType")
            val size = when (ct) { 5126, 5125 -> 4; 5123, 5122 -> 2; 5121, 5120 -> 1; else -> error("componente $ct") }
            val norm = a.optBoolean("normalized", false)
            val out = FloatArray(count * comps)
            if (!a.has("bufferView")) return Pair(out, comps)
            val (vOff, _, vStride) = viewBytes(a.getInt("bufferView"))
            val stride = if (vStride > 0) vStride else comps * size
            val base = vOff + a.optInt("byteOffset", 0)
            require(count == 0 || base + (count - 1) * stride + comps * size <= bytes.size) { "acessor fora do arquivo" }
            for (i in 0 until count) for (c in 0 until comps) {
                val q = base + i * stride + c * size
                out[i * comps + c] = when (ct) {
                    5126 -> b.getFloat(q)
                    5125 -> (b.getInt(q).toLong() and 0xFFFFFFFFL).toFloat()
                    5123 -> (b.getShort(q).toInt() and 0xFFFF).let { if (norm) it / 65535f else it.toFloat() }
                    5122 -> b.getShort(q).toFloat().let { if (norm) max(it / 32767f, -1f) else it }
                    5121 -> (b.get(q).toInt() and 0xFF).let { if (norm) it / 255f else it.toFloat() }
                    else -> b.get(q).toFloat().let { if (norm) max(it / 127f, -1f) else it }
                }
            }
            return Pair(out, comps)
        }

        fun indices(ai: Int): IntArray {
            val a = accessors.getJSONObject(ai)
            val count = a.getInt("count")
            val ct = a.getInt("componentType")
            val (vOff, _, _) = viewBytes(a.getInt("bufferView"))
            val base = vOff + a.optInt("byteOffset", 0)
            val size = when (ct) { 5125 -> 4; 5123 -> 2; 5121 -> 1; else -> error("índice $ct") }
            require(base + count * size <= bytes.size) { "índices fora do arquivo" }
            return IntArray(count) { i ->
                val q = base + i * size
                when (ct) { 5125 -> b.getInt(q); 5123 -> b.getShort(q).toInt() and 0xFFFF; else -> b.get(q).toInt() and 0xFF }
            }
        }

        // nós: matriz acumulada de cada malha
        val nodes = j.optJSONArray("nodes") ?: JSONArray()
        val meshes = j.optJSONArray("meshes") ?: error("GLB sem malha")
        val placed = ArrayList<Pair<Int, FloatArray>>()
        fun local(n: JSONObject): FloatArray {
            n.optJSONArray("matrix")?.let { m -> if (m.length() == 16) return FloatArray(16) { m.optDouble(it).toFloat() } }
            val t = n.optJSONArray("translation")
            val r = n.optJSONArray("rotation")
            val s = n.optJSONArray("scale")
            val tx = t?.optDouble(0)?.toFloat() ?: 0f; val ty = t?.optDouble(1)?.toFloat() ?: 0f; val tz = t?.optDouble(2)?.toFloat() ?: 0f
            val qx = r?.optDouble(0)?.toFloat() ?: 0f; val qy = r?.optDouble(1)?.toFloat() ?: 0f
            val qz = r?.optDouble(2)?.toFloat() ?: 0f; val qw = r?.optDouble(3)?.toFloat() ?: 1f
            val sx = s?.optDouble(0)?.toFloat() ?: 1f; val sy = s?.optDouble(1)?.toFloat() ?: 1f; val sz = s?.optDouble(2)?.toFloat() ?: 1f
            // coluna principal (glTF)
            return floatArrayOf(
                (1 - 2 * (qy * qy + qz * qz)) * sx, (2 * (qx * qy + qz * qw)) * sx, (2 * (qx * qz - qy * qw)) * sx, 0f,
                (2 * (qx * qy - qz * qw)) * sy, (1 - 2 * (qx * qx + qz * qz)) * sy, (2 * (qy * qz + qx * qw)) * sy, 0f,
                (2 * (qx * qz + qy * qw)) * sz, (2 * (qy * qz - qx * qw)) * sz, (1 - 2 * (qx * qx + qy * qy)) * sz, 0f,
                tx, ty, tz, 1f)
        }
        fun mul(a: FloatArray, c: FloatArray) = FloatArray(16) { k ->
            val col = k / 4; val row = k % 4
            var s = 0f
            for (i in 0 until 4) s += a[i * 4 + row] * c[col * 4 + i]
            s
        }
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f)
        fun visit(ni: Int, parent: FloatArray, depth: Int) {
            if (depth > 32 || ni < 0 || ni >= nodes.length()) return
            val n = nodes.getJSONObject(ni)
            val m = mul(parent, local(n))
            if (n.has("mesh")) placed.add(Pair(n.getInt("mesh"), m))
            n.optJSONArray("children")?.let { ch -> for (i in 0 until ch.length()) visit(ch.optInt(i, -1), m, depth + 1) }
        }
        val scenes = j.optJSONArray("scenes")
        val sceneNodes = scenes?.optJSONObject(j.optInt("scene", 0))?.optJSONArray("nodes")
        if (sceneNodes != null) for (i in 0 until sceneNodes.length()) visit(sceneNodes.optInt(i, -1), identity, 0)
        if (placed.isEmpty()) for (mi in 0 until meshes.length()) placed.add(Pair(mi, identity))

        val prims = ArrayList<Prim>()
        for ((mi, mat) in placed) {
            val ps = meshes.optJSONObject(mi)?.optJSONArray("primitives") ?: continue
            for (k in 0 until ps.length()) {
                val pr = ps.getJSONObject(k)
                if (pr.optInt("mode", 4) != 4) { notes.add("primitiva que não é de triângulos ignorada"); continue }
                val at = pr.getJSONObject("attributes")
                val pos = accessor(at.getInt("POSITION")).first
                val nv = pos.size / 3
                val nor = if (at.has("NORMAL")) accessor(at.getInt("NORMAL")).first else null
                val uv = if (at.has("TEXCOORD_0")) accessor(at.getInt("TEXCOORD_0")).first else null
                val col = if (at.has("COLOR_0")) accessor(at.getInt("COLOR_0")).let { (c, n) ->
                    FloatArray(nv * 3) { i -> c[(i / 3) * n + i % 3] }
                } else null
                val idx = if (pr.has("indices")) indices(pr.getInt("indices")) else IntArray(nv) { it }
                for (i in 0 until nv) {
                    val x = pos[3 * i]; val y = pos[3 * i + 1]; val z = pos[3 * i + 2]
                    pos[3 * i] = mat[0] * x + mat[4] * y + mat[8] * z + mat[12]
                    pos[3 * i + 1] = mat[1] * x + mat[5] * y + mat[9] * z + mat[13]
                    pos[3 * i + 2] = mat[2] * x + mat[6] * y + mat[10] * z + mat[14]
                    if (nor != null) {
                        val a = nor[3 * i]; val c = nor[3 * i + 1]; val d = nor[3 * i + 2]
                        val nx = mat[0] * a + mat[4] * c + mat[8] * d
                        val ny = mat[1] * a + mat[5] * c + mat[9] * d
                        val nz = mat[2] * a + mat[6] * c + mat[10] * d
                        val l = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-12f)
                        nor[3 * i] = nx / l; nor[3 * i + 1] = ny / l; nor[3 * i + 2] = nz / l
                    }
                }
                if (idx.any { it < 0 || it >= nv }) { notes.add("índices inválidos ignorados"); continue }
                prims.add(Prim(pos, nor, uv, col, idx, pr.optInt("material", -1)))
            }
        }
        require(prims.isNotEmpty()) { "o GLB não tem triângulos" }

        // textura base do primeiro material com textura
        val materials = j.optJSONArray("materials") ?: JSONArray()
        var tex: IntArray? = null
        var texSize = 0
        var texMaterial = -2
        var factor = floatArrayOf(1f, 1f, 1f)
        for (pr in prims) {
            val m = materials.optJSONObject(pr.material) ?: continue
            val pbr = m.optJSONObject("pbrMetallicRoughness") ?: continue
            pbr.optJSONArray("baseColorFactor")?.let { f -> factor = FloatArray(3) { f.optDouble(it, 1.0).toFloat() } }
            val ti = pbr.optJSONObject("baseColorTexture")?.optInt("index", -1) ?: -1
            if (ti < 0 || pr.uv == null) continue
            val src = j.optJSONArray("textures")?.optJSONObject(ti)?.optInt("source", -1) ?: -1
            val img = j.optJSONArray("images")?.optJSONObject(src) ?: continue
            val data: ByteArray? = when {
                img.has("bufferView") -> viewBytes(img.getInt("bufferView")).let { (o, l, _) -> bytes.copyOfRange(o, o + l) }
                img.optString("uri").startsWith("data:") -> android.util.Base64.decode(img.getString("uri").substringAfter(","), 0)
                else -> null
            }
            val bmp = data?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } ?: continue
            val s = min(maxTex, max(bmp.width, bmp.height)).coerceAtLeast(16)
            val sq = if (bmp.width == s && bmp.height == s) bmp else Bitmap.createScaledBitmap(bmp, s, s, true)
            val px = IntArray(s * s)
            sq.getPixels(px, 0, s, 0, 0, s, s)
            tex = px
            texSize = s
            texMaterial = pr.material
            break
        }
        if (prims.size > 1) notes.add("${prims.size} partes juntadas numa malha")

        // junta as primitivas
        val nv = prims.sumOf { it.pos.size / 3 }
        val ni = prims.sumOf { it.idx.size }
        val pos = FloatArray(nv * 3)
        val nor = FloatArray(nv * 3)
        val col = FloatArray(nv * 3) { 0.72f }
        val uvs = if (tex != null) FloatArray(nv * 2) else null
        val idx = IntArray(ni)
        var vo = 0
        var io = 0
        var haveNormals = true
        for (pr in prims) {
            val n = pr.pos.size / 3
            System.arraycopy(pr.pos, 0, pos, 3 * vo, 3 * n)
            if (pr.nor != null) System.arraycopy(pr.nor, 0, nor, 3 * vo, 3 * n) else haveNormals = false
            if (uvs != null && pr.uv != null && pr.material == texMaterial) System.arraycopy(pr.uv, 0, uvs, 2 * vo, 2 * n)
            for (i in 0 until n) for (c in 0 until 3) {
                col[3 * (vo + i) + c] = when {
                    tex != null && pr.uv != null && pr.material == texMaterial ->
                        sample(tex, texSize, pr.uv[2 * i], pr.uv[2 * i + 1], c) * factor[c]
                    pr.col != null -> pr.col[3 * i + c]
                    else -> materials.optJSONObject(pr.material)?.optJSONObject("pbrMetallicRoughness")
                        ?.optJSONArray("baseColorFactor")?.optDouble(c, 0.72)?.toFloat() ?: 0.72f
                }.coerceIn(0f, 1f)
            }
            for (k in pr.idx.indices) idx[io + k] = pr.idx[k] + vo
            vo += n
            io += pr.idx.size
        }

        // orientação: volume com sinal positivo = triângulos no sentido anti-horário vistos de fora
        var vol = 0.0
        for (t in 0 until ni / 3) {
            val a = 3 * idx[3 * t]; val bb = 3 * idx[3 * t + 1]; val c = 3 * idx[3 * t + 2]
            vol += pos[a] * (pos[bb + 1] * pos[c + 2] - pos[bb + 2] * pos[c + 1]) -
                pos[a + 1] * (pos[bb] * pos[c + 2] - pos[bb + 2] * pos[c]) +
                pos[a + 2] * (pos[bb] * pos[c + 1] - pos[bb + 1] * pos[c])
        }
        if (vol < 0) {
            for (t in 0 until ni / 3) { val x = idx[3 * t + 1]; idx[3 * t + 1] = idx[3 * t + 2]; idx[3 * t + 2] = x }
            notes.add("triângulos virados para dentro: corrigido")
        }
        // normais: recalcula se faltarem ou se apontarem para dentro
        val face = faceNormals(pos, idx)
        var agree = 0.0
        if (haveNormals) for (v in 0 until nv) agree += nor[3 * v] * face[3 * v] + nor[3 * v + 1] * face[3 * v + 1] + nor[3 * v + 2] * face[3 * v + 2]
        if (!haveNormals || agree < 0) System.arraycopy(face, 0, nor, 0, nor.size)

        // encaixa na grade da cena (o SF3D já usa y para cima e z para a câmera, como o app)
        var lo = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        var hi = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        for (v in 0 until nv) for (d in 0 until 3) { lo[d] = min(lo[d], pos[3 * v + d]); hi[d] = max(hi[d], pos[3 * v + d]) }
        var reach = 0f
        for (d in 0 until 3) reach = max(reach, max(abs(lo[d]), abs(hi[d])))
        if (fit && (reach > 0.95f || reach < 0.3f)) {
            val c = FloatArray(3) { (lo[it] + hi[it]) / 2 }
            var half = 1e-6f
            for (d in 0 until 3) half = max(half, (hi[d] - lo[d]) / 2)
            val s = 0.85f / half
            for (v in 0 until nv) for (d in 0 until 3) pos[3 * v + d] = (pos[3 * v + d] - c[d]) * s
            notes.add(String.format(Locale.US, "tamanho ajustado à grade (x%.2f)", s))
        }
        val mesh = if (tex != null && uvs != null) MeshData(pos, nor, col, idx, uvs, tex, texSize) else MeshData(pos, nor, col, idx)
        return Loaded(mesh, notes)
    }

    /** Normal por vértice (soma das faces ponderada pela área). */
    fun faceNormals(pos: FloatArray, idx: IntArray): FloatArray {
        val n = FloatArray(pos.size)
        for (t in 0 until idx.size / 3) {
            val a = 3 * idx[3 * t]; val b = 3 * idx[3 * t + 1]; val c = 3 * idx[3 * t + 2]
            val ux = pos[b] - pos[a]; val uy = pos[b + 1] - pos[a + 1]; val uz = pos[b + 2] - pos[a + 2]
            val vx = pos[c] - pos[a]; val vy = pos[c + 1] - pos[a + 1]; val vz = pos[c + 2] - pos[a + 2]
            val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
            for (q in intArrayOf(a, b, c)) { n[q] += nx; n[q + 1] += ny; n[q + 2] += nz }
        }
        for (v in 0 until n.size / 3) {
            val l = sqrt(n[3 * v] * n[3 * v] + n[3 * v + 1] * n[3 * v + 1] + n[3 * v + 2] * n[3 * v + 2])
            if (l > 1e-12f) { n[3 * v] /= l; n[3 * v + 1] /= l; n[3 * v + 2] /= l } else n[3 * v + 1] = 1f
        }
        return n
    }

    /** Cor (0..1) de um canal da textura no ponto (u, v), bilinear, com a linha 0 = v 0. */
    fun sample(tex: IntArray, size: Int, u: Float, v: Float, ch: Int): Float {
        fun wrap(t: Float) = (t - kotlin.math.floor(t)).let { if (t == 1f) 1f else it }
        val x = wrap(u) * (size - 1)
        val y = wrap(v) * (size - 1)
        val x0 = x.toInt().coerceIn(0, size - 1); val y0 = y.toInt().coerceIn(0, size - 1)
        val x1 = min(x0 + 1, size - 1); val y1 = min(y0 + 1, size - 1)
        val fx = x - x0; val fy = y - y0
        val sh = 16 - 8 * ch
        fun c(xx: Int, yy: Int) = ((tex[yy * size + xx] shr sh) and 255) / 255f
        return (c(x0, y0) * (1 - fx) + c(x1, y0) * fx) * (1 - fy) + (c(x0, y1) * (1 - fx) + c(x1, y1) * fx) * fy
    }

    /**
     * Nuvem densa de pontos coloridos sobre a superfície com textura: as cores do volume (Refinar,
     * peças, textura do app) saem da textura e não só dos vértices, que no SF3D são poucos.
     */
    fun colorCloud(m: MeshData, points: Int = 150_000): MeshData {
        val tex = m.texture
        val uv = m.uvs
        if (tex == null || uv == null || m.texSize <= 0 || m.triangleCount == 0) return m
        val p = m.positions
        val idx = m.indices
        val nt = m.triangleCount
        val cum = DoubleArray(nt)
        var acc = 0.0
        for (t in 0 until nt) {
            val a = 3 * idx[3 * t]; val b = 3 * idx[3 * t + 1]; val c = 3 * idx[3 * t + 2]
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]; val vy = p[c + 1] - p[a + 1]; val vz = p[c + 2] - p[a + 2]
            val nx = uy * vz - uz * vy; val ny = uz * vx - ux * vz; val nz = ux * vy - uy * vx
            acc += sqrt((nx * nx + ny * ny + nz * nz).toDouble())
            cum[t] = acc
        }
        if (acc <= 0) return m
        val n = points + m.vertexCount
        val pos = FloatArray(3 * n)
        val col = FloatArray(3 * n)
        System.arraycopy(p, 0, pos, 0, p.size)
        System.arraycopy(m.colors, 0, col, 0, m.colors.size)
        val rnd = Random(7)
        for (q in m.vertexCount until n) {
            val r = rnd.nextDouble() * acc
            var lo = 0; var hi = nt - 1
            while (lo < hi) { val mid = (lo + hi) ushr 1; if (cum[mid] < r) lo = mid + 1 else hi = mid }
            var s1 = rnd.nextFloat(); var s2 = rnd.nextFloat()
            if (s1 + s2 > 1f) { s1 = 1f - s1; s2 = 1f - s2 }
            val s0 = 1f - s1 - s2
            val ia = idx[3 * lo]; val ib = idx[3 * lo + 1]; val ic = idx[3 * lo + 2]
            for (d in 0 until 3) pos[3 * q + d] = s0 * p[3 * ia + d] + s1 * p[3 * ib + d] + s2 * p[3 * ic + d]
            val u = s0 * uv[2 * ia] + s1 * uv[2 * ib] + s2 * uv[2 * ic]
            val v = s0 * uv[2 * ia + 1] + s1 * uv[2 * ib + 1] + s2 * uv[2 * ic + 1]
            for (c in 0 until 3) col[3 * q + c] = sample(tex, m.texSize, u, v, c)
        }
        return MeshData(pos, FloatArray(3 * n), col, IntArray(0))
    }
}

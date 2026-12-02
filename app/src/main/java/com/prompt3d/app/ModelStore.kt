package com.prompt3d.app

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * Baixa modelos grandes das Releases do repositório (uma vez só) e confere pelo tamanho.
 * Arquivos maiores que o limite de 2 GB do GitHub vêm em partes (.part0, .part1...) e são
 * juntados durante o download, sem ocupar espaço em dobro.
 */
class ModelStore(
    private val ctx: Context,
    private val log: (String) -> Unit,
    private val isCancelled: () -> Boolean,
) {
    /** Manifesto simples: "nome tamanho" por linha (SDXS). */
    class Manifest(val files: List<Pair<String, Long>>)

    /** Arquivo da release: nome final, tamanho e quantas partes (0 = arquivo único). */
    class RemoteFile(val name: String, val size: Long, val parts: Int)

    /** Uma precisão do encoder do SF3D. */
    class Variant(val name: String, val iou: Float, val pcSeconds: Float, val files: List<String>)

    class Sf3dManifest(
        val values: Map<String, List<String>>,
        val files: Map<String, RemoteFile>,
        val variants: List<Variant>,
    ) {
        fun int(k: String, d: Int) = values[k]?.firstOrNull()?.toIntOrNull() ?: d
        fun float(k: String, d: Float) = values[k]?.firstOrNull()?.toFloatOrNull() ?: d
        val partSize get() = values["partsize"]?.firstOrNull()?.toLongOrNull() ?: 1_900_000_000L
        val recommended get() = values["recommended"]?.firstOrNull() ?: "int8"
        fun triplaneShape(): LongArray? = values["triplane"]?.map { it.toLong() }?.toLongArray()
        fun variant(name: String) = variants.firstOrNull { it.name == name }
    }

    fun manifest(asset: String): Manifest? = try {
        val files = ArrayList<Pair<String, Long>>()
        ctx.assets.open(asset).bufferedReader().readLines().filter { it.isNotBlank() }.forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            val size = if (p.size == 2) p[1].toLongOrNull() else null
            if (size != null && p[0].contains('.')) files.add(Pair(p[0], size))
        }
        Manifest(files)
    } catch (e: Exception) {
        null
    }

    fun sf3dManifest(asset: String): Sf3dManifest? = try {
        val values = HashMap<String, List<String>>()
        val files = HashMap<String, RemoteFile>()
        val variants = ArrayList<Variant>()
        ctx.assets.open(asset).bufferedReader().readLines().filter { it.isNotBlank() }.forEach { line ->
            val p = line.trim().split(Regex("\\s+"))
            when (p[0]) {
                "file" -> if (p.size >= 4) files[p[1]] = RemoteFile(p[1], p[2].toLong(), p[3].toInt())
                "variant" -> if (p.size >= 5) variants.add(Variant(p[1], p[2].toFloat(), p[3].toFloat(), p.drop(4)))
                else -> values[p[0]] = p.drop(1)
            }
        }
        Sf3dManifest(values, files, variants)
    } catch (e: Exception) {
        log("manifesto $asset inválido: ${e.message}")
        null
    }

    fun dir(name: String): File = File(ctx.filesDir, name).apply { mkdirs() }

    fun isReady(m: Manifest, dir: File) = m.files.all { (n, s) -> File(dir, n).length() == s }

    fun isReady(m: Sf3dManifest, v: Variant, dir: File) =
        v.files.all { n -> m.files[n]?.let { File(dir, n).length() == it.size } ?: false }

    fun ensure(release: String, m: Manifest, dir: File, progress: (Float) -> Unit = {}) {
        val total = m.files.sumOf { it.second }.coerceAtLeast(1)
        var before = 0L
        for ((name, size) in m.files) {
            val f = File(dir, name)
            if (f.length() == size) { before += size; continue }
            val tmp = File(dir, "$name.baixando")
            tmp.delete()
            download(BuildConfig.RELEASES_URL + release + "/" + name, tmp, size, 0L, size) { done ->
                progress((before + done).toFloat() / total)
            }
            finish(tmp, f, size)
            before += size
        }
        progress(1f)
    }

    /** Baixa os arquivos de uma precisão do SF3D (juntando partes), apagando as outras precisões. */
    fun ensure(release: String, m: Sf3dManifest, v: Variant, dir: File, progress: (Float) -> Unit = {}) {
        // libera espaço: os encoders têm de 0,4 a 3 GB cada
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith("encoder_") && !f.name.startsWith("encoder_${v.name}.")) {
                log("apagando ${f.name} para liberar espaço")
                f.delete()
            }
        }
        val list = v.files.mapNotNull { m.files[it] }
        val total = list.sumOf { it.size }.coerceAtLeast(1)
        var before = 0L
        for (rf in list) {
            val f = File(dir, rf.name)
            if (f.length() == rf.size) { before += rf.size; continue }
            val tmp = File(dir, rf.name + ".baixando")
            if (rf.parts == 0) {
                tmp.delete()
                download(BuildConfig.RELEASES_URL + release + "/" + rf.name, tmp, rf.size, 0L, rf.size) { done ->
                    progress((before + done).toFloat() / total)
                }
            } else {
                // retoma de onde parou, parte por parte
                var offset = 0L
                for (i in 0 until rf.parts) {
                    val partLen = minOf(m.partSize, rf.size - offset)
                    if (tmp.length() >= offset + partLen) { offset += partLen; continue }
                    if (tmp.length() != offset) {
                        // parte incompleta: corta o arquivo no inicio dela
                        java.io.RandomAccessFile(tmp, "rw").use { it.setLength(offset) }
                    }
                    val base = before + offset
                    download(BuildConfig.RELEASES_URL + release + "/" + rf.name + ".part" + i, tmp, partLen, offset, rf.size) { done ->
                        progress((base + done).toFloat() / total)
                    }
                    offset += partLen
                }
            }
            finish(tmp, f, rf.size)
            before += rf.size
        }
        progress(1f)
    }

    private fun finish(tmp: File, dest: File, size: Long) {
        if (tmp.length() != size) {
            tmp.delete()
            error("download de ${dest.name} incompleto, tente de novo")
        }
        dest.delete()
        if (!tmp.renameTo(dest)) error("não consegui salvar ${dest.name}")
    }

    /** Baixa url e acrescenta ao fim de dest (que deve ter exatamente "offset" bytes). */
    private fun download(url: String, dest: File, size: Long, offset: Long, totalForLog: Long, onBytes: (Long) -> Unit) {
        val free = dest.parentFile?.usableSpace ?: Long.MAX_VALUE
        if (free < size + 200_000_000L) {
            error(String.format(Locale.US, "espaço insuficiente: precisa de %.1f GB livres, há %.1f GB", size / 1e9, free / 1e9))
        }
        log(String.format(Locale.US, "baixando %s (%.0f MB)...", url.substringAfterLast('/'), size / 1e6))
        val t0 = System.nanoTime()
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        try {
            val code = conn.responseCode
            if (code != 200) {
                error("download falhou (HTTP $code). O repositório precisa ser público e a release precisa existir.\n$url")
            }
            conn.inputStream.use { input ->
                FileOutputStream(dest, offset > 0).use { out ->
                    val buf = ByteArray(1 shl 20)
                    var done = 0L
                    var nextLog = 0.1
                    while (true) {
                        if (isCancelled()) throw CancellationException("cancelado")
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        onBytes(done)
                        if (done.toDouble() / size >= nextLog) {
                            log("  ${(offset + done) * 100 / totalForLog}%")
                            nextLog += 0.1
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
        log(String.format(Locale.US, "  ok em %.0f s", (System.nanoTime() - t0) / 1e9))
    }
}

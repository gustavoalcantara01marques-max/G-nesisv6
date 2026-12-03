package com.prompt3d.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/** Modelos gerados ficam salvos no aparelho: malha + peças + miniatura + descrição. */
class Gallery(ctx: Context) {
    class Entry(val dir: File, val label: String, val time: Long) {
        val title: String
            get() = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(time)) + "  " + label
        val hasParts get() = File(dir, "pecas.json").exists()
        /** v8: tem o projeto (volume + plano das IAs), dá para continuar refinando. */
        val hasProject get() = ProjectIO.hasProject(dir)
        val sizeMb get() = (ProjectIO.dirSize(dir) / 1_000_000).toInt()
    }

    class Loaded(val mesh: MeshData, val preview: Bitmap?, val parts: List<PartMesh>?)

    private val root = File(ctx.filesDir, "galeria").apply { mkdirs() }

    fun save(mesh: MeshData, preview: Bitmap?, label: String, parts: List<PartMesh>?, project: ((File) -> Unit)? = null): Entry {
        var t = System.currentTimeMillis()
        while (File(root, t.toString()).exists()) t++
        val d = File(root, t.toString()).apply { mkdirs() }
        mesh.save(File(d, "malha.bin"))
        if (mesh.hasTexture) MeshData.saveTexture(mesh, d)
        preview?.let { b -> File(d, "previa.jpg").outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 85, it) } }
        try {
            val thumb = renderThumbnail(mesh)
            File(d, "miniatura.png").outputStream().use { thumb.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } catch (_: Throwable) {
        }
        File(d, "info.txt").writeText(label)
        val e = Entry(d, label, t)
        if (!parts.isNullOrEmpty()) saveParts(e, parts)
        if (project != null) {
            try {
                project(d)
            } catch (_: Throwable) {
                File(d, "projeto").deleteRecursively()
            }
        }
        return e
    }

    fun saveParts(e: Entry, parts: List<PartMesh>) {
        val d = File(e.dir, "pecas")
        d.deleteRecursively()
        d.mkdirs()
        val arr = JSONArray()
        parts.forEachIndexed { i, p ->
            p.mesh.save(File(d, "$i.bin"))
            // v8: textura de cada peça (visão explodida com textura)
            if (p.mesh.hasTexture) MeshData.saveTexture(p.mesh, File(d, "$i").apply { mkdirs() })
            val info = JSONArray()
            for (v in p.info) info.put(v.toDouble())
            arr.put(JSONObject().put("name", p.name).put("info", info))
        }
        File(e.dir, "pecas.json").writeText(arr.toString())
    }

    fun list(): List<Entry> = (root.listFiles() ?: emptyArray())
        .filter { File(it, "malha.bin").exists() }
        .mapNotNull { d ->
            val t = d.name.toLongOrNull() ?: return@mapNotNull null
            Entry(d, File(d, "info.txt").takeIf { it.exists() }?.readText() ?: "", t)
        }
        .sortedByDescending { it.time }

    fun load(e: Entry): Loaded {
        val mesh = MeshData.withTexture(MeshData.load(File(e.dir, "malha.bin")), e.dir)
        val prev = File(e.dir, "previa.jpg").takeIf { it.exists() }?.let { BitmapFactory.decodeFile(it.absolutePath) }
        var parts: List<PartMesh>? = null
        try {
            val j = File(e.dir, "pecas.json")
            if (j.exists()) {
                val arr = JSONArray(j.readText())
                parts = (0 until arr.length()).map { i ->
                    val o = arr.getJSONObject(i)
                    val ia = o.getJSONArray("info")
                    val info = FloatArray(PartMesh.INFO) { if (it < ia.length()) ia.optDouble(it, 0.0).toFloat() else 0f }
                    val pd = File(e.dir, "pecas")
                    PartMesh(o.optString("name", "Peça ${i + 1}"), MeshData.withTexture(MeshData.load(File(pd, "$i.bin")), File(pd, "$i")), info)
                }
            }
        } catch (_: Exception) {
            parts = null
        }
        return Loaded(mesh, prev, parts)
    }

    /** Miniatura para "Modelos Recentes": o modelo renderizado ou, se não houver, a imagem de entrada. */
    fun thumbnail(e: Entry, size: Int = 256): Bitmap? {
        val f = File(e.dir, "miniatura.png").takeIf { it.exists() } ?: File(e.dir, "previa.jpg").takeIf { it.exists() } ?: return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= size && o.outHeight / (sample * 2) >= size) sample *= 2
        return BitmapFactory.decodeFile(f.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    fun delete(e: Entry) {
        e.dir.deleteRecursively()
    }

    companion object {
        /** O modelo em três-quartos, com fundo transparente. */
        fun renderThumbnail(mesh: MeshData, tile: Int = 256): Bitmap {
            val px = NativeMesh.renderViews(mesh.positions, mesh.normals, mesh.colors, mesh.indices, tile, floatArrayOf(215f, 22f), 1)
                ?: IntArray(tile * tile)
            for (i in px.indices) if (px[i] == BACKGROUND) px[i] = 0
            return Bitmap.createBitmap(px, tile, tile, Bitmap.Config.ARGB_8888)
        }

        private const val BACKGROUND = 0xFF26262E.toInt()
    }
}

/** Tradução offline português -> inglês (ML Kit; o modelo de ~30 MB é baixado uma vez). */
object PromptTranslator {
    fun toEnglish(text: String, log: (String) -> Unit): String = try {
        val t = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.PORTUGUESE)
                .setTargetLanguage(TranslateLanguage.ENGLISH)
                .build(),
        )
        try {
            Tasks.await(t.downloadModelIfNeeded(DownloadConditions.Builder().build()), 180, TimeUnit.SECONDS)
            Tasks.await(t.translate(text), 30, TimeUnit.SECONDS)
        } finally {
            t.close()
        }
    } catch (e: Exception) {
        log("tradução indisponível (${e.javaClass.simpleName}), usando o texto original")
        text
    }
}

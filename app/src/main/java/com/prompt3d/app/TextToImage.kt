package com.prompt3d.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Debug
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Locale
import java.util.Random
import java.util.concurrent.CancellationException

/**
 * Fase 2: texto -> imagem com o SDXS-512-DreamShaper (1 passo).
 * Os modelos sao baixados uma vez da Release "modelos-sdxs-v1" e depois tudo roda offline.
 */
class TextToImage(
    private val ctx: Context,
    private val pipeline: Pipeline,
    private val log: (String) -> Unit,
) {
    companion object {
        const val THREADS = 4
        const val LATENT = 64
        const val RELEASE = "modelos-sdxs-v1"
        /** Sufixo que empurra o gerador para o tipo de imagem que o SF3D entende melhor (quando a IA não escreveu o prompt). */
        const val SUFFIX = ", single object, centered, full view, isolated on plain white background, " +
            "three-quarter view from slightly above, product photo, soft studio lighting"
    }

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val dir get() = pipeline.store.dir("sd")
    private val tokenizer by lazy {
        ClipTokenizer(
            ctx.assets.open("sd/vocab.txt").bufferedReader(Charsets.UTF_8).readLines(),
            ctx.assets.open("sd/merges.txt").bufferedReader(Charsets.UTF_8).readLines(),
        )
    }

    private inline fun <T> stage(name: String, block: () -> T): T {
        pipeline.checkCancel()
        val t0 = System.nanoTime()
        val r = block()
        log(String.format(Locale.US, "%-26s %7.0f ms | RAM %d MB", name, (System.nanoTime() - t0) / 1e6,
            Debug.getPss() / 1024))
        return r
    }

    private fun manifest() = pipeline.store.manifest("sd/sd_manifest.txt")
        ?: error("este APK foi compilado sem o SDXS (veja o log do GitHub)")

    fun ensureModels(progress: (Float) -> Unit) {
        val m = manifest()
        if (!pipeline.store.isReady(m, dir)) pipeline.store.ensure(RELEASE, m, dir, progress)
    }

    /** v8: pesos por mmap (o SDXS tem os pesos dentro do .onnx: o app separa o grafo uma vez). */
    private fun session(name: String): LoadedSession =
        ModelLoader.open(ctx, env, File(dir, name), ModelLoader.cpuOptions(pipeline.threads()),
            Settings.options(ctx).mmap, name.removeSuffix(".onnx"), log)

    private fun runFloat(s: OrtSession, inputs: Map<String, OnnxTensor>): Pair<FloatArray, LongArray> {
        val ro = OrtSession.RunOptions()
        val watcher = Thread {
            // vigia o botao Cancelar enquanto a rede roda
            try {
                while (!Thread.currentThread().isInterrupted) {
                    if (isCancelled()) { ro.setTerminate(true); break }
                    Thread.sleep(100)
                }
            } catch (_: InterruptedException) { }
        }
        watcher.start()
        try {
            return s.run(inputs, ro).use { out ->
                val t = out.get(0) as OnnxTensor
                val fb = t.floatBuffer
                Pair(FloatArray(fb.remaining()).also { fb.get(it) }, t.info.shape)
            }
        } catch (e: Exception) {
            if (isCancelled()) throw CancellationException("cancelado")
            throw e
        } finally {
            watcher.interrupt()
            ro.close()
        }
    }

    private fun isCancelled() = try { pipeline.checkCancel(); false } catch (_: CancellationException) { true }

    /** v9: cache de imagens: o mesmo pedido (texto + semente) reaproveita a imagem já gerada. */
    private fun cacheFile(full: String, seed: Long): File {
        val key = java.security.MessageDigest.getInstance("SHA-256").digest("sdxs|$seed|$full".toByteArray())
            .joinToString("") { "%02x".format(it) }.take(32)
        return File(File(ctx.cacheDir, "imagens"), "$key.png")
    }

    fun generate(prompt: String, seed: Long, addSuffix: Boolean, progress: (Float) -> Unit): Bitmap {
        val full = if (addSuffix) prompt.trim() + SUFFIX else prompt.trim()
        val useCache = Settings.options(ctx).imageCache
        val cf = cacheFile(full, seed)
        if (useCache && cf.exists()) {
            android.graphics.BitmapFactory.decodeFile(cf.absolutePath)?.let {
                cf.setLastModified(System.currentTimeMillis())
                log("── texto→imagem: mesma imagem de antes (cache, semente $seed) ──")
                progress(1f)
                return it
            }
        }
        val out = generateNew(full, seed, progress)
        if (useCache) try {
            cf.parentFile?.mkdirs()
            cf.outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
            // guarda só as 40 mais recentes
            cf.parentFile?.listFiles()?.sortedByDescending { it.lastModified() }?.drop(40)?.forEach { it.delete() }
        } catch (_: Exception) {
        }
        return out
    }

    private fun generateNew(full: String, seed: Long, progress: (Float) -> Unit): Bitmap {
        log("── texto→imagem (semente $seed) ──")
        pipeline.coolDown()
        val ids = stage("tokenizar") { tokenizer.encode(full) }

        // Cada parte e carregada, usada e liberada: nunca ha dois modelos na RAM.
        val (emb, embShape) = stage("texto (CLIP)") {
            session("sd_text.onnx").use { s ->
                OnnxTensor.createTensor(env, LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() }),
                    longArrayOf(1, ids.size.toLong())).use { t -> runFloat(s.session, mapOf("input_ids" to t)) }
            }
        }
        progress(0.2f)

        val rnd = Random(seed)
        val noise = FloatArray(4 * LATENT * LATENT) { rnd.nextGaussian().toFloat() }
        val (lat, latShape) = stage("UNet (1 passo)") {
            session("sd_unet.onnx").use { s ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(noise), longArrayOf(1, 4, LATENT.toLong(), LATENT.toLong())).use { n ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(emb), embShape).use { e ->
                        runFloat(s.session, mapOf("noise" to n, "text_emb" to e))
                    }
                }
            }
        }
        progress(0.85f)

        val (img, imgShape) = stage("decodificar (TAESD)") {
            session("sd_vae.onnx").use { s ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(lat), latShape).use { l ->
                    runFloat(s.session, mapOf("latents" to l))
                }
            }
        }
        progress(1f)

        val h = imgShape[2].toInt()
        val w = imgShape[3].toInt()
        val n = w * h
        val px = IntArray(n) { q ->
            val r = (img[q] * 255f).toInt().coerceIn(0, 255)
            val g = (img[n + q] * 255f).toInt().coerceIn(0, 255)
            val b = (img[2 * n + q] * 255f).toInt().coerceIn(0, 255)
            Color.rgb(r, g, b)
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    }
}

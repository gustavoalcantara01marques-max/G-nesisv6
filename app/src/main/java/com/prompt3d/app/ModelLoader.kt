package com.prompt3d.app

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.EnumSet
import java.util.Locale

/** Sessão ONNX e o que precisa viver junto com ela (pesos mapeados do disco). */
class LoadedSession(
    val session: OrtSession,
    private val options: OrtSession.SessionOptions,
    private val tensors: List<OnnxTensor>,
    /** Bytes de pesos lidos direto do arquivo (mmap). 0 = carregamento normal. */
    val mappedBytes: Long,
    val nnapi: Boolean,
) : AutoCloseable {
    override fun close() {
        try { session.close() } catch (_: Exception) { }
        tensors.forEach { try { it.close() } catch (_: Exception) { } }
        try { options.close() } catch (_: Exception) { }
    }
}

/**
 * Marca o passo arriscado em andamento (carregar por mmap, rodar na APU, uma geração inteira).
 * Se o app morrer no meio (falta de RAM, falha do driver), na próxima abertura o Gênesis sabe
 * onde foi e se protege (desliga a APU para aquele modelo, oferece Retomar...).
 */
object Guard {
    private const val STEP = "guard_step"
    private const val JOB = "guard_job"

    fun beginStep(ctx: Context, step: String) {
        Settings.prefs(ctx).edit().putString(STEP, step).putLong("${STEP}_t", System.currentTimeMillis()).commit()
    }

    fun endStep(ctx: Context) {
        Settings.prefs(ctx).edit().remove(STEP).commit()
    }

    fun beginJob(ctx: Context, job: String) {
        Settings.prefs(ctx).edit().putString(JOB, job).commit()
    }

    fun endJob(ctx: Context) {
        Settings.prefs(ctx).edit().remove(JOB).commit()
    }

    /** O que estava rodando quando o app morreu da última vez: (passo, tarefa). Limpa as marcas. */
    fun takeLeftover(ctx: Context): Pair<String?, String?> {
        val p = Settings.prefs(ctx)
        val r = Pair(p.getString(STEP, null), p.getString(JOB, null))
        p.edit().remove(STEP).remove(JOB).commit()
        return r
    }
}

/**
 * Carrega modelos ONNX. Com mmap (v8), os pesos ficam no arquivo e o Android lê só as partes em
 * uso: não há a cópia do modelo inteiro na RAM, e sob pressão de memória ele pode descartar
 * pedaços em vez de matar o app. Se algo falhar, carrega do jeito normal.
 */
object ModelLoader {
    /** Pesos menores que isso o ONNX Runtime lê sozinho (são muitos e pequenos). */
    private const val MIN_MAP = 64L * 1024

    private val addInitializer: java.lang.reflect.Method? by lazy {
        try {
            OrtSession.SessionOptions::class.java.methods.firstOrNull { it.name == "addInitializer" && it.parameterTypes.size == 2 }
        } catch (_: Throwable) {
            null
        }
    }

    private val fixDimMethod: java.lang.reflect.Method? by lazy {
        try {
            OrtSession.SessionOptions::class.java.methods.firstOrNull {
                it.name == "setSymbolicDimensionValue" && it.parameterTypes.size == 2
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Esta versão do ONNX Runtime aceita pesos vindos de fora (necessário para o mmap)? */
    val mmapSupported get() = addInitializer != null

    /** Fixa uma dimensão variável do modelo (a APU só aceita formas fixas). */
    fun fixDim(opts: OrtSession.SessionOptions, name: String, value: Long): Boolean {
        val m = fixDimMethod ?: return false
        return try {
            m.invoke(opts, name, value)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Flags da APU: FP16 relaxado para modelos FP32; nunca a "CPU de referência" do NNAPI (lenta). */
    fun nnapiFlags(fp32Model: Boolean): EnumSet<NNAPIFlags> {
        val f = EnumSet.of(NNAPIFlags.CPU_DISABLED)
        if (fp32Model) f.add(NNAPIFlags.USE_FP16)
        return f
    }

    /**
     * Abre um modelo. key identifica o modelo nas proteções (Guard) e no registro.
     * nnapi != null: tenta a APU (o que ela não roda fica na CPU do ONNX Runtime).
     */
    fun open(
        ctx: Context,
        env: OrtEnvironment,
        model: File,
        opts: OrtSession.SessionOptions,
        useMmap: Boolean,
        key: String,
        log: (String) -> Unit,
        nnapi: EnumSet<NNAPIFlags>? = null,
    ): LoadedSession {
        if (nnapi != null) opts.addNnapi(nnapi)
        val mmap = useMmap && mmapSupported && !Settings.mmapBad(ctx)
        if (!mmap) return openPlain(ctx, env, model, opts, key, nnapi)
        val tensors = ArrayList<OnnxTensor>()
        val path: File
        val mapped: Long
        try {
            val r = mapWeights(env, model, opts, tensors, log)
            path = r.first
            mapped = r.second
        } catch (e: Exception) {
            closeAll(tensors)
            log("  mmap não funcionou para $key (${e.message?.take(100)}); carregando do jeito normal")
            return openPlain(ctx, env, model, fresh(opts, nnapi), key, nnapi)
        }
        // sem "pré-empacotar" os pesos: senão o ONNX Runtime faz uma cópia deles na RAM
        if (mapped > 0) try { opts.addConfigEntry("session.disable_prepacking", "1") } catch (_: Exception) { }
        Guard.beginStep(ctx, (if (nnapi != null) "nnapi:" else "mmap:") + key)
        val session = try {
            env.createSession(path.absolutePath, opts)
        } catch (e: Exception) {
            closeAll(tensors)
            Guard.endStep(ctx)
            // pode ter sido o mmap ou a APU: tenta sem o mmap; se a APU falhar de novo, quem chamou decide
            log("  $key não abriu com mmap (${e.message?.take(100)}); tentando do jeito normal")
            return openPlain(ctx, env, model, fresh(opts, nnapi), key, nnapi)
        }
        Guard.endStep(ctx)
        if (mapped > 0) log(String.format(Locale.US, "  %s: %.0f MB de pesos lidos direto do arquivo (mmap)", key, mapped / 1e6))
        return LoadedSession(session, opts, tensors, mapped, nnapi != null)
    }

    private fun closeAll(tensors: List<OnnxTensor>) {
        tensors.forEach { try { it.close() } catch (_: Exception) { } }
    }

    private fun openPlain(ctx: Context, env: OrtEnvironment, model: File, opts: OrtSession.SessionOptions, key: String,
                          nnapi: EnumSet<NNAPIFlags>?): LoadedSession {
        if (nnapi != null) Guard.beginStep(ctx, "nnapi:$key")
        try {
            return LoadedSession(env.createSession(model.absolutePath, opts), opts, emptyList(), 0L, nnapi != null)
        } finally {
            if (nnapi != null) Guard.endStep(ctx)
        }
    }

    private var lastThreads = 4

    fun cpuOptions(threads: Int): OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        lastThreads = threads
        setIntraOpNumThreads(threads)
        // sem "espera ativa": os núcleos dormem entre as tarefas (menos calor, quase o mesmo tempo)
        try { addConfigEntry("session.intra_op.allow_spinning", "0") } catch (_: Exception) { }
        // BASIC: otimizar o grafo no celular com ALL_OPT duplica o modelo na RAM e derruba o sistema
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
        // sem arena nem plano de memória: o ONNX Runtime devolve a RAM ao sistema a cada uso
        setMemoryPatternOptimization(false)
        setCPUArenaAllocator(false)
    }

    /** Opções novas (as antigas já receberam pesos), com o mesmo número de núcleos e a APU, se pedida. */
    private fun fresh(old: OrtSession.SessionOptions, nnapi: EnumSet<NNAPIFlags>?): OrtSession.SessionOptions {
        try { old.close() } catch (_: Exception) { }
        return cpuOptions(lastThreads).also { if (nnapi != null) it.addNnapi(nnapi) }
    }

    /**
     * Mapeia os pesos grandes do arquivo e entrega ao ONNX Runtime. Modelos com pesos embutidos
     * (SDXS) ganham uma cópia só do grafo (".grafo.onnx", feita uma vez) que aponta para eles.
     * Retorna (modelo a abrir, bytes mapeados).
     */
    private fun mapWeights(env: OrtEnvironment, model: File, opts: OrtSession.SessionOptions,
                           tensors: ArrayList<OnnxTensor>, log: (String) -> Unit): Pair<File, Long> {
        var path = model
        var list = OnnxProto.scan(model)
        if (list.any { !it.external && it.rawLength >= MIN_MAP }) {
            val graph = File(model.parentFile, model.name.removeSuffix(".onnx") + ".grafo.onnx")
            val stamp = File(graph.path + ".info")
            val id = "${model.length()} ${model.lastModified()}"
            if (!graph.exists() || !stamp.exists() || stamp.readText() != id) {
                val n = OnnxProto.stripEmbedded(model, graph, MIN_MAP)
                stamp.writeText(id)
                log("  ${model.name}: grafo separado dos pesos ($n pesos, ${graph.length() / 1024} KB)")
            }
            path = graph
            list = OnnxProto.scan(graph)
        }
        val add = addInitializer ?: return Pair(model, 0L)
        val dir = path.parentFile ?: model.parentFile
        var mapped = 0L
        val channels = HashMap<String, FileChannel>()
        try {
            for (t in list) {
                if (!t.external || t.extLength < MIN_MAP || t.typedData) continue
                val es = OnnxProto.elementSize(t.dataType)
                if (es == 0) continue
                val count = t.dims.fold(1L) { a, d -> a * d }
                if (count * es != t.extLength || t.extLength > Int.MAX_VALUE - 64) continue
                val loc = t.extLocation ?: continue
                if (loc.contains("..") || loc.startsWith("/")) continue
                val ch = channels.getOrPut(loc) { RandomAccessFile(File(dir, loc), "rw").channel }
                // PRIVATE: cópia-na-escrita (se algo escrever, não estraga o arquivo nem trava o app)
                val bb = ch.map(FileChannel.MapMode.PRIVATE, t.extOffset, t.extLength).order(ByteOrder.LITTLE_ENDIAN)
                val tensor = tensorOf(env, bb, t) ?: continue
                tensors.add(tensor)
                add.invoke(opts, t.name, tensor)
                mapped += t.extLength
            }
        } finally {
            channels.values.forEach { try { it.close() } catch (_: Exception) { } }
        }
        return Pair(path, mapped)
    }

    private fun tensorOf(env: OrtEnvironment, bb: ByteBuffer, t: OnnxProto.Tensor): OnnxTensor? = try {
        val shape = t.dims
        when (t.dataType) {
            OnnxProto.FLOAT -> OnnxTensor.createTensor(env, bb.asFloatBuffer(), shape)
            OnnxProto.INT64 -> OnnxTensor.createTensor(env, bb.asLongBuffer(), shape)
            OnnxProto.INT32 -> OnnxTensor.createTensor(env, bb.asIntBuffer(), shape)
            OnnxProto.DOUBLE -> OnnxTensor.createTensor(env, bb.asDoubleBuffer(), shape)
            OnnxProto.UINT8 -> OnnxTensor.createTensor(env, bb, shape, OnnxJavaType.UINT8)
            OnnxProto.INT8 -> OnnxTensor.createTensor(env, bb, shape, OnnxJavaType.INT8)
            OnnxProto.BOOL -> OnnxTensor.createTensor(env, bb, shape, OnnxJavaType.BOOL)
            OnnxProto.FLOAT16 -> OnnxTensor.createTensor(env, bb, shape, OnnxJavaType.valueOf("FLOAT16"))
            else -> null
        }
    } catch (_: Exception) {
        null
    }
}

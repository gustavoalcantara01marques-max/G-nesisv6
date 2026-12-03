package com.prompt3d.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Leitor mínimo do formato protobuf do ONNX (v8): só o necessário para achar onde está cada peso
 * (initializer) no disco, sem carregar o modelo na RAM. Usado pelo carregamento por mmap.
 *
 * ModelProto.graph = campo 7; GraphProto.initializer = campo 5; TensorProto: dims 1, data_type 2,
 * name 8, raw_data 9, external_data 13 (chave 1, valor 2), data_location 14.
 */
object OnnxProto {
    const val FLOAT = 1
    const val UINT8 = 2
    const val INT8 = 3
    const val INT32 = 6
    const val INT64 = 7
    const val BOOL = 9
    const val FLOAT16 = 10
    const val DOUBLE = 11

    /** Um peso do modelo. raw* = bytes embutidos no .onnx; ext* = arquivo de dados externo. */
    class Tensor(
        val name: String,
        val dataType: Int,
        val dims: LongArray,
        val rawOffset: Long,
        val rawLength: Long,
        val extLocation: String?,
        val extOffset: Long,
        val extLength: Long,
        val typedData: Boolean,
    ) {
        val external get() = extLocation != null
        val bytes get() = if (external) extLength else rawLength
    }

    class Reader(private val b: ByteBuffer, var pos: Int, val end: Int) {
        fun more() = pos < end

        fun varint(): Long {
            var shift = 0
            var r = 0L
            while (true) {
                if (pos >= end) error("protobuf truncado")
                val x = b.get(pos++).toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl shift)
                if (x < 0x80) return r
                shift += 7
                if (shift > 63) error("varint inválido")
            }
        }

        /** Lê a etiqueta: (número do campo, tipo). */
        fun tag(): Pair<Int, Int> {
            val t = varint()
            return Pair((t ushr 3).toInt(), (t and 7).toInt())
        }

        /** Campo de tamanho variável: devolve [início, fim) do conteúdo e avança. */
        fun bytesRange(): Pair<Int, Int> {
            val n = varint()
            if (n < 0 || pos + n > end) error("protobuf truncado")
            val s = pos
            pos += n.toInt()
            return Pair(s, pos)
        }

        fun string(): String {
            val (s, e) = bytesRange()
            val a = ByteArray(e - s)
            val d = b.duplicate()
            d.position(s)
            d.get(a)
            return String(a, Charsets.UTF_8)
        }

        fun skip(wt: Int) {
            when (wt) {
                0 -> varint()
                1 -> pos += 8
                2 -> bytesRange()
                5 -> pos += 4
                else -> error("tipo de campo protobuf $wt não suportado")
            }
            if (pos > end) error("protobuf truncado")
        }
    }

    /** Lê os pesos de um modelo. Arquivos até 2 GB (limite do próprio protobuf). */
    fun scan(model: File): List<Tensor> = map(model).let { scan(it, 0, it.capacity()) }

    private fun map(model: File): ByteBuffer =
        RandomAccessFile(model, "r").use { it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()) }

    private fun scan(b: ByteBuffer, start: Int, end: Int): List<Tensor> {
        val out = ArrayList<Tensor>()
        val m = Reader(b, start, end)
        while (m.more()) {
            val (f, wt) = m.tag()
            if (f == 7 && wt == 2) {
                val (gs, ge) = m.bytesRange()
                val g = Reader(b, gs, ge)
                while (g.more()) {
                    val (gf, gwt) = g.tag()
                    if (gf == 5 && gwt == 2) {
                        val (ts, te) = g.bytesRange()
                        out.add(tensor(b, ts, te))
                    } else {
                        g.skip(gwt)
                    }
                }
            } else {
                m.skip(wt)
            }
        }
        return out
    }

    private fun tensor(b: ByteBuffer, start: Int, end: Int): Tensor {
        val r = Reader(b, start, end)
        val dims = ArrayList<Long>()
        var type = 0
        var name = ""
        var rawOff = -1L
        var rawLen = -1L
        var typed = false
        var loc: String? = null
        var extOff = 0L
        var extLen = -1L
        var location = 0
        while (r.more()) {
            val (f, wt) = r.tag()
            when {
                f == 1 && wt == 0 -> dims.add(r.varint())
                f == 1 && wt == 2 -> {
                    val (s, e) = r.bytesRange()
                    val p = Reader(b, s, e)
                    while (p.more()) dims.add(p.varint())
                }
                f == 2 && wt == 0 -> type = r.varint().toInt()
                f == 8 && wt == 2 -> name = r.string()
                f == 9 && wt == 2 -> {
                    val (s, e) = r.bytesRange()
                    rawOff = s.toLong()
                    rawLen = (e - s).toLong()
                }
                f in listOf(4, 5, 6, 7, 10, 11) -> {
                    typed = true
                    r.skip(wt)
                }
                f == 13 && wt == 2 -> {
                    val (s, e) = r.bytesRange()
                    val kv = Reader(b, s, e)
                    var k = ""
                    var v = ""
                    while (kv.more()) {
                        val (kf, kwt) = kv.tag()
                        when {
                            kf == 1 && kwt == 2 -> k = kv.string()
                            kf == 2 && kwt == 2 -> v = kv.string()
                            else -> kv.skip(kwt)
                        }
                    }
                    when (k) {
                        "location" -> loc = v
                        "offset" -> extOff = v.toLongOrNull() ?: 0L
                        "length" -> extLen = v.toLongOrNull() ?: -1L
                    }
                }
                f == 14 && wt == 0 -> location = r.varint().toInt()
                else -> r.skip(wt)
            }
        }
        val external = location == 1 && loc != null
        return Tensor(name, type, dims.toLongArray(), rawOff, rawLen, if (external) loc else null, extOff,
            if (external) extLen else -1L, typed)
    }

    /** Tamanho em bytes de um elemento (0 = tipo que o carregamento por mmap não trata). */
    fun elementSize(type: Int) = when (type) {
        FLOAT, INT32 -> 4
        INT64, DOUBLE -> 8
        FLOAT16 -> 2
        UINT8, INT8, BOOL -> 1
        else -> 0
    }

    // ───────────────────────── escrita: modelo sem os pesos embutidos ─────────────────────────

    private fun writeVarint(o: OutputStream, v0: Long) {
        var v = v0
        while (true) {
            if (v and 0x7FL.inv() == 0L) {
                o.write(v.toInt())
                return
            }
            o.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
    }

    private fun writeTag(o: OutputStream, field: Int, wt: Int) = writeVarint(o, ((field shl 3) or wt).toLong())

    private fun writeBytesField(o: OutputStream, field: Int, data: ByteArray) {
        writeTag(o, field, 2)
        writeVarint(o, data.size.toLong())
        o.write(data)
    }

    private fun copy(b: ByteBuffer, s: Int, e: Int, o: OutputStream) {
        val d = b.duplicate()
        d.position(s)
        val buf = ByteArray(minOf(1 shl 20, e - s).coerceAtLeast(1))
        var left = e - s
        while (left > 0) {
            val n = minOf(left, buf.size)
            d.get(buf, 0, n)
            o.write(buf, 0, n)
            left -= n
        }
    }

    private fun entry(key: String, value: String): ByteArray {
        val o = ByteArrayOutputStream()
        writeBytesField(o, 1, key.toByteArray())
        writeBytesField(o, 2, value.toByteArray())
        return o.toByteArray()
    }

    /**
     * Copia o modelo trocando os pesos embutidos (raw_data com pelo menos minBytes) por "dados
     * externos" que apontam para o próprio arquivo original, na posição exata dos bytes.
     * O resultado é pequeno (só o grafo) e o ONNX Runtime não precisa ler o modelo inteiro.
     * Retorna quantos pesos foram trocados.
     */
    fun stripEmbedded(model: File, out: File, minBytes: Long): Int {
        val b = map(model)
        val end = b.capacity()
        var changed = 0
        out.outputStream().buffered(1 shl 16).use { o ->
            val m = Reader(b, 0, end)
            while (m.more()) {
                val fieldStart = m.pos
                val (f, wt) = m.tag()
                if (f == 7 && wt == 2) {
                    val (gs, ge) = m.bytesRange()
                    val graph = ByteArrayOutputStream()
                    val g = Reader(b, gs, ge)
                    while (g.more()) {
                        val gStart = g.pos
                        val (gf, gwt) = g.tag()
                        if (gf == 5 && gwt == 2) {
                            val (ts, te) = g.bytesRange()
                            val t = tensor(b, ts, te)
                            if (!t.external && t.rawLength >= minBytes) {
                                writeBytesField(graph, 5, rebuild(b, ts, te, model.name, t))
                                changed++
                                continue
                            }
                        } else {
                            g.skip(gwt)
                        }
                        copy(b, gStart, g.pos, graph)
                    }
                    writeBytesField(o, 7, graph.toByteArray())
                } else {
                    m.skip(wt)
                    copy(b, fieldStart, m.pos, o)
                }
            }
        }
        return changed
    }

    private fun rebuild(b: ByteBuffer, start: Int, end: Int, location: String, t: Tensor): ByteArray {
        val o = ByteArrayOutputStream()
        val r = Reader(b, start, end)
        while (r.more()) {
            val s = r.pos
            val (f, wt) = r.tag()
            r.skip(wt)
            if (f == 9 || f == 13 || f == 14) continue
            copy(b, s, r.pos, o)
        }
        writeBytesField(o, 13, entry("location", location))
        writeBytesField(o, 13, entry("offset", t.rawOffset.toString()))
        writeBytesField(o, 13, entry("length", t.rawLength.toString()))
        writeTag(o, 14, 0)
        writeVarint(o, 1)
        return o.toByteArray()
    }
}

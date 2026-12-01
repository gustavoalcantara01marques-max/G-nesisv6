package com.prompt3d.app

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.pow

class MeshData(
    val positions: FloatArray,
    val normals: FloatArray,
    val colors: FloatArray,
    val indices: IntArray,
) {
    val vertexCount get() = positions.size / 3
    val triangleCount get() = indices.size / 3

    /** OBJ com cor por vertice ("v x y z r g b"), aceito por Blender, MeshLab etc. */
    fun writeObj(os: OutputStream, scale: Float = 1f) = writeObjMeshes(listOf("Genesis" to this), os, scale)

    /** glTF binario (.glb) com normais e cor por vertice (COLOR_0, em espaco linear). */
    fun writeGlb(os: OutputStream, scale: Float = 1f) = writeGlbMeshes(listOf("Genesis" to this), os, scale)

    fun scaled(s: Float) = if (s == 1f) positions else FloatArray(positions.size) { positions[it] * s }

    /** Formato proprio e compacto da galeria. */
    fun save(f: File) {
        val bytes = 12 + 4 * (positions.size + normals.size + colors.size + indices.size)
        val b = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(MAGIC).putInt(vertexCount).putInt(indices.size)
        b.asFloatBuffer().put(positions).put(normals).put(colors)
        b.position(12 + 4 * (positions.size + normals.size + colors.size))
        b.asIntBuffer().put(indices)
        f.writeBytes(b.array())
    }

    companion object {
        private const val MAGIC = 0x47454E31 // "GEN1"

        /** OBJ com um objeto ("o nome") por malha. */
        fun writeObjMeshes(meshes: List<Pair<String, MeshData>>, os: OutputStream, scale: Float = 1f) {
            val w = os.bufferedWriter()
            w.write("# Gênesis\n")
            val sb = StringBuilder(128)
            var base = 0
            for ((name, m) in meshes) {
                val positions = m.scaled(scale)
                w.write("o " + name.replace(Regex("\\s+"), "_") + "\n")
                for (v in 0 until m.vertexCount) {
                    sb.setLength(0)
                    sb.append("v ").append(positions[3 * v]).append(' ').append(positions[3 * v + 1]).append(' ')
                        .append(positions[3 * v + 2]).append(' ').append(m.colors[3 * v]).append(' ')
                        .append(m.colors[3 * v + 1]).append(' ').append(m.colors[3 * v + 2]).append('\n')
                    w.write(sb.toString())
                }
                for (v in 0 until m.vertexCount) {
                    sb.setLength(0)
                    sb.append("vn ").append(m.normals[3 * v]).append(' ').append(m.normals[3 * v + 1]).append(' ')
                        .append(m.normals[3 * v + 2]).append('\n')
                    w.write(sb.toString())
                }
                for (t in 0 until m.triangleCount) {
                    val a = m.indices[3 * t] + 1 + base
                    val b = m.indices[3 * t + 1] + 1 + base
                    val c = m.indices[3 * t + 2] + 1 + base
                    w.write("f $a//$a $b//$b $c//$c\n")
                }
                base += m.vertexCount
            }
            w.flush()
        }

        /** glTF binario (.glb): um nó com nome por malha (as peças aparecem separadas no Blender etc.). */
        fun writeGlbMeshes(meshes: List<Pair<String, MeshData>>, os: OutputStream, scale: Float = 1f) {
            var binLen = 0
            for ((_, m) in meshes) binLen += 3 * m.vertexCount * 12 + m.indices.size * 4
            val views = StringBuilder()
            val accessors = StringBuilder()
            val meshJson = StringBuilder()
            val nodes = StringBuilder()
            val sceneNodes = StringBuilder()
            var offset = 0
            for ((i, pair) in meshes.withIndex()) {
                val (name, m) = pair
                val positions = m.scaled(scale)
                val v = m.vertexCount
                val vecBytes = v * 12
                val idxBytes = m.indices.size * 4
                val min = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
                val max = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
                for (q in 0 until v) for (d in 0 until 3) {
                    val x = positions[3 * q + d]
                    if (x < min[d]) min[d] = x
                    if (x > max[d]) max[d] = x
                }
                if (v == 0) { min.fill(0f); max.fill(0f) }
                fun arr(a: FloatArray) = a.joinToString(",", "[", "]")
                val sep = if (i > 0) "," else ""
                views.append(sep)
                    .append("""{"buffer":0,"byteOffset":$offset,"byteLength":$vecBytes,"target":34962},""")
                    .append("""{"buffer":0,"byteOffset":${offset + vecBytes},"byteLength":$vecBytes,"target":34962},""")
                    .append("""{"buffer":0,"byteOffset":${offset + 2 * vecBytes},"byteLength":$vecBytes,"target":34962},""")
                    .append("""{"buffer":0,"byteOffset":${offset + 3 * vecBytes},"byteLength":$idxBytes,"target":34963}""")
                val a0 = 4 * i
                accessors.append(sep)
                    .append("""{"bufferView":$a0,"componentType":5126,"count":$v,"type":"VEC3","min":${arr(min)},"max":${arr(max)}},""")
                    .append("""{"bufferView":${a0 + 1},"componentType":5126,"count":$v,"type":"VEC3"},""")
                    .append("""{"bufferView":${a0 + 2},"componentType":5126,"count":$v,"type":"VEC3"},""")
                    .append("""{"bufferView":${a0 + 3},"componentType":5125,"count":${m.indices.size},"type":"SCALAR"}""")
                val quoted = org.json.JSONObject.quote(name)
                meshJson.append(sep).append("""{"name":$quoted,"primitives":[{"attributes":{"POSITION":$a0,"NORMAL":${a0 + 1},""")
                    .append(""""COLOR_0":${a0 + 2}},"indices":${a0 + 3},"material":0}]}""")
                nodes.append(sep).append("""{"mesh":$i,"name":$quoted}""")
                sceneNodes.append(sep).append(i)
                offset += 3 * vecBytes + idxBytes
            }
            val json = """{"asset":{"version":"2.0","generator":"Genesis"},"scene":0,"scenes":[{"nodes":[$sceneNodes]}],""" +
                """"nodes":[$nodes],"meshes":[$meshJson],"materials":[{"pbrMetallicRoughness":{"baseColorFactor":[1,1,1,1],""" +
                """"metallicFactor":0,"roughnessFactor":0.8},"doubleSided":true}],"buffers":[{"byteLength":$binLen}],""" +
                """"bufferViews":[$views],"accessors":[$accessors]}"""
            var jsonBytes = json.toByteArray(Charsets.UTF_8)
            val pad = (4 - jsonBytes.size % 4) % 4
            if (pad > 0) jsonBytes += ByteArray(pad) { ' '.code.toByte() }
            val total = 12 + 8 + jsonBytes.size + 8 + binLen
            val head = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN)
            head.putInt(0x46546C67).putInt(2).putInt(total).putInt(jsonBytes.size).putInt(0x4E4F534A)
            os.write(head.array())
            os.write(jsonBytes)
            val bh = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putInt(binLen).putInt(0x004E4942)
            os.write(bh.array())
            for ((_, m) in meshes) {
                val bytes = 3 * m.vertexCount * 12 + m.indices.size * 4
                val bin = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN)
                for (x in m.scaled(scale)) bin.putFloat(x)
                for (x in m.normals) bin.putFloat(x)
                for (x in m.colors) bin.putFloat(x.coerceIn(0f, 1f).toDouble().pow(2.2).toFloat()) // sRGB -> linear
                for (q in m.indices) bin.putInt(q)
                os.write(bin.array())
            }
            os.flush()
        }

        fun load(f: File): MeshData {
            val b = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            require(b.int == MAGIC) { "arquivo de malha inválido" }
            val v = b.int
            val ni = b.int
            val fb = b.asFloatBuffer()
            val pos = FloatArray(3 * v).also { fb.get(it) }
            val nor = FloatArray(3 * v).also { fb.get(it) }
            val col = FloatArray(3 * v).also { fb.get(it) }
            b.position(12 + 4 * 9 * v)
            val idx = IntArray(ni).also { b.asIntBuffer().get(it) }
            return MeshData(pos, nor, col, idx)
        }
    }
}

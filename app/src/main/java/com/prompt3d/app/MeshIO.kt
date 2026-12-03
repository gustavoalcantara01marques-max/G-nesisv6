package com.prompt3d.app

import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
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
    /** Textura (opcional): 2 floats por vértice (linha 0 da imagem = v 0) e pixels ARGB size x size. */
    val uvs: FloatArray? = null,
    val texture: IntArray? = null,
    val texSize: Int = 0,
) {
    val hasTexture get() = uvs != null && texture != null && texSize > 0
    val vertexCount get() = positions.size / 3
    val triangleCount get() = indices.size / 3

    /** OBJ com cor por vertice ("v x y z r g b"), aceito por Blender, MeshLab etc. */
    fun writeObj(os: OutputStream, scale: Float = 1f) = writeObjMeshes(listOf("Genesis" to this), os, scale)

    /** A textura como PNG (null se não houver). */
    fun texturePng(): ByteArray? {
        val t = texture ?: return null
        val b = Bitmap.createBitmap(t, texSize, texSize, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        b.compress(Bitmap.CompressFormat.PNG, 100, out)
        return out.toByteArray()
    }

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
        fun writeObjMeshes(meshes: List<Pair<String, MeshData>>, os: OutputStream, scale: Float = 1f, mtlName: String? = null) {
            val w = os.bufferedWriter()
            w.write("# Gênesis\n")
            if (mtlName != null) w.write("mtllib $mtlName\n")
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
                val uv = if (mtlName != null && m.hasTexture) m.uvs else null
                if (uv != null) {
                    w.write("usemtl genesis_textura\n")
                    for (v in 0 until m.vertexCount) w.write("vt ${uv[2 * v]} ${1f - uv[2 * v + 1]}\n")
                }
                for (t in 0 until m.triangleCount) {
                    val a = m.indices[3 * t] + 1 + base
                    val b = m.indices[3 * t + 1] + 1 + base
                    val c = m.indices[3 * t + 2] + 1 + base
                    if (uv != null) w.write("f $a/$a/$a $b/$b/$b $c/$c/$c\n") else w.write("f $a//$a $b//$b $c//$c\n")
                }
                base += m.vertexCount
            }
            w.flush()
        }

        fun writeMtl(os: OutputStream, pngName: String) {
            os.write("newmtl genesis_textura\nKa 1 1 1\nKd 1 1 1\nKs 0 0 0\nillum 1\nmap_Kd $pngName\n".toByteArray())
            os.flush()
        }

        /**
         * STL binário para impressão 3D: em milímetros, com z para cima e a base em z = 0.
         * heightMm = altura final do objeto.
         */
        fun writeStlMeshes(meshes: List<MeshData>, os: OutputStream, heightMm: Float) {
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            var tris = 0
            for (m in meshes) {
                tris += m.triangleCount
                for (v in 0 until m.vertexCount) {
                    val y = m.positions[3 * v + 1]
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                }
            }
            val s = heightMm / (maxY - minY).coerceAtLeast(1e-6f)
            val head = ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN)
            val title = "Genesis STL (mm, z para cima)".toByteArray()
            head.put(title, 0, minOf(80, title.size))
            head.position(80)
            head.putInt(tris)
            os.write(head.array())
            val buf = ByteBuffer.allocate(50 * 4096).order(ByteOrder.LITTLE_ENDIAN)
            val p = FloatArray(9)
            for (m in meshes) for (t in 0 until m.triangleCount) {
                for (k in 0 until 3) {
                    val v = m.indices[3 * t + k]
                    // app: y para cima, z para a câmera -> STL: X = x, Y = -z, Z = y
                    p[3 * k] = m.positions[3 * v] * s
                    p[3 * k + 1] = -m.positions[3 * v + 2] * s
                    p[3 * k + 2] = (m.positions[3 * v + 1] - minY) * s
                }
                val ux = p[3] - p[0]; val uy = p[4] - p[1]; val uz = p[5] - p[2]
                val vx = p[6] - p[0]; val vy = p[7] - p[1]; val vz = p[8] - p[2]
                var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
                val l = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
                if (l > 0f) { nx /= l; ny /= l; nz /= l }
                buf.putFloat(nx).putFloat(ny).putFloat(nz)
                for (x in p) buf.putFloat(x)
                buf.putShort(0)
                if (buf.remaining() < 50) {
                    os.write(buf.array(), 0, buf.position())
                    buf.clear()
                }
            }
            os.write(buf.array(), 0, buf.position())
            os.flush()
        }

        /**
         * glTF binario (.glb): um nó com nome por malha (as peças aparecem separadas no Blender etc.).
         * Malhas com textura levam TEXCOORD_0 e a imagem PNG dentro do arquivo.
         */
        fun writeGlbMeshes(meshes: List<Pair<String, MeshData>>, os: OutputStream, scale: Float = 1f) {
            val pngs = meshes.map { (_, m) -> if (m.hasTexture) m.texturePng() else null }
            fun meshBytes(m: MeshData, textured: Boolean) =
                3 * m.vertexCount * 12 + (if (textured) m.vertexCount * 8 else 0) + m.indices.size * 4
            var binLen = 0
            for ((i, pair) in meshes.withIndex()) binLen += meshBytes(pair.second, pngs[i] != null)
            val imgOffsets = IntArray(meshes.size)
            for ((i, png) in pngs.withIndex()) if (png != null) {
                imgOffsets[i] = binLen
                binLen += (png.size + 3) / 4 * 4
            }
            val views = ArrayList<String>()
            val accessors = ArrayList<String>()
            val meshJson = ArrayList<String>()
            val nodes = ArrayList<String>()
            val materials = arrayListOf(
                """{"pbrMetallicRoughness":{"baseColorFactor":[1,1,1,1],"metallicFactor":0,"roughnessFactor":0.8},"doubleSided":true}""")
            val images = ArrayList<String>()
            val textures = ArrayList<String>()
            var offset = 0
            for ((i, pair) in meshes.withIndex()) {
                val (name, m) = pair
                val textured = pngs[i] != null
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
                val a0 = accessors.size
                var o = offset
                views.add("""{"buffer":0,"byteOffset":$o,"byteLength":$vecBytes,"target":34962}"""); o += vecBytes
                accessors.add("""{"bufferView":${views.size - 1},"componentType":5126,"count":$v,"type":"VEC3","min":${arr(min)},"max":${arr(max)}}""")
                views.add("""{"buffer":0,"byteOffset":$o,"byteLength":$vecBytes,"target":34962}"""); o += vecBytes
                accessors.add("""{"bufferView":${views.size - 1},"componentType":5126,"count":$v,"type":"VEC3"}""")
                views.add("""{"buffer":0,"byteOffset":$o,"byteLength":$vecBytes,"target":34962}"""); o += vecBytes
                accessors.add("""{"bufferView":${views.size - 1},"componentType":5126,"count":$v,"type":"VEC3"}""")
                var attrs = """"POSITION":$a0,"NORMAL":${a0 + 1},"COLOR_0":${a0 + 2}"""
                var material = 0
                if (textured) {
                    views.add("""{"buffer":0,"byteOffset":$o,"byteLength":${v * 8},"target":34962}"""); o += v * 8
                    accessors.add("""{"bufferView":${views.size - 1},"componentType":5126,"count":$v,"type":"VEC2"}""")
                    // com textura a cor vem da imagem (sem multiplicar pela cor do vértice)
                    attrs = """"POSITION":$a0,"NORMAL":${a0 + 1},"TEXCOORD_0":${accessors.size - 1}"""
                    views.add("""{"buffer":0,"byteOffset":${imgOffsets[i]},"byteLength":${pngs[i]!!.size}}""")
                    images.add("""{"bufferView":${views.size - 1},"mimeType":"image/png"}""")
                    textures.add("""{"source":${images.size - 1},"sampler":0}""")
                    materials.add("""{"pbrMetallicRoughness":{"baseColorTexture":{"index":${textures.size - 1}},""" +
                        """"metallicFactor":0,"roughnessFactor":0.8},"doubleSided":true}""")
                    material = materials.size - 1
                }
                views.add("""{"buffer":0,"byteOffset":$o,"byteLength":$idxBytes,"target":34963}""")
                accessors.add("""{"bufferView":${views.size - 1},"componentType":5125,"count":${m.indices.size},"type":"SCALAR"}""")
                val quoted = org.json.JSONObject.quote(name)
                meshJson.add("""{"name":$quoted,"primitives":[{"attributes":{$attrs},"indices":${accessors.size - 1},"material":$material}]}""")
                nodes.add("""{"mesh":$i,"name":$quoted}""")
                offset += meshBytes(m, textured)
            }
            val texJson = if (images.isEmpty()) "" else
                ""","images":[${images.joinToString(",")}],"textures":[${textures.joinToString(",")}],""" +
                    """"samplers":[{"magFilter":9729,"minFilter":9729,"wrapS":33071,"wrapT":33071}]"""
            val json = """{"asset":{"version":"2.0","generator":"Genesis"},"scene":0,"scenes":[{"nodes":[${meshes.indices.joinToString(",")}]}],""" +
                """"nodes":[${nodes.joinToString(",")}],"meshes":[${meshJson.joinToString(",")}],"materials":[${materials.joinToString(",")}],""" +
                """"buffers":[{"byteLength":$binLen}],"bufferViews":[${views.joinToString(",")}],"accessors":[${accessors.joinToString(",")}]$texJson}"""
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
            for ((i, pair) in meshes.withIndex()) {
                val m = pair.second
                val textured = pngs[i] != null
                val bin = ByteBuffer.allocate(meshBytes(m, textured)).order(ByteOrder.LITTLE_ENDIAN)
                for (x in m.scaled(scale)) bin.putFloat(x)
                for (x in m.normals) bin.putFloat(x)
                for (x in m.colors) bin.putFloat(x.coerceIn(0f, 1f).toDouble().pow(2.2).toFloat()) // sRGB -> linear
                if (textured) for (x in m.uvs!!) bin.putFloat(x)
                for (q in m.indices) bin.putInt(q)
                os.write(bin.array())
            }
            for (png in pngs) if (png != null) {
                os.write(png)
                val p2 = (4 - png.size % 4) % 4
                if (p2 > 0) os.write(ByteArray(p2))
            }
            os.flush()
        }

        /** Guarda a textura (uv.bin + textura.png) ao lado da malha da galeria. */
        fun saveTexture(m: MeshData, dir: File) {
            val uv = m.uvs ?: return
            val png = m.texturePng() ?: return
            val b = ByteBuffer.allocate(4 + 4 * uv.size).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(m.texSize)
            b.asFloatBuffer().put(uv)
            File(dir, "uv.bin").writeBytes(b.array())
            File(dir, "textura.png").writeBytes(png)
        }

        /** A malha com a textura guardada, se houver. */
        fun withTexture(m: MeshData, dir: File): MeshData {
            val fu = File(dir, "uv.bin")
            val ft = File(dir, "textura.png")
            if (!fu.exists() || !ft.exists()) return m
            return try {
                val b = ByteBuffer.wrap(fu.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                val size = b.int
                val uv = FloatArray(2 * m.vertexCount)
                b.asFloatBuffer().get(uv)
                val bmp = android.graphics.BitmapFactory.decodeFile(ft.absolutePath) ?: return m
                if (bmp.width != size || bmp.height != size) return m
                val px = IntArray(size * size)
                bmp.getPixels(px, 0, size, 0, 0, size, size)
                MeshData(m.positions, m.normals, m.colors, m.indices, uv, px, size)
            } catch (e: Exception) {
                m
            }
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

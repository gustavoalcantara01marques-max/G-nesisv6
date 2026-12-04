package com.prompt3d.app

import android.opengl.GLES30
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Modelo a desenhar: a malha inteira, as peças para a visão explodida e (v8, opcional) o modelo de
 * antes da última edição, para comparar lado a lado.
 */
class ModelSet(val full: MeshData, val parts: List<PartMesh>, val before: MeshData? = null)

/** Estado de um quadro, preenchido pelo MeshView (tela) ou pelo HoloVideo (gravação). */
class FrameState {
    var time = 0f
    /** Giro do modelo e inclinação da câmera, em graus. */
    var yaw = 0f
    var pitch = 12f
    var zoom = 1f
    /** Troca de modo (0 normal, 1 holograma): abaixo de modeCut (0..1 da altura) já é o modo novo. */
    var modeFrom = 0
    var modeTo = 0
    var modeCut = 1f
    /** Materialização do modelo, de baixo para cima (0..1). */
    var reveal = 1f
    /** Visão explodida (0 = montado, 1 = peças afastadas). */
    var explode = 0f
    var selected = -1
    /** Intensidade da animação de geração (0..1). */
    var energy = 0f
    /** Núcleo pulsante no lugar do modelo (gerando sem modelo ainda). */
    var showCore = false
    var pyramid = false
    /** Área livre da tela (frações 0..1, origem no canto de cima), onde o modelo fica centralizado. */
    var focusX = 0f
    var focusY = 0f
    var focusW = 1f
    var focusH = 1f
    /** Comparar (v8): posição da divisão na tela (0..1, da esquerda); < 0 = desligado. */
    var compare = -1f

    fun copyFrom(o: FrameState) {
        time = o.time; yaw = o.yaw; pitch = o.pitch; zoom = o.zoom
        modeFrom = o.modeFrom; modeTo = o.modeTo; modeCut = o.modeCut; reveal = o.reveal
        explode = o.explode; selected = o.selected; energy = o.energy; showCore = o.showCore; pyramid = o.pyramid
        focusX = o.focusX; focusY = o.focusY; focusW = o.focusW; focusH = o.focusH
        compare = o.compare
    }
}

/**
 * Desenha a cena do Gênesis em OpenGL ES 3: fundo, piso, pedestal com anéis de luz, feixe do
 * projetor, partículas e o modelo (normal ou holograma), com visão explodida e modo pirâmide.
 * Não depende da tela: o mesmo código desenha no GLSurfaceView e no vídeo gravado.
 */
class HoloRenderer {
    companion object {
        /** Erros de shader vão para o registro do app. */
        @Volatile var onError: (String) -> Unit = {}
        val HOLO_BLUE = floatArrayOf(0.20f, 0.70f, 1.0f)
        val VIOLET = floatArrayOf(0.55f, 0.28f, 1.0f)
        val CYAN = floatArrayOf(0.30f, 0.85f, 1.0f)
        const val FLOOR_Y = -0.36f
        private const val FOV = 36f
        private const val TAU = (2 * PI).toFloat()
    }

    private class Prog(val id: Int) {
        private val loc = HashMap<String, Int>()
        fun u(name: String): Int = loc.getOrPut(name) { GLES30.glGetUniformLocation(id, name) }
    }

    private class Gpu(val vao: Int, val buffers: IntArray, val count: Int, val mode: Int, val indexed: Boolean)

    private class ModelGpu(val gpu: Gpu, val min: FloatArray, val max: FloatArray, val data: MeshData, val tex: Int = 0)

    private class Ring(
        val radius: Float, val width: Float, val heightFrac: Float, val tiltX: Float, val tiltZ: Float,
        val speed: Float, val color: FloatArray, val dash: Float, val intensity: Float,
    )

    private val rings = listOf(
        Ring(1.30f, 0.030f, 0.16f, 4f, -3f, 0.22f, VIOLET, 0f, 0.85f),
        Ring(1.48f, 0.022f, 0.50f, -6f, 5f, -0.16f, CYAN, 28f, 0.75f),
        Ring(1.38f, 0.028f, 0.84f, 5f, 7f, 0.30f, VIOLET, 0f, 0.7f),
    )

    private var ok = false
    private var pModel: Prog? = null
    private var pHolo: Prog? = null
    private var pPed: Prog? = null
    private var pRibbon: Prog? = null
    private var pCone: Prog? = null
    private var pDisc: Prog? = null
    private var pParticles: Prog? = null
    private var pBg: Prog? = null
    private var pFloor: Prog? = null
    private var gPed: Gpu? = null
    private var gRibbon: Gpu? = null
    private var gCone: Gpu? = null
    private var gDisc: Gpu? = null
    private var gParticles: Gpu? = null
    private var gBg: Gpu? = null
    private var gFloor: Gpu? = null
    private var gCore: Gpu? = null

    private var full: ModelGpu? = null
    private var beforeGpu: ModelGpu? = null
    private var partGpus: List<ModelGpu> = emptyList()
    private var partOffsets: List<FloatArray> = emptyList()
    private var partMinY = FloatArray(0)
    private var partCenters: List<FloatArray> = emptyList()
    @Volatile private var pending: ModelSet? = null
    @Volatile private var pendingSet = false
    @Volatile var current: ModelSet? = null
        private set

    // normalização do modelo: cena -> pedestal
    private var cx = 0f
    private var cz = 0f
    private var minY = 0f
    private var scale = 1f
    private var height = 1.6f
    private var grid = 12f

    private val view = FloatArray(16)
    private val proj = FloatArray(16)
    private val vp = FloatArray(16)
    private val tmp = FloatArray(16)
    private val tmp2 = FloatArray(16)
    private val model = FloatArray(16)
    private val cam = FloatArray(3)
    private var lastW = 1
    private var lastH = 1
    private var lift = 0.04f

    // ───────────────────────── criação ─────────────────────────

    /** Chamar com o contexto GL atual (de novo se o contexto for recriado). */
    fun init() {
        ok = false
        pModel = link(VS_MODEL, FS_NORMAL, "modelo")
        pHolo = link(VS_MODEL, FS_HOLO, "holograma")
        pPed = link(VS_PED, FS_PED, "pedestal")
        pRibbon = link(VS_RIBBON, FS_RIBBON, "anéis")
        pCone = link(VS_CONE, FS_CONE, "feixe")
        pDisc = link(VS_DISC, FS_DISC, "varredura")
        pParticles = link(VS_PARTICLES, FS_PARTICLES, "partículas")
        pBg = link(VS_BG, FS_BG, "fundo")
        pFloor = link(VS_FLOOR, FS_FLOOR, "piso")
        gPed = buildPedestal()
        gRibbon = buildStrip(256, -1f, 1f)
        gCone = buildStrip(128, 0f, 1f)
        gDisc = buildDisc(96)
        gParticles = buildParticles(420)
        gBg = makeGeometry(floatArrayOf(-1f, -1f, 3f, -1f, -1f, 3f), intArrayOf(2), GLES30.GL_TRIANGLES)
        gFloor = makeGeometry(floatArrayOf(-9f, -9f, 9f, -9f, -9f, 9f, 9f, 9f), intArrayOf(2), GLES30.GL_TRIANGLE_STRIP)
        gCore = uploadMesh(icosphere(2))
        full = null
        beforeGpu = null
        partGpus = emptyList()
        current?.let { if (!pendingSet) { pending = it; pendingSet = true } }
        ok = true
    }

    /** Troca o modelo (qualquer linha de execução); a cópia para a GPU acontece no próximo quadro. */
    fun setModel(set: ModelSet?) {
        pending = set
        pendingSet = true
    }

    private fun applyPending() {
        if (!pendingSet) return
        pendingSet = false
        val set = pending
        full?.let { free(it.gpu); freeTex(it.tex) }
        beforeGpu?.let { free(it.gpu); freeTex(it.tex) }
        partGpus.forEach { free(it.gpu); freeTex(it.tex) }
        full = null
        beforeGpu = null
        partGpus = emptyList()
        partOffsets = emptyList()
        partCenters = emptyList()
        current = set
        if (set == null) return
        val f = upload(set.full)
        full = f
        beforeGpu = set.before?.let { upload(it) }
        val dx = f.max[0] - f.min[0]
        val dy = f.max[1] - f.min[1]
        val dz = f.max[2] - f.min[2]
        val ext = max(dx, max(dy, dz)).coerceAtLeast(1e-4f)
        cx = (f.min[0] + f.max[0]) / 2
        cz = (f.min[2] + f.max[2]) / 2
        minY = f.min[1]
        scale = min(1.9f / ext, 2.05f / max(dx, dz).coerceAtLeast(1e-4f))
        height = dy * scale
        grid = 22f / ext
        val cy = (f.min[1] + f.max[1]) / 2
        val rm = 0.5f * ext * scale
        val gp = ArrayList<ModelGpu>()
        val offs = ArrayList<FloatArray>()
        val centers = ArrayList<FloatArray>()
        val mins = ArrayList<Float>()
        for (p in set.parts) {
            val g = upload(p.mesh)
            gp.add(g)
            val c = floatArrayOf((g.min[0] + g.max[0]) / 2, (g.min[1] + g.max[1]) / 2, (g.min[2] + g.max[2]) / 2)
            centers.add(c)
            val d = floatArrayOf((c[0] - cx) * scale, (c[1] - cy) * scale, (c[2] - cz) * scale)
            val len = sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
            val o = if (len < 0.06f * rm) floatArrayOf(0f, 0f, 0f) else {
                val k = (0.35f + 0.9f * len / rm) * rm * 0.75f / len
                floatArrayOf(d[0] * k, d[1] * k, d[2] * k)
            }
            offs.add(o)
            mins.add((g.min[1] - minY) * scale)
        }
        partGpus = gp
        partOffsets = offs
        partCenters = centers
        partMinY = mins.toFloatArray()
    }

    // ───────────────────────── quadro ─────────────────────────

    fun draw(w: Int, h: Int, s: FrameState) {
        applyPending()
        lastW = max(1, w)
        lastH = max(1, h)
        GLES30.glViewport(0, 0, lastW, lastH)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        if (!ok) return
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        if (s.pyramid) {
            drawPyramid(s)
            return
        }
        camera(s)
        lift = liftFor(s)
        drawBackground(s)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(true)
        drawFloor(s)
        drawPedestal(s)
        drawModelPhase(s, additive = false)
        additive(true)
        drawCone(s)
        drawModelPhase(s, additive = true)
        drawRings(s)
        if (s.energy > 0.01f) drawScanDisc(s)
        drawParticles(s)
        additive(false)
        if (comparing(s)) {
            // linha da divisão (antes | depois)
            val x = (s.compare * lastW).toInt().coerceIn(1, lastW - 2)
            GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
            GLES30.glScissor(x - 1, 0, 3, lastH)
            GLES30.glClearColor(CYAN[0], CYAN[1], CYAN[2], 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
        }
    }

    private fun comparing(s: FrameState) = s.compare >= 0f && beforeGpu != null && !useExploded(s) && !s.pyramid

    private fun additive(on: Boolean) {
        if (on) {
            GLES30.glEnable(GLES30.GL_BLEND)
            GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE)
            GLES30.glDepthMask(false)
        } else {
            GLES30.glDisable(GLES30.GL_BLEND)
            GLES30.glDepthMask(true)
        }
    }

    private fun liftFor(s: FrameState): Float {
        var l = 0.04f
        if (s.modeTo == 1 || s.modeFrom == 1) l += 0.025f * sin(s.time * 1.2f)
        if (s.explode > 0f && partGpus.isNotEmpty()) {
            var lowest = 0f
            for (i in partGpus.indices) lowest = min(lowest, partMinY[i] + partOffsets[i][1] * s.explode)
            l += max(0f, -lowest)
        }
        return l
    }

    private fun camera(s: FrameState) {
        val fw = max(1f, s.focusW * lastW)
        val fh = max(1f, s.focusH * lastH)
        val aspect = fw / fh
        val tanY = tan(FOV / 2f * PI.toFloat() / 180f)
        val tanFit = min(tanY, tanY * aspect)
        val h = if (full != null) height else 1.6f
        val rc = max(1.75f, 0.55f * h + 0.95f) * (1f + 0.4f * s.explode)
        val dist = rc / tanFit * 0.96f / s.zoom.coerceIn(0.4f, 3f)
        val ty = (h - 0.3f) / 2f + 0.15f * s.explode
        val p = s.pitch * PI.toFloat() / 180f
        cam[0] = 0f
        cam[1] = ty + dist * sin(p)
        cam[2] = -dist * cos(p)
        Matrix.setLookAtM(view, 0, cam[0], cam[1], cam[2], 0f, ty, 0f, 0f, 1f, 0f)
        Matrix.perspectiveM(tmp, 0, FOV, aspect, 0.05f, 80f)
        Matrix.setIdentityM(tmp2, 0)
        tmp2[0] = s.focusW
        tmp2[5] = s.focusH
        tmp2[12] = (s.focusX + s.focusW / 2f) * 2f - 1f
        tmp2[13] = 1f - (s.focusY + s.focusH / 2f) * 2f
        Matrix.multiplyMM(proj, 0, tmp2, 0, tmp, 0)
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
    }

    private fun modelMatrix(offset: FloatArray?, s: FrameState, out: FloatArray) {
        Matrix.setIdentityM(out, 0)
        Matrix.translateM(out, 0, 0f, lift, 0f)
        Matrix.rotateM(out, 0, s.yaw, 0f, 1f, 0f)
        if (offset != null && s.explode > 0f) {
            Matrix.translateM(out, 0, offset[0] * s.explode, offset[1] * s.explode, offset[2] * s.explode)
        }
        Matrix.scaleM(out, 0, scale, scale, scale)
        Matrix.translateM(out, 0, -cx, -minY, -cz)
    }

    private fun useExploded(s: FrameState) = s.explode > 0.002f && partGpus.isNotEmpty()

    // ── modelo: normal (opaco) e holograma (aditivo), com cortes para a troca de modo e a materialização ──

    private fun drawModelPhase(s: FrameState, additive: Boolean) {
        val wantMode = if (additive) 1 else 0
        if (full == null) {
            if (s.showCore && additive) drawCore(s)
            return
        }
        val reveal = s.reveal.coerceIn(0f, 1f)
        val transitioning = s.modeFrom != s.modeTo && s.modeCut < 1f
        if (s.modeTo == wantMode) {
            val hi = if (transitioning) min(reveal, s.modeCut) else reveal
            drawModel(s, wantMode, -10f, hi, if (hi < 0.999f) 1f else 0f)
        }
        if (transitioning && s.modeFrom == wantMode && reveal > s.modeCut) {
            drawModel(s, wantMode, s.modeCut, reveal, if (reveal < 0.999f) 1f else 0f)
        }
    }

    private fun drawModel(s: FrameState, mode: Int, lo: Float, hi: Float, edge: Float) {
        val p = (if (mode == 1) pHolo else pModel) ?: return
        GLES30.glUseProgram(p.id)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        GLES30.glUniform3f(p.u("uCam"), cam[0], cam[1], cam[2])
        GLES30.glUniform1f(p.u("uTime"), s.time)
        GLES30.glUniform1f(p.u("uBaseY"), lift)
        GLES30.glUniform1f(p.u("uHeight"), max(height, 0.05f))
        GLES30.glUniform1f(p.u("uCutLo"), if (lo <= 0f) -10f else lo)
        GLES30.glUniform1f(p.u("uCutHi"), if (hi >= 0.999f) 10f else hi)
        GLES30.glUniform1f(p.u("uEdge"), edge)
        GLES30.glUniform1f(p.u("uGlitch"), if (mode == 1) glitch(s.time) else 0f)
        if (mode == 1) setHoloUniforms(p, s)
        if (useExploded(s)) {
            for (i in partGpus.indices) {
                modelMatrix(partOffsets[i], s, model)
                val sel = s.selected == i
                GLES30.glUniformMatrix4fv(p.u("uModel"), 1, false, model, 0)
                GLES30.glUniform1f(p.u("uSel"), if (sel) 1f else 0f)
                GLES30.glUniform1f(p.u("uDim"), if (s.selected >= 0 && !sel) 0.55f else 1f)
                // v8: cada peça com a textura dela
                drawTextured(p, partGpus[i], mode)
            }
        } else {
            val f = full ?: return
            modelMatrix(null, s, model)
            GLES30.glUniformMatrix4fv(p.u("uModel"), 1, false, model, 0)
            GLES30.glUniform1f(p.u("uSel"), 0f)
            GLES30.glUniform1f(p.u("uDim"), 1f)
            val b = beforeGpu
            if (b != null && comparing(s)) {
                // v8: antes (esquerda da divisão) e depois (direita), na mesma posição e escala
                val split = (s.compare * lastW).toInt().coerceIn(0, lastW)
                GLES30.glEnable(GLES30.GL_SCISSOR_TEST)
                GLES30.glScissor(0, 0, split, lastH)
                drawTextured(p, b, mode)
                GLES30.glScissor(split, 0, lastW - split, lastH)
                drawTextured(p, f, mode)
                GLES30.glDisable(GLES30.GL_SCISSOR_TEST)
            } else {
                drawTextured(p, f, mode)
            }
        }
    }

    /** Desenha a malha com a textura dela (só no modo normal; o holograma usa a cor por vértice). */
    private fun drawTextured(p: Prog, g: ModelGpu, mode: Int) {
        val tex = mode == 0 && g.tex != 0
        if (tex) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, g.tex)
            GLES30.glUniform1i(p.u("uTex"), 0)
        }
        GLES30.glUniform1f(p.u("uUseTex"), if (tex) 1f else 0f)
        drawGpu(g.gpu)
        if (tex) GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    private fun setHoloUniforms(p: Prog, s: FrameState) {
        val t = s.time
        var flicker = 0.93f + 0.07f * sin(t * 23f) * sin(t * 7.3f)
        if ((t * 0.37f) % 1f < 0.015f) flicker *= 0.65f
        GLES30.glUniform1f(p.u("uFlicker"), flicker)
        val speed = 0.35f + 0.9f * s.energy
        GLES30.glUniform1f(p.u("uScan"), ((t * speed) % 1.25f) - 0.1f)
        GLES30.glUniform1f(p.u("uBand"), 0.35f + 0.65f * s.energy)
        GLES30.glUniform1f(p.u("uGrid"), grid)
        GLES30.glUniform3f(p.u("uColor"), HOLO_BLUE[0], HOLO_BLUE[1], HOLO_BLUE[2])
    }

    private fun glitch(t: Float): Float = if ((t * 0.21f) % 1f < 0.02f) 1f else 0f

    private fun drawCore(s: FrameState) {
        val p = pHolo ?: return
        val g = gCore ?: return
        GLES30.glUseProgram(p.id)
        val r = 0.42f * (1f + 0.06f * sin(s.time * 4f))
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, 0f, 0.95f, 0f)
        Matrix.rotateM(model, 0, s.time * 40f, 0.2f, 1f, 0.1f)
        Matrix.scaleM(model, 0, r, r, r)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        GLES30.glUniformMatrix4fv(p.u("uModel"), 1, false, model, 0)
        GLES30.glUniform3f(p.u("uCam"), cam[0], cam[1], cam[2])
        GLES30.glUniform1f(p.u("uTime"), s.time)
        GLES30.glUniform1f(p.u("uBaseY"), 0.95f - r)
        GLES30.glUniform1f(p.u("uHeight"), 2f * r)
        GLES30.glUniform1f(p.u("uCutLo"), -10f)
        GLES30.glUniform1f(p.u("uCutHi"), 10f)
        GLES30.glUniform1f(p.u("uEdge"), 0f)
        GLES30.glUniform1f(p.u("uGlitch"), 0f)
        GLES30.glUniform1f(p.u("uSel"), 0f)
        GLES30.glUniform1f(p.u("uDim"), 0.5f + 0.5f * s.energy)
        setHoloUniforms(p, s)
        GLES30.glUniform1f(p.u("uGrid"), 6f)
        drawGpu(g)
    }

    // ───────────────────────── cenário ─────────────────────────

    private fun drawBackground(s: FrameState) {
        val p = pBg ?: return
        val g = gBg ?: return
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glUseProgram(p.id)
        GLES30.glUniform2f(p.u("uRes"), lastW.toFloat(), lastH.toFloat())
        GLES30.glUniform2f(p.u("uGlow"), s.focusX + s.focusW / 2f, 1f - (s.focusY + s.focusH * 0.58f))
        GLES30.glUniform1f(p.u("uEnergy"), s.energy)
        drawGpu(g)
        GLES30.glDepthMask(true)
    }

    private fun drawFloor(s: FrameState) {
        val p = pFloor ?: return
        val g = gFloor ?: return
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glUseProgram(p.id)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        GLES30.glUniform1f(p.u("uY"), FLOOR_Y)
        GLES30.glUniform1f(p.u("uTime"), s.time)
        GLES30.glUniform1f(p.u("uEnergy"), s.energy)
        drawGpu(g)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawPedestal(s: FrameState) {
        val p = pPed ?: return
        val g = gPed ?: return
        GLES30.glUseProgram(p.id)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        GLES30.glUniform3f(p.u("uCam"), cam[0], cam[1], cam[2])
        GLES30.glUniform1f(p.u("uTime"), s.time)
        GLES30.glUniform1f(p.u("uEnergy"), s.energy)
        drawGpu(g)
    }

    private fun drawCone(s: FrameState) {
        val p = pCone ?: return
        val g = gCone ?: return
        val holo = if (s.modeTo == 1) 1f else 0f
        GLES30.glUseProgram(p.id)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        GLES30.glUniform3f(p.u("uCam"), cam[0], cam[1], cam[2])
        GLES30.glUniform1f(p.u("uR0"), 1.0f)
        GLES30.glUniform1f(p.u("uR1"), 1.12f)
        GLES30.glUniform1f(p.u("uH"), max(height + 0.5f, 2.1f))
        GLES30.glUniform1f(p.u("uTime"), s.time)
        GLES30.glUniform1f(p.u("uI"), 0.07f + 0.05f * holo + 0.22f * s.energy)
        GLES30.glUniform3f(p.u("uColor"), HOLO_BLUE[0], HOLO_BLUE[1], HOLO_BLUE[2])
        drawGpu(g)
    }

    private fun ribbon(p: Prog, g: Gpu, r: Float, w: Float, y: Float, tiltX: Float, tiltZ: Float, rot: Float,
                       color: FloatArray, intensity: Float, dash: Float, speed: Float, time: Float) {
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, 0f, y, 0f)
        Matrix.rotateM(model, 0, tiltX, 1f, 0f, 0f)
        Matrix.rotateM(model, 0, tiltZ, 0f, 0f, 1f)
        Matrix.rotateM(model, 0, rot, 0f, 1f, 0f)
        GLES30.glUniformMatrix4fv(p.u("uModel"), 1, false, model, 0)
        GLES30.glUniform1f(p.u("uR"), r)
        GLES30.glUniform1f(p.u("uW"), w)
        GLES30.glUniform3f(p.u("uColor"), color[0], color[1], color[2])
        GLES30.glUniform1f(p.u("uI"), intensity)
        GLES30.glUniform1f(p.u("uDash"), dash)
        GLES30.glUniform1f(p.u("uSpeed"), speed)
        GLES30.glUniform1f(p.u("uTime"), time)
        drawGpu(g)
    }

    private fun drawRings(s: FrameState) {
        val p = pRibbon ?: return
        val g = gRibbon ?: return
        GLES30.glUseProgram(p.id)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        val e = s.energy
        val h = if (full != null) height else 1.7f
        for (r in rings) {
            val rot = s.time * r.speed * (1f + 3f * e) * 57.3f
            ribbon(p, g, r.radius + 0.06f * e * sin(s.time * 2f + r.radius * 5f), r.width, 0.05f + r.heightFrac * h,
                r.tiltX, r.tiltZ, rot, r.color, r.intensity * (0.75f + 0.9f * e), r.dash, r.speed * (1f + 2f * e), s.time)
        }
        // halos do pedestal (imitam o brilho do neon)
        ribbon(p, g, 1.06f, 0.10f, 0.004f, 0f, 0f, 0f, CYAN, 0.30f + 0.45f * e, 0f, 0.2f, s.time)
        ribbon(p, g, 1.60f, 0.12f, -0.33f, 0f, 0f, 0f, VIOLET, 0.35f + 0.25f * e, 0f, 0.15f, s.time)
    }

    private fun drawScanDisc(s: FrameState) {
        val p = pDisc ?: return
        val g = gDisc ?: return
        val h = if (full != null) height else 1.7f
        GLES30.glUseProgram(p.id)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        GLES30.glUniform1f(p.u("uR"), 1.1f)
        GLES30.glUniform1f(p.u("uY"), 0.05f + (0.5f + 0.5f * sin(s.time * 1.3f)) * h)
        GLES30.glUniform1f(p.u("uI"), 0.9f * s.energy)
        GLES30.glUniform1f(p.u("uTime"), s.time)
        GLES30.glUniform3f(p.u("uColor"), CYAN[0], CYAN[1], CYAN[2])
        drawGpu(g)
    }

    private fun drawParticles(s: FrameState) {
        val p = pParticles ?: return
        val g = gParticles ?: return
        GLES30.glUseProgram(p.id)
        GLES30.glUniformMatrix4fv(p.u("uVP"), 1, false, vp, 0)
        GLES30.glUniform1f(p.u("uTime"), s.time)
        GLES30.glUniform1f(p.u("uEnergy"), s.energy)
        GLES30.glUniform1f(p.u("uHeight"), max(if (full != null) height else 1.7f, 1.2f))
        GLES30.glUniform1f(p.u("uPointScale"), lastH * 0.012f)
        GLES30.glUniform3f(p.u("uColor"), CYAN[0], CYAN[1], CYAN[2])
        drawGpu(g)
    }

    // ── modo pirâmide: 4 vistas em cruz, a base de cada uma virada para o centro ──

    private fun drawPyramid(s: FrameState) {
        if (full == null && !s.showCore) return
        val side = min(lastW, lastH)
        val tile = side / 3
        val ox = (lastW - side) / 2
        val oy = (lastH - side) / 2
        lift = liftFor(s)
        val h = if (full != null) height else 1.7f
        val rc = 0.5f * sqrt(h * h + 4.2f) * (1f + 0.35f * s.explode) + 0.1f
        val dist = rc / tan(FOV / 2f * PI.toFloat() / 180f) / s.zoom.coerceIn(0.4f, 3f)
        val ty = h / 2f + lift
        // (coluna, linha a partir de baixo, giro na tela, giro do modelo)
        val tiles = arrayOf(floatArrayOf(1f, 0f, 180f, 0f), floatArrayOf(2f, 1f, -90f, 90f),
            floatArrayOf(1f, 2f, 0f, 180f), floatArrayOf(0f, 1f, 90f, 270f))
        val baseYaw = s.yaw
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        for (t in tiles) {
            GLES30.glViewport(ox + t[0].toInt() * tile, oy + t[1].toInt() * tile, tile, tile)
            cam[0] = 0f
            cam[1] = ty + dist * 0.12f
            cam[2] = -dist
            Matrix.setLookAtM(view, 0, cam[0], cam[1], cam[2], 0f, ty, 0f, 0f, 1f, 0f)
            Matrix.perspectiveM(tmp, 0, FOV, 1f, 0.05f, 80f)
            Matrix.setRotateM(tmp2, 0, t[2], 0f, 0f, 1f)
            Matrix.multiplyMM(proj, 0, tmp2, 0, tmp, 0)
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
            s.yaw = baseYaw + t[3]
            GLES30.glDepthMask(true)
            GLES30.glDisable(GLES30.GL_BLEND)
            drawModelPhase(s, additive = false)
            additive(true)
            drawModelPhase(s, additive = true)
            additive(false)
        }
        s.yaw = baseYaw
        GLES30.glViewport(0, 0, lastW, lastH)
    }

    // ───────────────────────── toque: escolher a peça ─────────────────────────

    /** Índice da peça sob o ponto (pixels da tela) na visão explodida, ou -1. Chamar no GL. */
    fun pick(px: Float, py: Float, s: FrameState): Int {
        if (!useExploded(s) || s.pyramid) return -1
        camera(s)
        lift = liftFor(s)
        val nx = 2f * px / lastW - 1f
        val ny = 1f - 2f * py / lastH
        val inv = FloatArray(16)
        if (!Matrix.invertM(inv, 0, vp, 0)) return -1
        val near = unproject(inv, nx, ny, -1f)
        val far = unproject(inv, nx, ny, 1f)
        var best = -1
        var bestT = Float.MAX_VALUE
        val invM = FloatArray(16)
        for (i in partGpus.indices) {
            modelMatrix(partOffsets[i], s, model)
            if (!Matrix.invertM(invM, 0, model, 0)) continue
            val o = transform(invM, near)
            val e = transform(invM, far)
            val d = floatArrayOf(e[0] - o[0], e[1] - o[1], e[2] - o[2])
            val g = partGpus[i]
            if (!hitsBox(o, d, g.min, g.max)) continue
            val t = rayMesh(o, d, g.data, bestT)
            if (t < bestT) {
                bestT = t
                best = i
            }
        }
        return best
    }

    /** Posição na tela (pixels) do centro da peça i, para a etiqueta com o nome. */
    fun partScreen(i: Int, s: FrameState, out: FloatArray): Boolean {
        if (i < 0 || i >= partCenters.size || s.pyramid) return false
        modelMatrix(partOffsets[i], s, model)
        val c = partCenters[i]
        val wv = FloatArray(4)
        Matrix.multiplyMV(wv, 0, model, 0, floatArrayOf(c[0], c[1], c[2], 1f), 0)
        val clip = FloatArray(4)
        Matrix.multiplyMV(clip, 0, vp, 0, wv, 0)
        if (clip[3] <= 1e-4f) return false
        out[0] = (clip[0] / clip[3] + 1f) / 2f * lastW
        out[1] = (1f - clip[1] / clip[3]) / 2f * lastH
        return true
    }

    private fun unproject(inv: FloatArray, x: Float, y: Float, z: Float): FloatArray {
        val r = FloatArray(4)
        Matrix.multiplyMV(r, 0, inv, 0, floatArrayOf(x, y, z, 1f), 0)
        return floatArrayOf(r[0] / r[3], r[1] / r[3], r[2] / r[3])
    }

    private fun transform(m: FloatArray, p: FloatArray): FloatArray {
        val r = FloatArray(4)
        Matrix.multiplyMV(r, 0, m, 0, floatArrayOf(p[0], p[1], p[2], 1f), 0)
        return floatArrayOf(r[0], r[1], r[2])
    }

    private fun hitsBox(o: FloatArray, d: FloatArray, lo: FloatArray, hi: FloatArray): Boolean {
        var t0 = 0f
        var t1 = 1f
        for (a in 0 until 3) {
            if (abs(d[a]) < 1e-9f) {
                if (o[a] < lo[a] || o[a] > hi[a]) return false
                continue
            }
            var ta = (lo[a] - o[a]) / d[a]
            var tb = (hi[a] - o[a]) / d[a]
            if (ta > tb) { val x = ta; ta = tb; tb = x }
            t0 = max(t0, ta)
            t1 = min(t1, tb)
            if (t0 > t1) return false
        }
        return true
    }

    /** Möller–Trumbore em todos os triângulos; retorna o menor t (0..1 no segmento) ou MAX_VALUE. */
    private fun rayMesh(o: FloatArray, d: FloatArray, m: MeshData, limit: Float): Float {
        val p = m.positions
        val idx = m.indices
        var best = limit
        var t = 0
        while (t < idx.size) {
            val a = 3 * idx[t]
            val b = 3 * idx[t + 1]
            val c = 3 * idx[t + 2]
            t += 3
            val e1x = p[b] - p[a]; val e1y = p[b + 1] - p[a + 1]; val e1z = p[b + 2] - p[a + 2]
            val e2x = p[c] - p[a]; val e2y = p[c + 1] - p[a + 1]; val e2z = p[c + 2] - p[a + 2]
            val px = d[1] * e2z - d[2] * e2y
            val py = d[2] * e2x - d[0] * e2z
            val pz = d[0] * e2y - d[1] * e2x
            val det = e1x * px + e1y * py + e1z * pz
            if (abs(det) < 1e-12f) continue
            val inv = 1f / det
            val sx = o[0] - p[a]; val sy = o[1] - p[a + 1]; val sz = o[2] - p[a + 2]
            val u = (sx * px + sy * py + sz * pz) * inv
            if (u < 0f || u > 1f) continue
            val qx = sy * e1z - sz * e1y
            val qy = sz * e1x - sx * e1z
            val qz = sx * e1y - sy * e1x
            val v = (d[0] * qx + d[1] * qy + d[2] * qz) * inv
            if (v < 0f || u + v > 1f) continue
            val tt = (e2x * qx + e2y * qy + e2z * qz) * inv
            if (tt in 0f..best) best = tt
        }
        return best
    }

    // ───────────────────────── geometria ─────────────────────────

    private fun upload(m: MeshData): ModelGpu {
        val lo = floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        val hi = floatArrayOf(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE)
        val p = m.positions
        for (v in 0 until m.vertexCount) for (d in 0 until 3) {
            val x = p[3 * v + d]
            if (x < lo[d]) lo[d] = x
            if (x > hi[d]) hi[d] = x
        }
        if (m.vertexCount == 0) { lo.fill(0f); hi.fill(0f) }
        return ModelGpu(uploadMesh(m), lo, hi, m, if (m.hasTexture) uploadTexture(m) else 0)
    }

    /** Textura do modelo (RGBA, filtro linear, sem mipmaps: cada triângulo tem sua célula no atlas). */
    private fun uploadTexture(m: MeshData): Int {
        val t = m.texture ?: return 0
        val n = m.texSize
        val bb = ByteBuffer.allocateDirect(n * n * 4).order(ByteOrder.nativeOrder())
        for (p in t) {
            bb.put(((p shr 16) and 255).toByte()).put(((p shr 8) and 255).toByte()).put((p and 255).toByte()).put(255.toByte())
        }
        bb.position(0)
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA, n, n, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bb)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        return ids[0]
    }

    private fun freeTex(id: Int) {
        if (id != 0) GLES30.glDeleteTextures(1, intArrayOf(id), 0)
    }

    private fun uploadMesh(m: MeshData): Gpu {
        val n = m.vertexCount
        val data = FloatArray(n * 11)
        val uv = if (m.hasTexture) m.uvs else null
        for (v in 0 until n) {
            for (d in 0 until 3) {
                data[11 * v + d] = m.positions[3 * v + d]
                data[11 * v + 3 + d] = m.normals[3 * v + d]
                data[11 * v + 6 + d] = m.colors[3 * v + d]
            }
            if (uv != null) {
                data[11 * v + 9] = uv[2 * v]
                data[11 * v + 10] = uv[2 * v + 1]
            }
        }
        return makeGeometry(data, intArrayOf(3, 3, 3, 2), GLES30.GL_TRIANGLES, m.indices)
    }

    private fun makeGeometry(data: FloatArray, comps: IntArray, mode: Int, indices: IntArray? = null): Gpu {
        val ids = IntArray(2)
        GLES30.glGenVertexArrays(1, ids, 0)
        val vao = ids[0]
        val bufs = IntArray(if (indices != null) 2 else 1)
        GLES30.glGenBuffers(bufs.size, bufs, 0)
        GLES30.glBindVertexArray(vao)
        val vb = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        vb.put(data).position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, bufs[0])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, data.size * 4, vb, GLES30.GL_STATIC_DRAW)
        val stride = comps.sum() * 4
        var off = 0
        for ((a, c) in comps.withIndex()) {
            GLES30.glEnableVertexAttribArray(a)
            GLES30.glVertexAttribPointer(a, c, GLES30.GL_FLOAT, false, stride, off)
            off += c * 4
        }
        var count = data.size / comps.sum()
        if (indices != null) {
            val ib = ByteBuffer.allocateDirect(indices.size * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
            ib.put(indices).position(0)
            GLES30.glBindBuffer(GLES30.GL_ELEMENT_ARRAY_BUFFER, bufs[1])
            GLES30.glBufferData(GLES30.GL_ELEMENT_ARRAY_BUFFER, indices.size * 4, ib, GLES30.GL_STATIC_DRAW)
            count = indices.size
        }
        GLES30.glBindVertexArray(0)
        return Gpu(vao, bufs, count, mode, indices != null)
    }

    private fun drawGpu(g: Gpu) {
        GLES30.glBindVertexArray(g.vao)
        if (g.indexed) GLES30.glDrawElements(g.mode, g.count, GLES30.GL_UNSIGNED_INT, 0)
        else GLES30.glDrawArrays(g.mode, 0, g.count)
        GLES30.glBindVertexArray(0)
    }

    private fun free(g: Gpu) {
        GLES30.glDeleteBuffers(g.buffers.size, g.buffers, 0)
        GLES30.glDeleteVertexArrays(1, intArrayOf(g.vao), 0)
    }

    /** Pedestal: perfil girado em torno de y. zona: 1 disco emissor, 2 aro, 3 painel, 4 lateral, 5 base. */
    private fun buildPedestal(): Gpu {
        val profile = arrayOf(
            floatArrayOf(0f, 0f, 1.0f, 0f, 1f),
            floatArrayOf(1.0f, 0f, 1.12f, 0f, 2f),
            floatArrayOf(1.12f, 0f, 1.30f, 0f, 3f),
            floatArrayOf(1.30f, 0f, 1.30f, -0.12f, 4f),
            floatArrayOf(1.30f, -0.12f, 1.48f, -0.12f, 3f),
            floatArrayOf(1.48f, -0.12f, 1.48f, -0.30f, 4f),
            floatArrayOf(1.48f, -0.30f, 1.62f, -0.36f, 5f),
        )
        val n = 128
        val data = ArrayList<Float>()
        val idx = ArrayList<Int>()
        for (seg in profile) {
            val base = data.size / 9
            val dr = seg[2] - seg[0]
            val dy = seg[3] - seg[1]
            val len = sqrt(dr * dr + dy * dy).coerceAtLeast(1e-6f)
            val nr = -dy / len
            val ny = dr / len
            for (i in 0..n) {
                val a = TAU * i / n
                val ca = cos(a)
                val sa = sin(a)
                for (e in 0..1) {
                    val r = seg[2 * e]
                    val y = seg[2 * e + 1]
                    data.addAll(listOf(r * ca, y, r * sa, nr * ca, ny, nr * sa, seg[4], i.toFloat() / n, e.toFloat()))
                }
            }
            for (i in 0 until n) {
                val v0 = base + 2 * i
                idx.addAll(listOf(v0, v0 + 1, v0 + 2, v0 + 1, v0 + 3, v0 + 2))
            }
        }
        return makeGeometry(data.toFloatArray(), intArrayOf(3, 3, 3), GLES30.GL_TRIANGLES, idx.toIntArray())
    }

    /** Faixa em volta do eixo: (ângulo, b) com b em [b0, b1], em triangle strip. */
    private fun buildStrip(n: Int, b0: Float, b1: Float): Gpu {
        val data = FloatArray((n + 1) * 4)
        for (i in 0..n) {
            val a = TAU * i / n
            data[4 * i] = a
            data[4 * i + 1] = b0
            data[4 * i + 2] = a
            data[4 * i + 3] = b1
        }
        return makeGeometry(data, intArrayOf(2), GLES30.GL_TRIANGLE_STRIP)
    }

    private fun buildDisc(n: Int): Gpu {
        val data = FloatArray((n + 2) * 2)
        data[0] = 0f
        data[1] = 0f
        for (i in 0..n) {
            data[2 * (i + 1)] = TAU * i / n
            data[2 * (i + 1) + 1] = 1f
        }
        return makeGeometry(data, intArrayOf(2), GLES30.GL_TRIANGLE_FAN)
    }

    private fun buildParticles(n: Int): Gpu {
        val rnd = java.util.Random(7)
        val data = FloatArray(3 * n) { rnd.nextFloat() }
        return makeGeometry(data, intArrayOf(3), GLES30.GL_POINTS)
    }

    private fun icosphere(levels: Int): MeshData {
        val t = ((1.0 + sqrt(5.0)) / 2.0).toFloat()
        val verts = arrayListOf(
            floatArrayOf(-1f, t, 0f), floatArrayOf(1f, t, 0f), floatArrayOf(-1f, -t, 0f), floatArrayOf(1f, -t, 0f),
            floatArrayOf(0f, -1f, t), floatArrayOf(0f, 1f, t), floatArrayOf(0f, -1f, -t), floatArrayOf(0f, 1f, -t),
            floatArrayOf(t, 0f, -1f), floatArrayOf(t, 0f, 1f), floatArrayOf(-t, 0f, -1f), floatArrayOf(-t, 0f, 1f),
        ).map { v -> val l = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]); floatArrayOf(v[0] / l, v[1] / l, v[2] / l) }
            .toMutableList()
        var faces = mutableListOf(
            intArrayOf(0, 11, 5), intArrayOf(0, 5, 1), intArrayOf(0, 1, 7), intArrayOf(0, 7, 10), intArrayOf(0, 10, 11),
            intArrayOf(1, 5, 9), intArrayOf(5, 11, 4), intArrayOf(11, 10, 2), intArrayOf(10, 7, 6), intArrayOf(7, 1, 8),
            intArrayOf(3, 9, 4), intArrayOf(3, 4, 2), intArrayOf(3, 2, 6), intArrayOf(3, 6, 8), intArrayOf(3, 8, 9),
            intArrayOf(4, 9, 5), intArrayOf(2, 4, 11), intArrayOf(6, 2, 10), intArrayOf(8, 6, 7), intArrayOf(9, 8, 1),
        )
        repeat(levels) {
            val cache = HashMap<Long, Int>()
            fun mid(a: Int, b: Int): Int {
                val key = if (a < b) (a.toLong() shl 32) or b.toLong() else (b.toLong() shl 32) or a.toLong()
                return cache.getOrPut(key) {
                    val p = verts[a]
                    val q = verts[b]
                    val m = floatArrayOf(p[0] + q[0], p[1] + q[1], p[2] + q[2])
                    val l = sqrt(m[0] * m[0] + m[1] * m[1] + m[2] * m[2])
                    verts.add(floatArrayOf(m[0] / l, m[1] / l, m[2] / l))
                    verts.size - 1
                }
            }
            val next = ArrayList<IntArray>()
            for (f in faces) {
                val a = mid(f[0], f[1])
                val b = mid(f[1], f[2])
                val c = mid(f[2], f[0])
                next.add(intArrayOf(f[0], a, c)); next.add(intArrayOf(f[1], b, a))
                next.add(intArrayOf(f[2], c, b)); next.add(intArrayOf(a, b, c))
            }
            faces = next
        }
        val pos = FloatArray(verts.size * 3)
        verts.forEachIndexed { i, v -> v.copyInto(pos, 3 * i) }
        val idx = IntArray(faces.size * 3)
        faces.forEachIndexed { i, f -> f.copyInto(idx, 3 * i) }
        return MeshData(pos, pos.copyOf(), FloatArray(pos.size) { 1f }, idx)
    }

    // ───────────────────────── shaders ─────────────────────────

    private fun compile(type: Int, src: String, what: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val st = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, st, 0)
        if (st[0] == 0) {
            onError("shader ($what) não compilou: " + GLES30.glGetShaderInfoLog(s))
            GLES30.glDeleteShader(s)
            return 0
        }
        return s
    }

    private fun link(vs: String, fs: String, what: String): Prog? {
        val v = compile(GLES30.GL_VERTEX_SHADER, vs, what)
        val f = compile(GLES30.GL_FRAGMENT_SHADER, fs, what)
        if (v == 0 || f == 0) return null
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, v)
        GLES30.glAttachShader(p, f)
        GLES30.glLinkProgram(p)
        GLES30.glDeleteShader(v)
        GLES30.glDeleteShader(f)
        val st = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, st, 0)
        if (st[0] == 0) {
            onError("shader ($what) não ligou: " + GLES30.glGetProgramInfoLog(p))
            return null
        }
        return Prog(p)
    }
}

// Os shaders ficam fora da classe para não ocupar o objeto companheiro.
private const val VS_MODEL = """#version 300 es
uniform mat4 uVP;
uniform mat4 uModel;
uniform float uTime;
uniform float uGlitch;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNor;
layout(location = 2) in vec3 aCol;
layout(location = 3) in vec2 aUV;
out vec3 vWorld;
out vec3 vNor;
out vec3 vONor;
out vec3 vCol;
out vec3 vObj;
out vec2 vUV;
void main() {
    vec4 w = uModel * vec4(aPos, 1.0);
    if (uGlitch > 0.0) {
        float f = floor(uTime * 9.0);
        float r = fract(sin(floor(w.y * 16.0) * 91.7 + f * 17.3) * 43758.5453);
        w.x += step(0.9, r) * (r - 0.9) * 0.9;
    }
    vWorld = w.xyz;
    vNor = mat3(uModel) * aNor;
    vONor = aNor;
    vCol = aCol;
    vUV = aUV;
    vObj = aPos;
    gl_Position = uVP * w;
}"""

private const val FS_NORMAL = """#version 300 es
precision highp float;
in vec3 vWorld;
in vec3 vNor;
in vec3 vONor;
in vec3 vCol;
in vec3 vObj;
in vec2 vUV;
uniform sampler2D uTex;
uniform float uUseTex;
uniform vec3 uCam;
uniform float uBaseY;
uniform float uHeight;
uniform float uCutLo;
uniform float uCutHi;
uniform float uEdge;
uniform float uDim;
uniform float uSel;
uniform float uTime;
out vec4 outColor;
void main() {
    float hN = (vWorld.y - uBaseY) / uHeight;
    if (hN < uCutLo || hN > uCutHi) discard;
    vec3 n = normalize(vNor);
    if (!gl_FrontFacing) n = -n;
    vec3 v = normalize(uCam - vWorld);
    vec3 l1 = normalize(vec3(0.4, 0.8, -0.6));
    vec3 l2 = normalize(vec3(-0.7, 0.3, 0.5));
    float d1 = max(dot(n, l1), 0.0);
    float d2 = max(dot(n, l2), 0.0);
    vec3 hv = normalize(l1 + v);
    float spec = pow(clamp(dot(n, hv), 0.0, 1.0), 40.0) * 0.22;
    float rim = pow(clamp(1.0 - dot(n, v), 0.0, 1.0), 3.0);
    vec3 base = uUseTex > 0.5 ? texture(uTex, vUV).rgb : vCol;
    vec3 c = base * (0.28 + 0.65 * d1 + 0.22 * d2) + spec;
    c += rim * vec3(0.45, 0.30, 1.0) * 0.5;
    c += uSel * (vec3(0.05, 0.18, 0.25) + rim * vec3(0.3, 0.9, 1.0) * (0.8 + 0.2 * sin(uTime * 6.0)));
    c *= uDim;
    float e = uEdge * (1.0 - smoothstep(0.0, 0.035, abs(hN - uCutHi)));
    c += e * vec3(0.5, 0.9, 1.0) * 1.6;
    outColor = vec4(c, 1.0);
}"""

private const val FS_HOLO = """#version 300 es
precision highp float;
in vec3 vWorld;
in vec3 vNor;
in vec3 vONor;
in vec3 vCol;
in vec3 vObj;
uniform vec3 uCam;
uniform float uBaseY;
uniform float uHeight;
uniform float uCutLo;
uniform float uCutHi;
uniform float uEdge;
uniform float uDim;
uniform float uSel;
uniform float uTime;
uniform float uFlicker;
uniform float uScan;
uniform float uBand;
uniform float uGrid;
uniform vec3 uColor;
out vec4 outColor;
void main() {
    float hN = (vWorld.y - uBaseY) / uHeight;
    if (hN < uCutLo || hN > uCutHi) discard;
    vec3 n = normalize(vNor);
    vec3 v = normalize(uCam - vWorld);
    float ndv = abs(dot(n, v));
    float fres = pow(clamp(1.0 - ndv, 0.0, 1.0), 2.0);
    // linhas da malha: cortes nos planos x, y e z do objeto, com largura constante na tela
    vec3 p = vObj * uGrid;
    vec3 fw = max(fwidth(p), vec3(1e-4));
    vec3 g = abs(fract(p - 0.5) - 0.5) / fw;
    vec3 line = 1.0 - clamp(g - 0.25, 0.0, 1.0);
    vec3 an = abs(normalize(vONor));
    vec3 wgt = 1.0 - smoothstep(vec3(0.72), vec3(0.96), an);
    float lines = max(max(line.x * wgt.x, line.y * wgt.y * 1.15), line.z * wgt.z);
    vec3 p5 = p * 0.2;
    vec3 g5 = abs(fract(p5 - 0.5) - 0.5) / max(fwidth(p5), vec3(1e-4));
    vec3 major = 1.0 - clamp(g5 - 0.5, 0.0, 1.0);
    float majorL = max(max(major.x * wgt.x, major.y * wgt.y), major.z * wgt.z);
    float scanline = 0.78 + 0.22 * sin(gl_FragCoord.y * 1.9);
    float bd = (hN - uScan) * 12.0;
    float band = exp(-bd * bd) * uBand;
    float face = gl_FrontFacing ? 1.0 : 0.38;
    float luma = dot(vCol, vec3(0.3, 0.59, 0.11));
    float I = (0.06 + 0.95 * fres + 0.5 * lines + 0.35 * majorL) * face * (0.75 + 0.5 * luma);
    I += band * 0.55;
    I *= scanline * uFlicker * uDim * (1.0 + 0.9 * uSel);
    vec3 col = mix(uColor, vec3(0.82, 0.97, 1.0), clamp(I - 0.85, 0.0, 1.0) + band * 0.3 + uSel * 0.15);
    float e = uEdge * (1.0 - smoothstep(0.0, 0.035, abs(hN - uCutHi)));
    outColor = vec4(col * I * 0.85 + e * vec3(0.7, 0.95, 1.0) * 1.4, 1.0);
}"""

private const val VS_PED = """#version 300 es
uniform mat4 uVP;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNor;
layout(location = 2) in vec3 aAttr;
out vec3 vWorld;
out vec3 vNor;
out vec3 vAttr;
void main() {
    vWorld = aPos;
    vNor = aNor;
    vAttr = aAttr;
    gl_Position = uVP * vec4(aPos, 1.0);
}"""

private const val FS_PED = """#version 300 es
precision highp float;
in vec3 vWorld;
in vec3 vNor;
in vec3 vAttr;
uniform vec3 uCam;
uniform float uTime;
uniform float uEnergy;
out vec4 outColor;
void main() {
    vec3 n = normalize(vNor);
    vec3 v = normalize(uCam - vWorld);
    float r = length(vWorld.xz);
    float ang = atan(vWorld.z, vWorld.x);
    float zone = vAttr.x;
    float e = uEnergy;
    vec3 l = normalize(vec3(0.3, 1.0, -0.4));
    float dif = max(dot(n, l), 0.0);
    float fres = pow(clamp(1.0 - dot(n, v), 0.0, 1.0), 4.0);
    vec3 cyan = vec3(0.25, 0.75, 1.0);
    vec3 violet = vec3(0.55, 0.28, 1.0);
    vec3 c = vec3(0.04, 0.035, 0.09) * (0.35 + 0.9 * dif) + vec3(0.25, 0.2, 0.5) * fres * 0.5;
    if (zone < 1.5) {
        float rings = pow(clamp(0.5 + 0.5 * cos(r * 38.0 - uTime * (1.5 + 6.0 * e)), 0.0, 1.0), 8.0);
        float glow = exp(-r * 2.2);
        float s = fract(ang / 6.2831853 * 16.0);
        float spokes = (1.0 - smoothstep(0.0, 0.04, min(s, 1.0 - s))) * 0.12 * (1.0 - r);
        c = vec3(0.02, 0.03, 0.08) + cyan * (rings * (0.16 + 0.6 * e) + glow * (0.32 + 0.65 * e) + spokes);
    } else if (zone < 2.5) {
        c += cyan * (1.0 + 0.9 * e) * (0.75 + 0.25 * sin(ang * 3.0 + uTime * 2.0));
    } else if (zone < 3.5) {
        float s = fract(ang / 6.2831853 * 24.0);
        float line = 1.0 - smoothstep(0.0, 0.05, min(s, 1.0 - s));
        c += violet * line * (0.3 + 0.3 * e);
    } else if (zone < 4.5) {
        float bz = (vAttr.z - 0.5) * 7.0;
        float band = exp(-bz * bz);
        float dash = step(0.45, fract(vAttr.y * 48.0 - uTime * (0.3 + 1.5 * e)));
        c += violet * band * (0.45 + 0.55 * dash) * (0.9 + 0.8 * e);
    } else {
        c += violet * (0.8 + 0.6 * e) * (0.55 + 0.45 * vAttr.z);
    }
    outColor = vec4(c, 1.0);
}"""

private const val VS_RIBBON = """#version 300 es
uniform mat4 uVP;
uniform mat4 uModel;
uniform float uR;
uniform float uW;
layout(location = 0) in vec2 aAS;
out vec2 vAS;
void main() {
    float r = uR + aAS.y * uW;
    vAS = aAS;
    gl_Position = uVP * uModel * vec4(cos(aAS.x) * r, 0.0, sin(aAS.x) * r, 1.0);
}"""

private const val FS_RIBBON = """#version 300 es
precision highp float;
in vec2 vAS;
uniform vec3 uColor;
uniform float uI;
uniform float uDash;
uniform float uTime;
uniform float uSpeed;
out vec4 outColor;
void main() {
    float across = clamp(1.0 - abs(vAS.y), 0.0, 1.0);
    float g = pow(across, 3.0) * 0.6 + pow(across, 14.0) * 1.4;
    float u = vAS.x / 6.2831853;
    float m = 0.55 + 0.45 * sin(u * 12.566 + uTime * uSpeed * 3.0);
    float dash = uDash > 0.0 ? mix(0.2, 1.0, step(0.35, fract(u * uDash + uTime * uSpeed))) : 1.0;
    outColor = vec4(uColor * g * m * dash * uI, 1.0);
}"""

private const val VS_CONE = """#version 300 es
uniform mat4 uVP;
uniform float uR0;
uniform float uR1;
uniform float uH;
layout(location = 0) in vec2 aAV;
out vec2 vAV;
out vec3 vWorld;
out vec3 vNor;
void main() {
    float r = mix(uR0, uR1, aAV.y);
    vec3 p = vec3(cos(aAV.x) * r, aAV.y * uH, sin(aAV.x) * r);
    vWorld = p;
    vNor = vec3(cos(aAV.x), 0.0, sin(aAV.x));
    vAV = aAV;
    gl_Position = uVP * vec4(p, 1.0);
}"""

private const val FS_CONE = """#version 300 es
precision highp float;
in vec2 vAV;
in vec3 vWorld;
in vec3 vNor;
uniform vec3 uCam;
uniform vec3 uColor;
uniform float uI;
uniform float uTime;
out vec4 outColor;
void main() {
    vec3 v = normalize(uCam - vWorld);
    float edge = 1.0 - abs(dot(normalize(vNor), v));
    float u = vAV.x;
    float streak = 0.5 + 0.5 * sin(u * 47.0 + sin(u * 13.0 + uTime * 0.7) * 2.0);
    float fade = pow(clamp(1.0 - vAV.y, 0.0, 1.0), 1.8);
    float I = uI * fade * (0.25 + 0.75 * edge * edge) * (0.55 + 0.45 * streak);
    outColor = vec4(uColor * I, 1.0);
}"""

private const val VS_DISC = """#version 300 es
uniform mat4 uVP;
uniform float uR;
uniform float uY;
layout(location = 0) in vec2 aAR;
out float vR;
void main() {
    vR = aAR.y;
    gl_Position = uVP * vec4(cos(aAR.x) * aAR.y * uR, uY, sin(aAR.x) * aAR.y * uR, 1.0);
}"""

private const val FS_DISC = """#version 300 es
precision highp float;
in float vR;
uniform vec3 uColor;
uniform float uI;
uniform float uTime;
out vec4 outColor;
void main() {
    float r = vR;
    float dr = (r - 0.97) * 30.0;
    float rim = exp(-dr * dr);
    float rings = pow(clamp(0.5 + 0.5 * cos(r * 50.0 - uTime * 4.0), 0.0, 1.0), 12.0) * 0.25 * r;
    float I = uI * (rim + rings + 0.08 * r * r);
    outColor = vec4(uColor * I, 1.0);
}"""

private const val VS_PARTICLES = """#version 300 es
uniform mat4 uVP;
uniform float uTime;
uniform float uEnergy;
uniform float uHeight;
uniform float uPointScale;
layout(location = 0) in vec3 aSeed;
out float vA;
void main() {
    float speed = 0.06 + aSeed.y * 0.16;
    float t = fract(aSeed.x + uTime * speed * (0.5 + 1.5 * uEnergy));
    float ang = aSeed.z * 6.2831853 + uTime * (0.2 + 0.5 * aSeed.y) * (0.5 + uEnergy);
    float rad = 0.2 + 0.9 * fract(aSeed.z * 7.13 + aSeed.x * 3.1);
    vec3 p = vec3(cos(ang) * rad, t * uHeight * 1.3, sin(ang) * rad);
    gl_Position = uVP * vec4(p, 1.0);
    gl_PointSize = uPointScale * (1.5 + 3.0 * fract(aSeed.y * 13.7)) / max(gl_Position.w, 0.1);
    vA = (1.0 - t) * smoothstep(0.0, 0.08, t) * (0.12 + 0.88 * uEnergy);
}"""

private const val FS_PARTICLES = """#version 300 es
precision highp float;
in float vA;
uniform vec3 uColor;
out vec4 outColor;
void main() {
    float d = length(gl_PointCoord - vec2(0.5));
    float a = smoothstep(0.5, 0.0, d);
    outColor = vec4(uColor * a * a * vA, 1.0);
}"""

private const val VS_BG = """#version 300 es
layout(location = 0) in vec2 aP;
void main() {
    gl_Position = vec4(aP, 0.0, 1.0);
}"""

private const val FS_BG = """#version 300 es
precision highp float;
uniform vec2 uRes;
uniform vec2 uGlow;
uniform float uEnergy;
out vec4 outColor;
void main() {
    vec2 uv = gl_FragCoord.xy / uRes;
    vec2 d = (uv - uGlow) * vec2(uRes.x / uRes.y, 1.0);
    float r = length(d);
    vec3 c = mix(vec3(0.010, 0.008, 0.030), vec3(0.030, 0.018, 0.075), uv.y);
    c += vec3(0.22, 0.09, 0.50) * exp(-r * 2.4) * 0.45;
    c += vec3(0.06, 0.28, 0.65) * exp(-r * 5.5) * (0.18 + 0.32 * uEnergy);
    float sky = smoothstep(0.6, 1.0, uv.y);
    float beams = pow(abs(sin((uv.x - 0.5) / max(1.2 - uv.y, 0.15) * 9.0)), 40.0);
    c += vec3(0.35, 0.15, 0.8) * beams * sky * 0.10;
    vec2 q = uv - 0.5;
    c *= 1.0 - 0.9 * dot(q, q);
    outColor = vec4(c, 1.0);
}"""

private const val VS_FLOOR = """#version 300 es
uniform mat4 uVP;
uniform float uY;
layout(location = 0) in vec2 aXZ;
out vec2 vXZ;
void main() {
    vXZ = aXZ;
    gl_Position = uVP * vec4(aXZ.x, uY, aXZ.y, 1.0);
}"""

private const val FS_FLOOR = """#version 300 es
precision highp float;
in vec2 vXZ;
uniform float uTime;
uniform float uEnergy;
out vec4 outColor;
void main() {
    float r = length(vXZ);
    float fade = 1.0 - smoothstep(2.0, 8.5, r);
    vec2 q = vXZ * 1.25;
    vec2 g = abs(fract(q) - 0.5) / max(fwidth(q), vec2(1e-4));
    float grid = 1.0 - min(min(g.x, g.y), 1.0);
    float rr = r * 0.8 - uTime * 0.05;
    float circ = 1.0 - clamp(abs(fract(rr) - 0.5) / max(fwidth(rr), 1e-4), 0.0, 1.0);
    vec3 c = vec3(0.025, 0.02, 0.06);
    c += vec3(0.30, 0.15, 0.75) * grid * 0.22;
    c += vec3(0.20, 0.45, 1.0) * circ * 0.10;
    c += vec3(0.35, 0.18, 0.9) * exp(-r * 1.1) * (0.35 + 0.25 * uEnergy);
    outColor = vec4(c, fade);
}"""

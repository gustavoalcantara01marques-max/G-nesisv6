package com.prompt3d.app

import android.content.Context
import android.opengl.GLSurfaceView
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.min

/**
 * Visualizador 3D do Gênesis: o modelo gira sobre o pedestal. 1 dedo gira e inclina,
 * 2 dedos dão zoom, toque duplo volta à vista inicial e, na visão explodida, um toque
 * escolhe a peça.
 */
class MeshView(ctx: Context) : GLSurfaceView(ctx), GLSurfaceView.Renderer {
    interface Listener {
        /** Peça escolhida pelo toque (-1 = nenhuma). Na linha principal. */
        fun onPartPicked(index: Int)
        /** Posição da peça escolhida na tela, para a etiqueta. Na linha principal. */
        fun onPartScreen(x: Float, y: Float, visible: Boolean)
    }

    var listener: Listener? = null
    val renderer = HoloRenderer()

    // pedidos da interface (qualquer linha)
    @Volatile var hologram = false
    @Volatile var generating = false
    @Volatile var exploded = false
    @Volatile var explodeAmount = 1f
    @Volatile var pyramid = false
    @Volatile var selected = -1
    /** Comparar antes x depois (v8): posição da divisão (0..1); < 0 = desligado. */
    @Volatile var compare = -1f
    @Volatile private var focus = floatArrayOf(0f, 0f, 1f, 1f)

    // estado da animação (linha do GL)
    private val st = FrameState()
    private val t0 = System.nanoTime()
    private var lastNs = t0
    private var explodeCur = 0f
    private var energy = 0f
    private var modeTo = 0
    private var modeFrom = 0
    private var modeCut = 1f
    private var reveal = 1f
    private var hasModel = false
    @Volatile private var yaw = 205f
    @Volatile private var pitch = 12f
    @Volatile private var zoom = 1f
    @Volatile private var yawVel = 0f
    @Volatile private var lastTouchNs = 0L
    private var lastLabelNs = 0L
    private val screenPos = FloatArray(2)

    // toque
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var downNs = 0L
    private var lastTapNs = 0L
    private var moved = false

    private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            zoom = (zoom * detector.scaleFactor).coerceIn(0.5f, 2.6f)
            return true
        }
    })

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_CONTINUOUSLY
    }

    /** Troca o modelo. newMesh = modelo novo (materializa de baixo para cima); false = só as peças mudaram. */
    fun setModel(set: ModelSet?, newMesh: Boolean) {
        queueEvent {
            renderer.setModel(set)
            hasModel = set != null
            if (newMesh) {
                reveal = 0f
                selected = -1
            }
        }
    }

    /** Área livre da tela (pixels), onde o modelo fica centralizado. */
    fun setFocus(x: Int, y: Int, w: Int, h: Int) {
        val vw = width.coerceAtLeast(1).toFloat()
        val vh = height.coerceAtLeast(1).toFloat()
        focus = floatArrayOf(x / vw, y / vh, (w / vw).coerceIn(0.2f, 1f), (h / vh).coerceIn(0.2f, 1f))
    }

    fun resetView() {
        yaw = 205f
        pitch = 12f
        zoom = 1f
        yawVel = 0f
    }

    /** Cópia do estado atual (para gravar o vídeo igual ao que está na tela). */
    fun snapshotState(): FrameState = FrameState().also { synchronized(st) { it.copyFrom(st) } }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        renderer.init()
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {}

    override fun onDrawFrame(gl: GL10?) {
        val now = System.nanoTime()
        val dt = ((now - lastNs) / 1e9f).coerceIn(0f, 0.1f)
        lastNs = now
        val gen = generating
        energy += ((if (gen) 1f else 0f) - energy) * min(1f, dt * 2.5f)
        val want = if (gen || hologram) 1 else 0
        if (want != modeTo) {
            modeFrom = modeTo
            modeTo = want
            modeCut = 0f
        }
        if (modeCut < 1f) modeCut = min(1f, modeCut + dt / 0.9f)
        if (reveal < 1f) reveal = min(1f, reveal + dt / 1.4f)
        val target = if (exploded) explodeAmount else 0f
        explodeCur += (target - explodeCur) * min(1f, dt * 5f)
        if (abs(target - explodeCur) < 0.002f) explodeCur = target
        val idle = now - lastTouchNs > 4_000_000_000L
        if (idle) yaw += dt * (if (gen) 26f else 12f)
        yaw += yawVel * dt
        yawVel *= exp(-dt * 3f)

        synchronized(st) {
            st.time = (now - t0) / 1e9f
            st.yaw = yaw
            st.pitch = pitch
            st.zoom = zoom
            st.modeFrom = modeFrom
            st.modeTo = modeTo
            st.modeCut = modeCut
            st.reveal = reveal
            st.explode = explodeCur
            st.selected = if (explodeCur > 0.01f) selected else -1
            st.energy = energy
            st.showCore = gen && !hasModel
            st.pyramid = pyramid
            st.compare = compare
            val f = focus
            st.focusX = f[0]
            st.focusY = f[1]
            st.focusW = f[2]
            st.focusH = f[3]
        }
        renderer.draw(width, height, st)

        val sel = st.selected
        if (now - lastLabelNs > 50_000_000L) {
            lastLabelNs = now
            val ok = sel >= 0 && renderer.partScreen(sel, st, screenPos)
            val x = screenPos[0]
            val y = screenPos[1]
            post { listener?.onPartScreen(x, y, ok) }
        }
        // ~30 quadros por segundo (economiza bateria e não disputa a CPU com a geração)
        val spent = System.nanoTime() - now
        val frame = if (idle && !gen && modeCut >= 1f && reveal >= 1f) 50_000_000L else 33_000_000L
        if (spent < frame) {
            try {
                Thread.sleep((frame - spent) / 1_000_000L)
            } catch (_: InterruptedException) {
            }
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(e)
        lastTouchNs = System.nanoTime()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastX = e.x; lastY = e.y
                downX = e.x; downY = e.y
                downNs = System.nanoTime()
                moved = false
                yawVel = 0f
            }
            MotionEvent.ACTION_POINTER_DOWN -> moved = true
            MotionEvent.ACTION_POINTER_UP -> {
                val keep = if (e.actionIndex == 0) 1 else 0
                lastX = e.getX(keep); lastY = e.getY(keep)
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount == 1 && !scaleDetector.isInProgress) {
                val dx = e.x - lastX
                val dy = e.y - lastY
                if (hypot(e.x - downX, e.y - downY) > 12f * resources.displayMetrics.density) moved = true
                yaw += dx * 0.45f
                pitch = (pitch + dy * 0.3f).coerceIn(-5f, 65f)
                val dts = 0.016f
                yawVel = 0.6f * yawVel + 0.4f * (dx * 0.45f / dts)
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_UP -> {
                val now = System.nanoTime()
                if (!moved && now - downNs < 300_000_000L) {
                    if (now - lastTapNs < 320_000_000L) {
                        resetView()
                        lastTapNs = 0L
                    } else {
                        lastTapNs = now
                        yawVel = 0f
                        if (exploded) {
                            val x = e.x
                            val y = e.y
                            queueEvent {
                                val i = synchronized(st) { renderer.pick(x, y, st) }
                                post { listener?.onPartPicked(i) }
                            }
                        }
                    }
                } else if (!moved) {
                    yawVel = 0f
                } else {
                    yawVel = yawVel.coerceIn(-400f, 400f)
                }
            }
        }
        return true
    }
}

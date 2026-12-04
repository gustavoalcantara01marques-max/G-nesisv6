package com.prompt3d.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ExifInterface
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.ByteArrayInputStream
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Escaneamento 3D por foto guiada: a câmera mostra um quadro para enquadrar o objeto e um
 * indicador de inclinação (o ideal é de cima, em três-quartos, para a abertura aparecer).
 * A foto recortada no quadro volta para o app, que gera o modelo com o SF3D.
 */
class ScanActivity : Activity(), TextureView.SurfaceTextureListener, SensorEventListener {
    companion object {
        const val EXTRA_PATH = "foto"
        private const val REQ_CAMERA = 11
        /** Lado do quadro-guia em relação à largura da imagem. */
        const val GUIDE = 0.86f
    }

    private lateinit var texture: TextureView
    private lateinit var overlay: ScanOverlay
    private lateinit var review: FrameLayout
    private lateinit var reviewImage: ImageView
    private lateinit var torchBtn: LinearLayout
    private lateinit var shutter: View
    private lateinit var tips: TextView

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var previewSize = Size(1440, 1080)
    private var sensorOrientation = 90
    private var hasFlash = false
    private var torch = false
    private var capturing = false
    private var photo: Bitmap? = null
    private var sensors: SensorManager? = null
    private val grav = FloatArray(3)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val dm = resources.displayMetrics
        val w = dm.widthPixels
        val previewH = w * 4 / 3

        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val box = FrameLayout(this)
        texture = TextureView(this)
        overlay = ScanOverlay(this)
        box.addView(texture, FrameLayout.LayoutParams(w, previewH))
        box.addView(overlay, FrameLayout.LayoutParams(w, previewH))
        root.addView(box, FrameLayout.LayoutParams(w, previewH, Gravity.TOP).apply { topMargin = Theme.px(this@ScanActivity, 56) })

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(Theme.px(this@ScanActivity, 10), Theme.px(this@ScanActivity, 8), Theme.px(this@ScanActivity, 10), 0)
        }
        val close = Hud.button(this, "", IconDrawable.CLOSE)
        close.setOnClickListener { finish() }
        top.addView(close, LinearLayout.LayoutParams(Theme.px(this, 46), Theme.px(this, 42)))
        top.addView(Hud.text(this, "  Escaneamento 3D", 18f, Theme.TEXT, bold = true))
        root.addView(top, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, Theme.px(this, 56), Gravity.TOP))

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(Theme.px(this@ScanActivity, 16), 0, Theme.px(this@ScanActivity, 16), Theme.px(this@ScanActivity, 18))
        }
        tips = Hud.text(this, "Objeto inteiro dentro do quadro, sobre um fundo liso e bem iluminado. " +
            "Fotografe de cima, em três-quartos, para a abertura aparecer.", 13f, Theme.TEXT_DIM)
        tips.gravity = Gravity.CENTER
        bottom.addView(tips, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = Theme.px(this@ScanActivity, 14)
        })
        val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        torchBtn = Hud.button(this, "Luz", IconDrawable.FLASH)
        torchBtn.setOnClickListener { toggleTorch() }
        shutter = ShutterView(this)
        shutter.setOnClickListener { capture() }
        val gallerySpacer = View(this)
        controls.addView(torchBtn, LinearLayout.LayoutParams(Theme.px(this, 96), Theme.px(this, 46)))
        controls.addView(shutter, LinearLayout.LayoutParams(Theme.px(this, 84), Theme.px(this, 84)).apply {
            leftMargin = Theme.px(this@ScanActivity, 28); rightMargin = Theme.px(this@ScanActivity, 28)
        })
        controls.addView(gallerySpacer, LinearLayout.LayoutParams(Theme.px(this, 96), Theme.px(this, 46)))
        bottom.addView(controls)
        root.addView(bottom, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        // revisão da foto
        review = FrameLayout(this).apply { setBackgroundColor(Color.argb(235, 7, 6, 15)); visibility = View.GONE; isClickable = true }
        reviewImage = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
        review.addView(reviewImage, FrameLayout.LayoutParams((w * GUIDE).toInt(), (w * GUIDE).toInt(), Gravity.CENTER_HORIZONTAL or Gravity.TOP).apply {
            topMargin = Theme.px(this@ScanActivity, 56) + (previewH - (w * GUIDE).toInt()) / 2
        })
        val rv = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        val again = Hud.button(this, "Repetir", IconDrawable.BACK)
        again.setOnClickListener { hideReview() }
        val use = Hud.button(this, "Usar foto", IconDrawable.CUBE)
        use.setOnClickListener { usePhoto() }
        rv.addView(again, LinearLayout.LayoutParams(0, Theme.px(this, 52), 1f).apply { rightMargin = Theme.px(this@ScanActivity, 10) })
        rv.addView(use, LinearLayout.LayoutParams(0, Theme.px(this, 52), 1f))
        review.addView(rv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
            leftMargin = Theme.px(this@ScanActivity, 18); rightMargin = Theme.px(this@ScanActivity, 18); bottomMargin = Theme.px(this@ScanActivity, 30)
        })
        root.addView(review, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }

    override fun onResume() {
        super.onResume()
        startThread()
        if (texture.isAvailable) openCamera() else texture.surfaceTextureListener = this
        sensors?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    override fun onPause() {
        sensors?.unregisterListener(this)
        closeCamera()
        stopThread()
        super.onPause()
    }

    private fun startThread() {
        val t = HandlerThread("genesis-camera")
        t.start()
        thread = t
        handler = Handler(t.looper)
    }

    private fun stopThread() {
        thread?.quitSafely()
        try { thread?.join(500) } catch (_: InterruptedException) {}
        thread = null
        handler = null
    }

    // ───────────────────────── câmera ─────────────────────────

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = openCamera()
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}

    private fun ratio(s: Size) = s.width.toFloat() / s.height

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (camera != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQ_CAMERA)
            return
        }
        val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
        try {
            val id = mgr.cameraIdList.firstOrNull {
                mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: mgr.cameraIdList.firstOrNull() ?: run { fail("nenhuma câmera encontrada"); return }
            val ch = mgr.getCameraCharacteristics(id)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            Hud.enable(torchBtn, hasFlash)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: run { fail("câmera sem configurações"); return }
            val previews = map.getOutputSizes(SurfaceTexture::class.java)
            previewSize = previews.filter { abs(ratio(it) - 4f / 3f) < 0.02f && it.width <= 1920 }.maxByOrNull { it.width * it.height }
                ?: previews.filter { it.width <= 1920 }.maxByOrNull { it.width * it.height } ?: previews[0]
            val jpegs = map.getOutputSizes(ImageFormat.JPEG)
            val jpeg = jpegs.filter { abs(ratio(it) - ratio(previewSize)) < 0.02f && it.width * it.height <= 13_000_000 }.maxByOrNull { it.width * it.height }
                ?: jpegs.filter { it.width * it.height <= 13_000_000 }.maxByOrNull { it.width * it.height }
                ?: jpegs.minByOrNull { it.width * it.height } ?: Size(1920, 1440)
            resizePreview()
            val r = ImageReader.newInstance(jpeg.width, jpeg.height, ImageFormat.JPEG, 2)
            r.setOnImageAvailableListener({ rd ->
                val img = rd.acquireLatestImage() ?: return@setOnImageAvailableListener
                val bytes = try {
                    val buf = img.planes[0].buffer
                    ByteArray(buf.remaining()).also { buf.get(it) }
                } finally {
                    img.close()
                }
                val bmp = try { decodePhoto(bytes) } catch (t: Throwable) { null }
                runOnUiThread {
                    capturing = false
                    if (bmp == null) toast("Não consegui ler a foto, tente de novo") else showReview(bmp)
                }
            }, handler)
            reader = r
            mgr.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(c: CameraDevice) {
                    camera = c
                    startPreview()
                }

                override fun onDisconnected(c: CameraDevice) {
                    c.close()
                    camera = null
                }

                override fun onError(c: CameraDevice, error: Int) {
                    c.close()
                    camera = null
                    runOnUiThread { fail("erro da câmera ($error)") }
                }
            }, handler)
        } catch (e: Exception) {
            fail("não consegui abrir a câmera: ${e.message}")
        }
    }

    /** A prévia ocupa a largura da tela, com a proporção da câmera (em pé). */
    private fun resizePreview() {
        val w = resources.displayMetrics.widthPixels
        val h = (w * ratio(previewSize)).toInt()
        runOnUiThread {
            for (v in listOf<View>(texture, overlay)) {
                val lp = v.layoutParams
                lp.width = w
                lp.height = h
                v.layoutParams = lp
            }
        }
    }

    private fun startPreview() {
        val cam = camera ?: return
        val st = texture.surfaceTexture ?: return
        val r = reader ?: return
        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val surface = Surface(st)
        previewSurface = surface
        try {
            @Suppress("DEPRECATION")
            cam.createCaptureSession(listOf(surface, r.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    updatePreview()
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    runOnUiThread { fail("a câmera recusou a configuração") }
                }
            }, handler)
        } catch (e: Exception) {
            fail("não consegui iniciar a prévia: ${e.message}")
        }
    }

    private fun updatePreview() {
        val cam = camera ?: return
        val s = session ?: return
        val surface = previewSurface ?: return
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(surface)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            toast("prévia: ${e.message}")
        }
    }

    private fun toggleTorch() {
        if (!hasFlash) return
        torch = !torch
        Hud.setSelected(torchBtn, torch)
        handler?.post { updatePreview() }
    }

    private fun capture() {
        val cam = camera ?: return
        val s = session ?: return
        val r = reader ?: return
        if (capturing) return
        capturing = true
        overlay.flash()
        handler?.post {
            try {
                val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                b.addTarget(r.surface)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.FLASH_MODE, if (torch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF)
                b.set(CaptureRequest.JPEG_ORIENTATION, sensorOrientation)
                b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                s.capture(b.build(), null, handler)
            } catch (e: Exception) {
                runOnUiThread {
                    capturing = false
                    toast("não consegui tirar a foto: ${e.message}")
                }
            }
        }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        session = null
        try { camera?.close() } catch (_: Exception) {}
        camera = null
        reader?.close()
        reader = null
        previewSurface?.release()
        previewSurface = null
    }

    /** Lê o JPEG (girando pelo EXIF), recorta o quadro-guia e reduz para no máximo 1024 px. */
    private fun decodePhoto(bytes: ByteArray): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 1600) sample *= 2
        var bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: error("foto inválida")
        val rot = when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        if (rot != 0f) {
            val m = android.graphics.Matrix().apply { postRotate(rot) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        // a foto deve estar em pé, como a prévia; se o aparelho não girou, gira aqui
        if (bmp.width > bmp.height) {
            val m = android.graphics.Matrix().apply { postRotate(sensorOrientation.toFloat()) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        val side = (min(bmp.width, bmp.height) * GUIDE).toInt()
        val x = (bmp.width - side) / 2
        val y = (bmp.height - side) / 2
        var crop = Bitmap.createBitmap(bmp, x, y, side, side)
        if (side > 1024) crop = Bitmap.createScaledBitmap(crop, 1024, 1024, true)
        return crop
    }

    private fun showReview(b: Bitmap) {
        photo = b
        reviewImage.setImageBitmap(b)
        review.visibility = View.VISIBLE
    }

    private fun hideReview() {
        review.visibility = View.GONE
        photo = null
    }

    private fun usePhoto() {
        val b = photo ?: return
        try {
            val f = File(cacheDir, "escaneamento.jpg")
            f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            setResult(RESULT_OK, Intent().putExtra(EXTRA_PATH, f.absolutePath))
            finish()
        } catch (e: Exception) {
            toast("não consegui salvar a foto: ${e.message}")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_CAMERA) return
        if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) openCamera()
        else fail("Sem permissão da câmera. Libere em Configurações > Apps > Gênesis > Permissões.")
    }

    // ───────────────────────── inclinação ─────────────────────────

    override fun onSensorChanged(e: SensorEvent) {
        for (i in 0 until 3) grav[i] = 0.85f * grav[i] + 0.15f * e.values[i]
        val n = sqrt(grav[0] * grav[0] + grav[1] * grav[1] + grav[2] * grav[2])
        if (n < 1f) return
        // câmera traseira olha para -z do aparelho: inclinação para baixo = asin(az / |g|)
        val pitch = Math.toDegrees(asin((grav[2] / n).coerceIn(-1f, 1f).toDouble())).toFloat()
        val roll = Math.toDegrees(atan2(grav[0].toDouble(), grav[1].toDouble())).toFloat()
        overlay.setAngles(pitch, roll)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun fail(msg: String) {
        toast(msg)
        tips.text = msg
    }
}

/** Quadro-guia, varredura e inclinação desenhados sobre a prévia da câmera. */
class ScanOverlay(ctx: Context) : View(ctx) {
    private val dim = Paint().apply { color = Color.argb(130, 0, 0, 0) }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val txt = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Theme.TEXT; typeface = Theme.HEAD; textAlign = Paint.Align.CENTER }
    private val scan = Paint()
    private val path = Path()
    private val start = System.nanoTime()
    @Volatile private var pitch = 0f
    @Volatile private var roll = 0f
    private var flashAt = 0L

    fun setAngles(p: Float, r: Float) {
        pitch = p
        roll = r
    }

    fun flash() {
        flashAt = System.nanoTime()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        val w = width.toFloat()
        val h = height.toFloat()
        val side = min(w, h) * ScanActivity.GUIDE
        val r = RectF((w - side) / 2, (h - side) / 2, (w + side) / 2, (h + side) / 2)
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, w, h, Path.Direction.CW)
        path.addRect(r, Path.Direction.CW)
        canvas.drawPath(path, dim)

        val good = pitch in 22f..55f
        val level = abs(roll) < 5f
        val color = if (good) Theme.CYAN else Theme.VIOLET
        val c = side * 0.12f
        path.reset()
        path.fillType = Path.FillType.WINDING
        path.moveTo(r.left, r.top + c); path.lineTo(r.left, r.top); path.lineTo(r.left + c, r.top)
        path.moveTo(r.right - c, r.top); path.lineTo(r.right, r.top); path.lineTo(r.right, r.top + c)
        path.moveTo(r.right, r.bottom - c); path.lineTo(r.right, r.bottom); path.lineTo(r.right - c, r.bottom)
        path.moveTo(r.left + c, r.bottom); path.lineTo(r.left, r.bottom); path.lineTo(r.left, r.bottom - c)
        for ((sw, a) in listOf(10f to 40, 6f to 90, 3f to 255)) {
            stroke.strokeWidth = sw * d
            stroke.color = Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawPath(path, stroke)
        }
        // linha de varredura subindo e descendo dentro do quadro
        val t = (System.nanoTime() - start) / 1e9f
        val k = 0.5f + 0.5f * kotlin.math.sin(t * 1.6f)
        val y = r.top + k * r.height()
        scan.shader = LinearGradient(0f, y - 26 * d, 0f, y, Color.argb(0, 64, 196, 255), Color.argb(110, 64, 196, 255), Shader.TileMode.CLAMP)
        canvas.drawRect(r.left, y - 26 * d, r.right, y, scan)
        stroke.strokeWidth = 1.5f * d
        stroke.color = Theme.CYAN
        canvas.drawLine(r.left, y, r.right, y, stroke)
        // mira e nível
        val cx = w / 2
        val cy = h / 2
        stroke.color = if (level) Theme.CYAN else Color.argb(200, 255, 255, 255)
        stroke.strokeWidth = 2f * d
        canvas.save()
        canvas.rotate(-roll, cx, cy)
        canvas.drawLine(cx - 46 * d, cy, cx - 14 * d, cy, stroke)
        canvas.drawLine(cx + 14 * d, cy, cx + 46 * d, cy, stroke)
        canvas.restore()
        canvas.drawCircle(cx, cy, 5 * d, stroke)
        txt.textSize = 15 * d
        val msg = when {
            pitch < 22f -> String.format(Locale.US, "Incline o celular para baixo · %.0f° (ideal 30–45°)", pitch)
            pitch > 55f -> String.format(Locale.US, "De cima demais · %.0f° (ideal 30–45°)", pitch)
            else -> String.format(Locale.US, "Ângulo bom · %.0f°  ✓", pitch)
        }
        txt.color = if (good) Theme.CYAN else Theme.TEXT
        canvas.drawText(msg, cx, r.top - 12 * d, txt)
        val since = (System.nanoTime() - flashAt) / 1e9f
        if (flashAt != 0L && since < 0.25f) canvas.drawColor(Color.argb((180 * (1f - since / 0.25f)).toInt(), 255, 255, 255))
        postInvalidateOnAnimation()
    }
}

/** Botão de captura redondo, com aro neon. */
class ShutterView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isClickable = true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val d = resources.displayMetrics.density
        val cx = width / 2f
        val cy = height / 2f
        val r = min(cx, cy) - 6 * d
        p.style = Paint.Style.STROKE
        for ((sw, a) in listOf(10f to 40, 6f to 90, 3f to 255)) {
            p.strokeWidth = sw * d
            p.color = Color.argb(a, 64, 196, 255)
            canvas.drawCircle(cx, cy, r, p)
        }
        p.style = Paint.Style.FILL
        p.color = if (isPressed) Theme.CYAN else Color.argb(235, 234, 232, 255)
        canvas.drawCircle(cx, cy, r - 8 * d, p)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }
}

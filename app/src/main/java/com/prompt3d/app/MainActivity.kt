package com.prompt3d.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings as AndroidSettings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * Tela principal do Gênesis: o modelo no centro, sobre o pedestal holográfico, com o menu,
 * a Criação Rápida, os Modelos Recentes e as ferramentas do modelo em volta (HUD).
 * Em pé: menu em gaveta e painéis embaixo. Deitado: menu à esquerda e painéis à direita.
 */
class MainActivity : Activity(), Engine.Listener, MeshView.Listener {
    private lateinit var root: FrameLayout
    private lateinit var meshView: MeshView
    private lateinit var overlay: FrameLayout

    private lateinit var header: LinearLayout
    private lateinit var menuBtn: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var menuPanel: LinearLayout
    private lateinit var scrim: View

    private lateinit var quickCard: LinearLayout
    private lateinit var quickGrid: LinearLayout
    private val quickTiles = ArrayList<LinearLayout>()
    private lateinit var recentCard: LinearLayout
    private val recentSlots = ArrayList<ImageView>()
    private lateinit var recentEmpty: TextView
    private lateinit var bottomColumn: LinearLayout
    private lateinit var centerColumn: LinearLayout
    private lateinit var homeScroll: ScrollView
    private lateinit var homeColumn: LinearLayout

    private lateinit var toolScroll: LinearLayout
    // v9: 5 abas (Criar, Inspecionar, Modificar, Otimizar, Exportar)
    private val tabButtons = ArrayList<LinearLayout>()
    private val tabRows = ArrayList<LinearLayout>()
    private var currentTab = 0
    private lateinit var chipScroll: HorizontalScrollView
    private lateinit var btnVariation: LinearLayout
    private lateinit var btnResume: LinearLayout
    private lateinit var btnInspect: LinearLayout
    private lateinit var btnCritique: LinearLayout
    private lateinit var btnOverhang: LinearLayout
    private lateinit var btnThick: LinearLayout
    private lateinit var btnBackModel: LinearLayout
    private lateinit var btnAnalysis: LinearLayout
    private lateinit var btnChat: LinearLayout
    private lateinit var btnOptimize: LinearLayout
    private lateinit var btnRepair: LinearLayout
    private lateinit var btnMode: LinearLayout
    private lateinit var btnScale: LinearLayout
    private lateinit var btnSplit: LinearLayout
    private lateinit var btnCompare2: LinearLayout
    private lateinit var btnUndo2: LinearLayout
    private lateinit var btnHolo: LinearLayout
    private lateinit var btnExplode: LinearLayout
    private lateinit var btnPyramid: LinearLayout
    private lateinit var btnVideo: LinearLayout
    private lateinit var btnFix: LinearLayout
    private lateinit var btnRefine: LinearLayout
    private lateinit var btnExport: LinearLayout
    private lateinit var btnAr: LinearLayout
    // v8
    private lateinit var btnUndo: LinearLayout
    private lateinit var btnRedo: LinearLayout
    private lateinit var btnCompare: LinearLayout
    private lateinit var btnShare: LinearLayout
    private lateinit var compareBar: LinearLayout
    private lateinit var compareSeek: SeekBar
    private lateinit var btnPause: LinearLayout
    private lateinit var btnContinue: LinearLayout
    private var comparing = false
    private var shownBefore: MeshData? = null
    private var resumeAsked = false

    private lateinit var explodeBar: LinearLayout
    private lateinit var explodeSeek: SeekBar
    private lateinit var chipRow: LinearLayout
    private val chips = ArrayList<LinearLayout>()
    private lateinit var partLabel: TextView

    private lateinit var hudBox: LinearLayout
    private lateinit var progressHud: ProgressHud
    private lateinit var btnCancel: LinearLayout

    private lateinit var createPanel: LinearLayout
    private lateinit var createTitle: TextView
    private lateinit var promptEdit: EditText
    private lateinit var advancedBox: LinearLayout
    private lateinit var cParts: CheckBox
    private lateinit var sCandidates: Spinner
    private lateinit var sRounds: Spinner
    private lateinit var sRes: Spinner
    private lateinit var btnPrompt: LinearLayout
    private lateinit var btnGenerate: LinearLayout
    private var advancedMode = false

    private lateinit var pyramidExit: LinearLayout

    private var landscape = false
    private var drawerOpen = false
    private var pyramid = false
    private var recording = false
    private var wantExplode = false
    private var wasBusy = false
    private var shownMesh: MeshData? = null
    private var shownParts: List<PartMesh>? = null
    private val thumbs = HashMap<String, Bitmap>()
    private var logText: TextView? = null

    private fun px(v: Int) = Theme.px(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        HoloRenderer.onError = { Engine.log(it) }
        window.statusBarColor = Theme.BG
        window.navigationBarColor = Theme.BG
        root = FrameLayout(this).apply { setBackgroundColor(Theme.BG) }
        meshView = MeshView(this)
        meshView.listener = this
        root.addView(meshView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        overlay = FrameLayout(this)
        root.addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        buildViews()
        pyramidExit = Hud.button(this, "Sair da pirâmide", IconDrawable.CLOSE)
        pyramidExit.setOnClickListener { exitPyramid() }
        pyramidExit.visibility = View.GONE
        root.addView(pyramidExit, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, px(46), Gravity.TOP or Gravity.END).apply {
            topMargin = px(12); rightMargin = px(12)
        })
        arrange()
        setContentView(root)
        overlay.viewTreeObserver.addOnGlobalLayoutListener { updateFocus() }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        if (Engine.logSnapshot().isEmpty()) Engine.log("Gênesis v${BuildConfig.VERSION_NAME}: toque em Texto para 3D, Imagem para 3D ou Escaneamento 3D.")
        Engine.addListener(this)
        refresh()
        refreshRecents()
    }

    override fun onDestroy() {
        Engine.removeListener(this)
        super.onDestroy()
    }

    // ───────────────────────── montagem das peças da tela ─────────────────────────

    private fun buildViews() {
        // cabeçalho: logo, nome e status
        header = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        menuBtn = Hud.button(this, "", IconDrawable.MENU)
        menuBtn.setOnClickListener { toggleDrawer() }
        // v8: logo com fundo transparente (o brilho do HUD aparece por trás)
        val logo = ImageView(this).apply {
            setImageResource(R.drawable.logo_genesis)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val title = Hud.text(this, "GÊNESIS", 19f, Theme.TEXT, bold = true)
        title.letterSpacing = 0.18f
        statusView = Hud.text(this, "", 11f, Theme.TEXT_DIM)
        statusView.maxLines = 1
        statusView.ellipsize = android.text.TextUtils.TruncateAt.END
        titles.addView(title)
        titles.addView(statusView)
        header.addView(menuBtn, LinearLayout.LayoutParams(px(46), px(44)).apply { rightMargin = px(6) })
        header.addView(logo, LinearLayout.LayoutParams(px(48), px(48)).apply { rightMargin = px(8) })
        header.addView(titles, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        // menu
        menuPanel = Hud.panel(this)
        val items = listOf(
            Triple("Início", IconDrawable.HOME) { goHome() },
            Triple("Criar Modelo", IconDrawable.CUBE) { openCreate(false) },
            Triple("Editar Modelo", IconDrawable.EDIT) { editMenu() },
            Triple("Meus Projetos", IconDrawable.FOLDER) { showGallery() },
            Triple("Nuvem", IconDrawable.CLOUD) { showCloud() },
            Triple("Configurações", IconDrawable.GEAR) { showOptions() },
            Triple("Fila de gerações", IconDrawable.FOLDER) { showQueue() },
            Triple("Retomar geração", IconDrawable.PLAY) { askResume(true) },
            Triple("Diagnóstico", IconDrawable.FLASH) { showDiagnostics() },
            Triple("Registro", IconDrawable.LOG) { showLog() },
            Triple("Sobre", IconDrawable.INFO) { showAbout() },
        )
        for ((i, it) in items.withIndex()) {
            val row = menuItem(it.first, it.second, i == 0)
            val action = it.third
            row.setOnClickListener {
                closeDrawer()
                action()
            }
            menuPanel.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = px(4)
            })
        }
        scrim = View(this).apply {
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeDrawer() }
        }

        // Criação Rápida
        quickCard = Hud.panel(this)
        quickCard.addView(cardTitle("Criação Rápida", IconDrawable.FLASH))
        val tiles = listOf(
            Triple("Texto para 3D", IconDrawable.CUBE) { openCreate(false) },
            Triple("Imagem para 3D", IconDrawable.IMAGE) { pickImage() },
            Triple("Escaneamento 3D", IconDrawable.SCAN) { startScan() },
            Triple("Modo Avançado", IconDrawable.WAND) { openCreate(true) },
        )
        for (t in tiles) {
            val b = Hud.button(this, t.first, t.second, tile = true)
            val action = t.third
            b.setOnClickListener { action() }
            quickTiles.add(b)
        }
        quickGrid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        quickCard.addView(quickGrid)

        // Modelos Recentes
        recentCard = Hud.panel(this)
        val rh = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        rh.addView(Hud.text(this, "Modelos Recentes", 15f, Theme.TEXT, bold = true), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val all = Hud.text(this, "Ver todos →", 13f, Theme.CYAN, bold = true)
        all.setPadding(px(8), px(4), 0, px(4))
        all.setOnClickListener { showGallery() }
        rh.addView(all)
        recentCard.addView(rh, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = px(8)
        })
        val rr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (i in 0 until 3) {
            val frame = FrameLayout(this).apply {
                background = NeonDrawable(this@MainActivity, chamferDp = 10f, top = Theme.TILE_TOP, bottom = Theme.TILE_BOTTOM)
                setPadding(px(6), px(6), px(6), px(6))
                isClickable = true
            }
            val iv = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
            frame.addView(iv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            recentSlots.add(iv)
            rr.addView(frame, LinearLayout.LayoutParams(0, px(86), 1f).apply { if (i < 2) rightMargin = px(8) })
        }
        recentCard.addView(rr)
        recentEmpty = Hud.text(this, "Seus modelos aparecem aqui.", 12f, Theme.TEXT_DIM)
        recentCard.addView(recentEmpty)

        // ferramentas do modelo
        // v9: ferramentas em 5 abas
        val tabNames = listOf("Criar", "Inspecionar", "Modificar", "Otimizar", "Exportar")
        repeat(5) { tabRows.add(LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }) }
        var row = tabRows[0]
        fun chip(label: String, icon: Int, action: () -> Unit): LinearLayout {
            val b = Hud.button(this, label, icon)
            b.setOnClickListener { action() }
            row.addView(b, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(46)).apply { rightMargin = px(6) })
            return b
        }
        // CRIAR
        btnHolo = chip("Holograma", IconDrawable.HOLO) { toggleHolo() }
        btnExplode = chip("Explodir", IconDrawable.EXPLODE) { toggleExplode() }
        btnPyramid = chip("Pirâmide", IconDrawable.PYRAMID) { enterPyramid() }
        btnVideo = chip("Vídeo", IconDrawable.VIDEO) { recordVideo() }
        btnVariation = chip("Nova variação", IconDrawable.SPARK) { newVariation() }
        btnResume = chip("Retomar", IconDrawable.PLAY) { askResume(true) }
        // INSPECIONAR
        row = tabRows[1]
        btnInspect = chip("Inspecionar", IconDrawable.SPARK) { if (!Engine.inspectNow()) toast("Espere a tarefa atual terminar") }
        btnCritique = chip("Crítica da IA", IconDrawable.SPARK) { if (!Engine.critique()) toast("Precisa da chave do Groq (Configurações)") }
        btnCompare = chip("Comparar", IconDrawable.COMPARE) { toggleCompare() }
        btnOverhang = chip("Suspensos", IconDrawable.PYRAMID) { if (!Engine.printMap("suspensos")) toast("Espere a tarefa atual terminar") }
        btnThick = chip("Espessura", IconDrawable.SOLID) { if (!Engine.printMap("espessura")) toast("Espere a tarefa atual terminar") }
        btnBackModel = chip("Voltar ao modelo", IconDrawable.UNDO) { Engine.clearOverlay() }
        btnAnalysis = chip("Análise da imagem", IconDrawable.SPARK) { showAnalysis() }
        // MODIFICAR
        row = tabRows[2]
        btnChat = chip("Editar conversando", IconDrawable.SPARK) { showChatEdit() }
        btnRefine = chip("Refinar", IconDrawable.REFINE) { showRefineDialog() }
        btnFix = chip("Corrigir (IA)", IconDrawable.SPARK) { if (!Engine.aiFix()) toast("Corrigir funciona com modelos que têm projeto salvo (gerados na v8).") }
        btnUndo = chip("Desfazer", IconDrawable.UNDO) { undoRedo(true) }
        btnRedo = chip("Refazer", IconDrawable.REDO) { undoRedo(false) }
        // OTIMIZAR
        row = tabRows[3]
        btnOptimize = chip("Otimizar malha", IconDrawable.REFINE) { showOptimize() }
        btnRepair = chip("Reparar (STL)", IconDrawable.SPARK) { showRepair() }
        btnCompare2 = chip("Comparar", IconDrawable.COMPARE) { toggleCompare() }
        btnUndo2 = chip("Desfazer", IconDrawable.UNDO) { undoRedo(true) }
        btnMode = chip("Modo", IconDrawable.SOLID) { showModePicker() }
        // EXPORTAR
        row = tabRows[4]
        btnExport = chip("Exportar", IconDrawable.EXPORT) { export() }
        btnShare = chip("Compartilhar", IconDrawable.SHARE) { share() }
        btnAr = chip("Ver em AR", IconDrawable.AR) { viewInAr() }
        btnScale = chip("Escala (mm)", IconDrawable.EXPORT) { showScale() }
        btnSplit = chip("Dividir p/ impressora", IconDrawable.EXPLODE) { if (!Engine.splitForPrint()) toast("Espere a tarefa atual terminar") }
        chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        tabNames.forEachIndexed { i, n ->
            val t = Hud.button(this, n)
            t.setOnClickListener { selectTab(i) }
            tabBar.addView(t, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(36)).apply { rightMargin = px(4) })
            tabButtons.add(t)
        }
        toolScroll = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(HorizontalScrollView(this@MainActivity).apply { isHorizontalScrollBarEnabled = false; addView(tabBar) },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(4) })
            addView(chipScroll)
        }
        selectTab(0)

        // visão explodida
        explodeBar = Hud.panel(this)
        explodeBar.setPadding(px(12), px(8), px(12), px(8))
        val er = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        er.addView(Hud.text(this, "Afastamento", 12f, Theme.TEXT_DIM))
        explodeSeek = SeekBar(this).apply {
            max = 100
            progress = 55
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    meshView.explodeAmount = 0.3f + 1.3f * value / 100f
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        meshView.explodeAmount = 0.3f + 1.3f * 55 / 100f
        er.addView(explodeSeek, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        explodeBar.addView(er)
        chipRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val chipScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chipRow) }
        explodeBar.addView(chipScroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = px(4)
        })
        explodeBar.visibility = View.GONE

        // comparar antes x depois (v8)
        compareBar = Hud.panel(this)
        compareBar.setPadding(px(12), px(8), px(12), px(8))
        val cr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        cr.addView(Hud.text(this, "◀ Antes", 12f, Theme.TEXT_DIM, bold = true))
        compareSeek = SeekBar(this).apply {
            max = 100
            progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, value: Int, fromUser: Boolean) {
                    if (comparing) meshView.compare = value / 100f
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        cr.addView(compareSeek, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        cr.addView(Hud.text(this, "Depois ▶", 12f, Theme.TEXT_DIM, bold = true))
        compareBar.addView(cr)
        compareBar.visibility = View.GONE
        partLabel = Hud.text(this, "", 14f, Theme.TEXT, bold = true).apply {
            background = NeonDrawable(this@MainActivity, stroke = Theme.CYAN, chamferDp = 7f, glow = false)
            setPadding(px(12), px(6), px(12), px(6))
            visibility = View.GONE
        }

        // progresso
        hudBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; visibility = View.GONE }
        progressHud = ProgressHud(this)
        hudBox.addView(progressHud)
        btnCancel = Hud.button(this, "Cancelar", IconDrawable.STOP)
        btnCancel.setOnClickListener { Engine.cancel() }
        btnPause = Hud.button(this, "Pausar", IconDrawable.PAUSE)
        btnPause.setOnClickListener { Engine.pause(); refresh() }
        btnContinue = Hud.button(this, "Continuar", IconDrawable.PLAY)
        btnContinue.setOnClickListener { Engine.unpause(); refresh() }
        btnContinue.visibility = View.GONE
        val hudRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        hudRow.addView(btnPause, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(40)).apply { rightMargin = px(6) })
        hudRow.addView(btnContinue, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(40)).apply { rightMargin = px(6) })
        hudRow.addView(btnCancel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(40)))
        hudBox.addView(hudRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = px(6) })

        // painel de criação (texto / modo avançado)
        createPanel = Hud.panel(this)
        createPanel.visibility = View.GONE
        val ch = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        createTitle = Hud.text(this, "Texto para 3D", 17f, Theme.TEXT, bold = true)
        ch.addView(createTitle, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val closeCreate = Hud.button(this, "", IconDrawable.CLOSE)
        closeCreate.setOnClickListener { closeCreate() }
        ch.addView(closeCreate, LinearLayout.LayoutParams(px(44), px(40)))
        createPanel.addView(ch)
        promptEdit = EditText(this).apply {
            hint = "Descreva o objeto (ex.: uma caneca azul)"
            textSize = 15f
            setTextColor(Theme.TEXT)
            setHintTextColor(Theme.TEXT_DIM)
            minLines = 2
            maxLines = 6
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            background = NeonDrawable(this@MainActivity, stroke = Theme.VIOLET_SOFT, top = Color.argb(200, 10, 8, 26),
                bottom = Color.argb(200, 10, 8, 26), chamferDp = 8f, glow = false)
            setPadding(px(12), px(10), px(12), px(10))
        }
        createPanel.addView(promptEdit, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = px(8); bottomMargin = px(10)
        })
        val br = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnPrompt = Hud.button(this, "Gerar prompt (IA)", IconDrawable.SPARK)
        btnPrompt.setOnClickListener { generatePrompt() }
        btnGenerate = Hud.button(this, "Gerar 3D", IconDrawable.CUBE)
        btnGenerate.setOnClickListener { generateText() }
        br.addView(btnPrompt, LinearLayout.LayoutParams(0, px(48), 1f).apply { rightMargin = px(8) })
        br.addView(btnGenerate, LinearLayout.LayoutParams(0, px(48), 1f))
        createPanel.addView(br)
        advancedBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(0, px(8), 0, 0) }
        cParts = CheckBox(this).apply { text = "Gerar por partes (a IA divide o objeto em peças)"; setTextColor(Theme.TEXT) }
        advancedBox.addView(cParts)
        fun spinnerRow(label: String, items: List<String>): Spinner {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(Hud.text(this, label, 13f, Theme.TEXT_DIM), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val sp = Spinner(this).apply { adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items) }
            row.addView(sp)
            advancedBox.addView(row)
            return sp
        }
        sCandidates = spinnerRow("Candidatos (escolhe o melhor)", listOf("1", "2", "3"))
        sRounds = spinnerRow("Rodadas de correção da IA", listOf("0", "1", "2", "3"))
        sRes = spinnerRow("Resolução da malha", Settings.RESOLUTIONS.map { "$it³" })
        createPanel.addView(advancedBox)
        val hint = Hud.text(this, "Com a chave do Groq (menu > Nuvem), a IA melhora o pedido, corrige o modelo e dá nome às peças.", 11.5f, Theme.TEXT_DIM)
        hint.setPadding(0, px(8), 0, 0)
        createPanel.addView(hint)

        homeColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        homeScroll = ScrollView(this).apply { isVerticalScrollBarEnabled = false }
        bottomColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        centerColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
    }

    private fun cardTitle(t: String, icon: Int): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val ic = View(this@MainActivity)
        ic.background = IconDrawable(icon, Theme.VIOLET)
        addView(ic, LinearLayout.LayoutParams(px(20), px(20)).apply { rightMargin = px(8) })
        addView(Hud.text(this@MainActivity, t, 15f, Theme.TEXT, bold = true))
        setPadding(0, 0, 0, px(8))
    }

    private fun menuItem(label: String, icon: Int, selected: Boolean): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = NeonDrawable(this@MainActivity, stroke = if (selected) Theme.VIOLET else Color.TRANSPARENT,
            top = if (selected) Theme.SELECTED_TOP else Color.TRANSPARENT,
            bottom = if (selected) Theme.SELECTED_BOTTOM else Color.TRANSPARENT, chamferDp = 10f, glow = selected)
        setPadding(px(14), px(11), px(14), px(11))
        isClickable = true
        val ic = View(this@MainActivity)
        ic.background = IconDrawable(icon, if (selected) Color.WHITE else Theme.TEXT, 1.5f)
        addView(ic, LinearLayout.LayoutParams(px(24), px(24)).apply { rightMargin = px(16) })
        addView(Hud.text(this@MainActivity, label, 15f, Theme.TEXT, bold = selected))
    }

    private fun detach(v: View) {
        (v.parent as? ViewGroup)?.removeView(v)
    }

    /** Distribui as peças da tela conforme a orientação (em pé ou deitado). */
    private fun arrange() {
        landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        for (v in listOf<View>(header, menuPanel, scrim, quickCard, recentCard, toolScroll, explodeBar, compareBar, partLabel, hudBox,
            createPanel, bottomColumn, centerColumn, homeScroll, homeColumn)) detach(v)
        for (t in quickTiles) detach(t)
        overlay.removeAllViews()
        quickGrid.removeAllViews()
        bottomColumn.removeAllViews()
        centerColumn.removeAllViews()
        homeColumn.removeAllViews()
        homeScroll.removeAllViews()
        val perRow = if (landscape) 2 else 4
        var row: LinearLayout? = null
        for ((i, t) in quickTiles.withIndex()) {
            if (i % perRow == 0) {
                row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                quickGrid.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) topMargin = px(8)
                })
            }
            row?.addView(t, LinearLayout.LayoutParams(0, px(if (landscape) 86 else 82), 1f).apply {
                if (i % perRow != perRow - 1) rightMargin = px(7)
            })
        }
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        val wrap = FrameLayout.LayoutParams.WRAP_CONTENT
        fun lp(w: Int, h: Int) = LinearLayout.LayoutParams(w, h).apply { topMargin = px(8) }
        val dm = resources.displayMetrics
        if (!landscape) {
            menuBtn.visibility = View.VISIBLE
            overlay.addView(header, FrameLayout.LayoutParams(match, wrap, Gravity.TOP).apply {
                leftMargin = px(10); rightMargin = px(10); topMargin = px(8)
            })
            overlay.addView(hudBox, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = px(68) })
            bottomColumn.addView(explodeBar, lp(match, wrap))
            bottomColumn.addView(compareBar, lp(match, wrap))
            bottomColumn.addView(toolScroll, lp(match, wrap))
            bottomColumn.addView(quickCard, lp(match, wrap))
            bottomColumn.addView(recentCard, lp(match, wrap))
            overlay.addView(bottomColumn, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM).apply {
                leftMargin = px(8); rightMargin = px(8); bottomMargin = px(8)
            })
            overlay.addView(partLabel, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START))
            overlay.addView(createPanel, FrameLayout.LayoutParams(match, wrap, Gravity.TOP).apply {
                leftMargin = px(10); rightMargin = px(10); topMargin = px(66)
            })
            overlay.addView(scrim, FrameLayout.LayoutParams(match, match))
            overlay.addView(menuPanel, FrameLayout.LayoutParams(px(286), wrap, Gravity.TOP or Gravity.START).apply {
                topMargin = px(8); leftMargin = px(8)
            })
            menuPanel.visibility = if (drawerOpen) View.VISIBLE else View.INVISIBLE
            menuPanel.translationX = if (drawerOpen) 0f else -px(320).toFloat()
            scrim.visibility = if (drawerOpen) View.VISIBLE else View.GONE
        } else {
            drawerOpen = false
            menuBtn.visibility = View.GONE
            val side = min(px(300), (dm.widthPixels * 0.28f).toInt())
            overlay.addView(header, FrameLayout.LayoutParams(side, wrap, Gravity.TOP or Gravity.START).apply {
                leftMargin = px(10); topMargin = px(8)
            })
            menuPanel.visibility = View.VISIBLE
            menuPanel.translationX = 0f
            overlay.addView(menuPanel, FrameLayout.LayoutParams(side, wrap, Gravity.TOP or Gravity.START).apply {
                leftMargin = px(8); topMargin = px(68)
            })
            homeColumn.addView(quickCard, LinearLayout.LayoutParams(match, wrap))
            homeColumn.addView(recentCard, lp(match, wrap))
            homeScroll.addView(homeColumn)
            overlay.addView(homeScroll, FrameLayout.LayoutParams(side, match, Gravity.END).apply {
                rightMargin = px(8); topMargin = px(8); bottomMargin = px(8)
            })
            centerColumn.addView(explodeBar, lp(match, wrap))
            centerColumn.addView(compareBar, lp(match, wrap))
            centerColumn.addView(toolScroll, lp(wrap, wrap))
            overlay.addView(centerColumn, FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM).apply {
                leftMargin = side + px(16); rightMargin = side + px(16); bottomMargin = px(8)
            })
            overlay.addView(hudBox, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = px(8) })
            overlay.addView(partLabel, FrameLayout.LayoutParams(wrap, wrap, Gravity.TOP or Gravity.START))
            overlay.addView(createPanel, FrameLayout.LayoutParams((dm.widthPixels * 0.42f).toInt(), wrap, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = px(10)
            })
        }
    }

    /** Diz ao visualizador qual parte da tela está livre, para centralizar o modelo nela. */
    private fun updateFocus() {
        val w = overlay.width
        val h = overlay.height
        if (w == 0 || h == 0) return
        if (!landscape) {
            val top = header.bottom + px(4)
            val bottom = if (bottomColumn.parent != null) bottomColumn.top else h
            meshView.setFocus(0, top, w, max(bottom - top, h / 3))
        } else {
            val left = if (menuPanel.parent != null) menuPanel.right else 0
            val right = if (homeScroll.parent != null) homeScroll.left else w
            val bottom = if (centerColumn.parent != null) centerColumn.top else h
            meshView.setFocus(left, 0, max(right - left, w / 3), max(bottom, h / 2))
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
        refresh()
        refreshRecents()
    }

    // ───────────────────────── menu em gaveta ─────────────────────────

    private fun toggleDrawer() = if (drawerOpen) closeDrawer() else openDrawer()

    private fun openDrawer() {
        if (landscape) return
        drawerOpen = true
        scrim.visibility = View.VISIBLE
        scrim.alpha = 0f
        scrim.animate().alpha(1f).setDuration(200).start()
        menuPanel.visibility = View.VISIBLE
        menuPanel.animate().translationX(0f).setDuration(220).start()
    }

    private fun closeDrawer() {
        if (landscape || !drawerOpen) return
        drawerOpen = false
        scrim.animate().alpha(0f).setDuration(180).withEndAction { scrim.visibility = View.GONE }.start()
        menuPanel.animate().translationX(-(menuPanel.width + px(20)).toFloat()).setDuration(200).start()
    }

    private fun goHome() {
        closeCreate()
        if (pyramid) exitPyramid()
        if (meshView.exploded) setExploded(false)
        meshView.resetView()
    }

    // ───────────────────────── estado vindo do motor ─────────────────────────

    override fun onLog(line: String) = runOnUiThread {
        if (!Engine.busy && !recording) statusView.text = line
        logText?.let { it.text = Engine.logSnapshot().takeLast(400).joinToString("\n") }
    }

    override fun onProgress(p: Float) = runOnUiThread {
        if (Engine.busy) statusView.text = "${Engine.title} · ${(p * 100).toInt()}% (pode minimizar)"
    }

    override fun onState() = runOnUiThread { refresh() }

    private fun refresh() {
        val busy = Engine.busy
        val m = Engine.overlay ?: Engine.mesh
        val parts = Engine.parts
        val hasMesh = m != null
        val hasScene = Engine.canEditVolume
        val canUndo = Engine.canUndo
        if (comparing && (!canUndo || busy || m == null)) setComparing(false)
        val before = if (comparing) Engine.beforeMesh() else null
        if (m !== shownMesh || parts !== shownParts || before !== shownBefore) {
            val newMesh = m !== shownMesh
            shownMesh = m
            shownParts = parts
            shownBefore = before
            meshView.setModel(m?.let { ModelSet(it, parts.orEmpty(), before) }, newMesh)
            if (newMesh && meshView.exploded) setExploded(false)
            rebuildChips(parts)
        }
        if (wantExplode && parts != null && !Engine.separating) {
            wantExplode = false
            if (parts.size >= 2) setExploded(true) else toast("Este modelo ficou como uma peça só.")
        }
        meshView.generating = busy && Engine.title != "Testando precisões"
        hudBox.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) progressHud.invalidate()
        val pausedNow = Engine.paused || Engine.pauseReason != null
        btnPause.visibility = if (busy && !pausedNow) View.VISIBLE else View.GONE
        btnContinue.visibility = if (busy && pausedNow) View.VISIBLE else View.GONE
        toolScroll.visibility = if (hasMesh) View.VISIBLE else View.GONE
        for (t in quickTiles) Hud.enable(t, true) // ocupado: o pedido vai para a fila
        Hud.enable(btnExplode, hasMesh && !busy && !Engine.separating)
        Hud.setLabel(btnExplode, when {
            Engine.separating -> "Separando…"
            meshView.exploded -> "Montar"
            else -> "Explodir"
        })
        Hud.enable(btnPyramid, hasMesh)
        Hud.enable(btnVideo, hasMesh && !recording)
        Hud.enable(btnFix, !busy && hasScene)
        Hud.enable(btnRefine, !busy && hasMesh)
        Hud.enable(btnUndo, !busy && canUndo)
        Hud.enable(btnUndo2, !busy && canUndo)
        Hud.enable(btnCompare2, !busy && canUndo && !meshView.exploded)
        Hud.setSelected(btnCompare2, comparing)
        Hud.enable(btnVariation, !busy && promptEdit.text.isNotBlank())
        Hud.enable(btnResume, !busy && Engine.interrupted() != null)
        for (b in listOf(btnInspect, btnOverhang, btnThick, btnOptimize, btnRepair, btnScale, btnSplit)) Hud.enable(b, !busy && hasMesh)
        Hud.enable(btnCritique, !busy && hasMesh)
        Hud.enable(btnChat, !busy && hasMesh)
        Hud.enable(btnBackModel, Engine.overlay != null)
        Hud.enable(btnAnalysis, Engine.lastAnalysis != null)
        Hud.enable(btnRedo, !busy && Engine.canRedo)
        Hud.enable(btnCompare, !busy && canUndo && !meshView.exploded)
        Hud.setSelected(btnCompare, comparing)
        Hud.enable(btnShare, hasMesh && !busy)
        Hud.enable(btnExport, hasMesh && !busy)
        Hud.enable(btnAr, hasMesh && !busy)
        Hud.enable(btnPrompt, !busy)
        Hud.enable(btnGenerate, true)
        Hud.setLabel(btnPrompt, if (busy && Engine.title == "Gerando prompt com IA") "Gerando…" else "Gerar prompt (IA)")
        statusView.text = when {
            busy && Engine.pauseReason != null -> "${Engine.title} · ${Engine.pauseReason} · toque em Continuar para seguir"
            busy -> "${Engine.title} · ${(Engine.progress * 100).toInt()}%" +
                (Engine.remainingText()?.let { " · $it" } ?: "") +
                (Engine.queueSize.takeIf { it > 0 }?.let { " · +$it na fila" } ?: "") + " (pode minimizar)"
            Engine.separating -> "Separando as peças…"
            recording -> statusView.text
            Engine.overlayText != null -> Engine.overlayText!!
            Engine.lastOutcome != null -> "${Engine.title}: ${Engine.lastOutcome}"
            else -> Engine.logSnapshot().lastOrNull().orEmpty()
        }
        Engine.promptForField?.let {
            promptEdit.setText(it)
            promptEdit.setSelection(it.length)
            Engine.promptForField = null
            if (createPanel.visibility != View.VISIBLE) openCreate(advancedMode)
        }
        if (wasBusy && !busy) refreshRecents()
        wasBusy = busy
    }

    // ───────────────────────── comparar, retomar (v8) ─────────────────────────

    private fun toggleCompare() {
        if (comparing) {
            setComparing(false)
            refresh()
            return
        }
        if (!Engine.canUndo) {
            toast("Comparar mostra o modelo antes e depois de Refinar, Corrigir ou Mais resolução.")
            return
        }
        if (meshView.exploded) setExploded(false)
        toast("Carregando o modelo de antes…")
        Thread {
            val b = Engine.beforeMesh()
            runOnUiThread {
                if (b == null) {
                    toast("O modelo de antes não está mais na galeria")
                } else {
                    setComparing(true)
                    refresh()
                }
            }
        }.start()
    }

    private fun undoRedo(undo: Boolean) {
        if (comparing) setComparing(false)
        if (meshView.exploded) setExploded(false)
        val ok = if (undo) Engine.undo() else Engine.redo()
        if (!ok) toast(if (Engine.busy) "Espere a tarefa atual terminar" else if (undo) "Nada para desfazer" else "Nada para refazer")
        refresh()
    }

    private fun setComparing(on: Boolean) {
        comparing = on
        compareBar.visibility = if (on) View.VISIBLE else View.GONE
        meshView.compare = if (on) compareSeek.progress / 100f else -1f
        Hud.setSelected(btnCompare, on)
    }

    /** Geração interrompida (o app fechou no meio): oferece continuar da última etapa pronta. */
    private fun askResume(fromMenu: Boolean) {
        val it = Engine.interrupted()
        if (it == null) {
            if (fromMenu) toast(if (Engine.busy) "Espere a tarefa atual terminar" else "Nenhuma geração interrompida")
            return
        }
        resumeAsked = true
        AlertDialog.Builder(this)
            .setTitle("Retomar geração?")
            .setMessage("\"${it.first}\" parou no meio. Já estava pronto: ${it.second}.\n\n" +
                "Retomar continua dali, sem refazer o que já foi feito.")
            .setPositiveButton("Retomar") { _, _ -> if (!Engine.resumeInterrupted()) toast("Não consegui retomar") }
            .setNeutralButton("Depois", null)
            .setNegativeButton("Descartar") { _, _ -> Engine.discardInterrupted() }
            .show()
    }

    // ───────────────────────── criação ─────────────────────────

    private fun openCreate(advanced: Boolean) {
        closeDrawer()
        advancedMode = advanced
        createTitle.text = if (advanced) "Modo Avançado" else "Texto para 3D"
        advancedBox.visibility = if (advanced) View.VISIBLE else View.GONE
        if (advanced) {
            val o = Settings.options(this)
            sCandidates.setSelection((o.candidates - 1).coerceIn(0, 2))
            sRounds.setSelection(o.smartRounds.coerceIn(0, 3))
            sRes.setSelection(Settings.RESOLUTIONS.indexOf(o.res).coerceAtLeast(0))
        }
        createPanel.visibility = View.VISIBLE
        promptEdit.requestFocus()
    }

    private fun closeCreate() {
        if (createPanel.visibility != View.VISIBLE) return
        createPanel.visibility = View.GONE
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(promptEdit.windowToken, 0)
    }

    private fun generatePrompt() {
        val t = promptEdit.text.toString().trim()
        if (t.isEmpty()) {
            toast("Escreva o que você quer (ex.: uma caneca azul)")
            return
        }
        if (!Settings.groq(this).enabled) {
            AlertDialog.Builder(this)
                .setTitle("IA do Groq")
                .setMessage("Para gerar prompts com IA, coloque sua chave do Groq em Nuvem. Sem ela, toque em Gerar 3D direto.")
                .setPositiveButton("Abrir Nuvem") { _, _ -> showCloud() }
                .setNegativeButton("Agora não", null)
                .show()
            return
        }
        if (!Engine.enhancePrompt(t)) toast("Espere a tarefa atual terminar")
    }

    private fun generateText() {
        val t = promptEdit.text.toString().trim()
        if (t.isEmpty()) {
            toast("Descreva o objeto que você quer gerar")
            return
        }
        if (advancedMode) {
            val o = Settings.rawOptions(this)
            Settings.save(this, o.copy(
                candidates = sCandidates.selectedItemPosition + 1,
                smartRounds = sRounds.selectedItemPosition,
                res = Settings.RESOLUTIONS[sRes.selectedItemPosition.coerceIn(0, Settings.RESOLUTIONS.size - 1)],
            ))
        }
        val parts = advancedMode && cParts.isChecked
        preflight("texto", emptyList()) {
            if (Engine.generateFromText(t, parts)) closeCreate() else toast("A fila está cheia (10 pedidos)")
        }
    }

    private fun pickImage() {
        val i = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_PICK)
    }

    private fun startScan() {
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(this, ScanActivity::class.java), REQ_SCAN)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        try {
            when (requestCode) {
                REQ_PICK -> {
                    val uri = data?.data ?: return
                    val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val w = info.size.width
                        val h = info.size.height
                        val m = max(w, h)
                        if (m > 1536) decoder.setTargetSize(w * 1536 / m, h * 1536 / m)
                    }
                    Engine.log("imagem: ${bmp.width}x${bmp.height}")
                    confirmImage(bmp, "imagem")
                }
                REQ_SCAN -> {
                    val path = data?.getStringExtra(ScanActivity.EXTRA_PATH) ?: return
                    val bmp = BitmapFactory.decodeFile(path) ?: error("foto não encontrada")
                    Engine.log("escaneamento: foto ${bmp.width}x${bmp.height}")
                    confirmImage(bmp, "escaneamento")
                }
            }
        } catch (e: Exception) {
            toast("Não consegui abrir a imagem: ${e.message}")
        }
    }

    // ───────────────────────── holograma, explodida, pirâmide ─────────────────────────

    private fun toggleHolo() {
        meshView.hologram = !meshView.hologram
        Hud.setSelected(btnHolo, meshView.hologram)
        Hud.setLabel(btnHolo, if (meshView.hologram) "Normal" else "Holograma")
    }

    private fun toggleExplode() {
        if (meshView.exploded) {
            setExploded(false)
            return
        }
        val parts = Engine.parts
        when {
            parts == null -> {
                if (Engine.separateParts()) {
                    wantExplode = true
                    toast("Separando as peças…")
                } else {
                    toast("Espere a tarefa atual terminar")
                }
            }
            parts.size < 2 -> toast("Este modelo ficou como uma peça só.")
            else -> setExploded(true)
        }
        refresh()
    }

    private fun setExploded(on: Boolean) {
        if (on && comparing) setComparing(false)
        meshView.exploded = on
        if (!on) {
            meshView.selected = -1
            partLabel.visibility = View.GONE
        }
        explodeBar.visibility = if (on) View.VISIBLE else View.GONE
        Hud.setSelected(btnExplode, on)
        Hud.setLabel(btnExplode, if (on) "Montar" else "Explodir")
        updateChipSelection()
    }

    private fun rebuildChips(parts: List<PartMesh>?) {
        chipRow.removeAllViews()
        chips.clear()
        parts?.forEachIndexed { i, p ->
            val c = Hud.button(this, p.name)
            c.setOnClickListener { selectPart(if (meshView.selected == i) -1 else i) }
            chipRow.addView(c, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(40)).apply { rightMargin = px(6) })
            chips.add(c)
        }
        updateChipSelection()
    }

    private fun updateChipSelection() {
        for ((i, c) in chips.withIndex()) Hud.setSelected(c, i == meshView.selected)
    }

    private fun selectPart(i: Int) {
        meshView.selected = i
        updateChipSelection()
        val name = Engine.parts?.getOrNull(i)?.name
        if (i < 0 || name == null) partLabel.visibility = View.GONE else partLabel.text = name
    }

    override fun onPartPicked(index: Int) = selectPart(index)

    override fun onPartScreen(x: Float, y: Float, visible: Boolean) {
        if (!visible || !meshView.exploded || meshView.selected < 0 || pyramid) {
            partLabel.visibility = View.GONE
            return
        }
        partLabel.visibility = View.VISIBLE
        partLabel.translationX = (x - partLabel.width / 2f).coerceIn(0f, max(0f, overlay.width - partLabel.width.toFloat()))
        partLabel.translationY = (y - partLabel.height - px(22)).coerceAtLeast(0f)
    }

    private fun enterPyramid() {
        if (Engine.mesh == null) return
        pyramid = true
        closeDrawer()
        closeCreate()
        overlay.visibility = View.GONE
        pyramidExit.visibility = View.VISIBLE
        meshView.pyramid = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.screenBrightness = 1f
        window.attributes = lp
        toast("Coloque a pirâmide de acrílico (ponta para baixo) no centro da tela, num lugar escuro.")
    }

    private fun exitPyramid() {
        pyramid = false
        overlay.visibility = View.VISIBLE
        pyramidExit.visibility = View.GONE
        meshView.pyramid = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val lp = window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        when {
            pyramid -> exitPyramid()
            drawerOpen -> closeDrawer()
            createPanel.visibility == View.VISIBLE -> closeCreate()
            meshView.exploded -> setExploded(false)
            else -> super.onBackPressed()
        }
    }

    // ───────────────────────── vídeo ─────────────────────────

    private fun recordVideo() {
        if (Engine.mesh == null || recording) return
        AlertDialog.Builder(this)
            .setTitle("Gravar vídeo (8 s)")
            .setItems(arrayOf("Girando, como está na tela", "Pirâmide holográfica (4 vistas)")) { _, which -> startRecording(which == 1) }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun startRecording(pyr: Boolean) {
        val m = Engine.mesh ?: return
        val exploded = meshView.exploded
        val set = ModelSet(m, if (exploded) Engine.parts.orEmpty() else emptyList())
        val st = meshView.snapshotState()
        st.pyramid = pyr
        if (!exploded) {
            st.explode = 0f
            st.selected = -1
        }
        recording = true
        refresh()
        Thread({
            try {
                val f = File(cacheDir, "genesis_video.mp4")
                var last = -1
                HoloVideo.record(set, st, f) { p ->
                    val pct = (p * 100).toInt()
                    if (pct != last) {
                        last = pct
                        runOnUiThread { statusView.text = "Gravando vídeo… $pct%" }
                    }
                }
                val uri = saveVideo(f)
                Engine.log("vídeo salvo em Filmes/Genesis")
                runOnUiThread { shareVideo(uri) }
            } catch (t: Throwable) {
                Engine.log("ERRO no vídeo: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                recording = false
                runOnUiThread { refresh() }
            }
        }, "genesis-video").start()
    }

    private fun saveVideo(f: File): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "genesis_${System.currentTimeMillis()}.mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/Genesis")
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: error("não foi possível criar o vídeo")
        contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        f.delete()
        return uri
    }

    private fun shareVideo(uri: Uri) {
        val i = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        try {
            startActivity(Intent.createChooser(i, "Compartilhar vídeo do Gênesis"))
        } catch (e: ActivityNotFoundException) {
            toast("Vídeo salvo em Filmes/Genesis")
        }
    }

    // ───────────────────────── exportar, AR ─────────────────────────

    private fun saveToDownloads(name: String, mime: String, write: (java.io.OutputStream) -> Unit) {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Genesis")
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("não foi possível criar $name")
        contentResolver.openOutputStream(uri)!!.use(write)
    }

    private fun export() {
        val m = Engine.mesh ?: return
        val parts = Engine.parts?.takeIf { it.size >= 2 }
        val items = ArrayList<Pair<String, () -> Unit>>()
        val problem = ExportCheck.validate(listOf(m) + (parts?.map { it.mesh } ?: emptyList()))
        if (problem != null) {
            toast("Não dá para exportar: $problem")
            return
        }
        items.add((if (m.hasTexture) "Modelo inteiro (GLB + OBJ com textura)" else "Modelo inteiro (GLB + OBJ)") to { doExport(m, null) })
        items.add("glTF (.gltf + .bin, com textura)" to { doExportGltf(m, parts) })
        if (parts != null) items.add("Peças separadas (GLB + OBJ, ${parts.size} objetos)" to { doExport(m, parts) })
        items.add("STL para impressão 3D" to { askHeightMm { mm -> doExportStl(listOf("modelo" to m), mm, false) } })
        if (parts != null) items.add("STL das peças (um arquivo por peça)" to {
            askHeightMm { mm -> doExportStl(parts.map { it.name to it.mesh }, mm, true) }
        })
        AlertDialog.Builder(this)
            .setTitle("Exportar")
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun askHeightMm(go: (Float) -> Unit) {
        val box = dialogBox()
        val f = field("Altura em milímetros", Settings.prefs(this).getFloat("stlHeight", 100f).toInt().toString())
        f.inputType = InputType.TYPE_CLASS_NUMBER
        box.addView(label("Altura final do objeto impresso (mm). O arquivo sai com z para cima e a base apoiada na mesa."))
        box.addView(f)
        AlertDialog.Builder(this)
            .setTitle("STL para impressão 3D")
            .setView(box)
            .setPositiveButton("Exportar") { _, _ ->
                val mm = f.text.toString().toFloatOrNull()?.coerceIn(5f, 2000f) ?: 100f
                Settings.prefs(this).edit().putFloat("stlHeight", mm).apply()
                go(mm)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun doExportStl(meshes: List<Pair<String, MeshData>>, mm: Float, separate: Boolean) {
        Hud.enable(btnExport, false)
        Thread({
            try {
                val base = "genesis_${System.currentTimeMillis()}"
                Engine.log("STL: " + ExportCheck.stlNotes(meshes.map { it.second }))
                if (!separate) {
                    saveToDownloads("$base.stl", "application/sla") { MeshData.writeStlMeshes(meshes.map { it.second }, it, mm) }
                    Engine.log("salvo em Download/Genesis: $base.stl (${mm.toInt()} mm de altura)")
                } else {
                    // todas as peças na mesma escala: a altura vale para o modelo montado
                    val all = meshes.map { it.second }
                    var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                    for (m in all) for (v in 0 until m.vertexCount) { val y = m.positions[3 * v + 1]; minY = min(minY, y); maxY = max(maxY, y) }
                    for ((i, pair) in meshes.withIndex()) {
                        val m = pair.second
                        var a = Float.MAX_VALUE; var b = -Float.MAX_VALUE
                        for (v in 0 until m.vertexCount) { val y = m.positions[3 * v + 1]; a = min(a, y); b = max(b, y) }
                        val partMm = mm * (b - a) / (maxY - minY).coerceAtLeast(1e-6f)
                        val name = pair.first.replace(Regex("[^\\p{L}\\p{N}]+"), "_").trim('_').ifBlank { "peca" }
                        saveToDownloads("${base}_${i + 1}_$name.stl", "application/sla") { MeshData.writeStlMeshes(listOf(m), it, partMm) }
                    }
                    Engine.log("salvo em Download/Genesis: ${meshes.size} arquivos STL (${mm.toInt()} mm o modelo montado)")
                }
            } catch (t: Throwable) {
                Engine.log("ERRO ao exportar STL: ${t.message}")
            } finally {
                runOnUiThread { refresh() }
            }
        }, "genesis-stl").start()
    }

    private fun doExport(m: MeshData, parts: List<PartMesh>?) {
        Hud.enable(btnExport, false)
        Thread({
            try {
                val base = "genesis_${System.currentTimeMillis()}" + if (parts != null) "_pecas" else ""
                val meshes = parts?.map { it.name to it.mesh } ?: listOf("Genesis" to m)
                saveToDownloads("$base.glb", "application/octet-stream") { MeshData.writeGlbMeshes(meshes, it, AR_SCALE) }
                if (parts == null && m.hasTexture) {
                    saveToDownloads("$base.obj", "application/octet-stream") { MeshData.writeObjMeshes(meshes, it, AR_SCALE, "$base.mtl") }
                    saveToDownloads("$base.mtl", "application/octet-stream") { MeshData.writeMtl(it, "$base.png") }
                    saveToDownloads("$base.png", "image/png") { o -> o.write(m.texturePng()!!) }
                } else {
                    saveToDownloads("$base.obj", "application/octet-stream") { MeshData.writeObjMeshes(meshes, it, AR_SCALE) }
                }
                Engine.log("salvo em Download/Genesis: $base.glb e .obj (cerca de 30 cm)" +
                    if (parts != null) ", ${parts.size} peças separadas" else "")
            } catch (t: Throwable) {
                Engine.log("ERRO ao exportar: ${t.message}")
            } finally {
                runOnUiThread { refresh() }
            }
        }, "genesis-export").start()
    }

    private fun doExportGltf(m: MeshData, parts: List<PartMesh>?) {
        Hud.enable(btnExport, false)
        Thread({
            try {
                val base = "genesis_${System.currentTimeMillis()}"
                val meshes = parts?.map { it.name to it.mesh } ?: listOf("Genesis" to m)
                val tmp = File(cacheDir, "gltf").apply { deleteRecursively(); mkdirs() }
                val files = Gltf.write(meshes, tmp, base, AR_SCALE)
                for (f in files) saveToDownloads(f.name, "application/octet-stream") { o -> f.inputStream().use { it.copyTo(o) } }
                tmp.deleteRecursively()
                Engine.log("salvo em Download/Genesis: $base.gltf e $base.bin (abra os dois juntos)")
            } catch (t: Throwable) {
                Engine.log("ERRO ao exportar glTF: ${t.message}")
            } finally {
                runOnUiThread { refresh() }
            }
        }, "genesis-gltf").start()
    }

    private fun viewInAr() {
        val m = Engine.mesh ?: return
        try {
            val f = File(File(filesDir, "exports").apply { mkdirs() }, "genesis.glb")
            f.outputStream().use { m.writeGlb(it, AR_SCALE) }
            val uri = FileProvider.getUriForFile(this, "$packageName.arquivos", f)
            val sceneViewer = Intent(Intent.ACTION_VIEW).apply {
                data = Uri.parse("https://arvr.google.com/scene-viewer/1.0").buildUpon()
                    .appendQueryParameter("file", uri.toString())
                    .appendQueryParameter("mode", "ar_preferred")
                    .appendQueryParameter("title", "Gênesis")
                    .build()
                setPackage("com.google.ar.core")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            grantUriPermission("com.google.ar.core", uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            try {
                startActivity(sceneViewer)
            } catch (e: ActivityNotFoundException) {
                Engine.log("Google AR (ARCore) não encontrado, abrindo com outro app")
                val v = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "model/gltf-binary")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(v, "Abrir modelo 3D com"))
            }
        } catch (t: Throwable) {
            toast("Não foi possível abrir em AR: ${t.message}")
        }
    }

    // ───────────────────────── compartilhar (v8) ─────────────────────────

    private fun share() {
        val m = Engine.mesh ?: return
        val parts = Engine.parts?.takeIf { it.size >= 2 }
        val items = ArrayList<Pair<String, () -> Unit>>()
        items.add("GLB (o mais fácil: abre em visualizadores 3D, Drive, WhatsApp)" to { shareFiles("glb", m, null, 0f) })
        items.add((if (m.hasTexture) "OBJ com textura (3 arquivos: .obj, .mtl, .png)" else "OBJ (Blender, MeshLab…)") to {
            shareFiles("obj", m, null, 0f)
        })
        items.add("STL para impressão 3D" to { askHeightMm { mm -> shareFiles("stl", m, null, mm) } })
        if (parts != null) items.add("GLB com as ${parts.size} peças separadas" to { shareFiles("glb", m, parts, 0f) })
        AlertDialog.Builder(this)
            .setTitle("Compartilhar")
            .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun shareFiles(kind: String, m: MeshData, parts: List<PartMesh>?, mm: Float) {
        Hud.enable(btnShare, false)
        Thread({
            try {
                val dir = File(File(filesDir, "exports"), "compartilhar").apply { deleteRecursively(); mkdirs() }
                val name = (Engine.modelLabel.ifBlank { "genesis" }).replace(Regex("[^\\p{L}\\p{N}]+"), "_").trim('_').take(40)
                    .ifBlank { "genesis" }
                val base = "genesis_$name" + if (parts != null) "_pecas" else ""
                val files = ArrayList<File>()
                fun out(file: String, write: (java.io.OutputStream) -> Unit) {
                    val f = File(dir, file)
                    f.outputStream().buffered(1 shl 16).use(write)
                    files.add(f)
                }
                when (kind) {
                    "glb" -> out("$base.glb") { MeshData.writeGlbMeshes(parts?.map { it.name to it.mesh } ?: listOf("Genesis" to m), it, AR_SCALE) }
                    "obj" -> if (m.hasTexture) {
                        out("$base.obj") { MeshData.writeObjMeshes(listOf("Genesis" to m), it, AR_SCALE, "$base.mtl") }
                        out("$base.mtl") { MeshData.writeMtl(it, "$base.png") }
                        out("$base.png") { o -> o.write(m.texturePng()!!) }
                    } else {
                        out("$base.obj") { MeshData.writeObjMeshes(listOf("Genesis" to m), it, AR_SCALE) }
                    }
                    else -> out("$base.stl") { MeshData.writeStlMeshes(listOf(m), it, mm) }
                }
                val uris = files.map { FileProvider.getUriForFile(this, "$packageName.arquivos", it) }
                runOnUiThread {
                    val i = if (uris.size == 1) {
                        Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uris[0])
                    } else {
                        Intent(Intent.ACTION_SEND_MULTIPLE).setType("*/*").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                    }
                    i.putExtra(Intent.EXTRA_SUBJECT, "Modelo 3D do Gênesis")
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    try {
                        startActivity(Intent.createChooser(i, "Compartilhar modelo 3D"))
                    } catch (e: ActivityNotFoundException) {
                        toast("Nenhum app para compartilhar. Use Exportar (fica em Download/Genesis).")
                    }
                    refresh()
                }
                Engine.log("pronto para compartilhar: ${files.joinToString { it.name }}")
            } catch (t: Throwable) {
                Engine.log("ERRO ao compartilhar: ${t.message}")
                runOnUiThread { refresh() }
            }
        }, "genesis-compartilhar").start()
    }

    // ───────────────────────── galeria ─────────────────────────

    private fun refreshRecents() {
        val items = Engine.gallery.list().take(3)
        for ((i, iv) in recentSlots.withIndex()) {
            val e = items.getOrNull(i)
            val frame = iv.parent as View
            frame.visibility = if (e != null) View.VISIBLE else View.INVISIBLE
            iv.setImageBitmap(null)
            iv.tag = e?.dir?.path
            if (e == null) {
                frame.setOnClickListener(null)
                continue
            }
            frame.setOnClickListener { openEntry(e) }
            val cached = thumbs[e.dir.path]
            if (cached != null) {
                iv.setImageBitmap(cached)
            } else {
                Thread {
                    val b = try { Engine.gallery.thumbnail(e, 192) } catch (_: Throwable) { null }
                    if (b != null) runOnUiThread {
                        thumbs[e.dir.path] = b
                        if (iv.tag == e.dir.path) iv.setImageBitmap(b)
                    }
                }.start()
            }
        }
        recentEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openEntry(e: Gallery.Entry) {
        if (Engine.busy) {
            toast("Espere a tarefa atual terminar")
            return
        }
        try {
            if (meshView.exploded) setExploded(false)
            Engine.openFromGallery(e)
        } catch (t: Throwable) {
            Engine.log("ERRO ao abrir: ${t.message}")
        }
    }

    private fun showGallery() {
        val items = Engine.gallery.list()
        if (items.isEmpty()) {
            toast("Nenhum modelo salvo ainda")
            return
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14), px(8), px(14), px(8)) }
        var dialog: AlertDialog? = null
        val views = ArrayList<Pair<Gallery.Entry, ImageView>>()
        for (e in items) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, px(6), 0, px(6)) }
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = NeonDrawable(this@MainActivity, chamferDp = 6f, glow = false, top = Theme.TILE_TOP, bottom = Theme.TILE_BOTTOM)
                setPadding(px(4), px(4), px(4), px(4))
            }
            row.addView(iv, LinearLayout.LayoutParams(px(64), px(64)).apply { rightMargin = px(10) })
            val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            col.addView(Hud.text(this, e.title, 13f, Theme.TEXT))
            val tags = ArrayList<String>()
            if (e.hasProject) tags.add("projeto editável")
            if (e.hasParts) tags.add("peças separadas")
            tags.add("${e.sizeMb} MB")
            col.addView(Hud.text(this, tags.joinToString(" · "), 11f, Theme.TEXT_DIM))
            row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val open = Hud.button(this, "Abrir")
            open.setOnClickListener {
                dialog?.dismiss()
                openEntry(e)
            }
            val del = Hud.button(this, "", IconDrawable.CLOSE)
            del.setOnClickListener {
                Engine.gallery.delete(e)
                thumbs.remove(e.dir.path)
                box.removeView(row)
                Engine.log("apagado: ${e.title}")
                refreshRecents()
            }
            row.addView(open, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, px(40)).apply { rightMargin = px(6) })
            row.addView(del, LinearLayout.LayoutParams(px(44), px(40)))
            box.addView(row)
            views.add(e to iv)
        }
        Thread {
            for ((e, iv) in views) {
                val b = thumbs[e.dir.path] ?: try { Engine.gallery.thumbnail(e, 128) } catch (_: Throwable) { null }
                if (b != null) runOnUiThread { iv.setImageBitmap(b) }
            }
        }.start()
        dialog = AlertDialog.Builder(this)
            .setTitle("Meus Projetos (${items.size})")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton("Fechar", null)
            .show()
    }

    private fun editMenu() {
        if (Engine.mesh == null) {
            toast("Gere ou abra um modelo primeiro")
            return
        }
        val actions = listOf<Pair<String, () -> Unit>>(
            "Refinar com IAs (geometria e detalhes)" to { showRefineDialog() },
            "Corrigir com IA" to { if (!Engine.aiFix()) toast("Corrigir funciona com modelos que têm projeto salvo (gerados na v8).") },
            "Mais resolução" to { if (!Engine.refineMesh()) toast("Funciona com modelos que têm projeto salvo (gerados na v8).") },
            "Desfazer" to { undoRedo(true) },
            "Refazer" to { undoRedo(false) },
            "Comparar antes x depois" to { toggleCompare() },
            "Compartilhar (WhatsApp, Drive…)" to { share() },
            "Visão explodida" to { toggleExplode() },
            (if (meshView.hologram) "Modo normal" else "Holograma") to { toggleHolo() },
            "Gravar vídeo" to { recordVideo() },
            "Exportar" to { export() },
        )
        AlertDialog.Builder(this)
            .setTitle("Editar modelo")
            .setItems(actions.map { it.first }.toTypedArray()) { _, w -> actions[w].second() }
            .setNegativeButton("Fechar", null)
            .show()
    }

    // ───────────────────────── diálogos ─────────────────────────

    private fun dialogBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(px(20), px(8), px(20), 0)
    }

    private fun label(t: String) = TextView(this).apply { text = t; setPadding(0, px(12), 0, 0) }

    private fun field(hintText: String, value: String, secret: Boolean = false) = EditText(this).apply {
        hint = hintText
        setText(value)
        setSingleLine(true)
        textSize = 14f
        inputType = if (secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT
    }

    private fun showCloud() {
        val g = Settings.groq(this)
        val box = dialogBox()
        val eKey = field("chave da API do Groq (gsk_...)", g.key, secret = true)
        val eText = field("modelo de texto (vazio = automático)", g.textModel)
        val eVision = field("modelo de visão (vazio = automático)", g.visionModel)
        val test = android.widget.Button(this).apply {
            text = "Testar chave e listar modelos"
            isAllCaps = false
            setOnClickListener {
                val key = eKey.text.toString().trim()
                if (key.isEmpty()) {
                    toast("Cole a chave do Groq primeiro")
                    return@setOnClickListener
                }
                Thread {
                    val msg = try {
                        val c = GroqClient(GroqSettings(key, eText.text.toString(), eVision.text.toString())) { }
                        val models = c.models()
                        "Chave ok. Texto: ${c.textModel} | Visão: ${c.visionModel}\nModelos disponíveis: ${models.joinToString(", ")}"
                    } catch (e: Exception) {
                        "Falhou: ${e.message}"
                    }
                    Engine.log(msg)
                    runOnUiThread { toast(msg.lineSequence().first()) }
                }.start()
            }
        }
        box.addView(label("A IA do Groq roda na nuvem: melhora o pedido (Gerar prompt), revisa e corrige o modelo e dá nome às peças. " +
            "Crie a chave grátis em console.groq.com > API Keys. Ela fica só neste aparelho."))
        box.addView(eKey)
        box.addView(eText)
        box.addView(eVision)
        box.addView(test)
        AlertDialog.Builder(this)
            .setTitle("Nuvem (IA do Groq)")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Salvar") { _, _ ->
                Settings.saveGroq(this, GroqSettings(eKey.text.toString(), eText.text.toString(), eVision.text.toString()))
                toast("Configuração da nuvem salva")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun showOptions() {
        val o = Settings.rawOptions(this)
        val box = dialogBox()
        fun spinner(items: List<String>, sel: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
            setSelection(sel.coerceIn(0, items.size - 1))
        }
        fun check(t: String, v: Boolean) = CheckBox(this).apply { text = t; isChecked = v }
        val precisions = Precision.values().toList()
        val sPrecision = spinner(precisions.map { it.label }, precisions.indexOf(o.precision))
        val processors = Processor.values().toList()
        val sProcessor = spinner(processors.map { it.label }, processors.indexOf(o.processor))
        val sResO = spinner(Settings.RESOLUTIONS.map { "$it³" }, Settings.RESOLUTIONS.indexOf(o.res).coerceAtLeast(0))
        val sCand = spinner(listOf("1 (mais rápido)", "2", "3 (melhor escolha)"), o.candidates - 1)
        val sRnd = spinner(listOf("0 (desligado)", "1", "2", "3"), o.smartRounds)
        val cBg = check("Remover fundo da imagem", o.removeBg)
        val cKeep = check("Manter modelo na memória (mais rápido)", o.keepLoaded)
        val cLargest = check("Remover pedaços soltos da malha", o.keepLargest)
        val cSmooth = check("Suavizar superfície", o.smooth > 0)
        val cSimplify = check("Simplificar malha (menos triângulos)", o.simplify)
        val cRepair = check("Reparo geométrico automático", o.autoRepair)
        val cQc = check("Controle de qualidade + refinamento automático", o.autoQc)
        val cTranslate = check("Traduzir prompt sem IA (ML Kit, offline)", o.translate)
        val threadItems = listOf("2 núcleos (mais frio e leve)", "4 núcleos (os grandes, padrão)",
            "6 núcleos (entra núcleo pequeno: pode esquentar mais)", "8 núcleos (todos: costuma não ganhar tempo e esquenta)")
        val sThreads = spinner(threadItems, Settings.THREAD_CHOICES.indexOf(o.threads).let { if (it < 0) 1 else it })
        val cThermal = check("Limite por temperatura (cai para 2 núcleos ou pausa se esquentar)", o.thermalLimit)
        val cTex = check("Gerar textura (imagem com as cores, vai junto no GLB/OBJ)", o.textures)
        val sTex = spinner(Settings.TEX_SIZES.map { "$it x $it px" + if (it == 2048) " (mais lento, mais memória)" else "" },
            Settings.TEX_SIZES.indexOf(o.texSize).let { if (it < 0) 1 else it })
        val cPlanner = check("IA planejadora antes de gerar (peças, articulações, motor 3D)", o.planner)
        val cAutoRefine = check("Refinar sozinho no fim (IAs de geometria e detalhamento)", o.autoRefine)
        val cPhoto = check("Checar a foto antes de gerar (escura, tremida, cortada)", o.photoCheck)
        val cMmap = check("Carregar os pesos por mmap (menos RAM, menos risco de fechar)" +
            if (Settings.mmapBad(this)) " — desligado após uma falha" else "", o.mmap && !Settings.mmapBad(this))
        val cTriplane = check("Projeto completo: guardar o triplano (~35 MB por modelo; reabrir com as cores e a forma da rede)", o.saveTriplane)
        // v9
        val cAdaptive = check("Grade adaptativa (a rede calcula só perto da superfície: ~5x mais rápido)", o.adaptiveGrid)
        val cPreview = check("Prévia rápida durante a geração", o.quickPreview)
        val cProject = check("Textura projetada da imagem (frente mais nítida)", o.projectTexture)
        val cCache = check("Cache de imagens (mesmo pedido reaproveita a imagem)", o.imageCache)
        val cSuper = check("Supervisor: a IA decide os acabamentos (reparo, otimizar, checar impressão)", o.supervisor)
        val cVision = check("Analisar a imagem com IA antes de gerar", o.visionAnalyzer)
        val modes = OpMode.values().toList()
        val sMode = spinner(modes.map { it.label }, modes.indexOf(o.mode))
        fun num(hint: String, v: String) = field(hint, v).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val fBedX = num("Mesa: largura (mm)", o.bedX.toString())
        val fBedY = num("Mesa: profundidade (mm)", o.bedY.toString())
        val fBedZ = num("Mesa: altura máxima (mm)", o.bedZ.toString())
        val fTol = num("Folga dos encaixes (mm)", o.toleranceMm.toString())
        val fWall = num("Parede mínima (mm)", o.minWallMm.toString())
        val fOver = num("Ângulo máximo sem suporte (graus)", o.overhangDeg.toString())
        val btnApu = android.widget.Button(this).apply {
            text = "Testar a APU de novo (esquece falhas e tempos)"
            isAllCaps = false
            setOnClickListener {
                Settings.resetNnapi(this@MainActivity)
                Engine.releaseIfIdle()
                toast("A APU será testada de novo na próxima geração")
            }
        }
        val btnDiag = android.widget.Button(this).apply {
            text = "Diagnóstico (RAM, temperatura, núcleos)"
            isAllCaps = false
            setOnClickListener { showDiagnostics() }
        }
        val btnBench = android.widget.Button(this).apply {
            text = "Testar precisões neste aparelho"
            isAllCaps = false
            setOnClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Testar precisões")
                    .setMessage("Vou baixar cada precisão do SF3D (de 0,4 a 3 GB cada, uma por vez) e medir o tempo. " +
                        "Depois o modo automático usa a mais rápida. Use Wi-Fi. Continuar?")
                    .setPositiveButton("Testar") { _, _ -> Engine.benchmark() }
                    .setNegativeButton("Agora não", null)
                    .show()
            }
        }
        val btnBattery = android.widget.Button(this).apply {
            text = "Permitir rodar em segundo plano (bateria)"
            isAllCaps = false
            setOnClickListener { askBatteryExemption() }
        }
        box.addView(label("Núcleos do processador para a IA"))
        box.addView(sThreads)
        box.addView(cThermal)
        box.addView(btnDiag)
        box.addView(label("Precisão do SF3D (FP32/FP16/INT8/INT4)"))
        box.addView(sPrecision)
        box.addView(label("Processador (APU/GPU via NNAPI: só FP32/FP16; se falhar ou errar, volta para a CPU sozinho)"))
        box.addView(sProcessor)
        box.addView(btnApu)
        box.addView(btnBench)
        box.addView(label("Memória"))
        box.addView(cMmap)
        box.addView(label("Resolução da malha"))
        box.addView(sResO)
        box.addView(label("Candidatos por geração de texto (escolhe o melhor)"))
        box.addView(sCand)
        box.addView(label("Rodadas de refinamento inteligente"))
        box.addView(sRnd)
        for (c in listOf(cRepair, cQc, cBg, cKeep, cLargest, cSmooth, cSimplify, cTranslate)) box.addView(c)
        box.addView(label("Textura"))
        box.addView(cTex)
        box.addView(sTex)
        box.addView(label("IAs"))
        for (c in listOf(cPlanner, cAutoRefine, cPhoto)) box.addView(c)
        box.addView(label("Projetos (galeria)"))
        box.addView(cTriplane)
        box.addView(label("Velocidade e IA (v9)"))
        for (c in listOf(cAdaptive, cPreview, cProject, cCache, cSuper, cVision)) box.addView(c)
        box.addView(label("Modo de operação"))
        box.addView(sMode)
        box.addView(label("Impressão 3D: mesa, folga, parede mínima, ângulo de suporte"))
        for (f in listOf(fBedX, fBedY, fBedZ, fTol, fWall, fOver)) box.addView(f)
        box.addView(label("Segundo plano"))
        box.addView(btnBattery)
        AlertDialog.Builder(this)
            .setTitle("Configurações")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("OK") { _, _ ->
                val n = GenOptions(
                    precision = precisions[sPrecision.selectedItemPosition],
                    processor = processors[sProcessor.selectedItemPosition],
                    res = Settings.RESOLUTIONS[sResO.selectedItemPosition],
                    removeBg = cBg.isChecked,
                    keepLoaded = cKeep.isChecked,
                    keepLargest = cLargest.isChecked,
                    smooth = if (cSmooth.isChecked) 8 else 0,
                    simplify = cSimplify.isChecked,
                    translate = cTranslate.isChecked,
                    autoRepair = cRepair.isChecked,
                    autoQc = cQc.isChecked,
                    smartRounds = sRnd.selectedItemPosition,
                    candidates = sCand.selectedItemPosition + 1,
                    threads = Settings.THREAD_CHOICES[sThreads.selectedItemPosition],
                    thermalLimit = cThermal.isChecked,
                    textures = cTex.isChecked,
                    texSize = Settings.TEX_SIZES[sTex.selectedItemPosition],
                    planner = cPlanner.isChecked,
                    autoRefine = cAutoRefine.isChecked,
                    refineGeometry = o.refineGeometry,
                    refineDetail = o.refineDetail,
                    detailDensity = o.detailDensity,
                    detailRaiseRes = o.detailRaiseRes,
                    photoCheck = cPhoto.isChecked,
                    mmap = cMmap.isChecked,
                    saveTriplane = cTriplane.isChecked,
                    adaptiveGrid = cAdaptive.isChecked,
                    quickPreview = cPreview.isChecked,
                    projectTexture = cProject.isChecked,
                    imageCache = cCache.isChecked,
                    supervisor = cSuper.isChecked,
                    visionAnalyzer = cVision.isChecked,
                    mode = modes[sMode.selectedItemPosition],
                    bedX = fBedX.text.toString().toFloatOrNull()?.toInt()?.coerceIn(50, 2000) ?: o.bedX,
                    bedY = fBedY.text.toString().toFloatOrNull()?.toInt()?.coerceIn(50, 2000) ?: o.bedY,
                    bedZ = fBedZ.text.toString().toFloatOrNull()?.toInt()?.coerceIn(50, 2000) ?: o.bedZ,
                    toleranceMm = fTol.text.toString().toFloatOrNull()?.coerceIn(0f, 2f) ?: o.toleranceMm,
                    minWallMm = fWall.text.toString().toFloatOrNull()?.coerceIn(0.2f, 10f) ?: o.minWallMm,
                    overhangDeg = fOver.text.toString().toFloatOrNull()?.toInt()?.coerceIn(20, 80) ?: o.overhangDeg,
                )
                if (n.mmap && Settings.mmapBad(this)) Settings.setMmapBad(this, false)
                Settings.save(this, n)
                if (n.threads != o.threads) Engine.releaseIfIdle()
                if (!n.keepLoaded) Engine.releaseIfIdle()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun spinner(items: List<String>, sel: Int) = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, items)
        setSelection(sel.coerceIn(0, items.size - 1))
    }

    // ───────────────────────── antes de gerar: foto, tempo e bateria ─────────────────────────

    private fun confirmImage(bmp: Bitmap, label: String) {
        val go = { if (!Engine.generateFromImage(bmp, label)) toast("A fila está cheia (10 pedidos)") }
        if (!Settings.options(this).photoCheck) {
            preflight("imagem", emptyList(), go)
            return
        }
        toast("Conferindo a foto…")
        Thread({
            val issues = try {
                PhotoCheck.analyze(bmp, Engine.pipeline.foregroundMask(bmp))
            } catch (t: Throwable) {
                emptyList()
            }
            runOnUiThread { preflight("imagem", issues, go) }
        }, "genesis-foto").start()
    }

    private fun preflight(kind: String, issues: List<String>, go: () -> Unit) {
        val o = Settings.options(this)
        val est = Estimate.seconds(this, kind, o, Settings.groq(this).enabled)
        val msgs = ArrayList(issues)
        val level = Device.batteryLevel(this)
        if (level in 0..19 && !Device.charging(this)) {
            msgs.add("Bateria em $level%. A geração leva ${Estimate.text(est)} e gasta bastante bateria; se puder, conecte o carregador.")
        }
        val queued = Engine.busy || Engine.separating
        if (msgs.isEmpty()) {
            toast("Tempo estimado: ${Estimate.text(est)}" + if (queued) " · vai para a fila" else "")
            go()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Antes de gerar")
            .setMessage(msgs.joinToString("\n\n") { "• $it" } + "\n\nTempo estimado: ${Estimate.text(est)}." +
                if (queued) " Vai para a fila (${Engine.queueSize + 1}º)." else "")
            .setPositiveButton(if (queued) "Colocar na fila" else "Gerar mesmo assim") { _, _ -> go() }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ───────────────────────── Refinar ─────────────────────────

    // ───────────────────────── v9: abas e ferramentas ─────────────────────────

    private fun selectTab(i: Int) {
        currentTab = i
        tabButtons.forEachIndexed { k, b -> Hud.setSelected(b, k == i) }
        chipScroll.removeAllViews()
        (tabRows[i].parent as? android.view.ViewGroup)?.removeView(tabRows[i])
        chipScroll.addView(tabRows[i])
        chipScroll.scrollTo(0, 0)
    }

    override fun onJobDone(title: String, outcome: String) = runOnUiThread {
        if (outcome != "pronto" || isFinishing) return@runOnUiThread
        when (title) {
            "Inspecionando" -> Engine.lastInspection?.let { rep ->
                val auto = rep.issues.any { it.autoFix }
                val d = AlertDialog.Builder(this).setTitle("Relatório de qualidade")
                    .setMessage(rep.lines().joinToString("\n"))
                    .setNegativeButton("Fechar", null)
                if (auto) d.setPositiveButton("Reparar") { _, _ -> showRepair() }
                d.show()
            }
            "Crítica da IA" -> Engine.lastCritique?.let { lines ->
                AlertDialog.Builder(this).setTitle("Crítica da IA")
                    .setMessage(lines.joinToString("\n"))
                    .setPositiveButton("Corrigir") { _, _ -> if (!Engine.aiFix()) toast("Corrigir precisa de um modelo com projeto (v8 ou mais novo)") }
                    .setNegativeButton("Fechar", null)
                    .show()
            }
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        Engine.onTrimMemory(level)
    }

    private fun newVariation() {
        val t = promptEdit.text.toString().trim()
        if (t.isEmpty()) {
            toast("Escreva o pedido no campo de texto")
            return
        }
        if (Engine.generateFromText(t, false, variation = true)) toast("Gerando outra variação (imagem nova)")
    }

    private fun showAnalysis() {
        val a = Engine.lastAnalysis ?: return
        AlertDialog.Builder(this).setTitle("Análise da imagem (IA)").setMessage(a.joinToString("\n"))
            .setPositiveButton("OK", null).show()
    }

    private val chatHistory = ArrayList<String>()

    private fun showChatEdit() {
        if (Settings.groq(this).enabled.not()) {
            toast("Editar conversando precisa da chave do Groq (Configurações)")
            return
        }
        val box = dialogBox()
        box.addView(label("Diga o que mudar no modelo. Exemplos: \"rodas maiores\", \"tira a antena\", \"um furo no meio\", " +
            "\"base mais grossa\", \"mais arredondado\". A IA só usa operações que o app sabe fazer; Desfazer volta atrás."))
        if (chatHistory.isNotEmpty()) box.addView(label("Antes: " + chatHistory.takeLast(4).joinToString(" · ")))
        val f = EditText(this).apply { hint = "O que mudar?"; setSingleLine(false); minLines = 2; textSize = 14f }
        box.addView(f)
        AlertDialog.Builder(this).setTitle("Editar conversando").setView(box)
            .setPositiveButton("Aplicar") { _, _ ->
                val t = f.text.toString().trim()
                if (t.isEmpty()) return@setPositiveButton
                chatHistory.add(t)
                if (!Engine.editByChat(t)) toast("Espere a tarefa atual terminar")
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun showOptimize() {
        val m = Engine.mesh ?: return
        val tris = baseMesh(m).triangleCount
        val levels = OptLevel.values()
        AlertDialog.Builder(this).setTitle("Otimizar malha ($tris triângulos)")
            .setItems(levels.map { "${it.label} → ~${(tris * it.keep).toInt()}" }.toTypedArray()) { _, w ->
                if (!Engine.optimizeNow(levels[w])) toast("Espere a tarefa atual terminar")
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun showRepair() {
        val box = dialogBox()
        box.addView(label("Junta vértices duplicados, tira faces degeneradas e duplicadas, acerta a orientação das faces, " +
            "desvira partes do avesso e fecha buracos pequenos. O original fica salvo (Desfazer)."))
        val c = CheckBox(this).apply { text = "Remover pedaços soltos pequenos"; isChecked = true }
        box.addView(c)
        AlertDialog.Builder(this).setTitle("Reparar malha (STL)").setView(box)
            .setPositiveButton("Reparar") { _, _ -> if (!Engine.repairNow(c.isChecked)) toast("Espere a tarefa atual terminar") }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun showModePicker() {
        val modes = OpMode.values()
        val cur = Settings.rawOptions(this).mode
        AlertDialog.Builder(this).setTitle("Modo de operação")
            .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(cur)) { d, w ->
                Settings.save(this, Settings.rawOptions(this).copy(mode = modes[w]))
                toast("Modo: ${modes[w].label}")
                d.dismiss()
            }
            .setNegativeButton("Cancelar", null).show()
    }

    /** Escala: medidas reais em mm (a altura vale para STL, mapas e divisão para a impressora). */
    private fun showScale() {
        val m = Engine.mesh ?: return
        val size = PrintTools.size(baseMesh(m))
        val h0 = Settings.prefs(this).getFloat("stlHeight", 100f)
        val k = h0 / size[1]
        val o = Settings.options(this)
        val box = dialogBox()
        box.addView(label(String.format(java.util.Locale.US, "Agora: %.1f x %.1f x %.1f mm (largura x altura x profundidade). Mesa: %d x %d x %d mm.",
            size[0] * k, size[1] * k, size[2] * k, o.bedX, o.bedY, o.bedZ)))
        val fw = field("Largura (mm)", String.format(java.util.Locale.US, "%.1f", size[0] * k)).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val fh = field("Altura (mm)", String.format(java.util.Locale.US, "%.1f", h0)).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        val fd = field("Profundidade (mm)", String.format(java.util.Locale.US, "%.1f", size[2] * k)).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        box.addView(label("Mude UMA medida; as outras acompanham (proporção mantida)."))
        box.addView(fw); box.addView(fh); box.addView(fd)
        AlertDialog.Builder(this).setTitle("Escala (medidas reais)").setView(box)
            .setPositiveButton("Aplicar") { _, _ ->
                val w = fw.text.toString().toFloatOrNull()
                val h = fh.text.toString().toFloatOrNull()
                val d = fd.text.toString().toFloatOrNull()
                val newH = when {
                    h != null && kotlin.math.abs(h - h0) > 0.05f -> h
                    w != null && kotlin.math.abs(w - size[0] * k) > 0.05f -> w / size[0] * size[1]
                    d != null && kotlin.math.abs(d - size[2] * k) > 0.05f -> d / size[2] * size[1]
                    else -> h0
                }.coerceIn(2f, 5000f)
                Settings.prefs(this).edit().putFloat("stlHeight", newH).apply()
                val kk = newH / size[1]
                Engine.log(String.format(java.util.Locale.US, "escala: %.1f x %.1f x %.1f mm", size[0] * kk, newH, size[2] * kk))
            }
            .setNeutralButton("Caber na mesa") { _, _ ->
                val fit = minOf(o.bedX / size[0], o.bedZ / size[1], o.bedY / size[2]) * 0.95f
                val newH = (size[1] * fit).coerceIn(2f, 5000f)
                Settings.prefs(this).edit().putFloat("stlHeight", newH).apply()
                Engine.log(String.format(java.util.Locale.US, "escala para caber na mesa: %.1f x %.1f x %.1f mm", size[0] * fit, newH, size[2] * fit))
            }
            .setNegativeButton("Cancelar", null).show()
    }

    private fun showRefineDialog() {
        if (Engine.mesh == null) {
            toast("Gere ou abra um modelo primeiro")
            return
        }
        if (Engine.busy) {
            toast("Espere a tarefa atual terminar")
            return
        }
        val o = Settings.options(this)
        val box = dialogBox()
        val hasGroq = Settings.groq(this).enabled
        box.addView(label((if (hasGroq) "" else "Sem a chave do Groq: a geometria faz só as correções automáticas e os detalhes vêm de um conjunto básico.\n\n") +
            "A IA planejadora roda antes de gerar (Configurações). Aqui rodam as outras duas no modelo atual."))
        val cGeo = CheckBox(this).apply {
            text = "IA de geometria: buracos, defeitos, peças sobrepostas, paredes finas, partes soltas e proporções"
            isChecked = o.refineGeometry
        }
        val cDet = CheckBox(this).apply {
            text = "IA de detalhamento: parafusos, pistões, painéis, ranhuras, cabos, relevo e encaixes"
            isChecked = o.refineDetail
        }
        val sDen = spinner(listOf("Pouco detalhe", "Detalhe médio", "Muito detalhe"), o.detailDensity)
        val cRes = CheckBox(this).apply {
            text = "Subir para 192³ antes de detalhar (detalhes mais nítidos, leva mais tempo)"
            isChecked = o.detailRaiseRes
        }
        box.addView(cGeo)
        box.addView(cDet)
        box.addView(label("Quantidade de detalhes"))
        box.addView(sDen)
        box.addView(cRes)
        if (Engine.scene?.hasVolume != true) {
            box.addView(label(if (Engine.canEditVolume) "Projeto salvo: abre o volume, as peças da rede e o plano das IAs, e continua de onde parou."
            else "Modelo sem projeto (de versões antigas): ele vira volume ${o.res}³ antes de refinar (as cores vêm da malha)."))
        }
        box.addView(label("Não gostou? Desfazer volta ao modelo de antes, e Comparar mostra os dois lado a lado."))
        AlertDialog.Builder(this)
            .setTitle("Refinar com IAs")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Refinar") { _, _ ->
                if (!cGeo.isChecked && !cDet.isChecked) {
                    toast("Marque pelo menos uma IA")
                    return@setPositiveButton
                }
                Settings.save(this, Settings.rawOptions(this).copy(refineGeometry = cGeo.isChecked, refineDetail = cDet.isChecked,
                    detailDensity = sDen.selectedItemPosition, detailRaiseRes = cRes.isChecked))
                if (!Engine.refineAi(cGeo.isChecked, cDet.isChecked, cRes.isChecked)) toast("Espere a tarefa atual terminar")
            }
            .setNeutralButton("Mais resolução") { _, _ -> if (!Engine.refineMesh()) toast("Funciona com modelos que têm projeto salvo (gerados na v8).") }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ───────────────────────── fila e diagnóstico ─────────────────────────

    private fun showQueue() {
        val items = Engine.queueTitles()
        val msg = buildString {
            append(if (Engine.busy) "Agora: ${Engine.title} (${(Engine.progress * 100).toInt()}%)" else "Nenhuma tarefa rodando.")
            append("\n\n")
            if (items.isEmpty()) append("A fila está vazia. Toque em gerar (texto, imagem ou escaneamento) enquanto outra geração roda para colocar na fila.")
            else items.forEachIndexed { i, t -> append("${i + 1}. $t\n") }
        }
        val b = AlertDialog.Builder(this).setTitle("Fila de gerações").setMessage(msg).setPositiveButton("Fechar", null)
        if (items.isNotEmpty()) b.setNegativeButton("Limpar fila") { _, _ -> Engine.clearQueue() }
        b.show()
    }

    private fun dirSize(name: String): Long =
        File(filesDir, name).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private fun diagnosticsText(): String {
        val o = Settings.options(this)
        val mem = Device.memory(this)
        val temp = Device.batteryTemp(this)
        val st = Device.thermalStatus(this)
        val p = Engine.pipeline
        fun gb(b: Long) = String.format(java.util.Locale.US, "%.1f GB", b / 1e9)
        return buildString {
            append("Gênesis ${BuildConfig.VERSION_NAME} · ${Build.MODEL} · Android ${Build.VERSION.RELEASE}\n\n")
            append("Memória livre: ${gb(mem.availMem)} de ${gb(mem.totalMem)}" + if (mem.lowMemory) " (POUCA!)" else "")
            append("\nUsada pelo app: ${android.os.Debug.getPss() / 1024} MB")
            val (anon, file) = Device.ramSplitMb()
            if (anon >= 0) append(" (própria $anon MB · arquivos mapeados $file MB)")
            append("\nmmap: " + when {
                !o.mmap -> "desligado"
                Settings.mmapBad(this@MainActivity) -> "desligado após uma falha"
                !ModelLoader.mmapSupported -> "não suportado por esta versão do ONNX Runtime"
                else -> "ligado" + if (p.lastMappedMb > 0) " (último encoder: ${p.lastMappedMb} MB do arquivo)" else ""
            } + "\n\n")
            append("Temperatura da bateria: " + (if (temp.isNaN()) "—" else String.format(java.util.Locale.US, "%.1f °C", temp)))
            append("\nEstado térmico: ${Device.thermalName(st)}\n")
            append("Limite por temperatura: " + (if (o.thermalLimit) "ligado" else "desligado") + "\n\n")
            append("Núcleos: escolhidos ${o.threads} · em uso ${p.threadsInUse}" + (if (p.hotNow) " (limitado pelo calor)" else "") +
                " · o processador tem ${Device.cpuCount}\n")
            append("Precisão: escolhida ${o.precision.key} · última usada ${p.lastVariant ?: "—"}\n")
            append("Processador: escolhido ${o.processor.name} · último encoder na ${p.lastProcessor}\n")
            val badApu = listOf("fp32", "fp16").filter { Settings.nnapiBad(this@MainActivity, "encoder_$it") }
            append("APU: " + (if (badApu.isEmpty()) "sem falhas" else "desligada para ${badApu.joinToString()} (falhou antes)") +
                " · decoder: " + when (Settings.decoderNnapi(this@MainActivity)) { 1 -> "na APU"; 2 -> "na CPU (APU não compensou)"; else -> "não testado" } + "\n")
            val times = Precision.values().filter { it != Precision.AUTO }.flatMap { pr ->
                listOf(Processor.CPU, Processor.NNAPI).mapNotNull { pc ->
                    Settings.measured(this@MainActivity, pr.key, pc).takeIf { it > 0 }?.let {
                        "${pr.key} ${if (pc == Processor.NNAPI) "APU" else "CPU"} ${it.toInt()} s"
                    }
                }
            }
            append("Tempos medidos do encoder: " + (times.joinToString().ifBlank { "nenhum ainda" }) + "\n\n")
            val lvl = Device.batteryLevel(this@MainActivity)
            append("Bateria: " + (if (lvl >= 0) "$lvl%" else "—") + if (Device.charging(this@MainActivity)) " (carregando)" else "")
            append("\nModelos baixados: SF3D ${gb(dirSize("sf3d"))} · SDXS ${gb(dirSize("sdxs"))}\n")
            append("Textura: " + (if (o.textures) "${o.texSize} px" else "desligada") + " · Refinar sozinho: " + if (o.autoRefine) "sim" else "não")
            append("\n\nTarefa: " + if (Engine.busy) "${Engine.title} ${(Engine.progress * 100).toInt()}% " + (Engine.remainingText() ?: "") else "nenhuma")
            Engine.pauseReason?.let { append(" ($it)") }
            append(" · fila: ${Engine.queueSize}")
            Engine.interrupted()?.let { append("\nGeração interrompida: \"${it.first}\" (${it.second}) — menu > Retomar geração") }
            append("\nModo: ${Settings.rawOptions(this@MainActivity).mode.label} · grade adaptativa: " + (if (o.adaptiveGrid) "sim" else "não"))
            Engine.lastInspection?.let { append("\nÚltima inspeção: nota ${it.score}/100") }
            append("\nDesfazer: " + (if (Engine.canUndo) "disponível" else "—") + " · projeto editável: " + if (Engine.canEditVolume) "sim" else "não")
        }
    }

    private fun showDiagnostics() {
        val tv = TextView(this).apply {
            setPadding(px(20), px(12), px(20), px(4))
            textSize = 13f
            setTextIsSelectable(true)
            text = diagnosticsText()
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var open = true
        val tick = object : Runnable {
            override fun run() {
                if (!open) return
                tv.text = diagnosticsText()
                handler.postDelayed(this, 1000)
            }
        }
        handler.postDelayed(tick, 1000)
        AlertDialog.Builder(this)
            .setTitle("Diagnóstico")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Copiar") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gênesis", tv.text))
                toast("Diagnóstico copiado")
            }
            .setNegativeButton("Fechar", null)
            .setOnDismissListener { open = false }
            .show()
    }

    private fun askBatteryExemption() {
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Já está liberado. No Poco/HyperOS, confira também: Configurações > Apps > Gênesis > Bateria > Sem restrições.")
            return
        }
        try {
            @Suppress("BatteryLife")
            startActivity(Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun showLog() {
        val tv = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextColor(Color.rgb(140, 255, 170))
            setPadding(px(14), px(8), px(14), px(8))
            setTextIsSelectable(true)
            text = Engine.logSnapshot().takeLast(400).joinToString("\n")
        }
        logText = tv
        val sv = ScrollView(this).apply { addView(tv) }
        sv.post { sv.fullScroll(View.FOCUS_DOWN) }
        AlertDialog.Builder(this)
            .setTitle("Registro")
            .setView(sv)
            .setPositiveButton("Copiar") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Gênesis", Engine.logSnapshot().joinToString("\n")))
                toast("Registro copiado")
            }
            .setNegativeButton("Fechar", null)
            .setOnDismissListener { logText = null }
            .show()
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle("Gênesis v${BuildConfig.VERSION_NAME}")
            .setMessage("Modelos 3D a partir de texto, imagem ou foto, gerados no próprio celular.\n\n" +
                "• Imagem → 3D: Stable Fast 3D (Stability AI, Community License)\n" +
                "• Texto → imagem: SDXS-512\n" +
                "• Remoção de fundo: U²-Net\n" +
                "• IA na nuvem (opcional): Groq\n" +
                "• Motor: ONNX Runtime + núcleo de volume em C++\n" +
                "• Refinar: IAs de geometria e detalhamento (núcleo em C++ + Groq)\n\n" +
                "Holograma, visão explodida, pirâmide holográfica, vídeo, AR e exportação GLB/OBJ/STL.\n\n" +
                "v8: assinatura fixa (atualiza por cima), pesos por mmap, projetos que continuam de onde pararam, " +
                "desfazer/refazer e comparar, textura nas peças, malha sem arestas defeituosas, fila em segundo plano, " +
                "pausar e retomar, compartilhar e APU com proteção.\n\n" +
                "v9: vigia contra travamento, grade adaptativa, prévia rápida, editar conversando, crítica da IA, " +
                "textura projetada, inspetor e reparo, otimizador, modo impressão 3D, supervisor, glTF e 5 abas.")
            .setPositiveButton("OK", null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    override fun onPause() {
        super.onPause()
        Engine.activityVisible = false
        meshView.onPause()
    }

    override fun onResume() {
        super.onResume()
        Engine.activityVisible = true
        meshView.onResume()
        refresh()
        refreshRecents()
        if (!resumeAsked && Engine.interrupted() != null) overlay.post { askResume(false) }
    }

    companion object {
        private const val REQ_PICK = 1
        private const val REQ_NOTIF = 2
        private const val REQ_SCAN = 3
        /** O modelo vai de -1 a 1; no arquivo exportado fica com ~30 cm. */
        private const val AR_SCALE = 0.15f
    }
}

package com.avx.s21ultracam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.avx.s21ultracam.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: CameraPrefs
    private lateinit var catalog: CameraLensCatalog
    private lateinit var camera: Camera2Controller
    private lateinit var gyro: GyroHelper

    private var activeSlot: LensSlot = LensSlot.MAIN
    private var lastPhotoUri: Uri? = null
    private var permissionRequested: Boolean = false
    private var lastHistUpdateMs = 0L
    private var showingOptions = false
    private var activeGalleryJobId: Long? = null
    private var galleryDialog: ProcessingGalleryDialog? = null

    private val onnxPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "model.onnx"
            val ok = UltraAIEngine.importModelFromUri(this, uri, name)
            Toast.makeText(
                this,
                if (ok) "AI-модель загружена: ${UltraAIEngine.getModelName(this)}" else "Ошибка импорта .onnx",
                Toast.LENGTH_LONG
            ).show()
            if (optionsSubPage == "ai") buildOptionsScreen()
        }
    }

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) initCamera()
        else Toast.makeText(this, "Нужен доступ к камере", Toast.LENGTH_LONG).show()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        CrashActivity.install(this)
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = CameraPrefs(this)
        catalog = CameraLensCatalog(this)
        camera = Camera2Controller(
            context = this,
            textureView = binding.textureView,
            prefs = prefs,
            onProgress = { pct, lbl ->
                runOnUiThread {
                    binding.hdrOverlay.update(pct, lbl)
                    activeGalleryJobId?.let { ProcessingGalleryStore.update(it, pct, lbl) }
                    galleryDialog?.refresh()
                }
            },
            onProgressDone = { runOnUiThread { binding.hdrOverlay.hide() } },
            onStatus = { status ->
                runOnUiThread {
                    binding.tvHint.text = status
                    val jobId = activeGalleryJobId
                    if (jobId != null) {
                        when {
                            status.contains("DNG сохранён", ignoreCase = true) -> {
                                ProcessingGalleryStore.complete(jobId, "DNG сохранён")
                                activeGalleryJobId = null
                                binding.btnShutter.isEnabled = true
                            }
                            status == "CAP ERR" || status == "RAW стек ERR" || status.contains("Ошибка сохр.", ignoreCase = true) -> {
                                ProcessingGalleryStore.fail(jobId, status)
                                activeGalleryJobId = null
                                binding.btnShutter.isEnabled = true
                            }
                        }
                        galleryDialog?.refresh()
                    }
                }
            },
            onSceneDistance = { d ->
                runOnUiThread {
                    val text = when {
                        d > 2.5f -> {
                            val cm = (100f / d).toInt().coerceIn(5, 45)
                            "Макро · ${cm}см"
                        }
                        d in 0.01f..0.49f -> "Пейзаж · ∞"
                        d >= 0.5f -> String.format("%.1fм", 1f / d)
                        else -> "AF · AUTO"
                    }
                    binding.tvSceneBadge.text = text
                    binding.tvSceneBadge.setTextColor(if (d > 2.5f || (d in 0.01f..0.49f)) prefs.accentColor else Color.WHITE)
                }
            },
            onFocusResult = { locked ->
                runOnUiThread {
                    val col = if (locked) 0xFF2EE67A.toInt() else 0xFFFF4D4D.toInt()
                    binding.focusRing.background = roundedBg(0x00000000, 34f, col, 2.5f)
                    binding.focusRing.animate().alpha(0f).setStartDelay(1200).setDuration(300)
                        .withEndAction { binding.focusRing.visibility = View.GONE }.start()
                }
            },
            onPhotoSaved = { uri, status ->
                runOnUiThread {
                    lastPhotoUri = uri
                    binding.ivThumb.setImageURI(uri)
                    binding.tvHint.text = "$status · ${IspMode.entries[prefs.styleIndex].label}"
                    val finishedJobId = activeGalleryJobId
                    finishedJobId?.let { ProcessingGalleryStore.complete(it, status, uri) }
                    activeGalleryJobId = null
                    binding.btnShutter.isEnabled = true
                    galleryDialog?.refresh()
                    if (finishedJobId != null) {
                        Thread {
                            val finalThumb = runCatching {
                                contentResolver.loadThumbnail(uri, android.util.Size(240, 180), null)
                            }.getOrNull()
                            runOnUiThread {
                                ProcessingGalleryStore.updateThumbnail(finishedJobId, finalThumb)
                                galleryDialog?.refresh()
                            }
                        }.start()
                    }
                }
            }
        )
        gyro = GyroHelper(this) { level, _ ->
            camera.stabilityLevel = level
            binding.tvCardStab.text = level.label
            val color = when (level) {
                StabilityLevel.STABLE -> 0xFF1FA855.toInt()
                StabilityLevel.HAND -> 0xFFD98A00.toInt()
                StabilityLevel.SHAKE -> 0xFFE53935.toInt()
            }
            binding.tvCardStab.setTextColor(color)
        }

        setupControls()
        binding.textureView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                showFocusRing(event.x, event.y)
                camera.triggerFocus(event.x / v.width.coerceAtLeast(1), event.y / v.height.coerceAtLeast(1))
            }
            true
        }

        applyThemeAndAccent()
        buildOptionsScreen()
        updateUiLabels()
    }

    override fun onResume() {
        super.onResume()
        gyro.start()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            initCamera()
        } else if (!permissionRequested) {
            permissionRequested = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onPause() {
        gyro.stop()
        camera.stopBackground()
        super.onPause()
    }

    private fun initCamera() {
        try {
            catalog.discover()
            updateLensButtons()
        } catch (e: Exception) {
            binding.tvHint.text = "Ошибка: ${e.message}"
            return
        }
        binding.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) { openSlot(activeSlot) }
            override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) { camera.updatePreviewTransform(w, h) }
            override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(s: SurfaceTexture) {
                val now = System.currentTimeMillis()
                if (prefs.showHistogram && !showingOptions && now - lastHistUpdateMs > 300) {
                    lastHistUpdateMs = now
                    val thumb = binding.textureView.getBitmap(96, 72)
                    if (thumb != null) {
                        binding.histogramView.updateFromBitmap(thumb)
                        thumb.recycle()
                    }
                }
            }
        }
        if (binding.textureView.isAvailable && !showingOptions) openSlot(activeSlot)
    }

    private fun setupControls() {
        binding.btnLensUw.setOnClickListener { openSlot(LensSlot.UW) }
        binding.btnLensMain.setOnClickListener { openSlot(LensSlot.MAIN) }
        binding.btnLens3x.setOnClickListener { openSlot(LensSlot.TELE_3X) }
        binding.btnLens10x.setOnClickListener { openSlot(LensSlot.TELE_10X) }

        binding.cardOptics.setOnClickListener {
            val avail = listOf(LensSlot.UW, LensSlot.MAIN, LensSlot.TELE_3X, LensSlot.TELE_10X)
                .filter { catalog.slotMap.containsKey(it) }
            if (avail.isNotEmpty()) openSlot(avail[(avail.indexOf(activeSlot) + 1) % avail.size])
        }

        binding.btnStylePrev.setOnClickListener { cycleStyle(-1) }
        binding.btnStyleNext.setOnClickListener { cycleStyle(+1) }
        binding.cardProfile.setOnClickListener { cycleStyle(+1) }

        binding.btnHdr.setOnClickListener {
            prefs.adaptiveHdr = !prefs.adaptiveHdr
            binding.tvHint.text = if (prefs.adaptiveHdr) "HDR+ ВКЛ · стек ${prefs.burstFrames} кадра" else "HDR+ ВЫКЛ"
            updateUiLabels()
        }
        binding.btnDehaze.setOnClickListener {
            prefs.dehazeOn = !prefs.dehazeOn
            binding.tvHint.text = if (prefs.dehazeOn) "Антидымка ВКЛ" else "Антидымка ВЫКЛ"
            updateUiLabels()
        }

        binding.navPhoto.setOnClickListener {
            camera.nightMode = false; prefs.rawOnlyMode = false
            showOptions(false); updateNavHighlight(binding.navPhoto); updateUiLabels()
        }
        binding.navNight.setOnClickListener {
            camera.nightMode = true; prefs.rawOnlyMode = false
            showOptions(false); updateNavHighlight(binding.navNight)
            binding.tvHint.text = "Ночь · ${if (camera.stabilityLevel == StabilityLevel.STABLE) "6 кадров" else "4 кадра"}"
            updateUiLabels()
        }
        binding.navOptions.setOnClickListener {
            buildOptionsScreen(); showOptions(true); updateNavHighlight(binding.navOptions)
        }
        binding.navIds.text = "Галерея"
        binding.navIds.setOnClickListener {
            updateNavHighlight(binding.navIds)
            showProcessingGallery()
        }
        binding.navIds.setOnLongClickListener {
            showDiagnosticsDialog()
            true
        }

        binding.btnShutter.setOnClickListener {
            it.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }.start()
            val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation ?: 0
            else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation
            if (activeGalleryJobId != null) return@setOnClickListener
            val preview = runCatching { binding.textureView.getBitmap(240, 180) }.getOrNull()
            val modeLabel = when {
                prefs.rawOnlyMode -> "RAW"
                camera.nightMode -> "Ночь"
                prefs.adaptiveHdr -> "HDR+"
                else -> "Фото"
            }
            val jobId = ProcessingGalleryStore.create(activeSlot.label, modeLabel, preview)
            activeGalleryJobId = jobId
            binding.btnShutter.isEnabled = false
            if (!camera.takePhoto(rot * 90)) {
                ProcessingGalleryStore.fail(jobId, "Камера ещё не готова")
                activeGalleryJobId = null
                binding.btnShutter.isEnabled = true
                galleryDialog?.refresh()
                Toast.makeText(this, "Камера ещё не готова", Toast.LENGTH_SHORT).show()
            }
        }

        binding.ivThumb.setOnClickListener {
            val uri = lastPhotoUri ?: return@setOnClickListener
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, "image/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            }
        }

        binding.seekZoom.max = 40
        binding.seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val z = 1.0f + p * 0.1f
                camera.digitalZoom = z
                binding.tvZoom.text = String.format("%.1f×", z)
                camera.applyPreviewSettings()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun showProcessingGallery() {
        galleryDialog = ProcessingGalleryDialog(this, prefs.theme, prefs.accentColor) { job ->
            val srcUri = job.photoUri ?: return@ProcessingGalleryDialog
            if (UltraAIEngine.getSavedModelFile(this) == null) {
                Toast.makeText(this, "Сначала выбери .onnx модель в Опции → UltraAI", Toast.LENGTH_LONG).show()
                return@ProcessingGalleryDialog
            }
            val aiJobId = ProcessingGalleryStore.create(job.lensLabel, "AI · ${UltraAIEngine.getModelName(this)}", job.thumbnail)
            galleryDialog?.refresh()
            Thread {
                val res = UltraAIEngine.enhanceUri(this, srcUri) { pct, lbl ->
                    ProcessingGalleryStore.update(aiJobId, pct, lbl)
                    runOnUiThread { galleryDialog?.refresh() }
                }
                if (res.uri != null) {
                    ProcessingGalleryStore.complete(aiJobId, "AI готово (копия рядом)", res.uri)
                } else {
                    ProcessingGalleryStore.fail(aiJobId, res.error ?: "Ошибка AI")
                }
                runOnUiThread { galleryDialog?.refresh() }
            }.start()
        }.also { it.show() }
    }

    private fun showOptions(show: Boolean) {
        showingOptions = show
        binding.optionsScreen.visibility = if (show) View.VISIBLE else View.GONE
        binding.cameraScreen.visibility = if (show) View.GONE else View.VISIBLE
        if (!show && binding.textureView.isAvailable) openSlot(activeSlot)
    }

    private fun cycleStyle(dir: Int) {
        val list = IspMode.entries
        prefs.styleIndex = (prefs.styleIndex + dir + list.size) % list.size
        val st = list[prefs.styleIndex]
        binding.tvHint.text = "${st.label}: ${st.desc}"
        updateUiLabels()
    }

    private fun roundedBg(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 0f): GradientDrawable {
        val d = resources.displayMetrics.density
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = radiusDp * d
            if (strokeDp > 0f) setStroke((strokeDp * d).toInt(), strokeColor)
        }
    }

    private fun applyThemeAndAccent() {
        val th = prefs.theme
        val ac = prefs.accentColor
        val acSoft = (ac and 0x00FFFFFF) or 0x33000000

        binding.rootLayout.setBackgroundColor(th.bg)
        window.statusBarColor = th.bg
        window.navigationBarColor = th.bg
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (th.isDark) 0 else View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }

        val pillBg = roundedBg(th.card, 28f, 0x22FFFFFF, 1f)
        val cardBg = roundedBg(th.card, 20f, 0x22FFFFFF, 1f)
        binding.topInfoPill.background = pillBg
        binding.centerShutterPill.background = roundedBg(th.card, 36f)
        binding.bottomNav.background = roundedBg(th.card, 24f)
        binding.cardOptics.background = cardBg
        binding.cardProfile.background = cardBg
        binding.cardStab.background = cardBg
        binding.btnHdr.background = roundedBg(th.card, 22f)
        binding.btnDehaze.background = roundedBg(th.card, 22f)
        binding.ivThumb.background = roundedBg(th.card, 22f)
        binding.btnShutter.background = roundedBg(ac, 30f, 0x55FFFFFF, 3f)

        binding.tvTopLeft.setTextColor(th.text)
        binding.tvTopRight.setTextColor(ac)
        binding.tvModeTitle.setTextColor(th.text)
        binding.tvHint.setTextColor(th.sub)
        binding.tvZoom.setTextColor(ac)
        binding.tvCardOptics.setTextColor(th.text)
        binding.tvCardProfile.setTextColor(th.text)
        binding.btnStylePrev.setTextColor(th.text)
        binding.btnStyleNext.setTextColor(th.text)

        binding.seekZoom.progressTintList = ColorStateList.valueOf(ac)
        binding.seekZoom.thumbTintList = ColorStateList.valueOf(ac)
        binding.histogramView.setAccent(ac)
        binding.hdrOverlay.setAccent(ac)
        binding.histogramView.visibility = if (prefs.showHistogram) View.VISIBLE else View.INVISIBLE
        binding.gridOverlay.visibility = if (prefs.showGrid) View.VISIBLE else View.GONE

        updateLensButtons()
        updateNavHighlight(when {
            showingOptions -> binding.navOptions
            camera.nightMode -> binding.navNight
            else -> binding.navPhoto
        })
        updateUiLabels()
    }

    private fun updateNavHighlight(active: TextView) {
        val th = prefs.theme; val ac = prefs.accentColor
        val acSoft = (ac and 0x00FFFFFF) or 0x2E000000
        for (v in listOf(binding.navPhoto, binding.navNight, binding.navOptions, binding.navIds)) {
            val isAct = v === active
            v.background = if (isAct) roundedBg(acSoft, 18f) else null
            v.setTextColor(if (isAct) ac else th.sub)
        }
    }

    private fun updateUiLabels() {
        val lens = catalog.slotMap[activeSlot]
        val prof = ImageProcessor.profileForLens(lens?.id ?: "0")
        val st = IspMode.entries[prefs.styleIndex]
        val ac = prefs.accentColor; val th = prefs.theme

        binding.tvTopLeft.text = "S21 Ultra × ${prof.focalEqLabel}"
        val modeTag = when {
            prefs.rawOnlyMode -> "RAW DNG"
            camera.nightMode -> "НОЧЬ"
            prefs.adaptiveHdr -> "HDR+"
            else -> "STD"
        }
        binding.tvTopRight.text = "$modeTag · ${prof.apertureLabel}" + if (prefs.saveRawToo || prefs.rawOnlyMode) " · RAW" else ""
        binding.tvModeTitle.text = "${if (prefs.rawOnlyMode) "Чистый RAW" else if (camera.nightMode) "Ночь" else "Фото"} · ${st.label}"
        binding.tvCardOptics.text = "${activeSlot.label} · ${prof.focalEqLabel}"
        binding.tvCardProfile.text = st.label
        binding.btnHdr.setTextColor(if (prefs.adaptiveHdr) ac else th.sub)
        binding.btnDehaze.setTextColor(if (prefs.dehazeOn) ac else th.sub)
    }

    private fun openSlot(slot: LensSlot) {
        val lens = catalog.slotMap[slot] ?: return
        activeSlot = slot
        binding.seekZoom.progress = 0; binding.tvZoom.text = "1.0×"
        updateLensButtons(); updateUiLabels()
        camera.openLens(lens)
    }

    private fun updateLensButtons() {
        val ac = prefs.accentColor
        for ((slot, view) in listOf(
            LensSlot.UW to binding.btnLensUw,
            LensSlot.MAIN to binding.btnLensMain,
            LensSlot.TELE_3X to binding.btnLens3x,
            LensSlot.TELE_10X to binding.btnLens10x
        )) {
            val avail = catalog.slotMap.containsKey(slot)
            val act = slot == activeSlot
            view.isEnabled = avail
            view.background = if (act) roundedBg(ac, 14f) else null
            view.setTextColor(if (!avail) 0x55FFFFFF else Color.WHITE)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private var optionsSubPage: String? = null

    /** Full Harmonia-style Options Hub & Sub-screens with WaveformSlider, HarmoniaToggle & ToneCurvePreviewView! */
    private fun buildOptionsScreen() {
        val root = binding.optionsContainer
        root.removeAllViews()
        val th = prefs.theme; val ac = prefs.accentColor
        val acSoft = (ac and 0x00FFFFFF) or 0x26000000

        // Harmonia Top Header
        val hdr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        hdr.addView(TextView(this).apply {
            text = "◉"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(ac)
            background = roundedBg(acSoft, 14f)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        })
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
        }
        titleCol.addView(TextView(this).apply { text = "AvX UltraCam"; textSize = 19f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD })
        titleCol.addView(TextView(this).apply { text = "Galaxy S21 Ultra × Indigo RAW"; textSize = 11f; setTextColor(ac); typeface = Typeface.DEFAULT_BOLD })
        hdr.addView(titleCol)
        hdr.addView(TextView(this).apply {
            text = if (th.isDark) "☀" else "☾"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(th.text)
            background = roundedBg(th.card, 20f)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener {
                prefs.themeIndex = if (prefs.theme.isDark) 0 else AppTheme.DARK.ordinal
                applyThemeAndAccent(); buildOptionsScreen()
            }
        })
        root.addView(hdr)

        fun addBackRow(pageTitle: String) {
            root.addView(TextView(this).apply {
                text = "← Назад к опциям"; textSize = 13f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(2), dp(14), 0, dp(6))
                setOnClickListener { optionsSubPage = null; buildOptionsScreen() }
            })
            root.addView(TextView(this).apply {
                text = pageTitle; textSize = 24f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(2), dp(2), 0, dp(10))
            })
        }

        fun addCard(container: LinearLayout = root, body: (LinearLayout) -> Unit) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(th.card, 24f)
                setPadding(dp(18), dp(16), dp(18), dp(16))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
            }
            body(card)
            container.addView(card)
        }

        fun addNavCard(icon: String, title: String, subtitle: String, badge: String?, pageKey: String) {
            addCard { card ->
                card.setOnClickListener { optionsSubPage = pageKey; buildOptionsScreen() }
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                row.addView(TextView(this).apply {
                    text = icon; textSize = 18f; gravity = Gravity.CENTER; setTextColor(ac)
                    background = roundedBg(acSoft, 14f)
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                })
                val box = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(14); marginEnd = dp(8) }
                }
                box.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD })
                box.addView(TextView(this).apply { text = subtitle; textSize = 11f; setTextColor(th.sub) })
                row.addView(box)
                if (badge != null) {
                    row.addView(TextView(this).apply {
                        text = badge; textSize = 10f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                        background = roundedBg(ac, 12f)
                        setPadding(dp(10), dp(4), dp(10), dp(4))
                    })
                }
                card.addView(row)
            }
        }

        fun addToggle(parent: LinearLayout, title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(8), 0, dp(8)) }
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(12) } }
            box.addView(TextView(this).apply { text = title; textSize = 13f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD })
            box.addView(TextView(this).apply { text = sub; textSize = 11f; setTextColor(th.sub) })
            val sw = HarmoniaToggle(this, checked, ac) { b -> onChange(b); updateUiLabels() }.apply {
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(28))
            }
            row.addView(box); row.addView(sw); parent.addView(row)
        }

        fun addWaveSlider(parent: LinearLayout, label: String, sub: String, value: Int, defVal: Int, minV: Int = 0, maxV: Int = 100, fmt: (Int) -> String = { "$it%" }, onChange: (Int) -> Unit) {
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(10), 0, dp(2)) }
            val lblBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
            lblBox.addView(TextView(this).apply { text = label; textSize = 13f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD })
            lblBox.addView(TextView(this).apply { text = sub; textSize = 10f; setTextColor(th.sub) })
            val valTv = TextView(this).apply { text = fmt(value); textSize = 12f; setTextColor(ac); typeface = Typeface.DEFAULT_BOLD }
            top.addView(lblBox); top.addView(valTv)
            parent.addView(top)
            parent.addView(WaveformSlider(this, value, defVal, minV, maxV, ac) { nv ->
                valTv.text = fmt(nv); onChange(nv)
            }.apply { layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(34)) })
        }

        fun addChips(parent: LinearLayout, items: List<String>, selectedIdx: Int, onPick: (Int) -> Unit) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(8), 0, dp(4)) }
            items.forEachIndexed { idx, txt ->
                val sel = idx == selectedIdx
                row.addView(TextView(this).apply {
                    text = txt; textSize = 11f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (sel) Color.WHITE else th.text)
                    background = roundedBg(if (sel) ac else acSoft, 16f)
                    setPadding(dp(8), dp(7), dp(8), dp(7))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = if (idx < items.lastIndex) dp(5) else 0 }
                    setOnClickListener { onPick(idx) }
                })
            }
            parent.addView(row)
        }

        when (optionsSubPage) {
            "theme" -> {
                addBackRow("Тема и 12 акцентов")
                addCard { card ->
                    addChips(card, AppTheme.entries.map { it.label }, prefs.themeIndex) { idx ->
                        prefs.themeIndex = idx; applyThemeAndAccent(); buildOptionsScreen()
                    }
                    card.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(10)) })
                    for (r in 0..1) {
                        val sRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(5), 0, dp(5)) }
                        for (c in 0..5) {
                            val col = AccentPalette.colors[r * 6 + c]
                            val sel = col == prefs.accentColor
                            sRow.addView(TextView(this).apply {
                                text = if (sel) "✓" else ""; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                                background = roundedBg(col, 19f, if (sel) th.text else 0, if (sel) 2.5f else 0f)
                                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginStart = dp(6); marginEnd = dp(6) }
                                setOnClickListener { prefs.accentColor = col; applyThemeAndAccent(); buildOptionsScreen() }
                            })
                        }
                        card.addView(sRow)
                    }
                }
            }
            "style" -> {
                addBackRow("Стили и цветокоррекция")
                val curve = ToneCurvePreviewView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(100)).apply { bottomMargin = dp(10) }
                    update(ac, prefs.contrast, prefs.warmth, prefs.styleIndex)
                }
                addCard { card ->
                    card.addView(curve)
                    card.addView(TextView(this).apply {
                        text = "Двойной тап по волне сбрасывает настройку"; textSize = 10f; setTextColor(ac)
                        setPadding(0, dp(2), 0, dp(6))
                    })
                    addChips(card, IspMode.entries.map { it.label }, prefs.styleIndex) { idx ->
                        prefs.styleIndex = idx; updateUiLabels(); buildOptionsScreen()
                    }
                    addWaveSlider(card, "Тепло", "Баланс оттенка (лампа / холод)", prefs.warmth, 50) { prefs.warmth = it; curve.update(ac, prefs.contrast, it, prefs.styleIndex) }
                    addWaveSlider(card, "Контраст", "Крутизна кривой тона", prefs.contrast, 55) { prefs.contrast = it; curve.update(ac, it, prefs.warmth, prefs.styleIndex) }
                    addWaveSlider(card, "Насыщенность", "Глубина цвета", prefs.saturation, 50) { prefs.saturation = it }
                    addWaveSlider(card, "Виньетка", "Затемнение углов оптики", prefs.vignetteLevel, 28) { prefs.vignetteLevel = it }
                    addWaveSlider(card, "Зерно", "Плёночная фактура", prefs.grainLevel, 18) { prefs.grainLevel = it }
                }
            }
            "indigo" -> {
                addBackRow("Indigo RAW и HDR+")
                addCard { card ->
                    addToggle(card, "Стекинг в линейном RAW (Indigo)", "Потоковое сложение Bayer-кадров в C++ (~100 МБ RAM)", prefs.indigoRawEnabled) { prefs.indigoRawEnabled = it }
                    val fChoices = listOf(8, 16, 24, 32)
                    val curIdx = fChoices.indexOfFirst { it >= prefs.indigoFrameCount }.coerceAtLeast(0)
                    card.addView(TextView(this).apply { text = "Кадры в RAW-стеке:"; textSize = 12f; setTextColor(th.sub); setPadding(0, dp(6), 0, 0) })
                    addChips(card, listOf("8 RAW", "16 RAW", "24 RAW", "32 RAW"), curIdx) { idx -> prefs.indigoFrameCount = fChoices[idx]; buildOptionsScreen() }
                    card.addView(TextView(this).apply { text = "Super-Res зум (Drizzle):"; textSize = 12f; setTextColor(th.sub); setPadding(0, dp(8), 0, 0) })
                    val srSel = when { prefs.rawSuperResScale >= 20 -> 2; prefs.rawSuperResScale >= 15 -> 1; else -> 0 }
                    addChips(card, listOf("1.0× (12МП)", "1.5× (27МП)", "2.0× (48МП)"), srSel) { idx ->
                        prefs.rawSuperResScale = when (idx) { 2 -> 20; 1 -> 15; else -> 10 }
                        buildOptionsScreen()
                    }
                    addToggle(card, "Сохранять Linear DNG (16-bit)", "Чистый 16-бит RGB DNG в DCIM/S21UltraCam/RAW", prefs.saveLinearDng) { prefs.saveLinearDng = it }
                }
                addCard { card ->
                    addToggle(card, "Антидымка (3× / 10×)", "Убирает серую вуаль на длинном фокусе", prefs.dehazeOn) { prefs.dehazeOn = it }
                    addToggle(card, "Умный шумодав", "Чистит цветной шум в тенях, бережёт детали", prefs.smartDenoise) { prefs.smartDenoise = it }
                    addToggle(card, "Плёночный Halation / Bloom", "Мягкое свечение вокруг ярких фонарей", prefs.halationOn) { prefs.halationOn = it }
                    addWaveSlider(card, "Антидымка", "Сила очистки пелены", prefs.dehazeLevel, 55) { prefs.dehazeLevel = it }
                    addWaveSlider(card, "Шумодав", "Сила подавления шума", prefs.denoiseLevel, 55) { prefs.denoiseLevel = it }
                    addWaveSlider(card, "Резкость", "Мягкий порог без ореолов", prefs.sharpenLevel, 35) { prefs.sharpenLevel = it }
                }
            }
            "wm" -> {
                addBackRow("Водяной знак и видоискатель")
                addCard { card ->
                    addChips(card, listOf("Белая", "Dark", "Минимал", "Выкл"), prefs.watermarkIndex) { idx ->
                        prefs.watermarkIndex = idx; buildOptionsScreen()
                    }
                    card.addView(EditText(this).apply {
                        hint = "Подпись (Shot on AvX)"; setText(prefs.watermarkSignature); setTextColor(th.text)
                        setPadding(dp(4), dp(14), dp(4), dp(8))
                        setOnFocusChangeListener { _, _ -> prefs.watermarkSignature = text.toString().ifBlank { "Shot on AvX" } }
                    })
                }
                addCard { card ->
                    addToggle(card, "Сетка третей (3×3)", "Помощь по композиции", prefs.showGrid) { prefs.showGrid = it; applyThemeAndAccent() }
                    addToggle(card, "Живая гистограмма", "В стиле волны Harmonia", prefs.showHistogram) { prefs.showHistogram = it; applyThemeAndAccent() }
                    addToggle(card, "Только чистый RAW DNG", "Один кадр DNG без JPEG", prefs.rawOnlyMode) { prefs.rawOnlyMode = it }
                }
            }
            "ai" -> {
                addBackRow("UltraAI · Каталог моделей")

                // Active model & direct downloader / file picker
                addCard { card ->
                    val cur = UltraAIEngine.getModelName(this) ?: "Не выбрана"
                    card.addView(TextView(this).apply {
                        text = "Активная модель: $cur"
                        textSize = 14f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
                    })
                    card.addView(TextView(this).apply {
                        text = "Работает тайлами 256×256. Оригинал остаётся нетронутым, AI-копия сохраняется рядом по кнопке ✨ AI в Галерее."
                        textSize = 11f; setTextColor(th.sub); setPadding(0, dp(4), 0, dp(10))
                    })
                    val btnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                    btnRow.addView(TextView(this).apply {
                        text = "Выбрать .onnx"
                        textSize = 12f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                        background = roundedBg(ac, 14f)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) }
                        setOnClickListener { onnxPickerLauncher.launch(arrayOf("*/*")) }
                    })
                    val urlEt = EditText(this).apply {
                        hint = "Прямая ссылка https://.../model.onnx"
                        textSize = 11f; setTextColor(th.text); isSingleLine = true
                    }
                    val dlStatus = TextView(this).apply { textSize = 11f; setTextColor(ac); setPadding(0, dp(4), 0, 0) }
                    btnRow.addView(TextView(this).apply {
                        text = "Скачать URL"
                        textSize = 12f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                        setTextColor(th.text)
                        background = roundedBg(acSoft, 14f)
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                        setOnClickListener {
                            val link = urlEt.text.toString()
                            if (link.isBlank()) { dlStatus.text = "Вставь прямую ссылку на .onnx выше"; return@setOnClickListener }
                            dlStatus.text = "Загрузка..."
                            Thread {
                                val ok = UltraAIEngine.downloadModelFromUrl(this@MainActivity, link) { p ->
                                    runOnUiThread { dlStatus.text = "Загрузка: $p%" }
                                }
                                runOnUiThread {
                                    dlStatus.text = if (ok) "Готово! Модель активирована." else "Не удалось скачать (проверь прямую ссылку)"
                                    if (ok) buildOptionsScreen()
                                }
                            }.start()
                        }
                    })
                    card.addView(urlEt)
                    card.addView(btnRow)
                    card.addView(dlStatus)
                    if (UltraAIEngine.getSavedModelFile(this) != null) {
                        card.addView(TextView(this).apply {
                            text = "Отключить активную модель"
                            textSize = 11f; gravity = Gravity.CENTER; setTextColor(0xFFE53935.toInt())
                            setPadding(0, dp(8), 0, 0)
                            setOnClickListener { UltraAIEngine.clearModel(this@MainActivity); buildOptionsScreen() }
                        })
                    }
                }

                // Bundled (baked in APK assets/models/) + Downloaded local .onnx files
                val bundled = UltraAIEngine.listBundledAssets(this)
                val downloaded = UltraAIEngine.listDownloadedModels(this)
                if (bundled.isNotEmpty() || downloaded.isNotEmpty()) {
                    addCard { card ->
                        card.addView(TextView(this).apply {
                            text = "Готовые модели на телефоне"
                            textSize = 13f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
                            setPadding(0, 0, 0, dp(6))
                        })
                        for (a in bundled) {
                            card.addView(TextView(this).apply {
                                text = "📦 Вшита: $a (нажми чтобы включить)"
                                textSize = 12f; setTextColor(ac); setPadding(0, dp(6), 0, dp(6))
                                setOnClickListener {
                                    UltraAIEngine.importBundledAsset(this@MainActivity, a)
                                    buildOptionsScreen()
                                }
                            })
                        }
                        for (f in downloaded) {
                            val mb = String.format("%.1f МБ", f.length() / (1024f * 1024f))
                            val isAct = UltraAIEngine.getModelName(this) == f.name
                            card.addView(TextView(this).apply {
                                text = "${if (isAct) "✓ " else "• "}${f.name} ($mb)"
                                textSize = 12f; setTextColor(if (isAct) ac else th.text); setPadding(0, dp(5), 0, dp(5))
                                setOnClickListener { UltraAIEngine.selectModelFile(this@MainActivity, f); buildOptionsScreen() }
                            })
                        }
                    }
                }

                // Categorized Catalog with Difficulty Badges & Purpose
                for (cat in AiCategory.entries) {
                    val items = AiModelCatalog.presets.filter { it.category == cat }
                    if (items.isEmpty()) continue
                    root.addView(TextView(this).apply {
                        text = cat.label
                        textSize = 13f; setTextColor(ac); typeface = Typeface.DEFAULT_BOLD
                        setPadding(dp(4), dp(8), 0, dp(4))
                    })
                    for (m in items) {
                        addCard { card ->
                            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                            top.addView(TextView(this).apply {
                                text = m.name; textSize = 14f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            })
                            top.addView(TextView(this).apply {
                                text = m.difficulty.label; textSize = 9f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                                background = roundedBg(m.difficulty.colorHex, 10f)
                                setPadding(dp(8), dp(3), dp(8), dp(3))
                            })
                            card.addView(top)
                            card.addView(TextView(this).apply {
                                text = "${m.scaleLabel}  ·  ${m.estSize}  ·  ${m.bestFor}"
                                textSize = 11f; setTextColor(ac); setPadding(0, dp(2), 0, dp(4))
                            })
                            card.addView(TextView(this).apply {
                                text = m.summary
                                textSize = 11f; setTextColor(th.sub)
                            })
                            card.addView(TextView(this).apply {
                                text = "Открыть страницу модели ↗"
                                textSize = 11f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
                                setPadding(0, dp(8), 0, 0)
                                setOnClickListener {
                                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(m.repoUrl))) }
                                }
                            })
                        }
                    }
                }
            }
            else -> {
                root.addView(TextView(this).apply {
                    text = "Опции"; textSize = 28f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
                    setPadding(dp(2), dp(16), 0, dp(12))
                })
                addNavCard("🎨", "Тема и 12 акцентов", "Текущая: ${th.label} · живые цвета", "NEW", "theme")
                addNavCard("◐", "Стили и цветокоррекция", "Текущий: ${IspMode.entries[prefs.styleIndex].label} · кривая тона", IspMode.entries[prefs.styleIndex].label, "style")
                addNavCard("◈", "Indigo RAW и HDR+", "${prefs.indigoFrameCount}× RAW стек · Super-Res · C++ NDK", "PRO", "indigo")
                addNavCard("▣", "Водяной знак и RAW", "Galaxy S21 Ultra · ${prefs.watermarkSignature}", if (prefs.watermarkIndex == 3) "OFF" else "ON", "wm")
                addNavCard("✨", "UltraAI (ONNX)", UltraAIEngine.getModelName(this) ?: "Выбери .onnx модель (Real-ESRGAN / NAFNet)", if (UltraAIEngine.getSavedModelFile(this) != null) "ON" else "OFF", "ai")
            }
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        val ring = binding.focusRing
        ring.x = x - ring.width / 2f; ring.y = y - ring.height / 2f
        ring.alpha = 1f; ring.scaleX = 1.25f; ring.scaleY = 1.25f; ring.visibility = View.VISIBLE
        ring.background = roundedBg(0x00000000, 34f, prefs.accentColor, 2.0f)
        ring.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
    }

    private fun showDiagnosticsDialog() {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 28, 48, 12) }
        val infoText = buildString {
            appendLine("Package: $packageName")
            appendLine("C++ NDK ISP/RAW: ${if (NativeRawEngine.loaded) "ACTIVE (arm64-v8a)" else "fallback"}")
            appendLine("Indigo RAW stack: ${if (prefs.indigoRawEnabled) "${prefs.indigoFrameCount} frames, SR ${prefs.rawSuperResScale/10f}x" else "OFF"}")
            appendLine("OIS active on lens: ${camera.hasOis()}")
            for (slot in LensSlot.entries) {
                val lens = catalog.slotMap[slot]
                appendLine("  ${slot.label}: ${lens?.let { "ID ${it.id} (${it.eq35Mm.toInt()}mm)" } ?: "NOT FOUND"}")
            }
            appendLine()
            for (l in catalog.allLenses) {
                appendLine("• ID ${l.id}${if (l.isHiddenId) " [hidden]" else ""} [${if (l.isFront) "FRONT" else "REAR"}] ~${l.eq35Mm.toInt()}mm ${if (l.supportsRaw) "RAW" else "no-RAW"} ${l.hardwareLevel}")
            }
        }
        container.addView(TextView(this).apply { text = infoText; textSize = 11f })
        val et3x = EditText(this).apply { hint = "Manual 3x ID"; setText(catalog.getOverride(LensSlot.TELE_3X) ?: "") }
        val et10x = EditText(this).apply { hint = "Manual 10x ID"; setText(catalog.getOverride(LensSlot.TELE_10X) ?: "") }
        container.addView(et3x); container.addView(et10x); scroll.addView(container)
        AlertDialog.Builder(this).setTitle("Camera2 IDs").setView(scroll)
            .setPositiveButton("Применить") { _, _ ->
                catalog.setOverride(LensSlot.TELE_3X, et3x.text.toString())
                catalog.setOverride(LensSlot.TELE_10X, et10x.text.toString())
                catalog.discover(); updateLensButtons(); openSlot(activeSlot)
            }.setNegativeButton("Закрыть", null).show()
    }
}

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
            onProgress = { pct, lbl -> runOnUiThread { binding.hdrOverlay.update(pct, lbl) } },
            onProgressDone = { runOnUiThread { binding.hdrOverlay.hide() } },
            onStatus = { status -> runOnUiThread { binding.tvHint.text = status } },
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
        binding.navIds.setOnClickListener { showDiagnosticsDialog() }

        binding.btnShutter.setOnClickListener {
            it.animate().scaleX(0.88f).scaleY(0.88f).setDuration(80).withEndAction {
                it.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }.start()
            val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation ?: 0
            else @Suppress("DEPRECATION") windowManager.defaultDisplay.rotation
            camera.takePhoto(rot * 90)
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

    /** Full Harmonia-style in-app Options screen with 4 Themes, 12 Accents & ALL working sliders! */
    private fun buildOptionsScreen() {
        val root = binding.optionsContainer
        root.removeAllViews()
        val th = prefs.theme; val ac = prefs.accentColor
        val acSoft = (ac and 0x00FFFFFF) or 0x26000000

        // Header
        val hdr = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val badge = TextView(this).apply {
            text = "◉"; textSize = 20f; gravity = Gravity.CENTER; setTextColor(ac)
            background = roundedBg(acSoft, 14f)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        }
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(12) }
        }
        titleCol.addView(TextView(this).apply { text = "AvX UltraCam"; textSize = 19f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD })
        titleCol.addView(TextView(this).apply { text = "Galaxy S21 Ultra × Optics"; textSize = 11f; setTextColor(ac); typeface = Typeface.DEFAULT_BOLD })
        val themeBtn = TextView(this).apply {
            text = if (th.isDark) "☀" else "☾"; textSize = 18f; gravity = Gravity.CENTER; setTextColor(th.text)
            background = roundedBg(th.card, 20f)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnClickListener {
                prefs.themeIndex = if (prefs.theme.isDark) 0 else AppTheme.DARK.ordinal
                applyThemeAndAccent(); buildOptionsScreen()
            }
        }
        hdr.addView(badge); hdr.addView(titleCol); hdr.addView(themeBtn)
        root.addView(hdr)

        root.addView(TextView(this).apply {
            text = "Опции"; textSize = 26f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(2), dp(14), 0, dp(10))
        })

        // Helper to create Harmonia-style card
        fun addCard(title: String, subtitle: String, badgeText: String?, contentBuilder: (LinearLayout) -> Unit) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(th.card, 22f)
                setPadding(dp(16), dp(14), dp(16), dp(14))
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) }
            }
            val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val textBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f) }
            textBox.addView(TextView(this).apply { text = title; textSize = 15f; setTextColor(th.text); typeface = Typeface.DEFAULT_BOLD })
            textBox.addView(TextView(this).apply { text = subtitle; textSize = 11f; setTextColor(th.sub) })
            top.addView(textBox)
            if (badgeText != null) {
                top.addView(TextView(this).apply {
                    text = badgeText; textSize = 10f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
                    background = roundedBg(ac, 12f)
                    setPadding(dp(10), dp(4), dp(10), dp(4))
                })
            }
            card.addView(top)
            contentBuilder(card)
            root.addView(card)
        }

        fun addSlider(parent: LinearLayout, label: String, value: Int, onChange: (Int) -> Unit) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(6), 0, 0) }
            val tv = TextView(this).apply { text = "$label: $value"; textSize = 12f; setTextColor(th.text); layoutParams = LinearLayout.LayoutParams(dp(116), LinearLayout.LayoutParams.WRAP_CONTENT) }
            val sb = SeekBar(this).apply {
                max = 100; progress = value
                progressTintList = ColorStateList.valueOf(ac); thumbTintList = ColorStateList.valueOf(ac)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { if (u) { tv.text = "$label: $p"; onChange(p) } }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            row.addView(tv); row.addView(sb); parent.addView(row)
        }

        fun addCheck(parent: LinearLayout, label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
            parent.addView(CheckBox(this).apply {
                text = label; isChecked = checked; setTextColor(th.text); textSize = 12f
                buttonTintList = ColorStateList.valueOf(ac)
                setOnCheckedChangeListener { _, b -> onChange(b); updateUiLabels() }
            })
        }

        // Card 1: Themes & 12 Accents (just like Harmonia screenshot!)
        addCard("Тема и 12 акцентов", "Светлая, Сепия, Тональный, Тёмная + живой акцент", "NEW") { card ->
            val themeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, dp(8)) }
            for ((idx, t) in AppTheme.entries.withIndex()) {
                val sel = idx == prefs.themeIndex
                themeRow.addView(TextView(this).apply {
                    text = t.label; textSize = 11f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (sel) Color.WHITE else th.text)
                    background = roundedBg(if (sel) ac else acSoft, 14f)
                    setPadding(dp(10), dp(6), dp(10), dp(6))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(4) }
                    setOnClickListener { prefs.themeIndex = idx; applyThemeAndAccent(); buildOptionsScreen() }
                })
            }
            card.addView(themeRow)

            // 2 rows × 6 circular color swatches
            for (r in 0..1) {
                val swatchRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(4)) }
                for (c in 0..5) {
                    val col = AccentPalette.colors[r * 6 + c]
                    val sel = col == prefs.accentColor
                    swatchRow.addView(TextView(this).apply {
                        text = if (sel) "✓" else ""; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
                        background = roundedBg(col, 18f, if (sel) th.text else 0, if (sel) 2.5f else 0f)
                        layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(6); marginEnd = dp(6) }
                        setOnClickListener { prefs.accentColor = col; applyThemeAndAccent(); buildOptionsScreen() }
                    })
                }
                card.addView(swatchRow)
            }
        }

        // Card 2: Styles & Color Tuning
        addCard("Стили и цветокоррекция", "Leica · Kodak · Fuji · Натур. · Ч/Б", IspMode.entries[prefs.styleIndex].label) { card ->
            val stRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(0, dp(10), 0, dp(6)) }
            for ((idx, m) in IspMode.entries.withIndex()) {
                val sel = idx == prefs.styleIndex
                stRow.addView(TextView(this).apply {
                    text = m.label; textSize = 10f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (sel) Color.WHITE else th.text)
                    background = roundedBg(if (sel) ac else acSoft, 12f)
                    setPadding(dp(4), dp(6), dp(4), dp(6))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(3) }
                    setOnClickListener { prefs.styleIndex = idx; updateUiLabels(); buildOptionsScreen() }
                })
            }
            card.addView(stRow)
            addSlider(card, "Тепло", prefs.warmth) { prefs.warmth = it }
            addSlider(card, "Контраст", prefs.contrast) { prefs.contrast = it }
            addSlider(card, "Насыщенн.", prefs.saturation) { prefs.saturation = it }
            addSlider(card, "Виньетка", prefs.vignetteLevel) { prefs.vignetteLevel = it }
            addSlider(card, "Зерно", prefs.grainLevel) { prefs.grainLevel = it }
        }

        // Card 3: Computational Processing & Telephoto Quality
        addCard("Обработка и HDR+", "Антидымка для 10×, шумодав и порог резкости", "HDR+") { card ->
            addCheck(card, "Адаптивный HDR+ (стек кадров)", prefs.adaptiveHdr) { prefs.adaptiveHdr = it }
            addCheck(card, "Антидымка (убирает вуаль на 3×/10×)", prefs.dehazeOn) { prefs.dehazeOn = it }
            addCheck(card, "Умный шумодав (по теням)", prefs.smartDenoise) { prefs.smartDenoise = it }
            addCheck(card, "Плёночный Halation / Bloom", prefs.halationOn) { prefs.halationOn = it }
            addSlider(card, "Кадры HDR+", prefs.burstFrames * 16) { prefs.burstFrames = (it / 16).coerceIn(1, 6) }
            addSlider(card, "Антидымка", prefs.dehazeLevel) { prefs.dehazeLevel = it }
            addSlider(card, "Шумодав", prefs.denoiseLevel) { prefs.denoiseLevel = it }
            addSlider(card, "Резкость", prefs.sharpenLevel) { prefs.sharpenLevel = it }
        }

        // Card 4: RAW DNG & Watermark
        addCard("RAW DNG и Водяной знак", "12-bit DNG + подпись Galaxy S21 Ultra", "RAW") { card ->
            addCheck(card, "Сохранять RAW + JPEG", prefs.saveRawToo) { prefs.saveRawToo = it }
            addCheck(card, "Только чистый RAW DNG (все модули)", prefs.rawOnlyMode) { prefs.rawOnlyMode = it }
            val sp = Spinner(this).apply {
                adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, WatermarkStyle.entries.map { it.label })
                setSelection(prefs.watermarkIndex)
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { prefs.watermarkIndex = pos }
                    override fun onNothingSelected(p: AdapterView<*>?) {}
                }
            }
            val etSig = EditText(this).apply {
                hint = "Подпись (Shot on AvX)"; setText(prefs.watermarkSignature); setTextColor(th.text)
                setOnFocusChangeListener { _, _ -> prefs.watermarkSignature = text.toString().ifBlank { "Shot on AvX" } }
            }
            card.addView(sp); card.addView(etSig)
        }

        // Card 5: Viewfinder helpers
        addCard("Видоискатель и PRO", "Сетка, гистограмма и стабилизация", "PRO") { card ->
            addCheck(card, "Сетка третей (3×3)", prefs.showGrid) { prefs.showGrid = it; applyThemeAndAccent() }
            addCheck(card, "Живая гистограмма", prefs.showHistogram) { prefs.showHistogram = it; applyThemeAndAccent() }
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
            appendLine("C++ NDK engine: ${if (NativeIsp.loaded) "ACTIVE (arm64-v8a)" else "fallback"}")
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

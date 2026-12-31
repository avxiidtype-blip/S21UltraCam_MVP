package com.avx.s21ultracam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
    private lateinit var catalog: CameraLensCatalog
    private lateinit var camera: Camera2Controller
    private lateinit var gyro: GyroHelper

    private var activeSlot: LensSlot = LensSlot.MAIN
    private var lastPhotoUri: Uri? = null
    private var permissionRequested: Boolean = false
    private var lastHistUpdateMs = 0L
    private var darkTheme = false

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

        catalog = CameraLensCatalog(this)
        camera = Camera2Controller(
            context = this,
            textureView = binding.textureView,
            onProgress = { pct, lbl -> runOnUiThread { binding.hdrOverlay.update(pct, lbl) } },
            onProgressDone = { runOnUiThread { binding.hdrOverlay.hide() } },
            onStatus = { status -> runOnUiThread { binding.tvHint.text = status } },
            onPhotoSaved = { uri, status ->
                runOnUiThread {
                    lastPhotoUri = uri
                    binding.ivThumb.setImageURI(uri)
                    binding.tvHint.text = "$status · ${camera.ispMode.label}"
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
                if (now - lastHistUpdateMs > 300) {
                    lastHistUpdateMs = now
                    val thumb = binding.textureView.getBitmap(96, 72)
                    if (thumb != null) {
                        binding.histogramView.updateFromBitmap(thumb)
                        thumb.recycle()
                    }
                }
            }
        }
        if (binding.textureView.isAvailable) openSlot(activeSlot)
    }

    private fun setupControls() {
        binding.btnLensUw.setOnClickListener { openSlot(LensSlot.UW) }
        binding.btnLensMain.setOnClickListener { openSlot(LensSlot.MAIN) }
        binding.btnLens3x.setOnClickListener { openSlot(LensSlot.TELE_3X) }
        binding.btnLens10x.setOnClickListener { openSlot(LensSlot.TELE_10X) }

        binding.cardOptics.setOnClickListener {
            val order = listOf(LensSlot.UW, LensSlot.MAIN, LensSlot.TELE_3X, LensSlot.TELE_10X)
            val avail = order.filter { catalog.slotMap.containsKey(it) }
            if (avail.isEmpty()) return@setOnClickListener
            val next = avail[(avail.indexOf(activeSlot) + 1) % avail.size]
            openSlot(next)
        }

        binding.btnStylePrev.setOnClickListener { cycleStyle(-1) }
        binding.btnStyleNext.setOnClickListener { cycleStyle(+1) }
        binding.cardProfile.setOnClickListener { cycleStyle(+1) }

        binding.btnHdr.setOnClickListener {
            camera.adaptiveHdr = !camera.adaptiveHdr
            binding.tvHint.text = if (camera.adaptiveHdr) "HDR+ ВКЛ · пачка 4 кадра" else "HDR+ ВЫКЛ · 1 кадр"
            updateUiLabels()
        }

        binding.btnDehaze.setOnClickListener {
            camera.dehaze = !camera.dehaze
            binding.tvHint.text = if (camera.dehaze) "Антидымка ВКЛ (чище зум)" else "Антидымка ВЫКЛ"
            updateUiLabels()
        }

        binding.navPhoto.setOnClickListener {
            camera.nightMode = false
            camera.rawOnlyMode = false
            updateNavHighlight(binding.navPhoto)
            updateUiLabels()
        }
        binding.navNight.setOnClickListener {
            camera.nightMode = true
            camera.rawOnlyMode = false
            updateNavHighlight(binding.navNight)
            binding.tvHint.text = "Ночь: ${if (camera.stabilityLevel == StabilityLevel.STABLE) "6 кадров (штатив/упор)" else "4 кадра (с рук)"}"
            updateUiLabels()
        }
        binding.navOptions.setOnClickListener { showOptionsDialog() }
        binding.navIds.setOnClickListener { showDiagnosticsDialog() }

        binding.btnShutter.setOnClickListener {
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
        binding.seekZoom.progress = 0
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

    private fun cycleStyle(dir: Int) {
        val list = IspMode.entries
        val idx = (list.indexOf(camera.ispMode) + dir + list.size) % list.size
        camera.ispMode = list[idx]
        binding.tvHint.text = "${camera.ispMode.label}: ${camera.ispMode.desc}"
        updateUiLabels()
    }

    private fun updateNavHighlight(active: TextView) {
        val all = listOf(binding.navPhoto, binding.navNight, binding.navOptions, binding.navIds)
        for (v in all) {
            val isAct = v === active
            v.setBackgroundResource(if (isAct) R.drawable.bg_nav_active else 0)
            v.setTextColor(if (isAct) 0xFFE6328D.toInt() else (if (darkTheme) 0xFFB0A8B0.toInt() else 0xFF6B5D65.toInt()))
        }
    }

    private fun updateUiLabels() {
        val lens = catalog.slotMap[activeSlot]
        val prof = ImageProcessor.profileForLens(lens?.id ?: "0")
        binding.tvTopLeft.text = "S21 Ultra × ${prof.focalEqLabel}"
        val modeTag = when {
            camera.rawOnlyMode -> "RAW DNG"
            camera.nightMode -> "НОЧЬ"
            camera.adaptiveHdr -> "HDR+"
            else -> "STD"
        }
        binding.tvTopRight.text = "$modeTag · ${prof.apertureLabel}" + if (camera.saveRawToo || camera.rawOnlyMode) " · RAW" else ""

        val prefix = when {
            camera.rawOnlyMode -> "Чистый RAW"
            camera.nightMode -> "Ночь"
            else -> "Фото"
        }
        binding.tvModeTitle.text = "$prefix · ${camera.ispMode.label}"
        binding.tvCardOptics.text = "${activeSlot.label} · ${prof.focalEqLabel}"
        binding.tvCardProfile.text = camera.ispMode.label

        binding.btnHdr.setTextColor(if (camera.adaptiveHdr) 0xFFE6328D.toInt() else 0xFF887A82.toInt())
        binding.btnDehaze.setTextColor(if (camera.dehaze) 0xFFE6328D.toInt() else 0xFF887A82.toInt())
    }

    private fun openSlot(slot: LensSlot) {
        val lens = catalog.slotMap[slot] ?: return
        activeSlot = slot
        binding.seekZoom.progress = 0
        binding.tvZoom.text = "1.0×"
        updateLensButtons()
        updateUiLabels()
        camera.openLens(lens)
    }

    private fun updateLensButtons() {
        val pairs = listOf(
            LensSlot.UW to binding.btnLensUw,
            LensSlot.MAIN to binding.btnLensMain,
            LensSlot.TELE_3X to binding.btnLens3x,
            LensSlot.TELE_10X to binding.btnLens10x
        )
        for ((slot, view) in pairs) {
            val avail = catalog.slotMap.containsKey(slot)
            val active = slot == activeSlot
            view.isEnabled = avail
            view.setBackgroundResource(if (active) R.drawable.bg_lens_pill_active else 0)
            view.setTextColor(if (!avail) 0x55FFFFFF else Color.WHITE)
        }
    }

    private fun applyThemeColors() {
        val bg = if (darkTheme) 0xFF0D0D10.toInt() else 0xFFF5DCE6.toInt()
        val text = if (darkTheme) Color.WHITE else 0xFF1B161A.toInt()
        val sub = if (darkTheme) 0xFFAFA5AD.toInt() else 0xFF6B5D65.toInt()
        val cardRes = if (darkTheme) R.drawable.bg_harmonia_card_dark else R.drawable.bg_harmonia_card
        val pillRes = if (darkTheme) R.drawable.bg_harmonia_pill_dark else R.drawable.bg_harmonia_pill

        binding.rootLayout.setBackgroundColor(bg)
        binding.topInfoPill.setBackgroundResource(pillRes)
        binding.centerShutterPill.setBackgroundResource(pillRes)
        binding.bottomNav.setBackgroundResource(pillRes)
        binding.cardOptics.setBackgroundResource(cardRes)
        binding.cardProfile.setBackgroundResource(cardRes)
        binding.cardStab.setBackgroundResource(cardRes)

        binding.tvTopLeft.setTextColor(text)
        binding.tvModeTitle.setTextColor(text)
        binding.tvHint.setTextColor(sub)
        binding.tvCardOptics.setTextColor(text)
        binding.tvCardProfile.setTextColor(text)
        binding.btnStylePrev.setTextColor(text)
        binding.btnStyleNext.setTextColor(text)
        updateNavHighlight(if (camera.nightMode) binding.navNight else binding.navPhoto)
    }

    private fun showOptionsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 12)
        }

        val cbNr = CheckBox(this).apply { text = "Умный шумодав (по яркости)"; isChecked = camera.smartDenoise }
        val cbRawSave = CheckBox(this).apply { text = "Сохранять RAW + JPEG"; isChecked = camera.saveRawToo }
        val cbRawOnly = CheckBox(this).apply { text = "Режим только RAW DNG (все модули)"; isChecked = camera.rawOnlyMode }
        val cbDark = CheckBox(this).apply { text = "Тёмная тема (для ночи)"; isChecked = darkTheme }

        val wmLabel = TextView(this).apply { text = "\nСтиль водяного знака:"; textSize = 13f }
        val wmSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                WatermarkStyle.entries.map { it.label }
            )
            setSelection(WatermarkStyle.entries.indexOf(camera.watermarkStyle))
        }
        val etSig = EditText(this).apply {
            hint = "Подпись (по умолч. Shot on AvX)"
            setText(camera.watermarkSignature)
        }

        container.addView(cbNr)
        container.addView(cbRawSave)
        container.addView(cbRawOnly)
        container.addView(cbDark)
        container.addView(wmLabel)
        container.addView(wmSpinner)
        container.addView(etSig)

        AlertDialog.Builder(this)
            .setTitle("Опции UltraCam S21")
            .setView(container)
            .setPositiveButton("Сохранить") { _, _ ->
                camera.smartDenoise = cbNr.isChecked
                camera.saveRawToo = cbRawSave.isChecked
                camera.rawOnlyMode = cbRawOnly.isChecked
                darkTheme = cbDark.isChecked
                camera.watermarkStyle = WatermarkStyle.entries[wmSpinner.selectedItemPosition]
                camera.watermarkSignature = etSig.text.toString().ifBlank { "Shot on AvX" }
                applyThemeColors()
                updateUiLabels()
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }

    private fun showFocusRing(x: Float, y: Float) {
        val ring = binding.focusRing
        ring.x = x - ring.width / 2f
        ring.y = y - ring.height / 2f
        ring.alpha = 1f
        ring.scaleX = 1.25f
        ring.scaleY = 1.25f
        ring.visibility = View.VISIBLE
        ring.animate().scaleX(1f).scaleY(1f).setDuration(180).withEndAction {
            ring.animate().alpha(0f).setStartDelay(550).setDuration(250).withEndAction { ring.visibility = View.GONE }
        }.start()
    }

    private fun showDiagnosticsDialog() {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 28, 48, 12)
        }
        val infoText = buildString {
            appendLine("Package: $packageName")
            appendLine("OIS active on lens: ${camera.hasOis()}")
            appendLine("Mapped lenses:")
            for (slot in LensSlot.entries) {
                val lens = catalog.slotMap[slot]
                appendLine("  ${slot.label}: ${lens?.let { "ID ${it.id} (${it.eq35Mm.toInt()}mm)" } ?: "NOT FOUND"}")
            }
            appendLine()
            appendLine("All Camera2 IDs:")
            for (l in catalog.allLenses) {
                val side = if (l.isFront) "FRONT" else "REAR"
                val raw = if (l.supportsRaw) "RAW" else "no-RAW"
                val hid = if (l.isHiddenId) " [hidden]" else ""
                appendLine("• ID ${l.id}$hid [$side] ${String.format("%.1f", l.focalMm)}mm (~${l.eq35Mm.toInt()}mm) $raw ${l.hardwareLevel}")
            }
        }
        container.addView(TextView(this).apply { text = infoText; textSize = 11f })
        val et3x = EditText(this).apply { hint = "Manual 3x ID"; setText(catalog.getOverride(LensSlot.TELE_3X) ?: "") }
        val et10x = EditText(this).apply { hint = "Manual 10x ID"; setText(catalog.getOverride(LensSlot.TELE_10X) ?: "") }
        container.addView(et3x)
        container.addView(et10x)
        scroll.addView(container)

        AlertDialog.Builder(this)
            .setTitle("S21 Ultra Camera2 IDs")
            .setView(scroll)
            .setPositiveButton("Применить") { _, _ ->
                catalog.setOverride(LensSlot.TELE_3X, et3x.text.toString())
                catalog.setOverride(LensSlot.TELE_10X, et10x.text.toString())
                catalog.discover()
                updateLensButtons()
                openSlot(activeSlot)
            }
            .setNegativeButton("Закрыть", null)
            .show()
    }
}

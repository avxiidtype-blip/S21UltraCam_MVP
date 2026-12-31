package com.avx.s21ultracam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.avx.s21ultracam.databinding.ActivityMainBinding
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var catalog: CameraLensCatalog
    private lateinit var camera: Camera2Controller
    private lateinit var gyro: GyroHelper

    private var activeSlot: LensSlot = LensSlot.MAIN
    private var rawEnabled: Boolean = false
    private var lastPhotoUri: Uri? = null
    private var permissionRequested: Boolean = false
    private var lastHistUpdateMs = 0L

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            initCamera()
        } else {
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show()
        }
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
            onStatus = { status -> runOnUiThread { binding.tvStatus.text = status } },
            onPhotoSaved = { uri, status ->
                runOnUiThread {
                    lastPhotoUri = uri
                    binding.ivThumb.setImageURI(uri)
                    binding.tvStatus.text = status
                }
            }
        )
        gyro = GyroHelper(this) { level, _ ->
            camera.isShaking = (level == StabilityLevel.SHAKE)
            binding.tvGyroBadge.text = level.label
            binding.tvGyroBadge.setTextColor(level.colorHex)
        }

        setupButtons()
        binding.textureView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val x = event.x / v.width.coerceAtLeast(1)
                val y = event.y / v.height.coerceAtLeast(1)
                showFocusRing(event.x, event.y)
                camera.triggerFocus(x, y)
            }
            true
        }
    }

    override fun onResume() {
        super.onResume()
        gyro.start()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) {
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
            binding.tvStatus.text = "DISC ERR"
            Toast.makeText(this, "Discover error: ${e.message}", Toast.LENGTH_LONG).show()
            return
        }

        val listener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                openSlot(activeSlot)
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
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
        binding.textureView.surfaceTextureListener = listener
        if (binding.textureView.isAvailable) {
            openSlot(activeSlot)
        }
    }

    private fun setupButtons() {
        binding.btnLensUw.setOnClickListener { openSlot(LensSlot.UW) }
        binding.btnLensMain.setOnClickListener { openSlot(LensSlot.MAIN) }
        binding.btnLens3x.setOnClickListener { openSlot(LensSlot.TELE_3X) }
        binding.btnLens10x.setOnClickListener { openSlot(LensSlot.TELE_10X) }

        binding.btnHdr.setOnClickListener {
            camera.adaptiveHdr = !camera.adaptiveHdr
            styleToggle(binding.btnHdr, camera.adaptiveHdr)
        }
        binding.btnSr.setOnClickListener {
            camera.superRes2x = !camera.superRes2x
            styleToggle(binding.btnSr, camera.superRes2x)
        }
        binding.btnNr.setOnClickListener {
            camera.smartDenoise = !camera.smartDenoise
            styleToggle(binding.btnNr, camera.smartDenoise)
        }
        binding.btnWm.setOnClickListener {
            camera.watermark = !camera.watermark
            styleToggle(binding.btnWm, camera.watermark)
        }

        binding.btnIsp.setOnClickListener {
            val modes = IspMode.entries
            val next = modes[(modes.indexOf(camera.ispMode) + 1) % modes.size]
            camera.ispMode = next
            binding.btnIsp.text = next.label
            styleToggle(binding.btnIsp, next != IspMode.STD)
        }

        binding.btnRaw.setOnClickListener {
            rawEnabled = !rawEnabled
            styleToggle(binding.btnRaw, rawEnabled)
            openSlot(activeSlot)
        }

        binding.btnPro.setOnClickListener {
            val show = binding.proPanel.visibility != View.VISIBLE
            binding.proPanel.visibility = if (show) View.VISIBLE else View.GONE
            styleToggle(binding.btnPro, show)
        }

        binding.btnIds.setOnClickListener { showDiagnosticsDialog() }

        binding.btnShutter.setOnClickListener {
            val rot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation ?: 0
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.rotation
            }
            camera.takePhoto(rot * 90)
        }

        binding.ivThumb.setOnClickListener {
            val uri = lastPhotoUri ?: return@setOnClickListener
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "image/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { startActivity(intent) }
        }

        // Digital Zoom slider (1.0x .. 5.0x inside active lens)
        binding.seekZoom.max = 40
        binding.seekZoom.progress = 0
        binding.seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val z = 1.0f + progress * 0.1f
                camera.digitalZoom = z
                binding.tvZoom.text = String.format("%.1f×", z)
                camera.applyPreviewSettings()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // EV slider
        binding.seekEv.max = 24
        binding.seekEv.progress = 12
        binding.seekEv.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val range = camera.getEvRange()
                if (range.upper == range.lower) return
                val ratio = progress / 24f
                val step = (range.lower + ratio * (range.upper - range.lower)).toInt()
                binding.tvEv.text = if (step > 0) "EV +$step" else "EV $step"
                camera.setEvSteps(step)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Pro ISO slider (0 = AUTO)
        binding.seekIso.max = 100
        binding.seekIso.progress = 0
        binding.seekIso.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (progress == 0) {
                    camera.manualIso = null
                    binding.tvIso.text = "ISO AUTO"
                } else {
                    val r = camera.getIsoRange()
                    val iso = r.lower + ((r.upper - r.lower) * (progress / 100f)).toInt()
                    camera.manualIso = iso
                    binding.tvIso.text = "ISO $iso"
                }
                camera.applyPreviewSettings()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Pro Shutter slider (0 = AUTO, log-like curve)
        val shutterTableNs = longArrayOf(
            0L,
            250_000L, 500_000L, 1_000_000L, 2_000_000L, 4_000_000L,
            8_000_000L, 16_000_000L, 33_000_000L, 66_000_000L, 125_000_000L,
            250_000_000L, 500_000_000L, 1_000_000_000L
        )
        binding.seekShutter.max = shutterTableNs.lastIndex
        binding.seekShutter.progress = 0
        binding.seekShutter.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val ns = shutterTableNs[progress]
                if (ns == 0L) {
                    camera.manualShutterNs = null
                    binding.tvShutter.text = "S AUTO"
                } else {
                    camera.manualShutterNs = ns
                    val sec = ns / 1_000_000_000.0
                    binding.tvShutter.text = if (sec >= 0.5) String.format("%.1fs", sec) else "1/${(1.0 / sec).roundToInt()}"
                }
                camera.applyPreviewSettings()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // Pro Manual Focus slider (0 = AF AUTO)
        binding.seekFocus.max = 100
        binding.seekFocus.progress = 0
        binding.seekFocus.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                if (progress == 0) {
                    camera.manualFocusDist = null
                    binding.tvFocus.text = "AF AUTO"
                } else {
                    val mf = camera.getMinFocusDist() * (progress / 100f)
                    camera.manualFocusDist = mf
                    binding.tvFocus.text = String.format("MF %.1f", mf)
                }
                camera.applyPreviewSettings()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
    }

    private fun styleToggle(view: TextView, active: Boolean) {
        view.setTextColor(
            ContextCompat.getColor(
                this,
                if (active) R.color.accent_gold else R.color.text_secondary
            )
        )
    }

    private fun openSlot(slot: LensSlot) {
        val lens = catalog.slotMap[slot]
        if (lens == null) {
            Toast.makeText(this, "${slot.label} not found — check IDs", Toast.LENGTH_SHORT).show()
            return
        }
        activeSlot = slot
        binding.seekZoom.progress = 0
        binding.tvZoom.text = "1.0×"
        updateLensButtons()
        binding.tvLensBadge.text = "${slot.label} • ${lens.shortBadge()}"
        camera.openLens(lens, rawEnabled)
    }

    private fun updateLensButtons() {
        val pairs = listOf(
            LensSlot.UW to binding.btnLensUw,
            LensSlot.MAIN to binding.btnLensMain,
            LensSlot.TELE_3X to binding.btnLens3x,
            LensSlot.TELE_10X to binding.btnLens10x
        )
        for ((slot, view) in pairs) {
            val available = catalog.slotMap.containsKey(slot)
            val active = slot == activeSlot
            view.isEnabled = available
            view.setBackgroundResource(if (active) R.drawable.bg_lens_active else 0)
            view.setTextColor(
                ContextCompat.getColor(
                    this,
                    when {
                        active -> R.color.accent_gold
                        available -> R.color.text_primary
                        else -> R.color.text_disabled
                    }
                )
            )
        }
    }

    private fun showFocusRing(x: Float, y: Float) {
        val ring = binding.focusRing
        ring.x = x - ring.width / 2f
        ring.y = y - ring.height / 2f
        ring.alpha = 1f
        ring.scaleX = 1.25f
        ring.scaleY = 1.25f
        ring.visibility = View.VISIBLE
        ring.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(180)
            .withEndAction {
                ring.animate().alpha(0f).setStartDelay(550).setDuration(250).withEndAction {
                    ring.visibility = View.GONE
                }
            }
            .start()
    }

    private fun showDiagnosticsDialog() {
        val scroll = ScrollView(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }

        val infoText = buildString {
            appendLine("Package: $packageName")
            appendLine("Mapped lenses:")
            for (slot in LensSlot.entries) {
                val lens = catalog.slotMap[slot]
                appendLine("  ${slot.label}: ${lens?.let { "ID ${it.id} (${it.eq35Mm.toInt()}mm)" } ?: "NOT FOUND"}")
            }
            if (catalog.probeLog.isNotEmpty()) {
                appendLine()
                appendLine("Hidden ID Probe:")
                catalog.probeLog.forEach { appendLine("  $it") }
            }
            appendLine()
            appendLine("All Camera2 IDs:")
            for (l in catalog.allLenses) {
                val side = if (l.isFront) "FRONT" else "REAR"
                val raw = if (l.supportsRaw) "RAW" else "no-RAW"
                val hid = if (l.isHiddenId) " [hidden]" else ""
                appendLine("• ID ${l.id}$hid [$side] ${String.format("%.1f", l.focalMm)}mm (~${l.eq35Mm.toInt()}mm) ${l.sensorSizeLabel} $raw ${l.hardwareLevel}")
            }
        }

        container.addView(TextView(this).apply {
            text = infoText
            textSize = 11f
        })

        val et3x = EditText(this).apply {
            hint = "Manual 3x Camera ID (blank = auto)"
            setText(catalog.getOverride(LensSlot.TELE_3X) ?: "")
        }
        val et10x = EditText(this).apply {
            hint = "Manual 10x Camera ID (blank = auto)"
            setText(catalog.getOverride(LensSlot.TELE_10X) ?: "")
        }
        container.addView(et3x)
        container.addView(et10x)
        scroll.addView(container)

        AlertDialog.Builder(this)
            .setTitle("S21 Ultra Camera2 IDs")
            .setView(scroll)
            .setPositiveButton("Apply") { _, _ ->
                catalog.setOverride(LensSlot.TELE_3X, et3x.text.toString())
                catalog.setOverride(LensSlot.TELE_10X, et10x.text.toString())
                catalog.discover()
                updateLensButtons()
                openSlot(activeSlot)
            }
            .setNegativeButton("Close", null)
            .show()
    }
}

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

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var catalog: CameraLensCatalog
    private lateinit var camera: Camera2Controller

    private var activeSlot: LensSlot = LensSlot.MAIN
    private var rawEnabled: Boolean = false
    private var ispMode: IspMode = IspMode.NAT
    private var lastPhotoUri: Uri? = null
    private var permissionRequested: Boolean = false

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

        if (binding.textureView.isAvailable) {
            openSlot(activeSlot)
        } else {
            binding.textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                    openSlot(activeSlot)
                }

                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
            }
        }
    }

    private fun setupButtons() {
        binding.btnLensUw.setOnClickListener { openSlot(LensSlot.UW) }
        binding.btnLensMain.setOnClickListener { openSlot(LensSlot.MAIN) }
        binding.btnLens3x.setOnClickListener { openSlot(LensSlot.TELE_3X) }
        binding.btnLens10x.setOnClickListener { openSlot(LensSlot.TELE_10X) }

        binding.btnRaw.setOnClickListener {
            rawEnabled = !rawEnabled
            binding.btnRaw.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (rawEnabled) R.color.accent_gold else R.color.text_secondary
                )
            )
            openSlot(activeSlot)
        }

        binding.btnIsp.setOnClickListener {
            ispMode = if (ispMode == IspMode.NAT) IspMode.STD else IspMode.NAT
            camera.setIspMode(ispMode)
            binding.btnIsp.text = ispMode.label
            binding.btnIsp.setTextColor(
                ContextCompat.getColor(
                    this,
                    if (ispMode == IspMode.NAT) R.color.accent_gold else R.color.text_secondary
                )
            )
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
    }

    private fun openSlot(slot: LensSlot) {
        val lens = catalog.slotMap[slot]
        if (lens == null) {
            Toast.makeText(this, "${slot.label} not found — check IDs", Toast.LENGTH_SHORT).show()
            return
        }
        activeSlot = slot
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
            appendLine()
            appendLine("All Camera2 IDs:")
            for (l in catalog.allLenses) {
                val side = if (l.isFront) "FRONT" else "REAR"
                val raw = if (l.supportsRaw) "RAW" else "no-RAW"
                val phys = if (l.isPhysicalOnly) " [phys]" else ""
                appendLine("• ID ${l.id}$phys [$side] ${String.format("%.1f", l.focalMm)}mm (~${l.eq35Mm.toInt()}mm) ${l.sensorSizeLabel} $raw ${l.hardwareLevel}")
            }
        }

        container.addView(TextView(this).apply {
            text = infoText
            textSize = 12f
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
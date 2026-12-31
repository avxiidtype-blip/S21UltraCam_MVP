package com.avx.s21ultracam

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class CrashActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val trace = intent.getStringExtra(EXTRA_TRACE) ?: "No stack trace"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0E0E10.toInt())
            setPadding(36, 72, 36, 48)
        }

        val title = TextView(this).apply {
            text = "UltraCam S21 — Crash Log"
            textSize = 18f
            setTextColor(0xFFF5C542.toInt())
            setPadding(0, 0, 0, 16)
        }

        val btnCopy = Button(this).apply {
            text = "Скопировать ошибку"
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("UltraCam Crash", trace))
                Toast.makeText(this@CrashActivity, "Скопировано!", Toast.LENGTH_SHORT).show()
            }
        }

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setPadding(0, 20, 0, 0)
        }

        val body = TextView(this).apply {
            text = trace
            textSize = 11f
            setTextColor(0xFFEDEDED.toInt())
            setTextIsSelectable(true)
        }

        scroll.addView(body)
        root.addView(title)
        root.addView(btnCopy)
        root.addView(scroll)
        setContentView(root)
    }

    companion object {
        private const val EXTRA_TRACE = "extra_trace"

        fun install(context: Context) {
            val appCtx = context.applicationContext
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                try {
                    val stack = "${thread.name}\n${throwable.stackTraceToString()}"
                    val intent = Intent(appCtx, CrashActivity::class.java).apply {
                        putExtra(EXTRA_TRACE, stack)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    }
                    appCtx.startActivity(intent)
                    android.os.Process.killProcess(android.os.Process.myPid())
                    kotlin.system.exitProcess(1)
                } catch (_: Exception) {
                    prev?.uncaughtException(thread, throwable)
                }
            }
        }
    }
}

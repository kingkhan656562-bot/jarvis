package com.jarvis.phone

import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Diagnostic build only: shows on every screen what the voice session is doing, so a
 * failure on the user's phone can be located from a screenshot. Remove once it is found.
 * Needs the accessibility service for the overlay; without it, events show as toasts.
 */
object DebugPanel {
    private val main = Handler(Looper.getMainLooper())
    private val lines = ArrayDeque<String>()
    private var status = "Mic: abhi tak kuch nahi aaya"
    private var view: TextView? = null
    private var owner: JarvisAccessibilityService? = null

    fun log(text: String) = main.post {
        lines.addLast("${SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())}  ${text.take(90)}")
        while (lines.size > 8) lines.removeFirst()
        if (!render()) {
            owner?.applicationContext?.let { android.widget.Toast.makeText(it, text, android.widget.Toast.LENGTH_SHORT).show() }
        }
    }

    fun status(text: String) = main.post {
        status = text
        render()
    }

    private fun render(): Boolean {
        val svc = JarvisAccessibilityService.instance ?: return false
        try {
            if (view == null || owner !== svc) {
                val v = TextView(svc).apply {
                    setTextColor(Color.GREEN)
                    setBackgroundColor(0xCC000000.toInt())
                    textSize = 11f
                    setPadding(16, 8, 16, 8)
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP
                    y = 90
                }
                svc.getSystemService(WindowManager::class.java).addView(v, params)
                view = v
                owner = svc
            }
            view?.text = (listOf("JAANCH  |  $status") + lines).joinToString("\n")
            return true
        } catch (e: Exception) {
            android.util.Log.w("DebugPanel", "overlay failed: ${e.message}")
            return false
        }
    }
}

package com.aly.trueqibla

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Sahl Core (light) — the shared pieces every Sahl app has:
 * crash report screen, the Sahl chime, and Sahl Union (signature permission in the manifest).
 */
object SahlCore {
    const val UNION = "com.sahl.permission.UNION"

    /** Saves any crash and opens a simple report screen (works even when the main screen crashes). */
    fun catchCrashes(c: Context) {
        val app = c.applicationContext
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        if (prev is Handler) return
        Thread.setDefaultUncaughtExceptionHandler(Handler(app, prev))
    }

    private class Handler(val app: Context, val prev: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                val v = try { app.packageManager.getPackageInfo(app.packageName, 0).versionName } catch (x: Exception) { "?" }
                val log = "${app.packageName} v$v\n" + android.util.Log.getStackTraceString(e).take(6000)
                app.startActivity(Intent(app, SahlCrashActivity::class.java).putExtra("log", log)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                android.os.Process.killProcess(android.os.Process.myPid())
                System.exit(10)
            } catch (x: Exception) { prev?.uncaughtException(t, e) }
        }
    }

    /** The Sahl chime — the shared notification sound of every Sahl app (res/raw/sahl_chime). */
    fun chime(c: Context): Uri = Uri.parse("android.resource://${c.packageName}/raw/sahl_chime")

    fun applySafeInsets(view: android.view.View, includeIme: Boolean = false) {
        val l = view.paddingLeft; val t = view.paddingTop; val r = view.paddingRight; val b = view.paddingBottom
        view.setOnApplyWindowInsetsListener { v, insets ->
            val (il, it, ir, ib) = if (android.os.Build.VERSION.SDK_INT >= 30) {
                val mask = android.view.WindowInsets.Type.systemBars() or
                    android.view.WindowInsets.Type.displayCutout() or
                    (if (includeIme) android.view.WindowInsets.Type.ime() else 0)
                val ins = insets.getInsets(mask)
                intArrayOf(ins.left, ins.top, ins.right, ins.bottom)
            } else {
                @Suppress("DEPRECATION")
                intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            }
            v.setPadding(l + il, t + it, r + ir, b + ib)
            insets
        }
        view.requestApplyInsets()
    }

    fun chimeChannel(c: Context, id: String, name: String, importance: Int = NotificationManager.IMPORTANCE_HIGH) =
        NotificationChannel(id, name, importance).apply {
            setSound(chime(c), AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
        }
}

/** Plain crash-report screen styled with Sahl tokens (minimal dependencies so it cannot crash itself). */
class SahlCrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ar = try { SahlUi.isArabic(this) } catch (_: Exception) {
            resources.configuration.locales[0].language == "ar"
        }
        val p = try { SahlUi.palette(this) } catch (_: Exception) { SahlUi.Palette(true) }
        fun t(en: String, arabic: String) = if (ar) arabic else en
        val dp = { v: Int -> SahlUi.dp(this, v) }
        val log = intent.getStringExtra("log") ?: t("No report", "لا يوجد تقرير")

        window.decorView.setBackgroundColor(p.bg)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(p.bg)
            setPadding(dp(20), dp(18), dp(20), dp(20))
            layoutDirection = if (ar) android.view.View.LAYOUT_DIRECTION_RTL else android.view.View.LAYOUT_DIRECTION_LTR
        }
        SahlCore.applySafeInsets(box)
        box.addView(SahlUi.label(this, t("Sahl crash report", "تقرير أعطال سهل"), p, 22f, bold = true))
        box.addView(
            SahlUi.pillButton(this, t("Copy report", "نسخ التقرير"), primary = true, p = p) {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("crash", log))
                Toast.makeText(this@SahlCrashActivity, t("Copied", "تم النسخ"), Toast.LENGTH_SHORT).show()
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12); bottomMargin = dp(12) }
        )
        val logView = TextView(this).apply {
            text = log
            textSize = 11.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(p.ink)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            layoutDirection = android.view.View.LAYOUT_DIRECTION_LTR
        }
        val scroll = ScrollView(this).apply {
            background = SahlUi.shape(p.surface, dp(14), dp(1), p.ring)
            addView(logView)
        }
        box.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(box)
    }
}

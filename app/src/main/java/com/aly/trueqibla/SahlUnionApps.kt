package com.aly.trueqibla

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.ComponentName
import android.graphics.Color
import kotlin.math.roundToInt
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Shows all Sahl Union apps inside Settings:
 *  - Installed apps show their real icon and open on tap.
 *  - Uninstalled apps show a Sahl emerald & gold install badge and directly download the latest APK.
 */
object SahlUnionApps {
    private data class UnionApp(
        val pkgs: List<String>,
        val en: String,
        val ar: String,
        val repo: String,
        val order: Int = 1000,
        val component: ComponentName? = null
    )

    private val apps = listOf(
        UnionApp(listOf("com.sahl.phone"), "Phone", "الهاتف", "SahlPhone"),
        UnionApp(listOf("com.sahl.contacts"), "Contacts", "جهات الاتصال", "SahlContacts"),
        UnionApp(listOf("com.sahl.messages"), "Messages", "الرسائل", "SahlMessages"),
        UnionApp(listOf("com.sahl.camera"), "Camera", "الكاميرا", "SahlCamera"),
        UnionApp(listOf("com.sahl.gallery"), "Gallery", "المعرض", "SahlGallery"),
        UnionApp(listOf("com.sahl.files"), "Files", "الملفات", "SahlFiles"),
        UnionApp(listOf("com.sahl.adhan"), "Adhan", "الأذان", "SahlAdhan"),
        UnionApp(listOf("com.sahl.qibla", "com.aly.trueqibla"), "Qibla", "القبلة", "SahlQibla"),
        UnionApp(listOf("com.sahl.tools"), "Tools", "الأدوات", "SahlTools"),
        UnionApp(listOf("com.aly.sahlsync"), "Sync", "المزامنة", "SahlSync"),
        UnionApp(listOf("com.aly.sahlpdf", "com.sahl.pdf"), "PDF", "PDF", "SahlPDF"),
        UnionApp(listOf("com.sahl.home"), "Theme", "المظهر", "SahlHome")
    )

    fun strip(c: Context, textColor: Int): View {
        val pm = c.packageManager
        val d = c.resources.displayMetrics.density
        fun px(v: Number) = (v.toFloat() * d).roundToInt()
        val ar = SahlUi.isArabic(c)

        val row = LinearLayout(c).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(10), 0, px(4))
        }

        val discovered = pm.queryIntentActivities(
            Intent("com.sahl.action.UNION_APP"),
            PackageManager.GET_META_DATA or PackageManager.MATCH_DEFAULT_ONLY
        ).mapNotNull { entry ->
            val activity = entry.activityInfo ?: return@mapNotNull null
            val pkg = activity.packageName
            if (pkg == c.packageName) return@mapNotNull null
            val metadata = activity.metaData
            val raw = metadata?.get("com.sahl.union.short_label")
            val label = when (raw) {
                is Int -> runCatching {
                    val config = android.content.res.Configuration(c.resources.configuration)
                    config.setLocale(java.util.Locale(if (ar) "ar" else "en"))
                    c.createPackageContext(pkg, 0).createConfigurationContext(config).resources.getString(raw)
                }.getOrNull()
                is String -> raw
                else -> null
            }?.takeIf { it.isNotBlank() } ?: entry.loadLabel(pm).toString()
            val legacy = apps.firstOrNull { pkg in it.pkgs }
            UnionApp(legacy?.pkgs ?: listOf(pkg), label, label, legacy?.repo ?: "",
                metadata?.getInt("com.sahl.union.order", 1000) ?: 1000,
                ComponentName(pkg, activity.name))
        }.distinctBy { it.pkgs.first() }
        val known = discovered.flatMap { it.pkgs }.toSet()
        val legacy = apps.mapIndexed { index, app -> app.copy(order = (index + 1) * 10) }
            .filter { c.packageName !in it.pkgs && it.pkgs.none { pkg -> pkg in known } }
        for (app in (discovered + legacy).sortedWith(compareBy<UnionApp> { it.order }.thenBy { it.en })) {
            var installedPkg: String? = null
            var info: android.content.pm.ApplicationInfo? = null
            for (p in (app.component?.let { listOf(it.packageName) } ?: app.pkgs)) {
                val ai = try { pm.getApplicationInfo(p, 0) } catch (_: Exception) { null }
                if (ai != null) {
                    installedPkg = p
                    info = ai
                    break
                }
            }

            val item = LinearLayout(c).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(px(6), px(4), px(10), px(4))
                alpha = 1f
                setOnClickListener {
                    if (installedPkg != null) {
                        try {
                            val launch = app.component?.let { Intent("com.sahl.action.UNION_APP").setComponent(it) }
                                ?: pm.getLaunchIntentForPackage(installedPkg)
                            launch?.let { c.startActivity(it) }
                        } catch (_: Exception) { }
                    } else if (app.repo.isNotEmpty()) {
                        openLatestApk(c, app, ar)
                    }
                }
            }

            val label = if (ar) app.ar else app.en
            val tile = FrameLayout(c).apply {
                background = GradientDrawable().apply {
                    setColor(0xFF0E4D3B.toInt())
                    cornerRadius = px(12).toFloat()
                    setStroke(px(1.5).coerceAtLeast(1), 0xFFD4A359.toInt())
                }
                addView(ImageView(c).apply {
                    if (info != null) {
                        setImageDrawable(pm.getApplicationIcon(info))
                    } else {
                        setImageResource(R.drawable.ic_download)
                        setColorFilter(0xFFD4A359.toInt())
                    }
                    contentDescription = if (info != null) label else c.getString(R.string.union_download, label)
                }, FrameLayout.LayoutParams(px(40), px(40), Gravity.CENTER))
            }
            item.addView(tile, LinearLayout.LayoutParams(px(56), px(56)))
            item.addView(TextView(c).apply {
                text = label
                textSize = 11f
                setTextColor(if (info != null) textColor else Color.argb(190, Color.red(textColor), Color.green(textColor), Color.blue(textColor)))
                maxLines = 1
                gravity = Gravity.CENTER
                setPadding(0, px(4), 0, 0)
            })
            row.addView(item)
        }

        return HorizontalScrollView(c).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
    }

    private fun openLatestApk(c: Context, app: UnionApp, ar: Boolean) {
        val appCtx = c.applicationContext
        Toast.makeText(
            appCtx,
            c.getString(R.string.union_downloading, if (ar) app.ar else app.en),
            Toast.LENGTH_SHORT
        ).show()

        Thread {
            val fallback = "https://github.com/AliSherif1309/${app.repo}/releases/latest"
            val target = try {
                val con = (URL("https://api.github.com/repos/AliSherif1309/${app.repo}/releases/latest").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "SahlUnion")
                    setRequestProperty("Accept", "application/vnd.github+json")
                }
                try {
                    if (con.responseCode in 200..299) {
                        val body = con.inputStream.bufferedReader().use { it.readText() }
                        val assets = JSONObject(body).optJSONArray("assets")
                        var apkUrl: String? = null
                        if (assets != null) {
                            for (i in 0 until assets.length()) {
                                val a = assets.getJSONObject(i)
                                val name = a.optString("name", "")
                                if (name.endsWith(".apk", ignoreCase = true)) {
                                    apkUrl = a.optString("browser_download_url", "").takeIf { it.isNotEmpty() }
                                    break
                                }
                            }
                        }
                        apkUrl ?: fallback
                    } else fallback
                } finally {
                    con.disconnect()
                }
            } catch (_: Exception) {
                fallback
            }

            Handler(Looper.getMainLooper()).post {
                try {
                    appCtx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: Exception) { }
            }
        }.start()
    }
}

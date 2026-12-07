package com.aly.trueqibla

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/**
 * Pure (JVM-testable) JSON backup of the "qibla" SharedPreferences.
 *
 * Exact preference types are preserved (Boolean, Int, Long, Float, String, StringSet). Volatile keys
 * (update-check timestamps, live GPS timestamps, sky-lock expiry, room-average buffers) are never exported
 * or imported. Import is all-or-nothing: the payload is fully validated before any preference is touched.
 */
object QiblaBackup {
    const val APP_ID = "com.sahl.qibla"
    const val SCHEMA_VERSION = 1
    const val DEFAULT_FILE_NAME = "sahl-qibla-backup.json"
    const val MAX_BYTES = 1_000_000

    /** Keys that describe transient state and must never travel in a backup. */
    val EXCLUDED_KEYS: Set<String> = setOf(
        "verified_at", "lastUpdateCheck", "notifiedCode",
        "sky_lock_until", "sky_lock_expiry", "sky_anchor_at", "room_bias"
    )
    val EXCLUDED_PREFIXES: List<String> = listOf("room_avg_", "roomavg_", "sky_lock", "live_gps_", "tmp_", "cache_")

    fun isExcluded(key: String): Boolean = key in EXCLUDED_KEYS || EXCLUDED_PREFIXES.any { key.startsWith(it) }

    enum class Reason { MALFORMED, WRONG_APP, UNSUPPORTED_VERSION, EMPTY, WRITE_FAILED }

    sealed class Result {
        /** [entries] holds typed values (Boolean/Int/Long/Float/String/Set<String>). */
        data class Ok(val entries: Map<String, Any>) : Result() { val count: Int get() = entries.size }
        data class Error(val reason: Reason) : Result()
    }

    fun export(all: Map<String, *>, exportedAt: Long = System.currentTimeMillis()): String {
        val prefs = JSONObject()
        for (key in all.keys.sorted()) {
            if (isExcluded(key)) continue
            val entry = JSONObject()
            when (val v = all[key]) {
                is Boolean -> entry.put("type", "boolean").put("value", v)
                is Int -> entry.put("type", "int").put("value", v)
                is Long -> entry.put("type", "long").put("value", v)
                is Float -> {
                    if (!v.isFinite()) continue
                    entry.put("type", "float").put("value", v.toDouble())
                }
                is String -> entry.put("type", "string").put("value", v)
                is Set<*> -> {
                    val arr = JSONArray()
                    v.forEach { if (it is String) arr.put(it) }
                    entry.put("type", "stringset").put("value", arr)
                }
                else -> continue
            }
            prefs.put(key, entry)
        }
        return JSONObject()
            .put("appId", APP_ID)
            .put("schemaVersion", SCHEMA_VERSION)
            .put("exportedAt", exportedAt)
            .put("prefs", prefs)
            .toString(2)
    }

    /** Validates [json] without touching any preferences. */
    fun parse(json: String?): Result {
        if (json.isNullOrBlank() || json.length > MAX_BYTES) return Result.Error(Reason.MALFORMED)
        val root = try { JSONObject(json) } catch (_: JSONException) { return Result.Error(Reason.MALFORMED) }
        if (root.opt("appId") != APP_ID) return Result.Error(Reason.WRONG_APP)
        val version = root.opt("schemaVersion")
        if (version !is Number || version.toDouble() != SCHEMA_VERSION.toDouble()) return Result.Error(Reason.UNSUPPORTED_VERSION)
        val prefs = root.optJSONObject("prefs") ?: return Result.Error(Reason.MALFORMED)
        val out = LinkedHashMap<String, Any>()
        val keys = prefs.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key.isBlank()) return Result.Error(Reason.MALFORMED)
            val entry = prefs.optJSONObject(key) ?: return Result.Error(Reason.MALFORMED)
            if (isExcluded(key)) continue
            val raw = entry.opt("value")
            val value: Any = when (entry.opt("type")) {
                "boolean" -> raw as? Boolean ?: return Result.Error(Reason.MALFORMED)
                "int" -> {
                    if (raw !is Number || raw is Double || raw is Float) return Result.Error(Reason.MALFORMED)
                    val l = raw.toLong()
                    if (l < Int.MIN_VALUE || l > Int.MAX_VALUE) return Result.Error(Reason.MALFORMED)
                    l.toInt()
                }
                "long" -> {
                    if (raw !is Number || raw is Double || raw is Float) return Result.Error(Reason.MALFORMED)
                    raw.toLong()
                }
                "float" -> {
                    if (raw !is Number) return Result.Error(Reason.MALFORMED)
                    val f = raw.toFloat()
                    if (!f.isFinite()) return Result.Error(Reason.MALFORMED)
                    f
                }
                "string" -> raw as? String ?: return Result.Error(Reason.MALFORMED)
                "stringset" -> {
                    val arr = raw as? JSONArray ?: return Result.Error(Reason.MALFORMED)
                    val set = LinkedHashSet<String>()
                    for (i in 0 until arr.length()) set.add(arr.opt(i) as? String ?: return Result.Error(Reason.MALFORMED))
                    set
                }
                else -> return Result.Error(Reason.MALFORMED)
            }
            out[key] = value
        }
        if (out.isEmpty()) return Result.Error(Reason.EMPTY)
        return Result.Ok(out)
    }

    /** Parses [json] and, only if it is entirely valid, writes it into [prefs] (existing other keys stay). */
    fun restore(prefs: SharedPreferences, json: String?): Result {
        val parsed = parse(json)
        if (parsed !is Result.Ok) return parsed
        return apply(prefs, parsed.entries)
    }

    @Suppress("UNCHECKED_CAST")
    fun apply(prefs: SharedPreferences, entries: Map<String, Any>): Result {
        val ed = prefs.edit()
        for ((k, v) in entries) {
            if (isExcluded(k)) continue
            when (v) {
                is Boolean -> ed.putBoolean(k, v)
                is Int -> ed.putInt(k, v)
                is Long -> ed.putLong(k, v)
                is Float -> ed.putFloat(k, v)
                is String -> ed.putString(k, v)
                is Set<*> -> ed.putStringSet(k, v as Set<String>)
            }
        }
        return if (ed.commit()) Result.Ok(entries.filterKeys { !isExcluded(it) }) else Result.Error(Reason.WRITE_FAILED)
    }
}

/** Pure Setup / permissions / sensor readiness evaluation (no Android calls, JVM-testable). */
object SetupCheck {
    enum class Id { LOCATION, SENSORS, ACTIVITY, NOTIFICATIONS }
    enum class Status { READY, APPROXIMATE, SETUP, OPTIONAL, LIMITED, MISSING }
    enum class Fix { NONE, REQUEST_LOCATION, OPEN_LOCATION_SETTINGS, REQUEST_ACTIVITY, REQUEST_NOTIFICATIONS, OPEN_APP_SETTINGS, OPEN_NOTIFICATION_SETTINGS }

    data class Input(
        val sdk: Int,
        val fineGranted: Boolean,
        val coarseGranted: Boolean,
        val locationEnabled: Boolean,
        val hasMagnetometer: Boolean,
        val hasGyroRotation: Boolean,   // TYPE_GAME_ROTATION_VECTOR
        val hasRotationVector: Boolean, // TYPE_ROTATION_VECTOR
        val activityGranted: Boolean,
        val activityDeclared: Boolean = true,
        val notificationsGranted: Boolean = true, // runtime permission on 33+, areNotificationsEnabled below
        val notificationsEnabled: Boolean = true,
        val notificationsDeclared: Boolean = true,
        val locationBlocked: Boolean = false,    // user denied permanently: only App Settings can fix it
        val activityBlocked: Boolean = false,
        val notificationsBlocked: Boolean = false
    )

    data class Item(val id: Id, val status: Status, val fix: Fix = Fix.NONE)

    fun evaluate(i: Input): List<Item> {
        val out = ArrayList<Item>(4)

        val anyLoc = i.fineGranted || i.coarseGranted
        out += when {
            !anyLoc -> Item(Id.LOCATION, Status.SETUP, if (i.locationBlocked) Fix.OPEN_APP_SETTINGS else Fix.REQUEST_LOCATION)
            !i.locationEnabled -> Item(Id.LOCATION, Status.SETUP, Fix.OPEN_LOCATION_SETTINGS)
            i.fineGranted -> Item(Id.LOCATION, Status.READY)
            else -> Item(Id.LOCATION, Status.APPROXIMATE, if (i.locationBlocked) Fix.OPEN_APP_SETTINGS else Fix.REQUEST_LOCATION)
        }

        val compassReady = i.hasMagnetometer && (i.hasGyroRotation || i.hasRotationVector)
        out += Item(
            Id.SENSORS,
            when {
                compassReady && i.hasGyroRotation -> Status.READY
                i.hasMagnetometer || i.hasGyroRotation || i.hasRotationVector -> Status.LIMITED
                else -> Status.MISSING
            }
        )

        if (i.sdk < 29 || !i.activityDeclared || i.activityGranted) {
            out += Item(Id.ACTIVITY, Status.READY)
        } else {
            out += Item(Id.ACTIVITY, Status.OPTIONAL, if (i.activityBlocked) Fix.OPEN_APP_SETTINGS else Fix.REQUEST_ACTIVITY)
        }

        if (i.notificationsDeclared) {
            out += if (i.sdk >= 33) {
                if (i.notificationsGranted && i.notificationsEnabled) Item(Id.NOTIFICATIONS, Status.READY)
                else Item(Id.NOTIFICATIONS, Status.OPTIONAL,
                    if (i.notificationsBlocked || i.notificationsGranted) Fix.OPEN_NOTIFICATION_SETTINGS else Fix.REQUEST_NOTIFICATIONS)
            } else {
                if (i.notificationsEnabled) Item(Id.NOTIFICATIONS, Status.READY)
                else Item(Id.NOTIFICATIONS, Status.OPTIONAL, Fix.OPEN_NOTIFICATION_SETTINGS)
            }
        }
        return out
    }
}

/**
 * Settings tools: Export / Import (SAF, no extra permissions) and the Setup & Sensors health check.
 * All file I/O runs off the main thread; the health check refreshes only from [onResume] (no polling).
 */
class QiblaToolsHub(private val activity: Activity, private val onRestored: () -> Unit) {
    companion object {
        const val REQ_EXPORT = 7101
        const val REQ_IMPORT = 7102
        const val REQ_SETUP_LOCATION = 7111
        const val REQ_SETUP_ACTIVITY = 7112
        const val REQ_SETUP_NOTIFICATIONS = 7113
    }

    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val ar get() = SahlUi.isArabic(activity)
    private val p get() = SahlUi.palette(activity)
    private fun t(en: String, arabic: String) = if (ar) arabic else en
    private fun dp(v: Int) = SahlUi.dp(activity, v)
    private val prefs: SharedPreferences get() = activity.getSharedPreferences("qibla", Context.MODE_PRIVATE)
    private val asked = HashSet<String>()
    private var setupDialog: Dialog? = null
    private var setupBody: LinearLayout? = null

    fun close() {
        setupDialog?.dismiss(); setupDialog = null; setupBody = null
        io.shutdownNow()
    }

    private fun runIo(block: () -> Unit) {
        try { io.execute(block) } catch (_: RejectedExecutionException) {}
    }

    private fun ui(block: () -> Unit) {
        activity.runOnUiThread { if (!activity.isFinishing && !activity.isDestroyed) block() }
    }

    private fun toast(msg: String) = Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()

    // ------------------------------------------------------------------ settings rows

    private fun icon(res: Int, tint: Int, sizeDp: Int = 22) = ImageView(activity).apply {
        setImageResource(res)
        setColorFilter(tint)
        layoutParams = LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp))
    }

    private fun toolRow(iconRes: Int, title: String, desc: String, onClick: () -> Unit): View {
        val pal = p
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = SahlUi.ripple(SahlUi.shape(Color.TRANSPARENT, dp(12), dp(1), pal.ring), pal.green, dp(12))
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
        }
        row.addView(icon(iconRes, pal.green))
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(SahlUi.label(activity, title, pal, 15f, bold = true))
        col.addView(SahlUi.label(activity, desc, pal, 13f, color = pal.muted).apply { setPadding(0, dp(2), 0, 0) })
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12); marginEnd = dp(8) })
        row.addView(icon(R.drawable.ic_chevron_right, pal.muted, 20))
        return row
    }

    /** Setup, Export and Import rows for the Settings screen. */
    fun settingsRows(): List<View> = listOf(
        toolRow(R.drawable.ic_sensors, t("Setup & Sensors", "الإعداد والصلاحيات والحساسات"),
            t("Check location, compass, activity and notification readiness.", "تحقق من جاهزية الموقع والبوصلة والنشاط والإشعارات."),
            ::showSetup),
        toolRow(R.drawable.ic_backup, t("Export Settings (JSON)", "تصدير الإعدادات (JSON)"),
            t("Save your preferences to a file you choose.", "احفظ تفضيلاتك في ملف تختاره."), ::exportSettings),
        toolRow(R.drawable.ic_restore, t("Import Settings (JSON)", "استيراد الإعدادات (JSON)"),
            t("Restore preferences from a Sahl Qibla backup.", "استعد التفضيلات من نسخة احتياطية لسهل للقبلة."), ::importSettings)
    )

    // ------------------------------------------------------------------ export / import (SAF)

    @Suppress("DEPRECATION")
    private fun exportSettings() {
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json")
            .putExtra(Intent.EXTRA_TITLE, QiblaBackup.DEFAULT_FILE_NAME)
        try { activity.startActivityForResult(i, REQ_EXPORT) } catch (_: Exception) {
            toast(t("No file picker available", "لا يوجد منتقي ملفات متاح"))
        }
    }

    @Suppress("DEPRECATION")
    private fun importSettings() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream"))
        try { activity.startActivityForResult(i, REQ_IMPORT) } catch (_: Exception) {
            toast(t("No file picker available", "لا يوجد منتقي ملفات متاح"))
        }
    }

    /** Returns true when the request belongs to this hub. */
    fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQ_EXPORT && requestCode != REQ_IMPORT) return false
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) return true
        val app = activity.applicationContext
        if (requestCode == REQ_EXPORT) {
            runIo {
                val ok = try {
                    val json = QiblaBackup.export(app.getSharedPreferences("qibla", Context.MODE_PRIVATE).all)
                    app.contentResolver.openOutputStream(uri, "wt")?.use { it.write(json.toByteArray(Charsets.UTF_8)) } != null
                } catch (_: Exception) { false }
                ui { toast(if (ok) t("Settings exported", "تم تصدير الإعدادات") else t("Export failed", "فشل التصدير")) }
            }
        } else {
            runIo {
                val text = try {
                    app.contentResolver.openInputStream(uri)?.use { s ->
                        val buf = java.io.ByteArrayOutputStream()
                        val chunk = ByteArray(8192)
                        while (true) {
                            val n = s.read(chunk)
                            if (n < 0) break
                            buf.write(chunk, 0, n)
                            if (buf.size() > QiblaBackup.MAX_BYTES) throw java.io.IOException("too large")
                        }
                        buf.toString("UTF-8")
                    }
                } catch (_: Exception) { null }
                val parsed = QiblaBackup.parse(text)
                ui {
                    when (parsed) {
                        is QiblaBackup.Result.Error -> toast(errorText(parsed.reason))
                        is QiblaBackup.Result.Ok -> confirmImport(parsed)
                    }
                }
            }
        }
        return true
    }

    private fun errorText(r: QiblaBackup.Reason) = when (r) {
        QiblaBackup.Reason.WRONG_APP -> t("This file is not a Sahl Qibla backup", "هذا الملف ليس نسخة احتياطية لسهل للقبلة")
        QiblaBackup.Reason.UNSUPPORTED_VERSION -> t("Unsupported backup version", "إصدار النسخة الاحتياطية غير مدعوم")
        QiblaBackup.Reason.EMPTY -> t("The backup contains no settings", "النسخة الاحتياطية لا تحتوي على إعدادات")
        QiblaBackup.Reason.WRITE_FAILED -> t("Could not save settings", "تعذّر حفظ الإعدادات")
        QiblaBackup.Reason.MALFORMED -> t("The file is damaged or not valid JSON", "الملف تالف أو ليس JSON صالحًا")
    }

    private fun confirmImport(ok: QiblaBackup.Result.Ok) {
        SahlUi.sahlDialog(
            activity,
            t("Import settings?", "استيراد الإعدادات؟"),
            t("${ok.count} settings will be restored and will replace the matching current ones.",
                "ستُستعاد ${ok.count} إعدادات وتحلّ محل الإعدادات الحالية المطابقة."),
            actions = listOf(
                SahlUi.Action(t("Cancel", "إلغاء")),
                SahlUi.Action(t("Restore", "استعادة"), primary = true) {
                    runIo {
                        val res = QiblaBackup.apply(prefs, ok.entries)
                        ui {
                            if (res is QiblaBackup.Result.Ok) {
                                toast(t("Restored ${res.count} settings", "تمت استعادة ${res.count} إعدادات"))
                                onRestored()
                            } else toast(errorText(QiblaBackup.Reason.WRITE_FAILED))
                        }
                    }
                }
            )
        )
    }

    // ------------------------------------------------------------------ setup & sensors

    private fun declared(perm: String): Boolean = try {
        val pi = if (Build.VERSION.SDK_INT >= 33)
            activity.packageManager.getPackageInfo(activity.packageName, PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()))
        else @Suppress("DEPRECATION") activity.packageManager.getPackageInfo(activity.packageName, PackageManager.GET_PERMISSIONS)
        pi.requestedPermissions?.contains(perm) == true
    } catch (_: Exception) { false }

    private fun granted(perm: String) = activity.checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED

    private fun blocked(perms: List<String>) =
        perms.any { it in asked } && perms.none { granted(it) } && perms.none { activity.shouldShowRequestPermissionRationale(it) }

    private fun readInput(): SetupCheck.Input {
        val sm = activity.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val lm = activity.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val locOn = try {
            if (Build.VERSION.SDK_INT >= 28) lm.isLocationEnabled
            else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        } catch (_: Exception) { false }
        val actPerm = if (Build.VERSION.SDK_INT >= 29) Manifest.permission.ACTIVITY_RECOGNITION else ""
        val notifPerm = "android.permission.POST_NOTIFICATIONS"
        val nm = activity.getSystemService(NotificationManager::class.java)
        val loc = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        return SetupCheck.Input(
            sdk = Build.VERSION.SDK_INT,
            fineGranted = granted(Manifest.permission.ACCESS_FINE_LOCATION),
            coarseGranted = granted(Manifest.permission.ACCESS_COARSE_LOCATION),
            locationEnabled = locOn,
            hasMagnetometer = sm.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD) != null,
            hasGyroRotation = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) != null,
            hasRotationVector = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) != null,
            activityGranted = actPerm.isEmpty() || granted(actPerm),
            activityDeclared = actPerm.isNotEmpty() && declared(actPerm),
            notificationsGranted = Build.VERSION.SDK_INT < 33 || granted(notifPerm),
            notificationsEnabled = nm?.areNotificationsEnabled() ?: true,
            notificationsDeclared = declared(notifPerm),
            locationBlocked = blocked(loc),
            activityBlocked = actPerm.isNotEmpty() && blocked(listOf(actPerm)),
            notificationsBlocked = blocked(listOf(notifPerm))
        )
    }

    fun showSetup() {
        setupDialog?.dismiss()
        val body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        setupBody = body
        fillSetup(body)
        setupDialog = SahlUi.sahlBottomSheet(
            activity, t("Setup & Sensors", "الإعداد والصلاحيات والحساسات"), body,
            actions = listOf(SahlUi.Action(t("Close", "إغلاق"), primary = true)),
            onDismiss = { setupDialog = null; setupBody = null }
        )
    }

    /** Called from the Activity's onResume: refreshes the sheet if it is open (no background polling). */
    fun onResume() {
        val body = setupBody ?: return
        if (setupDialog?.isShowing == true) fillSetup(body)
    }

    fun onPermissionResult(requestCode: Int) {
        if (requestCode in REQ_SETUP_LOCATION..REQ_SETUP_NOTIFICATIONS) onResume()
    }

    private fun fillSetup(body: LinearLayout) {
        body.removeAllViews()
        val pal = p
        for (item in SetupCheck.evaluate(readInput())) body.addView(setupRow(item, pal),
            LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(8) })
        SahlUi.watch(body)
    }

    private fun setupRow(item: SetupCheck.Item, pal: SahlUi.Palette): View {
        val (iconRes, title) = when (item.id) {
            SetupCheck.Id.LOCATION -> R.drawable.ic_location to t("Location", "الموقع")
            SetupCheck.Id.SENSORS -> R.drawable.ic_compass to t("Compass & Gyro", "البوصلة والجيروسكوب")
            SetupCheck.Id.ACTIVITY -> R.drawable.ic_sensors to t("Physical activity (optional)", "النشاط البدني (اختياري)")
            SetupCheck.Id.NOTIFICATIONS -> R.drawable.ic_mosque to t("Notifications", "الإشعارات")
        }
        val (pillText, tone) = when (item.status) {
            SetupCheck.Status.READY -> t("Ready", "جاهز") to SahlUi.Tone.READY
            SetupCheck.Status.APPROXIMATE -> t("Approximate", "تقريبي") to SahlUi.Tone.WARN
            SetupCheck.Status.SETUP -> t("Setup", "يحتاج إعداد") to SahlUi.Tone.WARN
            SetupCheck.Status.OPTIONAL -> t("Optional", "اختياري") to SahlUi.Tone.NEUTRAL
            SetupCheck.Status.LIMITED -> t("Limited", "محدود") to SahlUi.Tone.WARN
            SetupCheck.Status.MISSING -> t("Missing", "غير متوفر") to SahlUi.Tone.ERROR
        }
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = SahlUi.shape(Color.TRANSPARENT, dp(14), dp(1), pal.ring)
        }
        row.addView(icon(iconRes, pal.green))
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(SahlUi.label(activity, title, pal, 15f, bold = true))
        col.addView(SahlUi.label(activity, detail(item), pal, 13f, color = pal.muted).apply { setPadding(0, dp(2), 0, 0) })
        if (item.fix != SetupCheck.Fix.NONE) {
            col.addView(SahlUi.pillButton(activity, t("Fix", "إصلاح"), true, pal) { fix(item.fix) },
                LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(8) })
        }
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12); marginEnd = dp(8) })
        row.addView(SahlUi.statusPill(activity, pillText, tone, pal))
        return row
    }

    private fun detail(item: SetupCheck.Item): String = when (item.id) {
        SetupCheck.Id.LOCATION -> when (item.status) {
            SetupCheck.Status.READY -> t("Precise location is on.", "الموقع الدقيق مُفعّل.")
            SetupCheck.Status.APPROXIMATE -> t("Only approximate location is allowed; Qibla may be less exact.", "الموقع التقريبي فقط مسموح؛ قد تقل دقة القبلة.")
            else -> if (item.fix == SetupCheck.Fix.OPEN_LOCATION_SETTINGS)
                t("Turn on Location in system settings.", "فعّل خدمة الموقع من إعدادات النظام.")
            else t("Allow location to point to the Qibla from where you are.", "اسمح بالموقع لتحديد القبلة من مكانك.")
        }
        SetupCheck.Id.SENSORS -> when (item.status) {
            SetupCheck.Status.READY -> t("Magnetometer and gyroscope are available.", "المغناطيسية والجيروسكوب متوفران.")
            SetupCheck.Status.LIMITED -> t("Some motion sensors are missing; the compass may be less steady.", "بعض حساسات الحركة غير متوفرة؛ قد تقل ثبات البوصلة.")
            else -> t("No compass hardware found. Use Sun & Moon mode.", "لا توجد بوصلة في الجهاز. استخدم وضع الشمس والقمر.")
        }
        SetupCheck.Id.ACTIVITY -> if (item.status == SetupCheck.Status.READY)
            t("Step sensing is ready for experimental room averaging.", "استشعار الخطوات جاهز لمتوسط الغرفة التجريبي.")
        else t("Only needed for experimental room averaging.", "مطلوب فقط لمتوسط الغرفة التجريبي.")
        SetupCheck.Id.NOTIFICATIONS -> if (item.status == SetupCheck.Status.READY)
            t("Sun-over-Kaaba reminders can be delivered.", "يمكن إرسال تذكيرات تعامد الشمس على الكعبة.")
        else t("Only needed for reminders and update alerts.", "مطلوب فقط للتذكيرات وتنبيهات التحديث.")
    }

    private fun appSettings() {
        try {
            activity.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}")))
        } catch (_: Exception) {}
    }

    private fun fix(f: SetupCheck.Fix) {
        try {
            when (f) {
                SetupCheck.Fix.REQUEST_LOCATION -> {
                    asked += Manifest.permission.ACCESS_FINE_LOCATION; asked += Manifest.permission.ACCESS_COARSE_LOCATION
                    activity.requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_SETUP_LOCATION)
                }
                SetupCheck.Fix.OPEN_LOCATION_SETTINGS -> activity.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                SetupCheck.Fix.REQUEST_ACTIVITY -> if (Build.VERSION.SDK_INT >= 29) {
                    asked += Manifest.permission.ACTIVITY_RECOGNITION
                    activity.requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), REQ_SETUP_ACTIVITY)
                } else appSettings()
                SetupCheck.Fix.REQUEST_NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= 33) {
                    asked += "android.permission.POST_NOTIFICATIONS"
                    activity.requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), REQ_SETUP_NOTIFICATIONS)
                } else appSettings()
                SetupCheck.Fix.OPEN_NOTIFICATION_SETTINGS -> activity.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
                SetupCheck.Fix.OPEN_APP_SETTINGS -> appSettings()
                SetupCheck.Fix.NONE -> Unit
            }
        } catch (_: Exception) { appSettings() }
    }
}

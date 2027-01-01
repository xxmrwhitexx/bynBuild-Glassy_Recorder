package com.glass.recorder

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ContentUris
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.text.format.DateUtils
import android.text.format.Formatter
import android.util.Size
import android.view.Gravity
import android.view.View
import android.widget.*

class MainActivity : Activity() {
    private var res = 1080
    private var fps = 60
    private var audio = 1
    private val audioNames = arrayOf("بدون صوت", "ميكروفون", "صوت داخلي", "كلاهما")
    private lateinit var list: LinearLayout
    private lateinit var button: TextView
    private var count: CountDownTimer? = null
    private var askedOverlay = false
    private val handler = Handler(Looper.getMainLooper())
    private val observer = object : ContentObserver(handler) { override fun onChange(self: Boolean) = refresh() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        page.addView(label("Glass Recorder", 24f))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = glass(32)
            setPadding(dp(16), dp(24), dp(16), dp(20))
        }
        button = label("", 18f).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                gradientType = GradientDrawable.RADIAL_GRADIENT
                gradientRadius = dp(90).toFloat()
                colors = intArrayOf(0xFFFF4D6D.toInt(), 0xFFD92D6B.toInt(), 0x00B14DFF)
            }
            setOnClickListener { onRecord() }
        }
        card.addView(button, LinearLayout.LayoutParams(dp(180), dp(180)))
        val chips = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun add(v: View) = chips.addView(v, LinearLayout.LayoutParams(-2, -2).apply { setMargins(dp(4), dp(16), dp(4), 0) })
        add(chip("${res}p") { res = if (res == 1080) 720 else 1080; it.text = "${res}p" })
        add(chip("${fps}fps") { fps = if (fps == 60) 30 else 60; it.text = "${fps}fps" })
        add(chip(audioNames[audio]) { audio = (audio + 1) % 4; it.text = audioNames[audio] })
        card.addView(chips)
        page.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        page.addView(label("التسجيلات", 18f).apply { setPadding(0, dp(24), 0, dp(4)) })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        page.addView(list)
        setContentView(FrameLayout(this).apply {
            addView(Glow(context))
            addView(ScrollView(context).apply { addView(page) })
        })
        contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
    }

    override fun onResume() { super.onResume(); idle(); refresh() }
    override fun onStop() { super.onStop(); count?.cancel(); count = null }
    override fun onDestroy() { contentResolver.unregisterContentObserver(observer); super.onDestroy() }

    private fun idle() { button.text = if (RecordService.active) "إيقاف وحفظ" else "بدء التسجيل" }

    private fun onRecord() {
        if (RecordService.active) {
            stopService(Intent(this, RecordService::class.java))
            handler.postDelayed({ idle(); refresh() }, 500)
            return
        }
        if (count != null) { count?.cancel(); count = null; idle(); return }
        val needed = mutableListOf<String>()
        if (audio != 0) needed += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33) needed += Manifest.permission.POST_NOTIFICATIONS
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            explain("نحتاج إذن الميكروفون لتسجيل الصوت، وإذن الإشعارات للتحكم أثناء التسجيل.") {
                requestPermissions(missing.toTypedArray(), 1)
            }
        } else if (!Settings.canDrawOverlays(this) && !askedOverlay) {
            askedOverlay = true
            explain("اسمح بالظهور فوق التطبيقات لعرض شريط التحكم العائم، ثم ارجع واضغط بدء التسجيل.") {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        } else capture()
    }

    private fun capture() = startActivityForResult(
        getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(), 2)

    private fun explain(text: String, ok: () -> Unit) {
        AlertDialog.Builder(this).setMessage(text).setPositiveButton("متابعة") { _, _ -> ok() }
            .setNegativeButton("إلغاء", null).show()
    }

    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
        if (audio != 0 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            Toast.makeText(this, "فعّل إذن الميكروفون من الإعدادات أو اختر بدون صوت", Toast.LENGTH_LONG).show()
        else if (p.isNotEmpty()) onRecord()
    }

    override fun onActivityResult(code: Int, result: Int, data: Intent?) {
        if (code != 2 || result != RESULT_OK || data == null) return
        val start = Intent(this, RecordService::class.java).setAction("start")
            .putExtra("code", result).putExtra("data", data).putExtra("res", res).putExtra("fps", fps)
            .putExtra("mic", audio == 1 || audio == 3).putExtra("internal", audio >= 2)
        // يبدأ العد بعد ظهور الواجهة من جديد
        handler.post {
            count = object : CountDownTimer(3000, 1000) {
                override fun onTick(ms: Long) { button.text = "${(ms + 999) / 1000}" }
                override fun onFinish() {
                    count = null
                    startForegroundService(start)
                    button.text = "إيقاف وحفظ"
                    moveTaskToBack(true)
                }
            }.start()
        }
    }

    private fun refresh() {
        list.removeAllViews()
        val m = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val cols = arrayOf(MediaStore.Video.Media._ID, MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE, MediaStore.Video.Media.DISPLAY_NAME)
        contentResolver.query(m, cols, "${MediaStore.Video.Media.RELATIVE_PATH}=?",
            arrayOf("Movies/GlassRecorder/"), "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use {
            while (it.moveToNext()) item(ContentUris.withAppendedId(m, it.getLong(0)),
                it.getLong(1), it.getLong(2), it.getString(3))
        }
        if (list.childCount == 0) list.addView(label("لا توجد تسجيلات بعد", 14f, 0x99FFFFFF.toInt()))
    }

    private fun item(uri: Uri, duration: Long, size: Long, name: String) {
        val row = LinearLayout(this).apply {
            background = glass(22)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { open(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "video/mp4")) }
        }
        val thumb = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        Thread {
            runCatching { contentResolver.loadThumbnail(uri, Size(240, 240), null) }
                .onSuccess { handler.post { thumb.setImageBitmap(it) } }
        }.start()
        row.addView(thumb, dp(64), dp(64))
        val info = "$name\n${DateUtils.formatElapsedTime(duration / 1000)} • ${Formatter.formatShortFileSize(this, size)}"
        row.addView(label(info, 12f).apply { setPadding(dp(8), 0, dp(8), 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(chip("مشاركة") {
            val send = Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, uri)
            send.clipData = android.content.ClipData.newRawUri("", uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            open(Intent.createChooser(send, "مشاركة"))
        })
        row.addView(chip("حذف") {
            explain("حذف هذا التسجيل نهائيًا؟") {
                runCatching { contentResolver.delete(uri, null, null) }
                refresh()
            }
        })
        list.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
    }

    private fun open(i: Intent) {
        runCatching { startActivity(i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            .onFailure { Toast.makeText(this, "لا يوجد تطبيق مناسب", Toast.LENGTH_SHORT).show() }
    }
}

package com.glass.recorder

import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.provider.Settings
import android.view.*
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.*

class RecordService : Service() {
    companion object { var active = false }
    private var engine: Engine? = null
    private var projection: MediaProjection? = null
    private var uri: Uri? = null
    private var file: ParcelFileDescriptor? = null
    private var pill: View? = null
    private var timer: TextView? = null
    private var pauseButton: TextView? = null
    private var paused = false
    private var elapsed = 0L
    private var since = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            val s = total() / 1000
            timer?.text = "● %02d:%02d".format(s / 60, s % 60)
            handler.postDelayed(this, 500)
        }
    }

    private fun total() = elapsed + if (paused) 0 else SystemClock.elapsedRealtime() - since
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        when (i?.action) {
            "start" -> if (engine == null) begin(i)
            "pause" -> toggle()
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin(i: Intent) {
        try {
            val mic = i.getBooleanExtra("mic", false)
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (mic && Build.VERSION.SDK_INT >= 30) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(NotificationChannel("rec", "التسجيل", NotificationManager.IMPORTANCE_LOW))
            startForeground(1, notification(), type)
            val p = getSystemService(MediaProjectionManager::class.java)
                .getMediaProjection(i.getIntExtra("code", 0), i.getParcelableExtra<Intent>("data")!!)!!
            projection = p
            p.registerCallback(object : MediaProjection.Callback() { override fun onStop() = stopSelf() }, handler)
            val name = "Glass_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
            uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, name)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/GlassRecorder")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            })!!
            file = contentResolver.openFileDescriptor(uri!!, "rw")!!
            val m = resources.displayMetrics
            val size = android.graphics.Point()
            @Suppress("DEPRECATION")
            getSystemService(android.hardware.display.DisplayManager::class.java).getDisplay(0).getRealSize(size)
            val scale = i.getIntExtra("res", 1080).toFloat() / minOf(size.x, size.y)
            fun align(v: Int) = (v * scale).toInt() / 16 * 16
            engine = Engine(file!!.fileDescriptor, p, align(size.x), align(size.y), m.densityDpi,
                i.getIntExtra("fps", 30), mic, i.getBooleanExtra("internal", false))
            active = true
            since = SystemClock.elapsedRealtime()
            if (Settings.canDrawOverlays(this)) showPill()
            handler.post(tick)
        } catch (e: Exception) {
            Toast.makeText(this, "تعذّر التسجيل، جرّب 720p أو 30fps: ${e.message}", Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    private fun toggle() {
        val e = engine ?: return
        if (!paused) elapsed = total()
        paused = !paused
        if (!paused) since = SystemClock.elapsedRealtime()
        e.setPaused(paused)
        pauseButton?.text = if (paused) "▶" else "❚❚"
        getSystemService(NotificationManager::class.java).notify(1, notification())
    }

    private fun action(a: String) = PendingIntent.getService(
        this, a.hashCode(), Intent(this, javaClass).setAction(a), PendingIntent.FLAG_IMMUTABLE)

    private fun notification() = Notification.Builder(this, "rec")
        .setSmallIcon(R.drawable.icon)
        .setContentTitle(if (paused) "التسجيل متوقف مؤقتًا" else "جارٍ تسجيل الشاشة")
        .setOngoing(true)
        .addAction(Notification.Action.Builder(null, if (paused) "استئناف" else "إيقاف مؤقت", action("pause")).build())
        .addAction(Notification.Action.Builder(null, "إنهاء وحفظ", action("stop")).build())
        .build()

    private fun showPill() {
        val wm = getSystemService(WindowManager::class.java)
        val lp = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.y = dp(48)
        val box = LinearLayout(this).apply {
            background = glass(40, 0xCC101728.toInt())
            setPadding(dp(8), dp(6), dp(8), dp(6))
            gravity = Gravity.CENTER_VERTICAL
        }
        timer = label("● 00:00", 15f).apply { setPadding(dp(12), dp(10), dp(12), dp(10)) }
        pauseButton = chip("❚❚") { toggle() }
        box.addView(timer)
        box.addView(pauseButton)
        box.addView(chip("■") { stopSelf() })
        var x = 0f; var y = 0f
        timer!!.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_MOVE) {
                lp.x += (ev.rawX - x).toInt(); lp.y += (ev.rawY - y).toInt()
                wm.updateViewLayout(box, lp)
            }
            x = ev.rawX; y = ev.rawY
            true
        }
        wm.addView(box, lp)
        pill = box
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        pill?.let { getSystemService(WindowManager::class.java).removeView(it) }
        val ok = engine?.stop() ?: false
        engine = null
        runCatching { file?.close() }
        uri?.let {
            if (ok) {
                contentResolver.update(it, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
                Toast.makeText(this, "حُفظ في Movies/GlassRecorder", Toast.LENGTH_SHORT).show()
            } else contentResolver.delete(it, null, null)
        }
        projection?.stop()
        active = false
        super.onDestroy()
    }
}

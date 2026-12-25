package app.gaku.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.gaku.GakuApp
import app.gaku.R
import app.gaku.overlay.Overlay
import app.gaku.ui.MainActivity

/**
 * Foreground service (type mediaProjection) that owns the projection session and the overlay.
 * Order required on Android 14+: consent → startForeground(mediaProjection) → getMediaProjection → registerCallback
 * → createVirtualDisplay (exactly once per token).
 */
class CaptureService : Service() {

    private var projection: MediaProjection? = null
    private var capturer: ScreenCapturer? = null
    private var controller: ReaderController? = null
    private val main = Handler(Looper.getMainLooper())

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                Intent.ACTION_SCREEN_OFF -> capturer?.pause()
                Intent.ACTION_USER_PRESENT, Intent.ACTION_SCREEN_ON -> capturer?.resume()
            }
        }
    }

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { main.post { stopEverything() } }
        override fun onCapturedContentResize(width: Int, height: Int) {
            main.post { val (w, h) = Overlay.screenSize(this@CaptureService); capturer?.resize(w, h) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val f = IntentFilter().apply { addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT) }
        ContextCompat.registerReceiver(this, screenReceiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent)
            ACTION_TOGGLE_HIDE -> controller?.let { it.setHidden(!it.isHidden) }
            ACTION_DIRECTION -> controller?.cycleDirection()
            ACTION_INSTANT -> controller?.toggleInstant()
            ACTION_AUTO_RESCAN -> controller?.toggleAutoRescan()
            ACTION_FREEZE -> controller?.toggleFreeze()
            ACTION_OCR -> controller?.runOcr()
            ACTION_SPEAK -> controller?.onSpeakSentence()
            ACTION_STOP -> { stopEverything(); return START_NOT_STICKY }
            else -> if (projection == null) { stopSelf(); return START_NOT_STICKY }
        }
        return START_NOT_STICKY
    }

    private fun start(intent: Intent) {
        // must be foreground with the mediaProjection type BEFORE getMediaProjection
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0
        ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
        if (projection != null) return
        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION") val data: Intent? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(EXTRA_DATA, Intent::class.java) else intent.getParcelableExtra(EXTRA_DATA)
        if (code != Activity.RESULT_OK || data == null) { stopEverything(); return }
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data) ?: error("projection refused")
            p.registerCallback(projectionCallback, main)
            projection = p
            val (w, h) = Overlay.screenSize(this)
            capturer = ScreenCapturer(p, w, h, resources.displayMetrics.densityDpi).also { it.start() }
            val ctx = Overlay.themed(this)
            controller = ReaderController(ctx, { capturer }, { stopEverything() }) { refreshNotification() }.also { it.show() }
            running = true
            refreshNotification()
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            Toast.makeText(this, "Could not start capture: ${e.message}", Toast.LENGTH_LONG).show()
            stopEverything()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val (w, h) = Overlay.screenSize(this)
        capturer?.resize(w, h)
        controller?.onScreenResized()
    }

    private fun stopEverything() {
        running = false
        controller?.destroy(); controller = null
        capturer?.release(); capturer = null
        projection?.let { runCatching { it.unregisterCallback(projectionCallback); it.stop() } }
        projection = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(screenReceiver) }
        if (running || projection != null) stopEverything()
        super.onDestroy()
    }

    // ---------------------------------------------------------------------------------------- notification

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
    }

    private fun action(a: String, req: Int) = PendingIntent.getService(this, req, Intent(this, CaptureService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    private fun buildNotification(): Notification {
        val s = GakuApp.instance.settings
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val pending = runCatching { GakuApp.instance.userDb.pendingCount() }.getOrDefault(0)
        val text = buildString {
            append(if (s.autoRescanEnabled) "Auto-Rescan ON" else "Double-tap box to read")
            append(" · Dir ").append(s.textDirection.name.first())
            if (s.freezeFrame) append(" · Frozen")
            if (s.instantMode) append(" · Instant")
            if (s.autoTtsEnabled) append(" · Auto-TTS")
            if (pending > 0) append(" · $pending to sync")
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, if (s.hidden) "Show" else "Hide", action(ACTION_TOGGLE_HIDE, 1))
            .addAction(0, if (s.autoRescanEnabled) "Auto ✓" else "Auto", action(ACTION_AUTO_RESCAN, 5))
            .addAction(0, "Dir: ${s.textDirection.name.first()}", action(ACTION_DIRECTION, 2))
            .addAction(0, if (s.instantMode) "Instant ✓" else "Instant", action(ACTION_INSTANT, 3))
            .addAction(0, "Stop", action(ACTION_STOP, 4))
            .build()
    }

    private fun refreshNotification() {
        if (!running) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification()) }
    }

    companion object {
        private const val TAG = "CaptureService"
        private const val CHANNEL = "gaku_capture"
        private const val NOTIF_ID = 7
        const val ACTION_START = "app.gaku.START"
        const val ACTION_TOGGLE_HIDE = "app.gaku.TOGGLE_HIDE"
        const val ACTION_DIRECTION = "app.gaku.DIRECTION"
        const val ACTION_INSTANT = "app.gaku.INSTANT"
        const val ACTION_AUTO_RESCAN = "app.gaku.AUTO_RESCAN"
        const val ACTION_FREEZE = "app.gaku.FREEZE"
        const val ACTION_OCR = "app.gaku.OCR"
        const val ACTION_SPEAK = "app.gaku.SPEAK"
        const val ACTION_STOP = "app.gaku.STOP"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        @Volatile var running = false; private set

        fun start(ctx: Context, code: Int, data: Intent) {
            ContextCompat.startForegroundService(ctx, Intent(ctx, CaptureService::class.java).setAction(ACTION_START).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
        }

        fun send(ctx: Context, action: String) {
            ctx.startService(Intent(ctx, CaptureService::class.java).setAction(action))
        }
    }
}

package com.app.demo

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.io.File

/**
 * Keeps a meeting recording while the screen is off or another app is open:
 * a foreground service with one notification that stays for as long as the
 * phone listens, so nobody is recorded without the phone showing it. Its Stop
 * ends the recording and keeps it; sending is only ever done in the app.
 */
class SticksMeetingService : Service() {
    companion object {
        private const val CHANNEL = "sticks_meeting"
        private const val ID = 7314
        private const val STOP = "rokct.intent.action.STICKS_MEETING_STOP"

        /** The meeting being recorded, if any. */
        @Volatile var recorder: SticksMeetingRecorder? = null
            private set
        @Volatile var meeting: String? = null
            private set

        /** What the app wants to know while it runs. */
        @Volatile var heard: (words: String, now: String) -> Unit = { _, _ -> }
        @Volatile var trouble: (why: String) -> Unit = {}
        @Volatile var ended: (id: String) -> Unit = {}

        @Volatile private var started: ((Boolean) -> Unit)? = null

        /**
         * Starts recording meeting [id] into [folder]; [done] hears whether the phone listens. With [page] the sound
         * is that of an online meeting in the app's own page (SticksMeetingPage), which gives it to the [recorder].
         */
        fun start(context: Context, id: String, folder: File, language: String, title: String, body: String, stop: String, channelName: String, page: Boolean = false, done: (Boolean) -> Unit) {
            if (recorder != null) return done(false)
            started = done
            val i = Intent(context, SticksMeetingService::class.java)
                .putExtra("id", id).putExtra("folder", folder.path).putExtra("language", language)
                .putExtra("title", title).putExtra("body", body).putExtra("stop", stop).putExtra("channelName", channelName)
                .putExtra("page", page)
            try {
                ContextCompat.startForegroundService(context, i)
            } catch (_: Exception) {
                answer(false) // Android lets nothing listen that starts in the background
            }
        }

        private fun answer(ok: Boolean) {
            started?.invoke(ok)
            started = null
        }

        /** Stops listening and keeps what there is; [done] when the last words are written. */
        fun stop(context: Context, done: () -> Unit = {}) {
            val r = recorder ?: return done()
            val id = meeting
            r.stop {
                recorder = null
                meeting = null
                context.stopService(Intent(context, SticksMeetingService::class.java))
                done()
                if (id != null) ended(id)
            }
        }
    }

    private var awake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stop(this)
            return START_NOT_STICKY
        }
        val id = intent?.getStringExtra("id")
        val folder = intent?.getStringExtra("folder")
        if (id == null || folder == null || recorder != null || !show(intent)) {
            answer(false)
            if (recorder == null) stopSelf()
            return START_NOT_STICKY
        }
        awake = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sticks:meeting").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
        val r = SticksMeetingRecorder(applicationContext, File(folder), intent.getStringExtra("language") ?: "en-US", { w, now -> heard(w, now) }, { trouble(it) })
        val listens = if (intent.getBooleanExtra("page", false)) { r.open(); true } else r.openMicrophone()
        if (listens) {
            recorder = r
            meeting = id
            answer(true)
        } else {
            answer(false)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** The notification has to be there before the phone may listen in the background. */
    private fun show(intent: Intent): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(NotificationChannel(CHANNEL, intent.getStringExtra("channelName") ?: "Meetings", NotificationManager.IMPORTANCE_LOW))
        }
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val stop = PendingIntent.getService(this, ID, Intent(this, SticksMeetingService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_audio_online)
            .setContentTitle(intent.getStringExtra("title") ?: "Recording")
            .setContentText(intent.getStringExtra("body") ?: "")
            .setUsesChronometer(true)
            .setWhen(System.currentTimeMillis())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .addAction(0, intent.getStringExtra("stop") ?: "Stop", stop)
            .apply { if (open != null) setContentIntent(open) }
            .build()
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(ID, n)
            }
            true
        } catch (_: Exception) {
            false // no microphone permission
        }
    }

    override fun onDestroy() {
        // Android ends the service itself now and then: what was heard stays.
        recorder?.stop {}
        recorder = null
        meeting = null
        awake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}

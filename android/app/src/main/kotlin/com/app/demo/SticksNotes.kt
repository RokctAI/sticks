package com.app.demo

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.view.FlutterCallbackInformation
import org.json.JSONObject
import java.util.Calendar
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Looks for a question to decide, and for the morning result, while Sticks is closed (Ray 2026-12-25: "Yes, build all
 * three"). There is no push service: Android starts [SticksNotesWorker] about four times an hour with a network, once at
 * half past seven on a working day ([SticksMorningReceiver]), and right after a tap on Approve or Decline.
 *
 * The job first asks the server itself, a small answer. Only when something is new does it start the app's own code
 * without a screen (`sticksInBackground` in sticks_pages.dart), which draws the notification as the open app does. Plain
 * messages wait for the app. While the app runs, the app looks.
 */
object SticksNotes {
    private const val PREFS = "sticks_notes"
    private const val WORK = "sticks_notes"
    private const val NOW = "sticks_notes_now"
    private const val KEY_HANDLE = "handle"

    /** When this copy of the app was installed: the code's handle is good for that copy only. */
    private const val KEY_COPY = "copy"
    private const val KEY_SEALS = "seals"
    private const val KEY_MORNING = "morning"

    /** The session the server refused, so it isn't tried again every quarter of an hour. */
    private const val KEY_REFUSED = "refused"
    private const val EVERY_MINUTES = 15L
    private const val START_SECONDS = 90L

    /** The app's code, running without a screen. */
    private var engine: FlutterEngine? = null
    private var finished: CountDownLatch? = null

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun copyOf(context: Context): Long = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** Somebody is signed in: look from now on. */
    fun watch(context: Context, handle: Long) {
        prefs(context).edit().putLong(KEY_HANDLE, handle).putLong(KEY_COPY, copyOf(context)).apply()
        val request = PeriodicWorkRequest.Builder(SticksNotesWorker::class.java, EVERY_MINUTES, TimeUnit.MINUTES).setConstraints(online).build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, request)
        atHalfPastSeven(context)
    }

    /** Signed out: nothing looks any more. */
    fun unwatch(context: Context) {
        val work = WorkManager.getInstance(context)
        work.cancelUniqueWork(WORK)
        work.cancelUniqueWork(NOW)
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(alarm(context))
        prefs(context).edit().clear().apply()
    }

    /** One look, as soon as there is a network. */
    fun now(context: Context) {
        val request = OneTimeWorkRequest.Builder(SticksNotesWorker::class.java).setConstraints(online).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        }.build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.APPEND_OR_REPLACE, request)
    }

    /** This morning needs no more looking. */
    fun morningDone(context: Context, day: String) = prefs(context).edit().putString(KEY_MORNING, day).apply()

    private fun alarm(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, SticksMorningReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** The next working morning. Android may hold it back a few minutes: it is no alarm clock. */
    internal fun atHalfPastSeven(context: Context) {
        val at = SticksMorning.next(Calendar.getInstance())
        (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager)
            .setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at.timeInMillis, alarm(context))
    }

    /** One look, off the main thread. */
    internal fun look(context: Context) {
        if (SticksNotifyBridge.session(context) == null || !prefs(context).contains(KEY_HANDLE)) return
        // A restarted phone forgets its alarms.
        atHalfPastSeven(context)
        val looked = CountDownLatch(1)
        val main = Handler(Looper.getMainLooper())
        val asked = CountDownLatch(1)
        var running = false
        main.post {
            running = SticksNotifyBridge.look { looked.countDown() }
            asked.countDown()
        }
        asked.await(10, TimeUnit.SECONDS)
        if (running) {
            looked.await(START_SECONDS, TimeUnit.SECONDS)
            return
        }
        val seals = news(context) ?: return
        if (!start(context, main)) return
        val edit = prefs(context).edit()
        if (seals.isNotEmpty()) edit.putStringSet(KEY_SEALS, seals)
        edit.apply()
    }

    /** What waits now, when there is a reason to start the app's code; null when there is none. */
    private fun news(context: Context): Set<String>? {
        val p = prefs(context)
        val due = SticksNotifyBridge.hasDecisions(context) || SticksMorning.due(Calendar.getInstance(), p.getString(KEY_MORNING, null))
        val token = SticksNotifyBridge.session(context)?.optString("token") ?: return null
        val c = SticksNotifyBridge.connect(context, "/internal/phone-notes") ?: return null
        return try {
            c.setRequestProperty("accept", "application/json")
            when (c.responseCode) {
                200 -> {
                    val asks = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).optJSONArray("asks")
                    val seals = (0 until (asks?.length() ?: 0)).mapNotNull { asks?.optJSONObject(it)?.optString("seal") }.toSet()
                    val known = p.getStringSet(KEY_SEALS, emptySet()) ?: emptySet()
                    if (due || !known.containsAll(seals)) seals else null
                }
                // The session ran out: the app's code can renew it, once.
                401 -> if (p.getString(KEY_REFUSED, null) == token) {
                    null
                } else {
                    p.edit().putString(KEY_REFUSED, token).apply()
                    emptySet()
                }
                // A server without this call, or one with trouble.
                else -> null
            }
        } catch (e: Exception) {
            null
        } finally {
            c.disconnect()
        }
    }

    /** Runs `sticksInBackground` and waits for it. True when it said that it had finished. */
    private fun start(context: Context, main: Handler): Boolean {
        val p = prefs(context)
        // The app was updated and not opened since: its code moved.
        if (p.getLong(KEY_COPY, 0) != copyOf(context)) return false
        val callback = FlutterCallbackInformation.lookupCallbackInformation(p.getLong(KEY_HANDLE, 0)) ?: return false
        val done = CountDownLatch(1)
        var said = false
        main.post {
            if (engine != null) {
                done.countDown()
                return@post
            }
            finished = done
            val loader = FlutterInjector.instance().flutterLoader()
            loader.startInitialization(context)
            loader.ensureInitializationComplete(context, null)
            val e = FlutterEngine(context)
            engine = e
            SticksNotifyBridge.attach(e.dartExecutor.binaryMessenger, context, null) {
                said = true
                done.countDown()
            }
            e.dartExecutor.executeDartCallback(DartExecutor.DartCallback(context.assets, loader.findAppBundlePath(), callback))
        }
        done.await(START_SECONDS, TimeUnit.SECONDS)
        main.post { if (finished === done) stop() }
        return said
    }

    /** The app opened, or the look is over. On the main thread. */
    internal fun stop() {
        engine?.destroy()
        engine = null
        finished?.countDown()
        finished = null
    }
}

/** Which mornings count: a working day, from half past seven until noon, once. */
object SticksMorning {
    fun due(now: Calendar, told: String?): Boolean {
        val minutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        return working(now) && minutes in (7 * 60 + 30) until (12 * 60) && dayOf(now) != told
    }

    fun next(now: Calendar): Calendar {
        val at = now.clone() as Calendar
        at.set(Calendar.HOUR_OF_DAY, 7)
        at.set(Calendar.MINUTE, 30)
        at.set(Calendar.SECOND, 5)
        at.set(Calendar.MILLISECOND, 0)
        while (!at.after(now) || !working(at)) at.add(Calendar.DAY_OF_MONTH, 1)
        return at
    }

    /** As the app writes a day (HomeBooks.dayOf). */
    fun dayOf(c: Calendar): String =
        String.format(java.util.Locale.ROOT, "%d-%02d-%02d", c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH))

    private fun working(c: Calendar): Boolean = c.get(Calendar.DAY_OF_WEEK).let { it != Calendar.SATURDAY && it != Calendar.SUNDAY }
}

/** The job behind [SticksNotes]. */
class SticksNotesWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        SticksNotes.look(applicationContext)
        return Result.success()
    }
}

/** Half past seven on a working day (see [SticksNotes.atHalfPastSeven]). Not exported. */
class SticksMorningReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        if (SticksNotifyBridge.session(app) == null) return
        SticksNotes.now(app)
        SticksNotes.atHalfPastSeven(app)
    }
}

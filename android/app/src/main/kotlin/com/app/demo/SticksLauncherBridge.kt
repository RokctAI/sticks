package com.app.demo

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.OnNewIntentProvider
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * Hands the Stick that needs the owner to our launcher on the same phone, and
 * takes the owner's answer back (Ray, 2026-11-27: the Bible card flips to the
 * Stick; "launcher just give the sticks app my answer").
 *
 * WHO MAY TALK: only apps signed with this app's key. The ask goes by
 * explicit broadcast to each package whose receiver answers
 * [ACTION_ASK] and passes checkSignatures; the launcher's receiver is guarded
 * by the signature-level rokct.permission.SESSION_HANDOFF. The answer comes
 * back to [SticksAnswerReceiver], guarded by the same permission and by
 * base_sdk's [SessionHandoffBridge.guardIsOurs]: Sticks does not define the
 * permission itself, so it checks that an app with our key did (queue item
 * 423). The answer from this app's own home-screen widget comes in through
 * [SticksWidgetAnswerReceiver], which no other app can reach.
 *
 * Sticks has its own server and sign-in, so the launcher never calls it: the
 * answer is handed to Dart (StickNotifier), which answers through the Sticks
 * client. When Dart is not running the answer waits in [PREFS] and is sent the
 * next time Sticks runs; the server keeps the ask open until then.
 * Registered by MainActivity's OPTIONAL_BRIDGES.
 */
object SticksLauncherBridge {
    private const val CHANNEL = "rokct.agent_sdk/sticks_launcher"
    const val ACTION_ASK = "rokct.intent.action.STICK_ASK"
    const val ACTION_ANSWER = "rokct.intent.action.STICK_ANSWER"
    /** The owner tapped the card: open that ask (Ray, 2026-12-23). */
    const val ACTION_OPEN = "rokct.intent.action.STICK_OPEN"
    /**
     * The launcher's phone button: open the dialer, with "number" filled in when it has one (Ray, 2026-12-24: "It will
     * open dialer in sticks"). An app that answers this action has the dialer; the launcher asks the phone which do.
     */
    const val ACTION_DIAL = "rokct.intent.action.STICK_DIAL"
    const val PERMISSION = "rokct.permission.SESSION_HANDOFF"
    const val PREFS = "sticks_launcher_answers"
    private const val OPEN_PREFS = "sticks_launcher_open"
    private val OPEN_KEYS = listOf("stickId", "confirm", "dial", "place", "question")

    /** A tap counts this long; after it, Sticks opens where it was. */
    private const val OPEN_FOR_MS = 60_000L

    @Volatile
    private var channel: MethodChannel? = null

    @JvmStatic
    fun register(messenger: BinaryMessenger, activity: Activity) {
        val ch = MethodChannel(messenger, CHANNEL)
        channel = ch
        // A Stick's notification that opened the app, or was tapped while it runs.
        tapped(activity, activity.intent)
        (activity as? OnNewIntentProvider)?.addOnNewIntentListener { tapped(activity, it) }
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "publish" -> {
                    @Suppress("UNCHECKED_CAST")
                    publish(activity, call.arguments as? Map<String, Any?>)
                    result.success(true)
                }
                "takeAnswers" -> result.success(takeAnswers(activity))
                "takeOpen" -> result.success(takeOpen(activity))
                "refreshWidget" -> {
                    SticksAskWidget.refresh(activity)
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }
    }

    /** Sends [ask] (or a clear, when null) to every same-key launcher. */
    private fun publish(context: Context, ask: Map<String, Any?>?) {
        val pm = context.packageManager
        val targets = try {
            pm.queryBroadcastReceivers(Intent(ACTION_ASK), 0)
                .mapNotNull { it.activityInfo?.packageName }
                .filter { it != context.packageName }
                .filter { pm.checkSignatures(context.packageName, it) == PackageManager.SIGNATURE_MATCH }
                .distinct()
        } catch (e: Exception) {
            emptyList()
        }
        for (pkg in targets) {
            val intent = Intent(ACTION_ASK).setPackage(pkg)
                .putExtra("source", context.packageName)
                .putExtra("clear", ask == null)
            ask?.forEach { (k, v) -> if (v is String) intent.putExtra(k, v) }
            try {
                context.sendBroadcast(intent, PERMISSION)
            } catch (e: Exception) {
                // A launcher that cannot be reached keeps showing the verse.
            }
        }
    }

    /** An answer from one of the two receivers below. False when it holds none. */
    fun received(context: Context, intent: Intent): Boolean {
        val confirm = intent.getStringExtra("confirm") ?: return false
        val answer = intent.getStringExtra("answer") ?: return false
        deliver(context, confirm, answer)
        return true
    }

    /**
     * What to open, an ask or the dialer, kept until Sticks asks for it: the
     * launcher starts Sticks right after this, and either may come first. When
     * Dart runs it is told, and takes it the same way.
     */
    fun opened(context: Context, intent: Intent) {
        val edit = context.getSharedPreferences(OPEN_PREFS, Context.MODE_PRIVATE).edit().clear()
        if (intent.action == ACTION_DIAL) {
            edit.putString("dial", intent.getStringExtra("number") ?: "")
        } else {
            edit.putString("stickId", intent.getStringExtra("stickId") ?: return)
                .putString("confirm", intent.getStringExtra("confirm") ?: "")
        }
        edit.putLong("at", System.currentTimeMillis())
            .apply()
        tellOpen()
    }

    private fun tellOpen() {
        val ch = channel ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post { ch.invokeMethod("open", null) }
    }

    /**
     * A tap on a Stick's own notification ([SticksNotifyBridge]): its chat opens, or its question, in the business it is in (agent queue
     * item 1144). Once: an app brought back from the recent ones carries its old intent again.
     */
    internal fun tapped(context: Context, intent: Intent?) {
        val stickId = intent?.getStringExtra(SticksNotifyBridge.EXTRA_STICK) ?: return
        val tap = intent.getStringExtra(SticksNotifyBridge.EXTRA_TAP).orEmpty()
        val question = intent.getBooleanExtra(SticksNotifyBridge.EXTRA_QUESTION, false)
        intent.removeExtra(SticksNotifyBridge.EXTRA_STICK)
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        val place = SticksNotifyBridge.tappedPlace(context, stickId, tap) ?: return
        context.getSharedPreferences(OPEN_PREFS, Context.MODE_PRIVATE).edit().clear()
            .putString("stickId", stickId)
            .putString("place", place)
            .apply { if (question) putString("question", "1") }
            .putLong("at", System.currentTimeMillis())
            .apply()
        tellOpen()
    }

    private fun takeOpen(context: Context): Map<String, String>? {
        val prefs = context.getSharedPreferences(OPEN_PREFS, Context.MODE_PRIVATE)
        val what = OPEN_KEYS.mapNotNull { k -> prefs.getString(k, null)?.let { k to it } }.toMap()
        if (what.isEmpty()) return null
        val age = System.currentTimeMillis() - prefs.getLong("at", 0)
        prefs.edit().clear().apply()
        return if (age in 0..OPEN_FOR_MS) what else null
    }

    /** Dart now, or kept for later. */
    private fun deliver(context: Context, confirm: String, answer: String) {
        val ch = channel
        if (ch != null) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                ch.invokeMethod(
                    "answer",
                    mapOf("confirm" to confirm, "answer" to answer),
                    object : MethodChannel.Result {
                        override fun success(r: Any?) {}
                        override fun error(c: String, m: String?, d: Any?) = keep(context, confirm, answer)
                        override fun notImplemented() = keep(context, confirm, answer)
                    },
                )
            }
        } else {
            keep(context, confirm, answer)
        }
    }

    private fun keep(context: Context, confirm: String, answer: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(confirm, answer).apply()
    }

    private fun takeAnswers(context: Context): Map<String, String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val all = prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()
        prefs.edit().clear().apply()
        return all
    }
}

/** The launcher's answer to a Stick's ask, or a tap on it (see [SticksLauncherBridge]). */
class SticksAnswerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!SessionHandoffBridge.guardIsOurs(context)) return
        when (intent.action) {
            SticksLauncherBridge.ACTION_ANSWER -> SticksLauncherBridge.received(context, intent)
            SticksLauncherBridge.ACTION_OPEN, SticksLauncherBridge.ACTION_DIAL -> SticksLauncherBridge.opened(context, intent)
        }
    }
}

/** The answer from this app's own home-screen widget ([SticksAskWidget]). Not exported. */
class SticksWidgetAnswerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SticksLauncherBridge.ACTION_ANSWER) return
        // Show the quiet line now.
        if (SticksLauncherBridge.received(context, intent)) SticksAskWidget.answered(context)
    }
}

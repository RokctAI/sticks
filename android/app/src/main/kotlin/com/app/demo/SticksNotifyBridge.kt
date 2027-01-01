package com.app.demo

import android.Manifest
import android.app.Activity
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.graphics.drawable.IconCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID

/**
 * Sticks notifications, the WhatsApp way (Ray, 2026-11-21).
 *
 * Each notification carries the full message and a public version that only
 * says who needs the owner ("Ada · 1 ask"). With "Hide work" (the default)
 * it is VISIBILITY_PRIVATE: on a locked phone Android shows only the public
 * version, and the words appear after unlock. "Show work" makes it public.
 * Registered by MainActivity's OPTIONAL_BRIDGES.
 *
 * Reply from the notification (Ray, 2026-12-18: "Can sticks get this quick
 * reply in notification?", built by Claude Duet): one notification per
 * Stick holds its latest messages as a conversation, and its Reply box
 * sends the answer into that Stick's chat as the owner's message, even
 * after the app was closed. [SticksReplyReceiver] posts it to the Sticks
 * server with the session the app last handed over ("session"); the
 * notification then shows the answer under "You". When the server cannot be
 * reached, or the session ran out, the answer is kept and the app sends it
 * the next time it runs ("takeReplies"), with the same id, so the server
 * takes it once.
 *
 * Somebody with several businesses gets them from each (agent queue item
 * 1144). "place" says which one a Stick is in; its answer goes out with that
 * business's own session or waits for the app, never with another one's. A
 * tap opens the Stick's chat there ([SticksLauncherBridge.tapped]).
 */
object SticksNotifyBridge {
    private const val CHANNEL = "rokct.agent_sdk/sticks_notify"
    private const val NOTIFY_CHANNEL = "sticks_asks"
    private const val WORK_CHANNEL = "sticks_working"
    private const val ASK_PERMISSION = 7311

    /**
     * On a phone without conversations (Android 10 and older) all Stick chats fold under one group in the shade. On a newer
     * one each stands by itself ([NotifyLook.alone]).
     */
    private const val GROUP = "sticks.chats"
    private const val SUMMARY = "sticks.summary"

    internal const val ACTION_REPLY = "rokct.intent.action.STICK_REPLY"
    internal const val REPLY_KEY = "sticks_reply_text"
    internal const val EXTRA_STICK = "stickId"
    internal const val ACTION_APPROVE = "rokct.intent.action.STICK_APPROVE"
    internal const val ACTION_DECLINE = "rokct.intent.action.STICK_DECLINE"
    internal const val EXTRA_MESSAGE = "message"

    /** On the launch intent of a question's notification: it opens as itself, not the chat ([SticksLauncherBridge.tapped]). */
    internal const val EXTRA_QUESTION = "sticks_question"

    /** Known to this app's own notification only, so no other app can open a chat with a made-up tap. */
    internal const val EXTRA_TAP = "sticks_tap"

    /** The app's own private store: the session, each chat and the answers waiting. */
    private const val PREFS = "sticks_reply"
    private const val KEY_SESSION = "session"
    private const val KEY_WAITING = "waiting"
    private const val KEY_DECISIONS = "decisions"
    private const val CHAT = "chat."
    private const val SHORTCUT = "stick."

    /** Messages a chat notification keeps (newest last). */
    private const val KEEP = 8

    /** The app's side of the channel, while it runs; null once it is gone. */
    @Volatile
    private var live: MethodChannel? = null

    @JvmStatic
    fun register(messenger: BinaryMessenger, activity: Activity) {
        // The app is open: it looks for itself.
        SticksNotes.stop()
        val ch = attach(messenger, activity, activity) {}
        live = ch
        SticksMeetingBridge.register(messenger, activity)
        // Its screen closed for good: from then on [SticksNotes] looks.
        activity.application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityDestroyed(a: Activity) {
                if (a !== activity) return
                if (live === ch) live = null
                activity.application.unregisterActivityLifecycleCallbacks(this)
            }

            override fun onActivityCreated(a: Activity, b: Bundle?) {}
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
        })
    }

    /**
     * Answers the app's side of the channel: [activity] while the app is open, null for the short look [SticksNotes] starts
     * while it is closed, which calls [done] when it has finished.
     */
    internal fun attach(messenger: BinaryMessenger, context: Context, activity: Activity?, done: () -> Unit): MethodChannel {
        val ch = MethodChannel(messenger, CHANNEL)
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "lookDone" -> {
                    result.success(true)
                    done()
                }
                "takeDecisions" -> result.success(takeDecisions(context))
                "facesWanted" -> result.success(StickFaces.wanted(context, call.arguments as? Map<*, *>))
                "face" -> result.success(
                    StickFaces.keep(context, call.argument<String>("stickId") ?: "", call.argument<String>("key") ?: "", call.argument<ByteArray>("png")),
                )
                "decided" -> {
                    decided(
                        context,
                        call.argument<String>("stickId") ?: "",
                        call.argument<String>("message") ?: "",
                        call.argument<String>("said") ?: "",
                    )
                    result.success(true)
                }
                "morningDone" -> {
                    SticksNotes.morningDone(context, call.argument<String>("day") ?: "")
                    result.success(true)
                }
                "ask" -> result.success(activity != null && ask(activity))
                "show" -> result.success(
                    show(
                        context,
                        stickId = call.argument<String>("stickId") ?: (call.argument<String>("id") ?: "").substringBefore('|'),
                        place = call.argument<String>("place") ?: "",
                        sender = call.argument<String>("sender") ?: (call.argument<String>("publicTitle") ?: ""),
                        title = call.argument<String>("title") ?: "",
                        body = call.argument<String>("body") ?: "",
                        publicTitle = call.argument<String>("publicTitle") ?: "",
                        publicBody = call.argument<String>("publicBody") ?: "",
                        channelName = call.argument<String>("channelName") ?: "Sticks",
                        showWork = call.argument<Boolean>("showWork") ?: false,
                        canReply = call.argument<Boolean>("canReply") ?: false,
                        replyLabel = call.argument<String>("replyLabel") ?: "Reply",
                        replyHint = call.argument<String>("replyHint") ?: "Reply",
                        you = call.argument<String>("you") ?: "You",
                        notSent = call.argument<String>("notSent") ?: "",
                        decide = call.argument<Map<String, Any>>("decide"),
                        bold = call.argument<Boolean>("bold") ?: false,
                    ),
                )
                "session" -> {
                    saveSession(context, call.arguments as? Map<*, *>)
                    result.success(true)
                }
                "takeReplies" -> result.success(takeReplies(context))
                "replySent" -> {
                    replySent(context, call.argument<String>("stickId") ?: "")
                    result.success(true)
                }
                "working" -> result.success(
                    working(
                        context,
                        id = call.argument<String>("id") ?: "",
                        title = call.argument<String>("title") ?: "",
                        body = call.argument<String>("body") ?: "",
                        channelName = call.argument<String>("channelName") ?: "Working",
                    ),
                )
                "blindOn" -> {
                    SticksBlindService.start(
                        context,
                        call.argument<String>("title") ?: "Sticks",
                        call.argument<String>("body") ?: "",
                        call.argument<String>("channelName") ?: "Blind mode",
                    )
                    result.success(true)
                }
                "blindOff" -> {
                    SticksBlindService.stop(context)
                    result.success(true)
                }
                "clear" -> {
                    val id = call.argument<String>("id") ?: ""
                    val nm = NotificationManagerCompat.from(context)
                    nm.cancel(NOTIFY_CHANNEL, id.hashCode())
                    nm.cancel(WORK_CHANNEL, id.hashCode())
                    // The heading over them, on an older phone, goes with the last one.
                    if (!othersShow(context, id)) nm.cancel(SUMMARY, 0)
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }
        return ch
    }

    /** Android 13+ needs the owner's yes before any notification shows. */
    private fun ask(activity: Activity): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        if (ActivityCompat.checkSelfPermission(activity, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return true
        ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.POST_NOTIFICATIONS), ASK_PERMISSION)
        return false
    }

    private fun allowed(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ActivityCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    // ---- one notification per Stick -------------------------------------

    private fun show(
        context: Context,
        stickId: String,
        place: String,
        sender: String,
        title: String,
        body: String,
        publicTitle: String,
        publicBody: String,
        channelName: String,
        showWork: Boolean,
        canReply: Boolean,
        replyLabel: String,
        replyHint: String,
        you: String,
        notSent: String,
        decide: Map<String, Any>?,
        bold: Boolean,
    ): Boolean {
        if (!allowed(context)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(NOTIFY_CHANNEL, channelName, NotificationManager.IMPORTANCE_HIGH))
        }
        // A chat the owner cleared from the shade, or opened, starts again.
        val chat = (if (showing(context, stickId)) loadChat(context, stickId) else null) ?: JSONObject()
        chat.put("stickId", stickId)
            .put("place", place)
            .put("tap", UUID.randomUUID().toString())
            .put("sender", sender.ifEmpty { title })
            .put("title", title)
            .put("publicTitle", publicTitle)
            .put("publicBody", publicBody)
            .put("channelName", channelName)
            .put("showWork", showWork)
            .put("canReply", canReply)
            .put("replyLabel", replyLabel)
            .put("replyHint", replyHint)
            .put("you", you)
            .put("notSent", notSent)
            .remove("note")
        // The buttons are for the newest thing it says: a message that asks nothing takes an older question's away.
        if (decide == null) chat.remove("decide") else chat.put("decide", JSONObject(decide))
        addMessage(chat, body, mine = false, bold = bold)
        saveChat(context, stickId, chat)
        return post(context, chat, alert = true)
    }

    /** Whether [stickId]'s chat notification is still in the shade. */
    private fun showing(context: Context, stickId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return try {
            nm.activeNotifications.any { it.tag == NOTIFY_CHANNEL && it.id == stickId.hashCode() }
        } catch (e: Exception) {
            false
        }
    }

    /** Whether a notification of another chat than [stickId]'s is in the shade; yes when this phone can't say. */
    private fun othersShow(context: Context, stickId: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return try {
            nm.activeNotifications.any { it.tag == NOTIFY_CHANNEL && it.id != stickId.hashCode() }
        } catch (e: Exception) {
            true
        }
    }

    /** The status-bar icon, as every app's notices use it (comms_sdk NotifyLook). */
    fun smallIcon(context: Context): Int = NotifyLook.smallIcon(context)

    /**
     * [stickId]'s chat as a conversation, in the look every app shares
     * (comms_sdk NotifyLook): the Stick's name heads it and its own [face]
     * shows large, or the app logo without one. Returns the shortcut id, or
     * null when it can't be made.
     */
    private fun conversation(context: Context, stickId: String, name: String, person: Person, face: IconCompat?): String? =
        NotifyLook.conversation(context, SHORTCUT + stickId, name, person, face)

    private fun addMessage(chat: JSONObject, text: String, mine: Boolean, bold: Boolean = false) {
        val all = chat.optJSONArray("messages") ?: JSONArray()
        // The same message from the Stick again (the app saw it twice) is
        // not a new line (Ray, 2026-12-19: one ask showed three times).
        if (!mine) {
            for (i in all.length() - 1 downTo 0) {
                val m = all.getJSONObject(i)
                if (m.optBoolean("mine")) continue
                if (m.optString("text") == text) return
                break
            }
        }
        all.put(JSONObject().put("text", text).put("at", System.currentTimeMillis()).put("mine", mine).put("bold", bold))
        val kept = JSONArray()
        for (i in maxOf(0, all.length() - KEEP) until all.length()) kept.put(all.get(i))
        chat.put("messages", kept)
    }

    /**
     * Draws [chat] as a conversation: the Stick's messages and the owner's
     * answers under "You", newest last, with the Reply box when the app is
     * signed in to a Sticks server. [alert] false redraws it quietly (an
     * answer was sent), so the phone does not ring again.
     */
    private fun post(context: Context, chat: JSONObject, alert: Boolean): Boolean {
        if (!allowed(context)) return false
        val stickId = chat.optString("stickId")
        val icon = smallIcon(context)
        val me = Person.Builder().setName(chat.optString("you", "You")).build()
        var stick = Person.Builder().setName(chat.optString("sender")).setKey(stickId).build()
        // What became of a tap is the app's word, not the Stick's.
        val app = Person.Builder().setName(context.applicationInfo.loadLabel(context.packageManager)).setKey("app").build()
        val style = NotificationCompat.MessagingStyle(me)
        val title = chat.optString("title")
        // Each Stick is a conversation, in the look every app shares (comms_sdk
        // NotifyLook, Ray 2026-12-20): the phone shows the Stick's own drawing large
        // (Ray, 2026-12-28) with the small icon at its corner, and the header
        // names the Stick, "Mandy · Sticks · now" (Ray, 2026-12-19). Without
        // one (an older phone, no launch intent), an ask's "Ada asks" heads it.
        val face = StickFaces.icon(context, stickId)
        val conversation = conversation(context, stickId, chat.optString("sender"), stick, face)
        // There the phone takes the picture from the person who writes. Not on newer ones: it would go along with each message.
        if (conversation == null && face != null) stick = stick.toBuilder().setIcon(face).build()
        if (conversation == null && title.isNotEmpty() && title != chat.optString("sender")) style.setConversationTitle(title)
        style.setGroupConversation(false)
        val messages = chat.optJSONArray("messages") ?: JSONArray()
        var last = ""
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            last = m.optString("text")
            val from = if (m.optBoolean("mine")) null else if (m.optBoolean("app")) app else stick
            style.addMessage(if (m.optBoolean("bold")) firstLineBold(last) else last, m.optLong("at"), from)
        }
        val decide = chat.optJSONObject("decide")
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            it.putExtra(EXTRA_STICK, stickId).putExtra(EXTRA_TAP, chat.optString("tap")).putExtra(EXTRA_QUESTION, decide != null)
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            PendingIntent.getActivity(context, stickId.hashCode(), it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val public = NotificationCompat.Builder(context, NOTIFY_CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(chat.optString("publicTitle"))
            .setContentText(chat.optString("publicBody"))
            .build()
        val showWork = chat.optBoolean("showWork")
        val n = NotificationCompat.Builder(context, NOTIFY_CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(title.ifEmpty { chat.optString("sender") })
            .setContentText(last)
            .setStyle(style)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setOnlyAlertOnce(!alert)
            .setGroup(if (conversation == null) GROUP else NotifyLook.alone(conversation))
            .setVisibility(if (showWork) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .apply {
                if (conversation != null) setShortcutId(conversation)
                if (open != null) setContentIntent(open)
                chat.optString("note").takeIf { it.isNotEmpty() }?.let { setSubText(it) }
                if (decide != null) {
                    if (decide.has("seal")) {
                        addAction(decideAction(context, stickId, decide.optString("approve"), decide.optString("message"), yes = true))
                        addAction(decideAction(context, stickId, decide.optString("decline"), decide.optString("message"), yes = false))
                    } else if (open != null) {
                        addAction(NotificationCompat.Action.Builder(icon, decide.optString("open"), open).build())
                    }
                }
                // One that has to be read in the app first is opened, not answered from here.
                if (chat.optBoolean("canReply") && (decide == null || decide.has("seal"))) addAction(replyAction(context, chat))
            }
            .build()
        val summary = if (conversation != null) null else NotificationCompat.Builder(context, NOTIFY_CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(chat.optString("channelName"))
            .setGroup(GROUP)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .build()
        return try {
            val nm = NotificationManagerCompat.from(context)
            nm.notify(NOTIFY_CHANNEL, stickId.hashCode(), n)
            // The heading of an app from before 1.2.56 would keep the small face from the ones it still holds.
            if (summary != null) nm.notify(SUMMARY, 0, summary) else nm.cancel(SUMMARY, 0)
            true
        } catch (e: SecurityException) {
            false
        }
    }

    /** The money stands out in the morning result. */
    private fun firstLineBold(text: String): CharSequence = SpannableString(text).apply {
        setSpan(StyleSpan(Typeface.BOLD), 0, text.substringBefore('\n').length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private fun replyAction(context: Context, chat: JSONObject): NotificationCompat.Action {
        val stickId = chat.optString("stickId")
        val input = RemoteInput.Builder(REPLY_KEY).setLabel(chat.optString("replyHint")).build()
        val intent = Intent(context, SticksReplyReceiver::class.java)
            .setAction(ACTION_REPLY)
            .putExtra(EXTRA_STICK, stickId)
        // A reply box needs a mutable intent: Android writes the words into it.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        val pending = PendingIntent.getBroadcast(context, stickId.hashCode(), intent, flags)
        return NotificationCompat.Action.Builder(smallIcon(context), chat.optString("replyLabel"), pending)
            .addRemoteInput(input)
            .setAllowGeneratedReplies(false)
            .setSemanticAction(NotificationCompat.Action.SEMANTIC_ACTION_REPLY)
            .setShowsUserInterface(false)
            .build()
    }

    // ---- Approve and Decline (Ray 2026-12-25: "Yes, build all three") -----

    /**
     * On a locked phone a tap first asks for the unlock: Android 12 and newer do that themselves, [decide] looks on older
     * ones. The server gives the button only for a question that is shown whole here.
     */
    private fun decideAction(context: Context, stickId: String, label: String, message: String, yes: Boolean): NotificationCompat.Action {
        val intent = Intent(context, SticksDecideReceiver::class.java)
            .setAction(if (yes) ACTION_APPROVE else ACTION_DECLINE)
            .putExtra(EXTRA_STICK, stickId)
            .putExtra(EXTRA_MESSAGE, message)
        val pending = PendingIntent.getBroadcast(context, stickId.hashCode(), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Action.Builder(smallIcon(context), label, pending)
            .setAuthenticationRequired(true)
            .setShowsUserInterface(false)
            .build()
    }

    /** One tap: kept, the buttons go, and the app sends it, open or not. */
    internal fun decide(context: Context, stickId: String, message: String, yes: Boolean) {
        val chat = loadChat(context, stickId) ?: return
        val decide = chat.optJSONObject("decide") ?: return
        // A newer question took its place: the tap was for the one before.
        if (decide.optString("message") != message || !decide.has("seal")) return
        val guard = context.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && guard?.isDeviceLocked == true) {
            chat.put("note", decide.optString("unlock"))
            post(context, chat, alert = false)
            return
        }
        keepDecision(context, stickId, chat.optString("place"), message, decide.optString("seal"), yes)
        chat.remove("decide")
        chat.put("note", decide.optString("sending"))
        saveChat(context, stickId, chat)
        post(context, chat, alert = false)
        val ch = live
        if (ch == null) {
            SticksNotes.now(context)
            return
        }
        Handler(Looper.getMainLooper()).post {
            ch.invokeMethod(
                "decisionWaiting",
                null,
                object : MethodChannel.Result {
                    override fun success(r: Any?) {}
                    override fun error(c: String, m: String?, d: Any?) = SticksNotes.now(context)
                    override fun notImplemented() = SticksNotes.now(context)
                },
            )
        }
    }

    /** The app's word on a tap: "You approved this", or why nothing went out. */
    private fun decided(context: Context, stickId: String, message: String, said: String) {
        val chat = loadChat(context, stickId) ?: return
        // A newer question keeps its buttons.
        if (chat.optJSONObject("decide")?.optString("message") == message) chat.remove("decide")
        chat.remove("note")
        val all = chat.optJSONArray("messages") ?: JSONArray()
        all.put(JSONObject().put("text", said).put("at", System.currentTimeMillis()).put("mine", false).put("app", true))
        chat.put("messages", all)
        saveChat(context, stickId, chat)
        if (showing(context, stickId)) post(context, chat, alert = false)
    }

    @Synchronized
    private fun keepDecision(context: Context, stickId: String, place: String, message: String, seal: String, yes: Boolean) {
        val all = prefs(context).getString(KEY_DECISIONS, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
        all.put(JSONObject().put("stickId", stickId).put("place", place).put("message", message).put("seal", seal).put("yes", yes))
        prefs(context).edit().putString(KEY_DECISIONS, all.toString()).commit()
    }

    /** Each tap is handed to the app once; the server refuses a second answer to the same question anyway. */
    @Synchronized
    private fun takeDecisions(context: Context): List<Map<String, Any>> {
        val all = prefs(context).getString(KEY_DECISIONS, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
        prefs(context).edit().remove(KEY_DECISIONS).commit()
        return (0 until all.length()).map { i ->
            val o = all.getJSONObject(i)
            mapOf("stickId" to o.optString("stickId"), "place" to o.optString("place"), "message" to o.optString("message"), "seal" to o.optString("seal"), "yes" to o.optBoolean("yes"))
        }
    }

    /** The session the app handed over, for [SticksNotes]; null when signed out. */
    internal fun session(context: Context): JSONObject? =
        prefs(context).getString(KEY_SESSION, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    internal fun hasDecisions(context: Context): Boolean = prefs(context).contains(KEY_DECISIONS)

    /**
     * Asks the app, when it runs, to look for news now: Android may have put it to sleep behind another app. False when it
     * doesn't run; [done] is called when it has looked. On the main thread.
     */
    internal fun look(done: () -> Unit): Boolean {
        val ch = live ?: return false
        ch.invokeMethod(
            "look",
            null,
            object : MethodChannel.Result {
                override fun success(r: Any?) = done()
                override fun error(c: String, m: String?, d: Any?) = done()
                override fun notImplemented() = done()
            },
        )
        return true
    }

    // ---- the answer ------------------------------------------------------

    /**
     * Sends the owner's [text] to [stickId]'s chat (called off the main
     * thread by [SticksReplyReceiver]), then redraws the notification with
     * it under "You". Kept for the app when it could not be sent.
     */
    internal fun reply(context: Context, stickId: String, text: String) {
        val id = "sticks-notify-${UUID.randomUUID()}"
        val chat = loadChat(context, stickId)
        val place = chat?.optString("place").orEmpty()
        val sent = send(context, stickId, place, text, id)
        if (!sent) keep(context, id, stickId, place, text)
        if (chat != null) {
            addMessage(chat, text, mine = true)
            if (sent) chat.remove("note") else chat.put("note", chat.optString("notSent"))
            saveChat(context, stickId, chat)
            post(context, chat, alert = false)
        } else {
            // Nothing to draw it in: the spinner on the Reply box still stops.
            NotificationManagerCompat.from(context).cancel(NOTIFY_CHANNEL, stickId.hashCode())
        }
        // The app, if it runs: show the answer in the chat, or send it now.
        val ch = live ?: return
        Handler(Looper.getMainLooper()).post {
            try {
                ch.invokeMethod(if (sent) "replied" else "replyWaiting", mapOf("stickId" to stickId))
            } catch (e: Exception) {
                // The app has gone; it reads the kept answer when it starts.
            }
        }
    }

    /** The app sent a kept answer: the "not sent yet" line goes. */
    private fun replySent(context: Context, stickId: String) {
        val chat = loadChat(context, stickId) ?: return
        if (!chat.has("note")) return
        chat.remove("note")
        saveChat(context, stickId, chat)
        if (showing(context, stickId)) post(context, chat, alert = false)
    }

    /**
     * threads/send on the Sticks server with the session the app handed
     * over: the same call and headers the app's own client sends. Short
     * waits, so the phone does not hold the answer long; a slow server only
     * means the app sends it again with the same id.
     */
    private fun send(context: Context, stickId: String, place: String, text: String, id: String): Boolean {
        val body = JSONObject().put("json", JSONObject().put("botId", stickId).put("text", text).put("clientNonce", id))
        var c: HttpURLConnection? = null
        return try {
            c = connect(context, "/rpc/threads/send", place)?.apply {
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("content-type", "application/json")
            } ?: return false
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            c.responseCode in 200..299
        } catch (e: Exception) {
            false
        } finally {
            c?.disconnect()
        }
    }

    /** A call to the Sticks server as the signed-in person, in [place] ([sessionOf]); null when signed out. */
    internal fun connect(context: Context, path: String, place: String = ""): HttpURLConnection? {
        val s = session(context)?.let { sessionOf(it, place) } ?: return null
        val base = s.optString("base").trimEnd('/')
        val token = s.optString("token")
        if (base.isEmpty() || token.isEmpty() || !base.startsWith("https://")) return null
        return (URL("$base$path").openConnection() as HttpURLConnection).apply {
            connectTimeout = 4000
            readTimeout = 5000
            setRequestProperty("origin", "rakazo://")
            setRequestProperty("authorization", "Bearer $token")
            s.optString("space").takeIf { it.isNotEmpty() }?.let { setRequestProperty("x-rakazo-space-id", it) }
            s.optString("pulsar").takeIf { it.isNotEmpty() }?.let { setRequestProperty("x-pulsar-token", it) }
        }
    }

    /**
     * The session of [place] among those the app handed over: the open business's own, or that of another one. Null when
     * the app gave none for it.
     */
    internal fun sessionOf(all: JSONObject, place: String): JSONObject? {
        val open = all.optString("place")
        if (place.isEmpty() || place == open) return all
        val others = all.optJSONObject("places")
        others?.optJSONObject(place)?.let { return it }
        // The same business, where the app didn't know its space yet.
        fun near(other: String) = other.substringBefore('|') == place.substringBefore('|') && (other.endsWith("|") || place.endsWith("|"))
        if (near(open)) return all
        return others?.keys()?.asSequence()?.firstOrNull { near(it) }?.let { others.optJSONObject(it) }
    }

    /** The place of [stickId]'s notification when [tap] is the one it carries, else null. */
    internal fun tappedPlace(context: Context, stickId: String, tap: String): String? =
        loadChat(context, stickId)?.takeIf { tap.isNotEmpty() && it.optString("tap") == tap }?.optString("place")

    // ---- what is kept on the phone ----------------------------------------

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * The app's Sticks session (server, token, space, Pulsar token), handed
     * over while it runs, in the app's own private store, the same place the
     * app keeps its token. Empty: signed out, so no Reply box can send.
     * "forget" (a real sign-out) also drops the kept answers and chats, so
     * nothing goes out under the next account.
     */
    private fun saveSession(context: Context, args: Map<*, *>?) {
        val token = args?.get("token") as? String
        val edit = prefs(context).edit()
        if (token.isNullOrEmpty()) {
            edit.remove(KEY_SESSION)
            SticksNotes.unwatch(context)
            if (args?.get("forget") == true) {
                StickFaces.forget(context)
                // Signed out: no Reply box is left to send under the next account.
                val nm = NotificationManagerCompat.from(context)
                val shortcuts = mutableListOf<String>()
                for (k in prefs(context).all.keys) {
                    if (k.startsWith(CHAT)) {
                        nm.cancel(NOTIFY_CHANNEL, k.removePrefix(CHAT).hashCode())
                        shortcuts.add(SHORTCUT + k.removePrefix(CHAT))
                    }
                    if (k == KEY_WAITING || k == KEY_DECISIONS || k.startsWith(CHAT)) edit.remove(k)
                }
                nm.cancel(SUMMARY, 0)
                // The Sticks' conversations go too, so the next account sees none.
                NotifyLook.forget(context, shortcuts)
            }
        } else {
            val s = JSONObject().put("token", token)
            for (k in listOf("base", "space", "pulsar", "place")) (args[k] as? String)?.let { s.put(k, it) }
            // A look while the app is closed reads the open business alone.
            if (args["keep"] == true) session(context)?.let { old -> for (k in listOf("place", "places")) old.opt(k)?.let { s.put(k, it) } }
            (args["places"] as? Map<*, *>)?.let { places ->
                val others = JSONObject()
                for ((place, own) in places) if (place is String && own is Map<*, *>) others.put(place, JSONObject(own))
                s.put("places", others)
            }
            edit.putString(KEY_SESSION, s.toString())
            (args["background"] as? String)?.toLongOrNull()?.let { SticksNotes.watch(context, it) }
        }
        edit.apply()
    }

    private fun loadChat(context: Context, stickId: String): JSONObject? =
        prefs(context).getString(CHAT + stickId, null)?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun saveChat(context: Context, stickId: String, chat: JSONObject) {
        prefs(context).edit().putString(CHAT + stickId, chat.toString()).apply()
    }

    @Synchronized
    private fun keep(context: Context, id: String, stickId: String, place: String, text: String) {
        val all = prefs(context).getString(KEY_WAITING, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: JSONArray()
        all.put(JSONObject().put("id", id).put("stickId", stickId).put("place", place).put("text", text))
        prefs(context).edit().putString(KEY_WAITING, all.toString()).commit()
    }

    /** The answers that could not be sent, oldest first, handed to the app once. */
    @Synchronized
    private fun takeReplies(context: Context): List<Map<String, String>> {
        val all = prefs(context).getString(KEY_WAITING, null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()
        prefs(context).edit().remove(KEY_WAITING).commit()
        return (0 until all.length()).map { i ->
            val o = all.getJSONObject(i)
            mapOf("id" to o.optString("id"), "stickId" to o.optString("stickId"), "place" to o.optString("place"), "text" to o.optString("text"))
        }
    }

    /** Live working status: quiet, ongoing, no sound; says only who works. */
    private fun working(context: Context, id: String, title: String, body: String, channelName: String): Boolean {
        if (!allowed(context)) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(WORK_CHANNEL, channelName, NotificationManager.IMPORTANCE_LOW))
        }
        val n = NotificationCompat.Builder(context, WORK_CHANNEL)
            .setSmallIcon(smallIcon(context))
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(WORK_CHANNEL, id.hashCode(), n)
            true
        } catch (e: SecurityException) {
            false
        }
    }
}

/**
 * Each Stick's own drawing, head and shoulders, for the large picture of its notification (Ray, 2026-12-28: "But on
 * notification big one is possible to be the stick that's sending the message?"). The app draws it while it is open
 * (stick_notice_face.dart) and it is kept here, so it shows with the app closed too. Nothing kept, or not readable: the
 * app's logo, as before.
 *
 * One file for each Stick: whose, what it shows and which copy of the app drew it. After an update of the app all are drawn
 * again, and the old ones show until then.
 */
internal object StickFaces {
    private const val FOLDER = "stick_faces"

    private fun folder(context: Context) = File(context.noBackupFilesDir, FOLDER)

    private fun of(stickId: String): String =
        MessageDigest.getInstance("SHA-256").digest(stickId.toByteArray()).take(16).joinToString("") { "%02x".format(it) } + "."

    private fun file(context: Context, stickId: String, key: String): File {
        val copy = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        return File(folder(context), of(stickId) + key.filter { it.isLetterOrDigit() } + ".$copy.png")
    }

    /** The Sticks of [keys] (Stick to what its drawing shows) whose drawing isn't here. */
    fun wanted(context: Context, keys: Map<*, *>?): List<String> =
        keys.orEmpty().entries.mapNotNull { (id, key) -> (id as? String)?.takeIf { key is String && !file(context, id, key).exists() } }

    /** Keeps [png] in place of the Stick's older one. Written beside it first, so a half one is never read. */
    @Synchronized
    fun keep(context: Context, stickId: String, key: String, png: ByteArray?): Boolean = try {
        val to = file(context, stickId, key)
        val new = File(folder(context).apply { mkdirs() }, "new")
        if (stickId.isEmpty() || png == null || BitmapFactory.decodeByteArray(png, 0, png.size) == null) {
            false
        } else {
            new.writeBytes(png)
            new.renameTo(to).also { kept -> if (kept) all(context, stickId).filter { it != to }.forEach { it.delete() } }
        }
    } catch (e: Exception) {
        false
    }

    private fun all(context: Context, stickId: String): List<File> =
        of(stickId).let { whose -> folder(context).listFiles { f -> f.name.startsWith(whose) }.orEmpty().sortedByDescending { it.lastModified() } }

    /** For the phone to cut round or square: it shows the middle two thirds. */
    fun icon(context: Context, stickId: String): IconCompat? = try {
        all(context, stickId).firstNotNullOfOrNull { BitmapFactory.decodeFile(it.path) }?.let { IconCompat.createWithAdaptiveBitmap(it) }
    } catch (e: Exception) {
        null
    }

    /** Signed out: the next account sees none of them. */
    @Synchronized
    fun forget(context: Context) {
        folder(context).deleteRecursively()
    }
}

/**
 * The Reply box on a Stick's notification (see [SticksNotifyBridge]). Not
 * exported: only this app's own notification can reach it. Sends off the
 * main thread, so it also works when the app is closed.
 */
class SticksReplyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != SticksNotifyBridge.ACTION_REPLY) return
        val stickId = intent.getStringExtra(SticksNotifyBridge.EXTRA_STICK) ?: return
        val text = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(SticksNotifyBridge.REPLY_KEY)?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        val app = context.applicationContext
        val done = goAsync()
        Thread {
            try {
                SticksNotifyBridge.reply(app, stickId, text)
            } finally {
                done.finish()
            }
        }.start()
    }
}

/** Approve and Decline on a question's notification (see [SticksNotifyBridge.decide]). Not exported. */
class SticksDecideReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val yes = when (intent.action) {
            SticksNotifyBridge.ACTION_APPROVE -> true
            SticksNotifyBridge.ACTION_DECLINE -> false
            else -> return
        }
        val stickId = intent.getStringExtra(SticksNotifyBridge.EXTRA_STICK) ?: return
        SticksNotifyBridge.decide(context.applicationContext, stickId, intent.getStringExtra(SticksNotifyBridge.EXTRA_MESSAGE) ?: return, yes)
    }
}

package com.app.demo

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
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

    /** All Stick chats fold under one group in the shade. */
    private const val GROUP = "sticks.chats"
    private const val SUMMARY = "sticks.summary"

    internal const val ACTION_REPLY = "rokct.intent.action.STICK_REPLY"
    internal const val REPLY_KEY = "sticks_reply_text"
    internal const val EXTRA_STICK = "stickId"

    /** Known to this app's own notification only, so no other app can open a chat with a made-up tap. */
    internal const val EXTRA_TAP = "sticks_tap"

    /** The app's own private store: the session, each chat and the answers waiting. */
    private const val PREFS = "sticks_reply"
    private const val KEY_SESSION = "session"
    private const val KEY_WAITING = "waiting"
    private const val CHAT = "chat."
    private const val SHORTCUT = "stick."

    /** Messages a chat notification keeps (newest last). */
    private const val KEEP = 8

    /** The app's side of the channel, while it runs; null once it is gone. */
    @Volatile
    private var live: MethodChannel? = null

    @JvmStatic
    fun register(messenger: BinaryMessenger, activity: Activity) {
        val ch = MethodChannel(messenger, CHANNEL)
        live = ch
        SticksMeetingBridge.register(messenger, activity)
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "ask" -> result.success(ask(activity))
                "show" -> result.success(
                    show(
                        activity,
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
                    ),
                )
                "session" -> {
                    saveSession(activity, call.arguments as? Map<*, *>)
                    result.success(true)
                }
                "takeReplies" -> result.success(takeReplies(activity))
                "replySent" -> {
                    replySent(activity, call.argument<String>("stickId") ?: "")
                    result.success(true)
                }
                "working" -> result.success(
                    working(
                        activity,
                        id = call.argument<String>("id") ?: "",
                        title = call.argument<String>("title") ?: "",
                        body = call.argument<String>("body") ?: "",
                        channelName = call.argument<String>("channelName") ?: "Working",
                    ),
                )
                "blindOn" -> {
                    SticksBlindService.start(
                        activity,
                        call.argument<String>("title") ?: "Sticks",
                        call.argument<String>("body") ?: "",
                        call.argument<String>("channelName") ?: "Blind mode",
                    )
                    result.success(true)
                }
                "blindOff" -> {
                    SticksBlindService.stop(activity)
                    result.success(true)
                }
                "clear" -> {
                    val id = call.argument<String>("id") ?: ""
                    val nm = NotificationManagerCompat.from(activity)
                    nm.cancel(NOTIFY_CHANNEL, id.hashCode())
                    nm.cancel(WORK_CHANNEL, id.hashCode())
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }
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
        addMessage(chat, body, mine = false)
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

    /** The status-bar icon, as every app's notices use it (comms_sdk NotifyLook). */
    fun smallIcon(context: Context): Int = NotifyLook.smallIcon(context)

    /**
     * [stickId]'s chat as a conversation, in the look every app shares
     * (comms_sdk NotifyLook): the Stick's name heads it and the app logo
     * shows large. Returns the shortcut id, or null when it can't be made.
     */
    private fun conversation(context: Context, stickId: String, name: String, person: Person): String? =
        NotifyLook.conversation(context, SHORTCUT + stickId, name, person)

    private fun addMessage(chat: JSONObject, text: String, mine: Boolean) {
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
        all.put(JSONObject().put("text", text).put("at", System.currentTimeMillis()).put("mine", mine))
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
        val stick = Person.Builder().setName(chat.optString("sender")).setKey(stickId).build()
        val style = NotificationCompat.MessagingStyle(me)
        val title = chat.optString("title")
        // Each Stick is a conversation, in the look every app shares (comms_sdk
        // NotifyLook, Ray 2026-12-20): the phone shows the app's logo large with
        // the small icon at its corner, and the header names the Stick,
        // "Mandy · Sticks · now" (Ray, 2026-12-19). Without
        // one (an older phone, no launch intent), an ask's "Ada asks" heads it.
        val conversation = conversation(context, stickId, chat.optString("sender"), stick)
        if (conversation == null && title.isNotEmpty() && title != chat.optString("sender")) style.setConversationTitle(title)
        style.setGroupConversation(false)
        val messages = chat.optJSONArray("messages") ?: JSONArray()
        var last = ""
        for (i in 0 until messages.length()) {
            val m = messages.getJSONObject(i)
            last = m.optString("text")
            style.addMessage(last, m.optLong("at"), if (m.optBoolean("mine")) null else stick)
        }
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            it.putExtra(EXTRA_STICK, stickId).putExtra(EXTRA_TAP, chat.optString("tap"))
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
            .setGroup(GROUP)
            .setVisibility(if (showWork) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .apply {
                if (conversation != null) setShortcutId(conversation)
                if (open != null) setContentIntent(open)
                chat.optString("note").takeIf { it.isNotEmpty() }?.let { setSubText(it) }
                if (chat.optBoolean("canReply")) addAction(replyAction(context, chat))
            }
            .build()
        val summary = NotificationCompat.Builder(context, NOTIFY_CHANNEL)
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
            nm.notify(SUMMARY, 0, summary)
            true
        } catch (e: SecurityException) {
            false
        }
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
        val s = prefs(context).getString(KEY_SESSION, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
            ?.let { sessionOf(it, place) } ?: return false
        val base = s.optString("base").trimEnd('/')
        val token = s.optString("token")
        if (base.isEmpty() || token.isEmpty() || !base.startsWith("https://")) return false
        val body = JSONObject().put("json", JSONObject().put("botId", stickId).put("text", text).put("clientNonce", id))
        var c: HttpURLConnection? = null
        return try {
            c = (URL("$base/rpc/threads/send").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 4000
                readTimeout = 5000
                doOutput = true
                setRequestProperty("content-type", "application/json")
                setRequestProperty("origin", "rakazo://")
                setRequestProperty("authorization", "Bearer $token")
                s.optString("space").takeIf { it.isNotEmpty() }?.let { setRequestProperty("x-rakazo-space-id", it) }
                s.optString("pulsar").takeIf { it.isNotEmpty() }?.let { setRequestProperty("x-pulsar-token", it) }
            }
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            c.responseCode in 200..299
        } catch (e: Exception) {
            false
        } finally {
            c?.disconnect()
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
            if (args?.get("forget") == true) {
                // Signed out: no Reply box is left to send under the next account.
                val nm = NotificationManagerCompat.from(context)
                val shortcuts = mutableListOf<String>()
                for (k in prefs(context).all.keys) {
                    if (k.startsWith(CHAT)) {
                        nm.cancel(NOTIFY_CHANNEL, k.removePrefix(CHAT).hashCode())
                        shortcuts.add(SHORTCUT + k.removePrefix(CHAT))
                    }
                    if (k == KEY_WAITING || k.startsWith(CHAT)) edit.remove(k)
                }
                nm.cancel(SUMMARY, 0)
                // The Sticks' conversations go too, so the next account sees none.
                NotifyLook.forget(context, shortcuts)
            }
        } else {
            val s = JSONObject().put("token", token)
            for (k in listOf("base", "space", "pulsar", "place")) (args[k] as? String)?.let { s.put(k, it) }
            (args["places"] as? Map<*, *>)?.let { places ->
                val others = JSONObject()
                for ((place, own) in places) if (place is String && own is Map<*, *>) others.put(place, JSONObject(own))
                s.put("places", others)
            }
            edit.putString(KEY_SESSION, s.toString())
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

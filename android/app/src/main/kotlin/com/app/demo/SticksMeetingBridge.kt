package com.app.demo

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.app.ActivityCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import java.io.File

/**
 * The app's side of the meeting recorder (meeting_ears.dart). Registered by
 * SticksNotifyBridge. The recording belongs to [SticksMeetingService], not to
 * a page: it goes on when the page, or the whole app, is closed.
 */
object SticksMeetingBridge {
    private const val CHANNEL = "rokct.agent_sdk/sticks_meeting"
    private const val ASK_PERMISSION = 7315

    @JvmStatic
    fun register(messenger: BinaryMessenger, activity: Activity) {
        val ch = MethodChannel(messenger, CHANNEL)
        val main = Handler(Looper.getMainLooper())
        fun tell(what: String, with: Any?) = main.post { try { ch.invokeMethod(what, with) } catch (_: Exception) {} }
        SticksMeetingService.heard = { words, now -> tell("heard", mapOf("words" to words, "now" to now)) }
        SticksMeetingService.trouble = { why -> tell("trouble", why) }
        SticksMeetingService.ended = { id -> tell("ended", id) }
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                // Words from our own sound need Android 13.
                "possible" -> result.success(Build.VERSION.SDK_INT >= 33)
                // Whether the words can be written without internet; a phone that can still get the language is asked to.
                "offline" -> if (Build.VERSION.SDK_INT < 33) result.success(false) else {
                    MeetingWords.onPhone(activity, call.arguments as? String ?: "en-US", get = true) { tag, _ -> result.success(tag != null) }
                }
                // Left out of the phone's backup, so the sound never leaves the phone.
                "folder" -> result.success(File(activity.noBackupFilesDir, "meetings").path)
                "ask" -> {
                    if (!mayListen(activity)) ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.RECORD_AUDIO), ASK_PERMISSION)
                    result.success(null)
                }
                // While Android's own question is up, the app's window is not the one in front.
                "may" -> result.success(if (mayListen(activity)) "yes" else if (activity.hasWindowFocus()) "no" else "asking")
                "start" -> SticksMeetingService.start(
                    activity,
                    id = call.argument<String>("id")!!,
                    folder = File(call.argument<String>("folder")!!),
                    language = call.argument<String>("language") ?: "en-US",
                    title = call.argument<String>("title") ?: "Sticks",
                    body = call.argument<String>("body") ?: "",
                    stop = call.argument<String>("stop") ?: "Stop",
                    channelName = call.argument<String>("channelName") ?: "Meetings",
                    page = call.argument<Boolean>("page") ?: false,
                ) { result.success(it) }
                "status" -> {
                    val r = SticksMeetingService.recorder
                    result.success(if (r == null) null else mapOf("id" to SticksMeetingService.meeting, "seconds" to r.seconds, "words" to r.said, "offline" to r.withoutInternet))
                }
                "stop" -> SticksMeetingService.stop(activity) { result.success(null) }
                // An online meeting in our own page: whether this phone can hear one, and the ear put in the page
                // that shows now, before it opens the meeting.
                "pagePossible" -> result.success(Build.VERSION.SDK_INT >= 33 && SticksMeetingPage.possible)
                "hearPage" -> {
                    val page = pageIn(activity.window.decorView)
                    if (page != null) SticksMeetingPage.listen(page, (call.arguments as List<*>).map { "$it" }.toSet()) { SticksMeetingService.recorder?.push(it) }
                    result.success(page != null)
                }
                else -> result.notImplemented()
            }
        }
    }

    private fun pageIn(v: View): WebView? = when (v) {
        is WebView -> v
        is ViewGroup -> (0 until v.childCount).firstNotNullOfOrNull { pageIn(v.getChildAt(it)) }
        else -> null
    }

    private fun mayListen(activity: Activity) =
        ActivityCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
}

package com.app.demo

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.view.View
import io.flutter.embedding.android.FlutterFragment
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * Sticks voice as a real Android call.
 *
 * Blind mode asks for "start" when a voice session opens and "end" when it
 * closes. While it is open, Android sees an ongoing self-managed call (like
 * WhatsApp's), so a paired watch, earbuds or car kit carries the sound over
 * Bluetooth call audio and can hang up. A hang-up from any of those comes back
 * to Dart as "onEnded". Registered by MainActivity's OPTIONAL_BRIDGES.
 */
object SticksCallBridge {
    private const val CHANNEL = "rokct.agent_sdk/sticks_call"
    private const val ACCOUNT_ID = "sticks_voice"
    private var channel: MethodChannel? = null

    @JvmStatic
    fun register(messenger: BinaryMessenger, activity: Activity) {
        val ch = MethodChannel(messenger, CHANNEL)
        channel = ch
        ch.setMethodCallHandler { call, result ->
            when (call.method) {
                "start" -> result.success(start(activity, call.argument<String>("name") ?: "Sticks"))
                // Whether the call's sound is on the loudspeaker, so a reply
                // played into the call keeps that route.
                "speaker" -> result.success(SticksConnectionService.onSpeaker)
                "takeKeys" -> result.success(takeKeys(activity))
                "end" -> {
                    SticksConnectionService.endActive()
                    result.success(true)
                }
                else -> result.notImplemented()
            }
        }
    }

    /** Called by the connection when the call ends outside the app. */
    fun notifyEnded() {
        channel?.invokeMethod("onEnded", null)
    }

    /** Telecom refused the call: Dart keeps the voice on the phone speaker. */
    fun notifyFailed() {
        channel?.invokeMethod("onFailed", null)
    }

    /**
     * Android hands the volume keys to the view that has its focus. On a phone
     * that is used by touch no view gets it when an app opens, only once
     * somebody taps in a text field, so blind mode opened by itself never
     * heard a key (agent queue item 234).
     */
    private fun takeKeys(activity: Activity): Boolean =
        activity.findViewById<View>(FlutterFragment.FLUTTER_VIEW_ID)?.requestFocus() ?: false

    private fun start(context: Context, name: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        return try {
            val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            val handle = PhoneAccountHandle(
                ComponentName(context, SticksConnectionService::class.java),
                ACCOUNT_ID,
            )
            telecom.registerPhoneAccount(
                PhoneAccount.builder(handle, name)
                    .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                    .build(),
            )
            SticksConnectionService.callerName = name
            val extras = Bundle().apply {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            }
            SticksConnectionService.want {
                try {
                    telecom.placeCall(Uri.fromParts("sip", name, null), extras)
                } catch (e: Exception) {
                    SticksConnectionService.refused()
                    notifyFailed()
                }
            }
            true
        } catch (e: Exception) {
            // No MANAGE_OWN_CALLS, or the phone refuses: voice still works on
            // the phone speaker, just not through the watch.
            false
        }
    }
}

package com.app.demo

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.telephony.TelephonyManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel

/**
 * The phone's own dialer and contacts for telephony_sdk's dialer (agent queue item 870).
 *
 * A normal call is handed to the phone's dialer with the number filled in; the person presses Call there. So there is
 * no permission to place calls. Contacts and the list of calls are each read only after their owner said yes to them, and
 * stay in the app's memory. Google Play gives the list of calls only to the phone's main calling app, so the app takes that
 * permission out of the file it makes for the store; there "mayReadCalls" answers null and nobody is asked.
 * Registered through base_sdk's OPTIONAL_BRIDGES.
 */
object TelephonyDialerBridge {
    private const val CHANNEL = "rokct.telephony_sdk/dialer"
    private const val ASK = 0x5444
    private const val MOST_CALLS = 200

    private val main = Handler(Looper.getMainLooper())

    fun register(messenger: BinaryMessenger, activity: Activity) {
        MethodChannel(messenger, CHANNEL).setMethodCallHandler { call, result ->
            val number = call.argument<String>("number") ?: ""
            when (call.method) {
                "dial" -> result.success(
                    number.isNotBlank() && open(activity, Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null))),
                )
                "openCallList" -> result.success(
                    open(activity, Intent(Intent.ACTION_VIEW).setType(CallLog.Calls.CONTENT_TYPE)) ||
                        open(activity, Intent(Intent.ACTION_DIAL)),
                )
                "isEmergency" -> result.success(isEmergency(activity, number))
                "mayReadContacts" -> result.success(may(activity, Manifest.permission.READ_CONTACTS))
                "askForContacts" -> {
                    ask(activity, Manifest.permission.READ_CONTACTS, call.argument<Boolean>("again") == true)
                    result.success(null)
                }
                "contacts" -> read(result) { contacts(activity) }
                "mayReadCalls" -> result.success(
                    if (holds(activity, Manifest.permission.READ_CALL_LOG)) may(activity, Manifest.permission.READ_CALL_LOG) else null,
                )
                "askForCalls" -> {
                    if (holds(activity, Manifest.permission.READ_CALL_LOG)) {
                        ask(activity, Manifest.permission.READ_CALL_LOG, call.argument<Boolean>("again") == true)
                    }
                    result.success(null)
                }
                "calls" -> read(result) { calls(activity) }
                else -> result.notImplemented()
            }
        }
    }

    /** Away from the page, so a long list doesn't hold it up. */
    private fun read(result: MethodChannel.Result, rows: () -> List<Map<String, Any?>>) = Thread {
        val found = try {
            rows()
        } catch (e: Exception) {
            emptyList()
        }
        main.post { result.success(found) }
    }.start()

    /** False when nothing on this device can open it, as on a tablet without a dialer. */
    private fun open(activity: Activity, intent: Intent): Boolean = try {
        activity.startActivity(intent)
        true
    } catch (e: Exception) {
        false
    }

    private fun isEmergency(context: Context, number: String): Boolean {
        if (number.isBlank() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        return try {
            (context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager)?.isEmergencyNumber(number) == true
        } catch (e: Exception) {
            false
        }
    }

    private fun may(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** Whether this copy of the app names [permission] at all; the phone asks for no other. */
    private fun holds(context: Context, permission: String): Boolean = try {
        context.packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
            .requestedPermissions?.contains(permission) == true
    } catch (e: Exception) {
        false
    }

    /** Asks; when the phone won't ask any more, opens this app's page in its settings, where the owner can still say yes. */
    private fun ask(activity: Activity, permission: String, again: Boolean) {
        if (again && !ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)) {
            open(
                activity,
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
            )
        } else {
            ActivityCompat.requestPermissions(activity, arrayOf(permission), ASK)
        }
    }

    /** One row for each number of each contact. */
    private fun contacts(context: Context): List<Map<String, String>> {
        if (!may(context, Manifest.permission.READ_CONTACTS)) return emptyList()
        val out = mutableListOf<Map<String, String>>()
        context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            null,
            null,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE NOCASE ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0) ?: continue
                val number = c.getString(1) ?: continue
                out.add(mapOf("name" to name, "number" to number))
            }
        }
        return out
    }

    /** The newest calls, newest first. What was refused, blocked or went to voicemail is one that was missed. */
    private fun calls(context: Context): List<Map<String, Any?>> {
        if (!may(context, Manifest.permission.READ_CALL_LOG)) return emptyList()
        val out = mutableListOf<Map<String, Any?>>()
        context.contentResolver.query(
            CallLog.Calls.CONTENT_URI,
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.TYPE, CallLog.Calls.DATE),
            null,
            null,
            "${CallLog.Calls.DATE} DESC",
        )?.use { c ->
            while (c.moveToNext() && out.size < MOST_CALLS) {
                val kind = when (c.getInt(2)) {
                    CallLog.Calls.INCOMING_TYPE, CallLog.Calls.ANSWERED_EXTERNALLY_TYPE -> "incoming"
                    CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                    else -> "missed"
                }
                out.add(
                    mapOf(
                        "number" to (c.getString(0) ?: ""),
                        "name" to (c.getString(1) ?: ""),
                        "kind" to kind,
                        "at" to c.getLong(3),
                    ),
                )
            }
        }
        return out
    }
}

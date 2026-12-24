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
 * no permission to place calls, and none to read the call list, which Google Play gives only to an app that is the
 * phone's dialer itself. Contacts are read only after their owner said yes, and stay in the app's memory.
 * Registered through base_sdk's OPTIONAL_BRIDGES.
 */
object TelephonyDialerBridge {
    private const val CHANNEL = "rokct.telephony_sdk/dialer"
    private const val ASK = 0x5444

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
                "mayReadContacts" -> result.success(mayRead(activity))
                "askForContacts" -> {
                    ask(activity, call.argument<Boolean>("again") == true)
                    result.success(null)
                }
                "contacts" -> Thread {
                    val found = try {
                        contacts(activity)
                    } catch (e: Exception) {
                        emptyList()
                    }
                    main.post { result.success(found) }
                }.start()
                else -> result.notImplemented()
            }
        }
    }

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

    private fun mayRead(context: Context) =
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    /** Asks; when the phone won't ask any more, opens this app's page in its settings, where the owner can still say yes. */
    private fun ask(activity: Activity, again: Boolean) {
        if (again && !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.READ_CONTACTS)) {
            open(
                activity,
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)),
            )
        } else {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.READ_CONTACTS), ASK)
        }
    }

    /** One row for each number of each contact. */
    private fun contacts(context: Context): List<Map<String, String>> {
        if (!mayRead(context)) return emptyList()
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
}

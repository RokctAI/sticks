package com.app.demo

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telecom.CallAudioState
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import androidx.annotation.RequiresApi

/**
 * The self-managed call behind a Sticks voice session. Telecom routes its
 * audio to Bluetooth call audio when a headset or watch is connected.
 */
@RequiresApi(Build.VERSION_CODES.O)
class SticksConnectionService : ConnectionService() {
    companion object {
        var callerName: String = "Sticks"

        /** True while the call's sound is on the loudspeaker. */
        @Volatile var onSpeaker: Boolean = false
        private var active: Connection? = null

        /** Blind mode wants a call; Android was asked for one and hasn't made it yet. */
        private var wanted = false
        private var asked = false
        private var endedAt = 0L

        /**
         * Android keeps one call of ours at a time. Asked for a second one while the first is still there, it puts its
         * own question over the app ("Placing this call will end your Sticks call"), which blind mode can't be used
         * under (agent queue item 234). So the open call is kept, and a new one waits until the last has gone.
         */
        fun want(place: () -> Unit) {
            wanted = true
            if (active != null || asked) return
            asked = true
            val gone = endedAt + 1000 - SystemClock.elapsedRealtime()
            val go = Runnable {
                if (wanted) {
                    place()
                } else {
                    asked = false
                }
            }
            if (gone <= 0) go.run() else Handler(Looper.getMainLooper()).postDelayed(go, gone)
        }

        fun refused() {
            asked = false
        }

        fun endActive() {
            wanted = false
            val c = active ?: return
            active = null
            endedAt = SystemClock.elapsedRealtime()
            c.setDisconnected(DisconnectCause(DisconnectCause.LOCAL))
            c.destroy()
        }
    }

    override fun onCreateOutgoingConnection(
        account: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ): Connection {
        asked = false
        // Blind mode was left before Android had made the call.
        if (!wanted) return Connection.createCanceledConnection()
        val c = object : Connection() {
            private var routed = false

            // A self-managed call opens on the earpiece, so the Stick's voice
            // was too quiet to hear (Ray, 2026-11-28). With no watch, earbuds
            // or headset it goes to the loudspeaker; those keep the call.
            override fun onCallAudioStateChanged(state: CallAudioState?) {
                if (state == null) return
                onSpeaker = state.route == CallAudioState.ROUTE_SPEAKER
                if (routed) return
                routed = true
                val other = CallAudioState.ROUTE_BLUETOOTH or CallAudioState.ROUTE_WIRED_HEADSET
                if (state.supportedRouteMask and other == 0) {
                    onSpeaker = true
                    setAudioRoute(CallAudioState.ROUTE_SPEAKER)
                }
            }

            override fun onDisconnect() = hangUp(DisconnectCause.REMOTE)
            override fun onAbort() = hangUp(DisconnectCause.CANCELED)
            private fun hangUp(cause: Int) {
                onSpeaker = false
                if (active === this) active = null
                endedAt = SystemClock.elapsedRealtime()
                setDisconnected(DisconnectCause(cause))
                destroy()
                SticksCallBridge.notifyEnded()
            }
        }
        c.connectionProperties = Connection.PROPERTY_SELF_MANAGED
        c.audioModeIsVoip = true
        c.setAddress(request?.address, TelecomManager.PRESENTATION_ALLOWED)
        c.setCallerDisplayName(callerName, TelecomManager.PRESENTATION_ALLOWED)
        active = c
        c.setActive()
        return c
    }

    override fun onCreateOutgoingConnectionFailed(
        account: PhoneAccountHandle?,
        request: ConnectionRequest?,
    ) {
        refused()
        SticksCallBridge.notifyFailed()
    }
}

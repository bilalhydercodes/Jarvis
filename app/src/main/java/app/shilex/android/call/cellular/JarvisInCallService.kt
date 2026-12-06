package app.shilex.android.call.cellular

import android.app.Application
import android.os.Build
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.InCallService
import android.telecom.VideoProfile
import app.shilex.android.Diag
import app.shilex.android.call.engine.CallCoordinator

/**
 * Optional [InCallService] used ONLY if the user grants JARVIS the Default Phone (`ROLE_DIALER`)
 * role for testing [Call.answer] when OEMs block [android.telecom.TelecomManager.acceptRingingCall].
 * Never forces `ROLE_DIALER` and contains zero hidden APIs.
 */
class JarvisInCallService : InCallService() {
    private val callback = object : Call.Callback() {
        override fun onStateChanged(call: Call, state: Int) {
            val app = applicationContext as? Application ?: return
            val coordinator = CallCoordinator.get(app)
            when (state) {
                Call.STATE_RINGING -> {
                    val number = call.details?.handle?.schemeSpecificPart.orEmpty()
                    coordinator.onCellularRinging(number, source = "InCallService")
                }
                Call.STATE_ACTIVE -> coordinator.onCellularOffHook(source = "InCallService")
                Call.STATE_DISCONNECTED -> coordinator.onCellularIdle(source = "InCallService")
                else -> Unit
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        (applicationContext as? Application)?.let { CallCoordinator.get(it).onInCallServiceBound(true) }
        Diag.i("incall: service bound")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        activeCall?.unregisterCallback(callback)
        activeCall = null
        (applicationContext as? Application)?.let { CallCoordinator.get(it).onInCallServiceBound(false) }
        super.onDestroy()
    }

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        activeCall?.unregisterCallback(callback)
        activeCall = call
        call.registerCallback(callback)
        val app = applicationContext as? Application ?: return
        val number = call.details?.handle?.schemeSpecificPart.orEmpty()
        @Suppress("DEPRECATION")
        val state = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) call.details.state else call.state
        if (state == Call.STATE_RINGING) {
            CallCoordinator.get(app).onCellularRinging(number, source = "InCallService")
        } else if (state == Call.STATE_ACTIVE) {
            CallCoordinator.get(app).onCellularOffHook(source = "InCallService")
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        call.unregisterCallback(callback)
        if (activeCall === call) {
            activeCall = null
            (applicationContext as? Application)?.let { CallCoordinator.get(it).onCellularIdle(source = "InCallService") }
        }
    }

    fun answerCurrentCall(): Boolean {
        val call = activeCall ?: return false
        return runCatching {
            call.answer(VideoProfile.STATE_AUDIO_ONLY)
            true
        }.getOrDefault(false)
    }

    fun setSpeakerRoute(on: Boolean): Boolean = runCatching {
        @Suppress("DEPRECATION")
        setAudioRoute(if (on) CallAudioState.ROUTE_SPEAKER else CallAudioState.ROUTE_EARPIECE)
        true
    }.getOrDefault(false)

    fun disconnectCurrentCall(): Boolean {
        val call = activeCall ?: return false
        return runCatching {
            call.disconnect()
            true
        }.getOrDefault(false)
    }

    companion object {
        @Volatile var instance: JarvisInCallService? = null
            private set
        @Volatile private var activeCall: Call? = null
    }
}

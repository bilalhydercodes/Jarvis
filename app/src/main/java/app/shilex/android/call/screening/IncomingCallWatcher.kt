package app.shilex.android.call.screening

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import app.shilex.android.Diag
import app.shilex.android.call.engine.CallCoordinator

/**
 * Observes cellular call state (`RINGING` / `OFFHOOK` / `IDLE`) using public [TelephonyManager] APIs
 * (Android 10-16) when the user explicitly opts into the Experimental Speakerphone Cellular PoC.
 */
class IncomingCallWatcher(private val context: Context) {
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private var started = false
    private var api31Callback: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null
    @Volatile private var lastNumber: String = ""

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (started) return true
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val app = context.applicationContext as? android.app.Application ?: return false
        val coordinator = CallCoordinator.get(app)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleState(coordinator, state, lastNumber)
                }
            }
            val ok = runCatching {
                telephony?.registerTelephonyCallback(context.mainExecutor, cb)
                api31Callback = cb
                true
            }.onFailure {
                Diag.w("call-watch: registerTelephonyCallback failed (${it.javaClass.simpleName})")
            }.getOrDefault(false)
            started = ok
            return ok
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    if (!phoneNumber.isNullOrBlank()) lastNumber = phoneNumber
                    handleState(coordinator, state, lastNumber)
                }
            }
            @Suppress("DEPRECATION")
            val ok = runCatching {
                telephony?.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyListener = listener
                true
            }.getOrDefault(false)
            started = ok
            return ok
        }
    }

    fun stop() {
        if (!started) return
        started = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            api31Callback?.let { runCatching { telephony?.unregisterTelephonyCallback(it) } }
            api31Callback = null
        } else {
            @Suppress("DEPRECATION")
            legacyListener?.let { runCatching { telephony?.listen(it, PhoneStateListener.LISTEN_NONE) } }
            legacyListener = null
        }
    }

    private fun handleState(coordinator: CallCoordinator, state: Int, number: String) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> coordinator.onCellularRinging(number)
            TelephonyManager.CALL_STATE_OFFHOOK -> coordinator.onCellularOffHook()
            TelephonyManager.CALL_STATE_IDLE -> {
                lastNumber = ""
                coordinator.onCellularIdle()
            }
        }
    }
}

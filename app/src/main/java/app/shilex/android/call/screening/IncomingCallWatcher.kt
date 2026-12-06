package app.shilex.android.call.screening

import android.Manifest
import android.annotation.SuppressLint
import android.app.Application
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
 * (Android 10-16) and reports exact registration status & errors to [CallCoordinator].
 */
class IncomingCallWatcher(private val context: Context) {
    data class StartResult(
        val registered: Boolean,
        val method: String,
        val error: String? = null,
    )

    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private var started = false
    private var api31Callback: TelephonyCallback? = null
    @Suppress("DEPRECATION")
    private var legacyListener: PhoneStateListener? = null
    @Volatile private var lastNumber: String = ""

    @SuppressLint("MissingPermission")
    fun start(): StartResult {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            started = false
            return StartResult(false, "None", "READ_PHONE_STATE permission not granted.")
        }
        val app = context.applicationContext as? Application
            ?: return StartResult(false, "None", "Application context unavailable.")
        val tm = telephony ?: return StartResult(false, "None", "TelephonyManager unavailable.")
        val coordinator = CallCoordinator.get(app)

        if (started) {
            val method = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "TelephonyCallback (API 31+)" else "PhoneStateListener"
            return StartResult(true, method, null)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                override fun onCallStateChanged(state: Int) {
                    handleState(coordinator, state, lastNumber, "TelephonyCallback")
                }
            }
            return try {
                tm.registerTelephonyCallback(context.mainExecutor, cb)
                api31Callback = cb
                started = true
                Diag.i("call-watch: registered TelephonyCallback")
                StartResult(true, "TelephonyCallback (API 31+)", null)
            } catch (t: Throwable) {
                started = false
                Diag.w("call-watch: registerTelephonyCallback failed (${t.javaClass.simpleName})")
                StartResult(false, "TelephonyCallback (API 31+)", "${t.javaClass.simpleName}: ${t.message}")
            }
        } else {
            @Suppress("DEPRECATION")
            val listener = object : PhoneStateListener() {
                @Deprecated("Deprecated in Java")
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    if (!phoneNumber.isNullOrBlank()) lastNumber = phoneNumber
                    handleState(coordinator, state, lastNumber, "PhoneStateListener")
                }
            }
            return try {
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
                legacyListener = listener
                started = true
                Diag.i("call-watch: registered PhoneStateListener")
                StartResult(true, "PhoneStateListener", null)
            } catch (t: Throwable) {
                started = false
                StartResult(false, "PhoneStateListener", "${t.javaClass.simpleName}: ${t.message}")
            }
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

    private fun handleState(coordinator: CallCoordinator, state: Int, number: String, source: String) {
        when (state) {
            TelephonyManager.CALL_STATE_RINGING -> coordinator.onCellularRinging(number, source)
            TelephonyManager.CALL_STATE_OFFHOOK -> coordinator.onCellularOffHook(source)
            TelephonyManager.CALL_STATE_IDLE -> {
                lastNumber = ""
                coordinator.onCellularIdle(source)
            }
        }
    }
}

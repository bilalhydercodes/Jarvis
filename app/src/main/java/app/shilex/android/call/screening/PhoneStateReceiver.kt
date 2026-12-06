package app.shilex.android.call.screening

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import app.shilex.android.Diag
import app.shilex.android.call.engine.CallCoordinator

/**
 * Manifest-registered receiver for `android.intent.action.PHONE_STATE`.
 * Ensures incoming SIM call transitions wake JARVIS even when the app is in the background,
 * swiped away, or the screen is locked (when READ_PHONE_STATE is granted).
 */
class PhoneStateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val app = context.applicationContext as? Application ?: return
        val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        @Suppress("DEPRECATION")
        val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER).orEmpty()
        val coordinator = CallCoordinator.get(app)
        Diag.i("phone-state-rx: $stateStr")
        when (stateStr) {
            TelephonyManager.EXTRA_STATE_RINGING -> coordinator.onCellularRinging(number, source = "PhoneStateReceiver")
            TelephonyManager.EXTRA_STATE_OFFHOOK -> coordinator.onCellularOffHook(source = "PhoneStateReceiver")
            TelephonyManager.EXTRA_STATE_IDLE -> coordinator.onCellularIdle(source = "PhoneStateReceiver")
        }
    }
}

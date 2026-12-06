package app.shilex.android.call.screening

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.Call
import android.telecom.CallScreeningService
import androidx.core.content.ContextCompat
import app.shilex.android.Diag
import app.shilex.android.call.engine.CallCoordinator
import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallHandlingMode
import app.shilex.android.call.rules.CallInstructionStore
import app.shilex.android.call.rules.InstructionResolver
import app.shilex.android.data.Settings
import app.shilex.android.tools.ContactsReader

/**
 * Official Android 10+ `CallScreeningService` (`ROLE_CALL_SCREENING`).
 * Evaluates "Teach JARVIS" rules and Never-Answer directives before the phone rings.
 * Note: Android does not expose call audio to CallScreeningService; it handles pre-ring
 * screening & rejection only without needing root or `ROLE_DIALER`.
 */
class JarvisCallScreeningService : CallScreeningService() {

    override fun onScreenCall(callDetails: Call.Details) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            respondToCall(callDetails, CallResponse.Builder().build())
            return
        }
        val settings = Settings(this)
        val paused = settings.callPausedUntilMillis > System.currentTimeMillis()
        if (!settings.callAssistantEnabled || paused) {
            respondToCall(callDetails, CallResponse.Builder().build())
            return
        }

        val number = callDetails.handle?.schemeSpecificPart.orEmpty()
        val contact = resolveContact(this, number)
        val isSaved = contact != null
        val displayName = contact ?: ""
        val initialClass = CallClassifier.classify(
            CallClassifier.Signals(
                callerName = displayName,
                isSavedContact = isSaved,
            ),
        )
        val rules = CallInstructionStore(this).all(includeExpired = false)
        val policy = InstructionResolver.resolve(
            all = rules,
            callerName = displayName,
            callerNumber = number,
            category = initialClass.category,
            userContext = settings.callUserContext,
        )

        if (policy.shouldNeverAnswer) {
            Diag.i("call-screen: never-answer rule matched; rejecting silently")
            respondToCall(
                callDetails,
                CallResponse.Builder()
                    .setDisallowCall(true)
                    .setRejectCall(true)
                    .setSkipNotification(true)
                    .build(),
            )
            return
        }

        val mode = runCatching { CallHandlingMode.valueOf(settings.callHandlingMode) }
            .getOrDefault(CallHandlingMode.UNKNOWN_ONLY)
        val shouldHandle = shouldHandleCall(mode, isSaved, policy.matchedInstructions.isNotEmpty(), policy.forceHandleAll)

        if (shouldHandle && settings.speakerphonePocEnabled) {
            CallCoordinator.get(application).onCellularIncomingHint(
                callerName = displayName,
                callerNumber = number,
                isSavedContact = isSaved,
                initialCategory = initialClass.category,
            )
        }
        respondToCall(callDetails, CallResponse.Builder().build())
    }

    companion object {
        fun shouldHandleCall(
            mode: CallHandlingMode,
            isSavedContact: Boolean,
            hasMatchedRule: Boolean,
            forceAll: Boolean,
        ): Boolean = when {
            mode == CallHandlingMode.OFF -> false
            forceAll -> true
            mode == CallHandlingMode.ALL_INCOMING -> true
            mode == CallHandlingMode.UNANSWERED_ONLY -> true
            mode == CallHandlingMode.UNKNOWN_ONLY -> !isSavedContact || hasMatchedRule
            mode == CallHandlingMode.SELECTED_CONTACTS -> hasMatchedRule
            else -> false
        }

        fun resolveContact(context: Context, number: String): String? {
            if (number.isBlank()) return null
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                return null
            }
            val targetDigits = number.filter(Char::isDigit).takeLast(10)
            if (targetDigits.length < 6) return null
            return runCatching {
                val uri = android.net.Uri.withAppendedPath(
                    android.provider.ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                    android.net.Uri.encode(number),
                )
                context.contentResolver.query(
                    uri,
                    arrayOf(android.provider.ContactsContract.PhoneLookup.DISPLAY_NAME),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
            }.getOrNull()
        }
    }
}

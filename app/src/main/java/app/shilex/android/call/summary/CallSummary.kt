package app.shilex.android.call.summary

import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallTransport
import app.shilex.android.call.model.CallTurn
import app.shilex.android.call.model.CallUrgency

/**
 * Post-call structured summary stored privately on device.
 * Raw audio is never stored by default, and [retainedTranscript] stays empty unless the user opts in.
 */
data class CallSummary(
    val id: String,
    val callerName: String,
    val callerNumber: String,
    val category: CallCategory,
    val urgency: CallUrgency,
    val reason: String,
    val conciseSummary: String,
    val importantDetails: Map<String, String>,
    val requestedActions: List<String>,
    val callbackRecommendation: String,
    val deadlines: List<String>,
    val durationSeconds: Long,
    val transport: CallTransport,
    val aiConsentObtained: Boolean,
    val takenOverByOwner: Boolean,
    val quotaFallbackUsed: Boolean,
    val timestampMillis: Long = System.currentTimeMillis(),
    val retainedTranscript: List<CallTurn> = emptyList(),
)

/** Urgent alert surfaced when a handled call is classified as EMERGENCY or triggers emergency Teach rule. */
data class EmergencyCallAlert(
    val id: String,
    val callerLabel: String,
    val callerNumber: String,
    val reason: String,
    val atMillis: Long = System.currentTimeMillis(),
    val acknowledged: Boolean = false,
)

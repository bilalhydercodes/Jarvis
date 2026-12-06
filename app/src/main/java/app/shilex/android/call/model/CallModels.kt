package app.shilex.android.call.model

/** Semantic caller category used by screening, Teach JARVIS, and call summaries. */
enum class CallCategory(val label: String) {
    FAMILY("Family"),
    FRIENDS("Friends"),
    COLLEGE("College"),
    RECRUITMENT("Recruitment"),
    BUSINESS("Business"),
    DELIVERY("Delivery"),
    PROMOTIONAL("Promotional"),
    SUSPECTED_SCAM("Suspected scam"),
    EMERGENCY("Emergency"),
    UNKNOWN("Unknown");

    /** Important categories must never be auto-rejected solely on AI classification. */
    val protectedFromAutoReject: Boolean
        get() = this == FAMILY || this == FRIENDS || this == COLLEGE ||
            this == RECRUITMENT || this == BUSINESS || this == EMERGENCY
}

enum class CallUrgency(val label: String) {
    LOW("Low"),
    MEDIUM("Medium"),
    HIGH("High"),
    EMERGENCY("Emergency"),
}

/**
 * How an incoming call reaches JARVIS. Kept explicit so simulated or experimental modes are
 * never misreported as full cellular carrier audio integration.
 */
enum class CallTransport(val label: String, val supportsRealTakeover: Boolean) {
    /** Offline/single-phone test mode. Takeover is unavailable because no real caller leg exists. */
    SIMULATOR("Test Simulator", supportsRealTakeover = false),

    /** Zero-cost serverless P2P audio call between two Android phones over Wi-Fi/hotspot/LAN. */
    DIRECT_P2P("Direct P2P Call (Zero-Cost)", supportsRealTakeover = true),

    /** Experimental speakerphone acoustic coupling during a real SIM call (device-HAL dependent). */
    SPEAKERPHONE_POC("Experimental Speakerphone (Cellular)", supportsRealTakeover = true),
}

enum class CallHandlingMode(val label: String, val detail: String) {
    OFF("Off", "JARVIS does not screen or handle incoming calls."),
    UNKNOWN_ONLY("Unknown callers only", "Only numbers not saved in your contacts are handled."),
    SELECTED_CONTACTS("Selected contacts & rules", "Only callers matching your Teach JARVIS rules are handled."),
    UNANSWERED_ONLY("Unanswered / delayed", "Rings normally first; JARVIS steps in after your delay."),
    ALL_INCOMING("All incoming calls", "All callers except your Never-Answer list are handled."),
}

enum class CallSessionState(val label: String, val terminal: Boolean = false) {
    IDLE("Idle", terminal = true),
    RINGING("Ringing"),
    DELAY_WAITING("Waiting to answer"),
    ANSWERING("Answering"),
    CONSENT_DISCLOSURE("AI disclosure & consent"),
    ACTIVE_AI("AI speaking with caller"),
    USER_TAKEOVER("Owner took over call"),
    ENDING("Ending call"),
    SUMMARIZING("Generating summary"),
    COMPLETED("Completed", terminal = true),
    FAILED("Failed", terminal = true),
}

enum class CallSpeaker { CALLER, JARVIS, OWNER_NOTE, SYSTEM }

data class CallTurn(
    val speaker: CallSpeaker,
    val text: String,
    val atMillis: Long = System.currentTimeMillis(),
)

data class LiveCallSnapshot(
    val callId: String,
    val callerName: String,
    val callerNumber: String,
    val isSavedContact: Boolean,
    val transport: CallTransport,
    val state: CallSessionState,
    val category: CallCategory,
    val urgency: CallUrgency,
    val currentIntention: String,
    val aiStatus: String,
    val connectionStatus: String,
    val detectedLanguage: String,
    val consentObtained: Boolean,
    val monitorMuted: Boolean,
    val startedAtMillis: Long,
    val transcript: List<CallTurn>,
    val capturedDetails: Map<String, String>,
    val quotaExhausted: Boolean = false,
    val securityNotice: String? = null,
)

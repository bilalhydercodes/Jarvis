package app.shilex.android.call.cellular

/**
 * Real-time diagnostic state for physical cellular call answering & audio verification.
 * Every step is tracked separately so API invocation is never mistaken for actual call connection
 * or remote caller audio delivery.
 */
data class CallDiagnostics(
    val readPhoneStateGranted: Boolean = false,
    val answerCallsGranted: Boolean = false,
    val recordAudioGranted: Boolean = false,
    val callScreeningRoleHeld: Boolean = false,
    val defaultDialerRoleHeld: Boolean = false,
    val watcherRegistered: Boolean = false,
    val watcherMethod: String = "Not started",
    val watcherError: String? = null,
    val inCallServiceBound: Boolean = false,
    val incomingCallDetected: Boolean = false,
    val incomingSource: String = "",
    val answerTimerStarted: Boolean = false,
    val answerTimerSecondsLeft: Int = 0,
    val answerApiInvoked: Boolean = false,
    val answerApiMethod: String = "",
    val actualCallConnected: Boolean = false,
    val speakerphoneActivated: Boolean = false,
    val microphoneAudioAvailable: Boolean = false,
    val micNonZeroPercent: Int = 0,
    val geminiConnected: Boolean = false,
    val aiAudioGenerated: Boolean = false,
    val aiAudioChunksPlayed: Int = 0,
    val remoteCallerHeardAi: Boolean? = null,
    val exactFailureReason: String? = null,
    val updatedAtMillis: Long = System.currentTimeMillis(),
) {
    fun resetCallSteps(): CallDiagnostics = copy(
        incomingCallDetected = false,
        incomingSource = "",
        answerTimerStarted = false,
        answerTimerSecondsLeft = 0,
        answerApiInvoked = false,
        answerApiMethod = "",
        actualCallConnected = false,
        speakerphoneActivated = false,
        microphoneAudioAvailable = false,
        micNonZeroPercent = 0,
        geminiConnected = false,
        aiAudioGenerated = false,
        aiAudioChunksPlayed = 0,
        remoteCallerHeardAi = null,
        exactFailureReason = null,
        updatedAtMillis = System.currentTimeMillis(),
    )
}

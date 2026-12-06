package app.shilex.android.call.cellular

/**
 * Diagnostic report captured during an Experimental Speakerphone Cellular PoC test.
 * Never logs caller speech or personal numbers; strictly technical audio/HAL measurements.
 */
data class HardwareTestReport(
    val timestampMillis: Long = System.currentTimeMillis(),
    val androidApiLevel: Int,
    val deviceManufacturer: String,
    val deviceModel: String,
    val audioSourceUsed: String,
    val audioUsageUsed: String,
    val autoAnswerAttempted: Boolean,
    val autoAnswerSucceeded: Boolean,
    val speakerphoneActivated: Boolean,
    val audioRecordInitialized: Boolean,
    val totalFramesRead: Int,
    val nonZeroFrames: Int,
    val maxRawMicRms: Int,
    val maxCleanedMicRms: Int,
    val speexAecActive: Boolean,
    val audioTrackPlayedChunks: Int,
    val hardwareBlockerDetected: String?,
    /** Filled manually by the tester during two-phone testing (Phone A <-> Phone B). */
    val phoneAHeardAiVoice: Boolean? = null,
    val phoneBHearCallerVoice: Boolean? = null,
) {
    val nonZeroCaptureRatio: Float
        get() = if (totalFramesRead <= 0) 0f else nonZeroFrames.toFloat() / totalFramesRead.toFloat()
}

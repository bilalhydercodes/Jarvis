package app.shilex.android.ui.call

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import app.shilex.android.assistant.Languages
import app.shilex.android.call.cellular.CallDiagnostics
import app.shilex.android.call.cellular.HardwareTestReport
import app.shilex.android.call.engine.CallCoordinator
import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallHandlingMode
import app.shilex.android.call.model.LiveCallSnapshot
import app.shilex.android.call.rules.CallInstruction
import app.shilex.android.call.rules.CallInstructionStore
import app.shilex.android.call.rules.InstructionResolver
import app.shilex.android.call.rules.TeachParser
import app.shilex.android.call.summary.CallSummary
import app.shilex.android.call.summary.EmergencyCallAlert
import app.shilex.android.call.voip.DirectP2pCallTransport
import app.shilex.android.data.KeyVault
import app.shilex.android.data.LiveModels
import app.shilex.android.data.QuotaCircuitBreaker
import app.shilex.android.data.Settings
import kotlinx.coroutines.flow.StateFlow

/** ViewModel connecting JARVIS Call Assistant engine, Teach rules, P2P, and PoC UI. */
class CallViewModel(app: Application) : AndroidViewModel(app) {
    private val settings = Settings(app)
    private val vault = KeyVault(app)
    private val instructionStore = CallInstructionStore(app)
    private val coordinator = CallCoordinator.get(app)

    val liveCall: StateFlow<LiveCallSnapshot?> = coordinator.liveCall
    val summaries: StateFlow<List<CallSummary>> = coordinator.summaries
    val alerts: StateFlow<List<EmergencyCallAlert>> = coordinator.alerts
    val lastHardwareReport: StateFlow<HardwareTestReport?> = coordinator.lastHardwareReport
    val healthReport: StateFlow<CallCoordinator.HealthCheckReport?> = coordinator.healthReport
    val diagnostics: StateFlow<CallDiagnostics> = coordinator.diagnostics
    val p2pStatus: StateFlow<DirectP2pCallTransport.Status> = coordinator.p2p.status

    var assistantEnabled by mutableStateOf(settings.callAssistantEnabled)
        private set
    var pausedUntilMillis by mutableStateOf(settings.callPausedUntilMillis)
        private set
    var handlingMode by mutableStateOf(
        runCatching { CallHandlingMode.valueOf(settings.callHandlingMode) }.getOrDefault(CallHandlingMode.UNKNOWN_ONLY),
    )
        private set
    var answerDelaySeconds by mutableIntStateOf(settings.callAnswerDelaySeconds)
        private set
    var userContext by mutableStateOf(settings.callUserContext)
        private set
    var speakerphonePocEnabled by mutableStateOf(settings.speakerphonePocEnabled)
        private set
    var pocAudioSource by mutableStateOf(settings.pocAudioSource)
        private set
    var pocAudioUsage by mutableStateOf(settings.pocAudioUsage)
        private set
    var strictFreeTierOnly by mutableStateOf(settings.strictFreeTierOnly)
        private set
    var maxCallDurationSeconds by mutableIntStateOf(settings.callMaxDurationSeconds)
        private set
    var retainAudio by mutableStateOf(settings.retainCallAudio)
        private set
    var retainTranscript by mutableStateOf(settings.retainFullTranscript)
        private set
    var callVoice by mutableStateOf(settings.callVoice)
        private set
    var callLanguage by mutableStateOf(settings.callLanguage)
        private set

    var instructions by mutableStateOf(instructionStore.all(includeExpired = true))
        private set
    var conflicts by mutableStateOf(InstructionResolver.detectConflicts(instructionStore.all(includeExpired = false)))
        private set

    fun hasGeminiKey(): Boolean = vault.read(KeyVault.GEMINI_KEY) != null
    fun currentFreeTierModel(): String = LiveModels.current(strictFreeTier = strictFreeTierOnly)
    fun quotaState(): QuotaCircuitBreaker.State = QuotaCircuitBreaker.current()
    fun resetQuotaBreaker() = QuotaCircuitBreaker.reset()

    fun setCallAssistantEnabled(enabled: Boolean) {
        assistantEnabled = enabled
        settings.callAssistantEnabled = enabled
        if (!enabled) coordinator.endActiveCall("Assistant turned off")
        coordinator.syncCellularWatcher()
    }

    fun pauseForMinutes(minutes: Int) {
        val until = System.currentTimeMillis() + minutes * 60_000L
        pausedUntilMillis = until
        settings.callPausedUntilMillis = until
        coordinator.syncCellularWatcher()
    }

    fun clearPause() {
        pausedUntilMillis = 0L
        settings.callPausedUntilMillis = 0L
        coordinator.syncCellularWatcher()
    }

    fun updateHandlingMode(mode: CallHandlingMode) {
        handlingMode = mode
        settings.callHandlingMode = mode.name
    }

    fun setAnswerDelay(seconds: Int) {
        answerDelaySeconds = seconds.coerceIn(0, 30)
        settings.callAnswerDelaySeconds = answerDelaySeconds
    }

    fun updateUserContext(ctx: String) {
        userContext = ctx
        settings.callUserContext = ctx
    }

    fun setSpeakerphonePoc(enabled: Boolean) {
        speakerphonePocEnabled = enabled
        settings.speakerphonePocEnabled = enabled
        coordinator.syncCellularWatcher()
    }

    fun setAudioProbe(source: String, usage: String) {
        pocAudioSource = source
        pocAudioUsage = usage
        settings.pocAudioSource = source
        settings.pocAudioUsage = usage
    }

    fun setStrictFreeTier(strict: Boolean) {
        strictFreeTierOnly = strict
        settings.strictFreeTierOnly = strict
    }

    fun setMaxCallDuration(seconds: Int) {
        maxCallDurationSeconds = seconds.coerceIn(30, 300)
        settings.callMaxDurationSeconds = maxCallDurationSeconds
    }

    fun setPrivacyRetention(audio: Boolean, transcript: Boolean) {
        retainAudio = audio
        retainTranscript = transcript
        settings.retainCallAudio = audio
        settings.retainFullTranscript = transcript
    }

    fun setVoiceAndLanguage(voiceName: String, langCode: String) {
        callVoice = voiceName
        callLanguage = Languages.normalize(langCode)
        settings.callVoice = callVoice
        settings.callLanguage = callLanguage
    }

    fun addTeachInstruction(rawText: String): String? = when (val parsed = TeachParser.parse(rawText)) {
        is TeachParser.ParseResult.Rejected -> parsed.reason
        is TeachParser.ParseResult.Parsed -> {
            if (!instructionStore.addOrUpdate(parsed.instruction)) {
                "Instructions cannot store passwords, PINs, OTPs, or cards."
            } else {
                refreshInstructions()
                null
            }
        }
    }

    fun updateInstructionText(rule: CallInstruction, newText: String): String? =
        when (val parsed = TeachParser.parse(newText)) {
            is TeachParser.ParseResult.Rejected -> parsed.reason
            is TeachParser.ParseResult.Parsed -> {
                instructionStore.addOrUpdate(parsed.instruction.copy(id = rule.id, createdAtMillis = rule.createdAtMillis))
                refreshInstructions()
                null
            }
        }

    fun toggleInstruction(id: String, enabled: Boolean) {
        instructionStore.setEnabled(id, enabled)
        refreshInstructions()
    }

    fun deleteInstruction(id: String) {
        instructionStore.delete(id)
        refreshInstructions()
    }

    fun seedStarterInstructions() {
        instructionStore.seedDefaultsIfEmpty()
        refreshInstructions()
    }

    fun refreshInstructions() {
        instructionStore.pruneExpired()
        instructions = instructionStore.all(includeExpired = true)
        conflicts = InstructionResolver.detectConflicts(instructionStore.all(includeExpired = false))
    }

    fun startSimulatedCall(callerName: String, number: String, category: CallCategory, openingLine: String = "") =
        coordinator.startSimulatedCall(callerName, number, category, openingLine)

    fun sendSimulatedCallerSpeech(text: String) = coordinator.sendSimulatedCallerText(text)
    fun sendOwnerInstruction(text: String): String? = coordinator.sendOwnerLiveInstruction(text)
    fun toggleMuteMonitor() = coordinator.toggleMuteMonitor()
    fun takeOverCall(): String? = coordinator.takeOverCall()
    fun endActiveCall() = coordinator.endActiveCall("Ended from monitor")
    fun startP2pReceiver(deviceLabel: String = "JARVIS-PhoneB") = coordinator.p2p.startReceiverServer(deviceLabel)
    fun stopP2pReceiver() = coordinator.p2p.stopServer()
    fun startP2pDiscovery() = coordinator.p2p.startDiscovery()
    fun placeP2pCall(host: String, port: Int, callerName: String) = coordinator.p2p.placeCall(host, port, callerName)
    fun hangUpP2pCaller() = coordinator.p2p.hangUp()
    fun recordTwoPhoneCheck(a: Boolean?, b: Boolean?) = coordinator.updateTwoPhoneManualResult(a, b)
    fun setRemoteCallerHeardAi(heard: Boolean) = coordinator.setRemoteCallerHeardAi(heard)
    fun syncCellularWatcherNow() {
        coordinator.syncCellularWatcher()
        coordinator.runHealthCheck()
    }
    fun runHealthCheck() = coordinator.runHealthCheck()
    fun deleteSummary(id: String) = coordinator.deleteSummary(id)
    fun clearAllCallData() = coordinator.clearAllCallHistory()
    fun acknowledgeEmergency(id: String) = coordinator.acknowledgeEmergency(id)
}

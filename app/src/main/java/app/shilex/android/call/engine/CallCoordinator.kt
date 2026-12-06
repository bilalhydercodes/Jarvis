package app.shilex.android.call.engine

import android.Manifest
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.shilex.android.Branding
import app.shilex.android.Diag
import app.shilex.android.MainActivity
import app.shilex.android.R
import app.shilex.android.audio.Speaker
import app.shilex.android.call.cellular.CallDiagnostics
import app.shilex.android.call.cellular.HardwareTestReport
import app.shilex.android.call.cellular.JarvisInCallService
import app.shilex.android.call.cellular.SpeakerphoneCallBridge
import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallHandlingMode
import app.shilex.android.call.model.CallSessionState
import app.shilex.android.call.model.CallSpeaker
import app.shilex.android.call.model.CallTransport
import app.shilex.android.call.model.CallTurn
import app.shilex.android.call.model.CallUrgency
import app.shilex.android.call.model.LiveCallSnapshot
import app.shilex.android.call.rules.CallInstructionStore
import app.shilex.android.call.rules.InstructionResolver
import app.shilex.android.call.rules.ResolvedCallPolicy
import app.shilex.android.call.screening.CallClassifier
import app.shilex.android.call.screening.IncomingCallWatcher
import app.shilex.android.call.screening.JarvisCallScreeningService
import app.shilex.android.call.security.CallSafetyGuard
import app.shilex.android.call.summary.CallSummary
import app.shilex.android.call.summary.CallSummaryGenerator
import app.shilex.android.call.summary.CallSummaryStore
import app.shilex.android.call.summary.EmergencyCallAlert
import app.shilex.android.call.voip.DirectP2pCallTransport
import app.shilex.android.data.KeyVault
import app.shilex.android.data.LiveModels
import app.shilex.android.data.Network
import app.shilex.android.data.QuotaCircuitBreaker
import app.shilex.android.data.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Central coordinator for JARVIS's zero-cost Call Assistant:
 * - Simulator mode (1-phone testing)
 * - Direct P2P VoIP mode (2-phone Wi-Fi/Hotspot/LAN genuine two-way audio + verified Takeover)
 * - Experimental Speakerphone Cellular PoC (2-phone SIM test with HAL diagnostics)
 */
class CallCoordinator private constructor(private val app: Application) {
    data class HealthCheckReport(
        val checkedAtMillis: Long = System.currentTimeMillis(),
        val checks: List<CheckItem>,
    ) {
        data class CheckItem(val title: String, val ok: Boolean, val detail: String)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    private val settings = Settings(app)
    private val vault = KeyVault(app)
    private val instructionStore = CallInstructionStore(app)
    private val summaryStore = CallSummaryStore(app)
    private val stateMachine = CallSessionStateMachine()
    private val localSpeaker = Speaker()

    private val _liveCall = MutableStateFlow<LiveCallSnapshot?>(null)
    val liveCall: StateFlow<LiveCallSnapshot?> = _liveCall.asStateFlow()

    private val _summaries = MutableStateFlow(summaryStore.all())
    val summaries: StateFlow<List<CallSummary>> = _summaries.asStateFlow()

    private val _alerts = MutableStateFlow(summaryStore.emergencyAlerts())
    val alerts: StateFlow<List<EmergencyCallAlert>> = _alerts.asStateFlow()

    private val _lastHardwareReport = MutableStateFlow<HardwareTestReport?>(null)
    val lastHardwareReport: StateFlow<HardwareTestReport?> = _lastHardwareReport.asStateFlow()

    private val _healthReport = MutableStateFlow<HealthCheckReport?>(null)
    val healthReport: StateFlow<HealthCheckReport?> = _healthReport.asStateFlow()

    private val _diagnostics = MutableStateFlow(CallDiagnostics())
    val diagnostics: StateFlow<CallDiagnostics> = _diagnostics.asStateFlow()

    @Volatile private var awaitingOffHookCallId: String? = null
    @Volatile private var pendingAnswerPolicy: ResolvedCallPolicy? = null
    @Volatile private var pendingAnswerMeta: Triple<String, String, Pair<Boolean, CallCategory>>? = null
    private var offHookTimeoutJob: Job? = null

    val p2p = DirectP2pCallTransport(
        context = app,
        scope = scope,
        onIncomingCall = { name, ip -> startP2pIncoming(name, ip) },
        onRemoteAccepted = { Diag.i("p2p: remote AI answered") },
        onCallerPcm = { pcm -> onExternalAudioChunk(pcm) },
        onPeerHangup = { endActiveCall("Caller hung up") },
    )

    private val watcher = IncomingCallWatcher(app)
    private var speakerBridge: SpeakerphoneCallBridge? = null
    private var answerDelayJob: Job? = null
    private var pendingCellularHint: Triple<String, String, Boolean>? = null

    private val conversation = CallConversationEngine(
        context = app,
        http = http,
        scope = scope,
        callbacks = object : CallConversationEngine.Callbacks {
            override fun onTurnAdded(turn: CallTurn) {
                val snap = _liveCall.value ?: return
                _liveCall.value = snap.copy(transcript = snap.transcript + turn)
            }

            override fun onStateMetadata(category: CallCategory, urgency: CallUrgency, intention: String, language: String) {
                val snap = _liveCall.value ?: return
                _liveCall.value = snap.copy(
                    category = category,
                    urgency = urgency,
                    currentIntention = intention,
                    detectedLanguage = language,
                )
            }

            override fun onDetailCaptured(key: String, value: String) {
                val snap = _liveCall.value ?: return
                val updated = snap.capturedDetails.toMutableMap().apply { put(key, value) }
                val updatedName = if (key == "caller_name" && snap.callerName.isBlank()) value else snap.callerName
                _liveCall.value = snap.copy(callerName = updatedName, capturedDetails = updated)
            }

            override fun onEmergency(reason: String) {
                val snap = _liveCall.value ?: return
                _liveCall.value = snap.copy(urgency = CallUrgency.EMERGENCY, category = CallCategory.EMERGENCY)
                raiseEmergencyAlert(snap.callerName.ifBlank { snap.callerNumber.ifBlank { "Caller" } }, snap.callerNumber, reason)
            }

            override fun onConsentStatus(obtained: Boolean, refused: Boolean) {
                val snap = _liveCall.value ?: return
                _liveCall.value = snap.copy(consentObtained = obtained)
            }

            override fun onAiAudio(pcm: ByteArray, sampleRate: Int) {
                val snap = _liveCall.value ?: return
                _diagnostics.value = _diagnostics.value.copy(
                    aiAudioGenerated = true,
                    aiAudioChunksPlayed = _diagnostics.value.aiAudioChunksPlayed + 1,
                    updatedAtMillis = System.currentTimeMillis(),
                )
                when (snap.transport) {
                    CallTransport.DIRECT_P2P -> {
                        val pcm16 = if (sampleRate == 16_000) pcm else resamplePcm16(pcm, sampleRate, 16_000)
                        p2p.sendAiAudio16k(pcm16)
                    }
                    CallTransport.SPEAKERPHONE_POC -> {
                        speakerBridge?.playAiAudio(pcm, sampleRate)
                    }
                    CallTransport.SIMULATOR -> {
                        if (!snap.monitorMuted) localSpeaker.play(pcm, sampleRate)
                    }
                }
            }

            override fun onAiInterrupted() {
                val snap = _liveCall.value ?: return
                when (snap.transport) {
                    CallTransport.DIRECT_P2P -> p2p.sendClearAudio()
                    CallTransport.SPEAKERPHONE_POC -> speakerBridge?.interruptPlayback()
                    CallTransport.SIMULATOR -> localSpeaker.flush()
                }
            }

            override fun onAiStatusChanged(status: String, connection: String, quotaExhausted: Boolean) {
                val snap = _liveCall.value ?: return
                _diagnostics.value = _diagnostics.value.copy(
                    geminiConnected = "Gemini Live" in connection,
                    exactFailureReason = if (quotaExhausted) status else _diagnostics.value.exactFailureReason,
                    updatedAtMillis = System.currentTimeMillis(),
                )
                _liveCall.value = snap.copy(
                    aiStatus = status,
                    connectionStatus = connection,
                    quotaExhausted = quotaExhausted,
                )
            }

            override fun onRequestEndCall(reason: String) {
                endActiveCall(reason)
            }
        },
    )

    fun refreshPermissionDiagnostics() {
        val readPhone = ContextCompat.checkSelfPermission(app, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val answerCalls = ContextCompat.checkSelfPermission(app, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        val recordAudio = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val rm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) app.getSystemService(RoleManager::class.java) else null
        val screeningHeld = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && rm?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        val dialerHeld = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && rm?.isRoleHeld(RoleManager.ROLE_DIALER) == true
        _diagnostics.value = _diagnostics.value.copy(
            readPhoneStateGranted = readPhone,
            answerCallsGranted = answerCalls,
            recordAudioGranted = recordAudio,
            callScreeningRoleHeld = screeningHeld,
            defaultDialerRoleHeld = dialerHeld,
            inCallServiceBound = JarvisInCallService.instance != null,
            updatedAtMillis = System.currentTimeMillis(),
        )
    }

    fun onInCallServiceBound(bound: Boolean) {
        _diagnostics.value = _diagnostics.value.copy(
            inCallServiceBound = bound,
            updatedAtMillis = System.currentTimeMillis(),
        )
    }

    fun syncCellularWatcher(): IncomingCallWatcher.StartResult {
        refreshPermissionDiagnostics()
        val paused = settings.callPausedUntilMillis > System.currentTimeMillis()
        val result = if (settings.callAssistantEnabled && !paused && settings.speakerphonePocEnabled) {
            watcher.start()
        } else {
            watcher.stop()
            val reason = when {
                !settings.callAssistantEnabled -> "Call Assistant is OFF."
                paused -> "Call Assistant is paused."
                else -> "Cellular Speakerphone PoC is OFF."
            }
            IncomingCallWatcher.StartResult(false, "Stopped", reason)
        }
        _diagnostics.value = _diagnostics.value.copy(
            watcherRegistered = result.registered,
            watcherMethod = result.method,
            watcherError = result.error,
            updatedAtMillis = System.currentTimeMillis(),
        )
        return result
    }

    /** Called by [JarvisCallScreeningService] right before cellular ringing starts. */
    fun onCellularIncomingHint(callerName: String, callerNumber: String, isSavedContact: Boolean, initialCategory: CallCategory) {
        pendingCellularHint = Triple(callerName, callerNumber, isSavedContact)
        Diag.i("call: cellular pre-ring hint saved (${initialCategory.label})")
    }

    /** Called by [IncomingCallWatcher], [PhoneStateReceiver], or [JarvisInCallService] when SIM rings. */
    fun onCellularRinging(numberFromListener: String, source: String = "Telephony") {
        refreshPermissionDiagnostics()
        val paused = settings.callPausedUntilMillis > System.currentTimeMillis()
        if (!settings.callAssistantEnabled || paused || !settings.speakerphonePocEnabled) {
            val skipWhy = when {
                !settings.callAssistantEnabled -> "Ignored incoming call ($source): Call Assistant is OFF."
                paused -> "Ignored incoming call ($source): Call Assistant is paused."
                else -> "Ignored incoming call ($source): Experimental Speakerphone PoC is OFF."
            }
            _diagnostics.value = _diagnostics.value.copy(
                incomingCallDetected = true,
                incomingSource = source,
                exactFailureReason = skipWhy,
                updatedAtMillis = System.currentTimeMillis(),
            )
            return
        }

        // Deduplicate if multiple observers (TelephonyCallback + PhoneStateReceiver + InCallService) fire for the same ring.
        if (_liveCall.value?.transport == CallTransport.SPEAKERPHONE_POC &&
            _liveCall.value?.state in setOf(CallSessionState.DELAY_WAITING, CallSessionState.ANSWERING, CallSessionState.ACTIVE_AI)
        ) {
            return
        }

        val hint = pendingCellularHint
        pendingCellularHint = null
        val number = hint?.second?.ifBlank { numberFromListener } ?: numberFromListener
        val name = hint?.first ?: JarvisCallScreeningService.resolveContact(app, number).orEmpty()
        val isSaved = hint?.third ?: name.isNotEmpty()

        val mode = runCatching { CallHandlingMode.valueOf(settings.callHandlingMode) }.getOrDefault(CallHandlingMode.UNKNOWN_ONLY)
        val initialClass = CallClassifier.classify(CallClassifier.Signals(name, isSaved))
        val policy = InstructionResolver.resolve(
            instructionStore.all(includeExpired = false),
            name,
            number,
            initialClass.category,
            settings.callUserContext,
        )
        if (policy.shouldNeverAnswer) {
            _diagnostics.value = _diagnostics.value.copy(
                incomingCallDetected = true,
                incomingSource = source,
                exactFailureReason = "Skipped: Matched 'Never answer' Teach JARVIS rule.",
                updatedAtMillis = System.currentTimeMillis(),
            )
            return
        }
        if (!JarvisCallScreeningService.shouldHandleCall(mode, isSaved, policy.matchedInstructions.isNotEmpty(), policy.forceHandleAll)) {
            _diagnostics.value = _diagnostics.value.copy(
                incomingCallDetected = true,
                incomingSource = source,
                exactFailureReason = "Skipped: Handling mode '${mode.label}' did not match caller (saved=$isSaved).",
                updatedAtMillis = System.currentTimeMillis(),
            )
            return
        }

        val callId = "cell-${UUID.randomUUID().toString().take(8)}"
        if (stateMachine.beginIncoming(callId, number, CallTransport.SPEAKERPHONE_POC) !is CallSessionStateMachine.Transition.Ok) {
            return
        }

        val delaySec = settings.callAnswerDelaySeconds
        stateMachine.advance(CallSessionState.DELAY_WAITING)
        _diagnostics.value = _diagnostics.value.resetCallSteps().copy(
            incomingCallDetected = true,
            incomingSource = source,
            answerTimerStarted = true,
            answerTimerSecondsLeft = delaySec,
            updatedAtMillis = System.currentTimeMillis(),
        )
        _liveCall.value = LiveCallSnapshot(
            callId = callId,
            callerName = name,
            callerNumber = number,
            isSavedContact = isSaved,
            transport = CallTransport.SPEAKERPHONE_POC,
            state = CallSessionState.DELAY_WAITING,
            category = initialClass.category,
            urgency = initialClass.urgency,
            currentIntention = "Incoming cellular call — answering in ${delaySec}s",
            aiStatus = "Waiting ${delaySec}s",
            connectionStatus = "Cellular SIM ($source)",
            detectedLanguage = settings.callLanguage,
            consentObtained = false,
            monitorMuted = false,
            startedAtMillis = System.currentTimeMillis(),
            transcript = listOf(CallTurn(CallSpeaker.SYSTEM, "Cellular ring detected via $source. Auto-answer in ${delaySec}s.")),
            capturedDetails = emptyMap(),
        )

        answerDelayJob?.cancel()
        answerDelayJob = scope.launch {
            for (rem in delaySec downTo 1) {
                _diagnostics.value = _diagnostics.value.copy(
                    answerTimerSecondsLeft = rem,
                    updatedAtMillis = System.currentTimeMillis(),
                )
                delay(1_000L)
                if (stateMachine.activeCallId != callId) return@launch
            }
            _diagnostics.value = _diagnostics.value.copy(answerTimerSecondsLeft = 0)
            if (stateMachine.activeCallId != callId) return@launch
            invokeCellularAnswer(callId, name, number, isSaved, initialClass.category, policy)
        }
    }

    fun onCellularOffHook(source: String = "Telephony") {
        val snap = _liveCall.value ?: return
        if (snap.transport != CallTransport.SPEAKERPHONE_POC) return

        // Case 1: Owner answered manually before timer finished.
        if (snap.state == CallSessionState.DELAY_WAITING && awaitingOffHookCallId != snap.callId) {
            answerDelayJob?.cancel()
            _diagnostics.value = _diagnostics.value.copy(
                exactFailureReason = "Owner answered manually before timer elapsed ($source).",
                updatedAtMillis = System.currentTimeMillis(),
            )
            endActiveCall("Owner answered manually")
            return
        }

        // Case 2: Verified RINGING -> OFFHOOK transition after our answer API call!
        if (awaitingOffHookCallId == snap.callId) {
            awaitingOffHookCallId = null
            offHookTimeoutJob?.cancel()
            offHookTimeoutJob = null
            _diagnostics.value = _diagnostics.value.copy(
                actualCallConnected = true,
                exactFailureReason = null,
                updatedAtMillis = System.currentTimeMillis(),
            )
            startCellularAudioPipelineAfterConnect(snap.callId)
        }
    }

    fun onCellularIdle(source: String = "Telephony") {
        val snap = _liveCall.value ?: return
        if (snap.transport == CallTransport.SPEAKERPHONE_POC) {
            answerDelayJob?.cancel()
            offHookTimeoutJob?.cancel()
            awaitingOffHookCallId = null
            endActiveCall("Cellular call ended ($source)")
        }
    }

    private fun invokeCellularAnswer(
        callId: String,
        name: String,
        number: String,
        isSaved: Boolean,
        category: CallCategory,
        policy: ResolvedCallPolicy,
    ) {
        stateMachine.advance(CallSessionState.ANSWERING)
        val bridge = SpeakerphoneCallBridge(
            context = app,
            audioSourceName = settings.pocAudioSource,
            audioUsageName = settings.pocAudioUsage,
            onCallerPcm = { pcm -> conversation.sendCallerAudio16k(pcm) },
            onDiagnostic = { report ->
                _lastHardwareReport.value = report
                _diagnostics.value = _diagnostics.value.copy(
                    micNonZeroPercent = (report.nonZeroCaptureRatio * 100).toInt(),
                    microphoneAudioAvailable = report.nonZeroFrames > 0,
                    exactFailureReason = report.hardwareBlockerDetected ?: _diagnostics.value.exactFailureReason,
                    updatedAtMillis = System.currentTimeMillis(),
                )
            },
        )
        speakerBridge = bridge
        pendingAnswerPolicy = policy
        pendingAnswerMeta = Triple(name, number, isSaved to category)
        awaitingOffHookCallId = callId

        val ans = bridge.invokeAnswerApi()
        _diagnostics.value = _diagnostics.value.copy(
            answerApiInvoked = ans.invoked,
            answerApiMethod = ans.method,
            exactFailureReason = ans.error,
            updatedAtMillis = System.currentTimeMillis(),
        )
        if (!ans.invoked) {
            awaitingOffHookCallId = null
            _lastHardwareReport.value = bridge.currentReport()
            endActiveCall(ans.error ?: "Answer API failed")
            return
        }

        // Wait up to 4 seconds for genuine RINGING -> OFFHOOK confirmation before starting audio/AI.
        offHookTimeoutJob?.cancel()
        offHookTimeoutJob = scope.launch {
            delay(4_000L)
            if (awaitingOffHookCallId == callId) {
                awaitingOffHookCallId = null
                val reason = "${ans.method} returned without exception, but call never transitioned to OFFHOOK within 4s. " +
                    "Grant Default Phone (ROLE_DIALER) in Diagnostics to test InCallService.Call.answer()."
                _diagnostics.value = _diagnostics.value.copy(
                    actualCallConnected = false,
                    exactFailureReason = reason,
                    updatedAtMillis = System.currentTimeMillis(),
                )
                endActiveCall(reason)
            }
        }
    }

    private fun startCellularAudioPipelineAfterConnect(callId: String) {
        val bridge = speakerBridge ?: return
        val policy = pendingAnswerPolicy ?: return
        val meta = pendingAnswerMeta ?: return
        pendingAnswerPolicy = null
        pendingAnswerMeta = null
        if (stateMachine.activeCallId != callId) return

        val speakerOk = bridge.enableSpeakerphone()
        val micStarted = bridge.startAudioLoop()
        _lastHardwareReport.value = bridge.currentReport()
        _diagnostics.value = _diagnostics.value.copy(
            speakerphoneActivated = speakerOk,
            microphoneAudioAvailable = micStarted,
            exactFailureReason = if (!micStarted) bridge.currentReport().hardwareBlockerDetected else null,
            updatedAtMillis = System.currentTimeMillis(),
        )

        if (!micStarted) {
            _liveCall.value = _liveCall.value?.copy(
                state = CallSessionState.USER_TAKEOVER,
                aiStatus = "Mic blocked by Android HAL — manual call active",
                currentIntention = "Call connected; microphone unavailable to third-party app",
                transcript = (_liveCall.value?.transcript.orEmpty()) + CallTurn(
                    CallSpeaker.SYSTEM,
                    "Call connected (OFFHOOK), but AudioRecord failed/blocked during MODE_IN_CALL. Handing call to owner.",
                ),
            )
            return
        }

        stateMachine.advance(CallSessionState.CONSENT_DISCLOSURE)
        stateMachine.advance(CallSessionState.ACTIVE_AI)
        _liveCall.value = _liveCall.value?.copy(
            state = CallSessionState.ACTIVE_AI,
            currentIntention = "Call connected — starting AI disclosure",
            transcript = (_liveCall.value?.transcript.orEmpty()) + CallTurn(
                CallSpeaker.SYSTEM,
                "Call OFFHOOK verified. Speakerphone=${if (speakerOk) "ON" else "OFF"}; SpeexDSP AEC active.",
            ),
        )
        conversation.start(
            key = vault.read(KeyVault.GEMINI_KEY),
            callerName = meta.first,
            callerNumber = meta.second,
            isSavedContact = meta.third.first,
            initialCategory = meta.third.second,
            policy = policy,
            textOnlySimulation = false,
        )
    }

    fun setRemoteCallerHeardAi(heard: Boolean) {
        _diagnostics.value = _diagnostics.value.copy(
            remoteCallerHeardAi = heard,
            updatedAtMillis = System.currentTimeMillis(),
        )
        updateTwoPhoneManualResult(heard, _lastHardwareReport.value?.phoneBHearCallerVoice)
    }

    private fun startP2pIncoming(callerName: String, peerIp: String) {
        val paused = settings.callPausedUntilMillis > System.currentTimeMillis()
        if (!settings.callAssistantEnabled || paused) {
            p2p.hangUp()
            return
        }
        val callId = "p2p-${UUID.randomUUID().toString().take(8)}"
        if (stateMachine.beginIncoming(callId, peerIp, CallTransport.DIRECT_P2P) !is CallSessionStateMachine.Transition.Ok) {
            p2p.hangUp()
            return
        }
        val initialClass = CallClassifier.classify(CallClassifier.Signals(callerName, isSavedContact = false))
        val policy = InstructionResolver.resolve(
            instructionStore.all(includeExpired = false),
            callerName,
            peerIp,
            initialClass.category,
            settings.callUserContext,
        )
        if (policy.shouldNeverAnswer) {
            p2p.hangUp()
            stateMachine.resetToIdle()
            return
        }

        val delaySec = minOf(settings.callAnswerDelaySeconds, 6)
        stateMachine.advance(CallSessionState.DELAY_WAITING)
        _liveCall.value = LiveCallSnapshot(
            callId = callId,
            callerName = callerName,
            callerNumber = peerIp,
            isSavedContact = false,
            transport = CallTransport.DIRECT_P2P,
            state = CallSessionState.DELAY_WAITING,
            category = initialClass.category,
            urgency = initialClass.urgency,
            currentIntention = "Direct P2P call ringing — auto-answering in ${delaySec}s",
            aiStatus = "Ringing ($delaySec s)",
            connectionStatus = "Direct P2P ($peerIp)",
            detectedLanguage = settings.callLanguage,
            consentObtained = false,
            monitorMuted = false,
            startedAtMillis = System.currentTimeMillis(),
            transcript = listOf(CallTurn(CallSpeaker.SYSTEM, "Direct P2P call from $callerName ($peerIp).")),
            capturedDetails = emptyMap(),
        )

        answerDelayJob?.cancel()
        answerDelayJob = scope.launch {
            if (delaySec > 0) delay(delaySec * 1000L)
            if (stateMachine.activeCallId != callId) return@launch
            stateMachine.advance(CallSessionState.ANSWERING)
            p2p.sendAnsweredSignal()
            stateMachine.advance(CallSessionState.CONSENT_DISCLOSURE)
            stateMachine.advance(CallSessionState.ACTIVE_AI)
            _liveCall.value = _liveCall.value?.copy(state = CallSessionState.ACTIVE_AI, currentIntention = "Screening P2P call")
            conversation.start(
                key = vault.read(KeyVault.GEMINI_KEY),
                callerName = callerName,
                callerNumber = peerIp,
                isSavedContact = false,
                initialCategory = initialClass.category,
                policy = policy,
                textOnlySimulation = false,
            )
        }
    }

    /** Starts a local single-phone simulated call so Teach JARVIS, summaries & safety can be tested anytime. */
    fun startSimulatedCall(callerName: String, callerNumber: String, initialCategory: CallCategory, openingLine: String = "") {
        val callId = "sim-${UUID.randomUUID().toString().take(8)}"
        if (stateMachine.beginIncoming(callId, callerNumber, CallTransport.SIMULATOR) !is CallSessionStateMachine.Transition.Ok) {
            return
        }
        val isSaved = JarvisCallScreeningService.resolveContact(app, callerNumber) != null
        val policy = InstructionResolver.resolve(
            instructionStore.all(includeExpired = false),
            callerName,
            callerNumber,
            initialCategory,
            settings.callUserContext,
        )
        stateMachine.advance(CallSessionState.ANSWERING)
        stateMachine.advance(CallSessionState.CONSENT_DISCLOSURE)
        stateMachine.advance(CallSessionState.ACTIVE_AI)

        _liveCall.value = LiveCallSnapshot(
            callId = callId,
            callerName = callerName,
            callerNumber = callerNumber,
            isSavedContact = isSaved,
            transport = CallTransport.SIMULATOR,
            state = CallSessionState.ACTIVE_AI,
            category = initialCategory,
            urgency = CallUrgency.MEDIUM,
            currentIntention = "Simulated incoming call",
            aiStatus = "Starting",
            connectionStatus = "Simulator (offline/local)",
            detectedLanguage = settings.callLanguage,
            consentObtained = false,
            monitorMuted = false,
            startedAtMillis = System.currentTimeMillis(),
            transcript = listOf(CallTurn(CallSpeaker.SYSTEM, "Started Simulator mode (not cellular audio).")),
            capturedDetails = emptyMap(),
        )
        conversation.start(
            key = vault.read(KeyVault.GEMINI_KEY),
            callerName = callerName,
            callerNumber = callerNumber,
            isSavedContact = isSaved,
            initialCategory = initialCategory,
            policy = policy,
            textOnlySimulation = true,
        )
        if (openingLine.isNotBlank()) {
            scope.launch {
                delay(800)
                conversation.sendSimulatedCallerSpeech(openingLine)
            }
        }
    }

    fun sendSimulatedCallerText(text: String) {
        if (_liveCall.value?.transport != CallTransport.SIMULATOR) return
        conversation.sendSimulatedCallerSpeech(text)
    }

    /** Injects a live authenticated instruction from the owner ("Ask them what the salary range is"). */
    fun sendOwnerLiveInstruction(text: String): String? = conversation.injectOwnerInstruction(text)

    fun toggleMuteMonitor() {
        val snap = _liveCall.value ?: return
        val next = !snap.monitorMuted
        if (next) localSpeaker.flush()
        _liveCall.value = snap.copy(monitorMuted = next)
    }

    /**
     * Real verified Call Takeover.
     * Refuses to fake takeover in Simulator mode. In P2P mode, bridges Phone B's live mic/speaker
     * onto the socket and disconnects Gemini; in Speakerphone PoC, hands the active cellular call back to the owner.
     */
    fun takeOverCall(): String? {
        val snap = _liveCall.value ?: return "No active call."
        if (!snap.transport.supportsRealTakeover) {
            return "Takeover is disabled in Simulator mode because no real audio leg exists."
        }
        val tr = stateMachine.advance(CallSessionState.USER_TAKEOVER)
        if (tr is CallSessionStateMachine.Transition.Rejected) return tr.reason

        answerDelayJob?.cancel()
        conversation.stop()

        when (snap.transport) {
            CallTransport.DIRECT_P2P -> {
                if (!p2p.activateVerifiedTakeover()) {
                    return "P2P audio socket is not connected."
                }
            }
            CallTransport.SPEAKERPHONE_POC -> {
                speakerBridge?.stop()
                speakerBridge = null
            }
            CallTransport.SIMULATOR -> return "No real call to take over."
        }
        _liveCall.value = snap.copy(
            state = CallSessionState.USER_TAKEOVER,
            aiStatus = "Owner speaking directly",
            transcript = snap.transcript + CallTurn(CallSpeaker.SYSTEM, "Owner took over the call; AI disconnected."),
        )
        return null
    }

    fun endActiveCall(reason: String = "Ended by user") {
        val snap = _liveCall.value ?: return
        answerDelayJob?.cancel()
        answerDelayJob = null
        offHookTimeoutJob?.cancel()
        offHookTimeoutJob = null
        awaitingOffHookCallId = null
        pendingAnswerPolicy = null
        pendingAnswerMeta = null
        val takenOver = snap.state == CallSessionState.USER_TAKEOVER
        stateMachine.advance(CallSessionState.ENDING)
        conversation.stop()
        localSpeaker.flush()

        when (snap.transport) {
            CallTransport.DIRECT_P2P -> p2p.hangUp()
            CallTransport.SPEAKERPHONE_POC -> {
                val bridge = speakerBridge
                speakerBridge = null
                if (bridge != null) {
                    if (!takenOver) bridge.hangUpCellularCall()
                    _lastHardwareReport.value = bridge.stop()
                }
            }
            CallTransport.SIMULATOR -> Unit
        }

        stateMachine.advance(CallSessionState.SUMMARIZING)
        val durationSec = ((System.currentTimeMillis() - snap.startedAtMillis) / 1000L).coerceAtLeast(1L)
        _liveCall.value = snap.copy(state = CallSessionState.SUMMARIZING, aiStatus = "Summarizing…")

        scope.launch {
            val summary = CallSummaryGenerator.generate(
                http = http,
                apiKey = vault.read(KeyVault.GEMINI_KEY),
                strictFreeTierOnly = settings.strictFreeTierOnly,
                callId = snap.callId,
                callerName = snap.callerName,
                callerNumber = snap.callerNumber,
                category = snap.category,
                urgency = snap.urgency,
                intention = snap.currentIntention,
                details = snap.capturedDetails,
                turns = snap.transcript,
                durationSeconds = durationSec,
                transport = snap.transport,
                consentObtained = snap.consentObtained,
                takenOverByOwner = takenOver,
                retainTranscript = settings.retainFullTranscript,
                quotaFallbackUsed = snap.quotaExhausted,
            )
            summaryStore.add(summary)
            _summaries.value = summaryStore.all()
            stateMachine.complete(snap.callerNumber, failed = false)
            stateMachine.resetToIdle()
            _liveCall.value = null
            Diag.i("call: finished ($reason, ${durationSec}s)")
        }
    }

    fun updateTwoPhoneManualResult(phoneAHeardAi: Boolean?, phoneBHeardCaller: Boolean?) {
        val current = _lastHardwareReport.value ?: return
        _lastHardwareReport.value = current.copy(
            phoneAHeardAiVoice = phoneAHeardAi,
            phoneBHearCallerVoice = phoneBHeardCaller,
        )
    }

    fun refreshSummaries() {
        _summaries.value = summaryStore.all()
        _alerts.value = summaryStore.emergencyAlerts()
    }

    fun deleteSummary(id: String) {
        summaryStore.delete(id)
        refreshSummaries()
    }

    fun clearAllCallHistory() {
        summaryStore.clearAll()
        refreshSummaries()
    }

    fun acknowledgeEmergency(id: String) {
        summaryStore.acknowledgeAlert(id)
        refreshSummaries()
    }

    fun runHealthCheck(): HealthCheckReport {
        val hasKey = vault.read(KeyVault.GEMINI_KEY) != null
        val online = Network.online(app)
        val quota = QuotaCircuitBreaker.current()
        val micGranted = ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val phoneStateGranted = ContextCompat.checkSelfPermission(app, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val answerGranted = ContextCompat.checkSelfPermission(app, Manifest.permission.ANSWER_PHONE_CALLS) == PackageManager.PERMISSION_GRANTED
        val contactsGranted = ContextCompat.checkSelfPermission(app, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        val roleHeld = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            app.getSystemService(RoleManager::class.java)?.isRoleHeld(RoleManager.ROLE_CALL_SCREENING) == true
        } else false
        val batteryExempt = app.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(app.packageName) == true
        val model = LiveModels.current(strictFreeTier = settings.strictFreeTierOnly)

        val checks = listOf(
            HealthCheckReport.CheckItem("Free Gemini API key", hasKey, if (hasKey) "Encrypted in Android Keystore." else "Add a free AI Studio key in Settings."),
            HealthCheckReport.CheckItem("Free-tier quota status", !quota.exhausted, if (quota.exhausted) quota.reason else "Ready (using free-tier model: $model)."),
            HealthCheckReport.CheckItem("Internet connectivity", online, if (online) "Online for Gemini Live." else "Offline (local fallback only)."),
            HealthCheckReport.CheckItem("Microphone permission", micGranted, if (micGranted) "Granted." else "Required for voice & P2P audio."),
            HealthCheckReport.CheckItem("Call Screening role", roleHeld, if (roleHeld) "JARVIS is default Call Screening app." else "Optional: lets JARVIS screen/reject Never-Answer calls pre-ring."),
            HealthCheckReport.CheckItem("Phone state & auto-answer", phoneStateGranted && answerGranted, if (phoneStateGranted && answerGranted) "Granted for Speakerphone PoC." else "Optional: needed only for Speakerphone PoC."),
            HealthCheckReport.CheckItem("Contacts permission", contactsGranted, if (contactsGranted) "Granted for saved-contact matching." else "Optional: needed to identify saved contacts."),
            HealthCheckReport.CheckItem("Background battery exemption", batteryExempt, if (batteryExempt) "Unrestricted." else "Recommended so background listeners aren't killed."),
        )
        return HealthCheckReport(checks = checks).also { _healthReport.value = it }
    }

    private fun onExternalAudioChunk(pcm16k: ByteArray) {
        conversation.sendCallerAudio16k(pcm16k)
    }

    private fun raiseEmergencyAlert(callerLabel: String, number: String, reason: String) {
        val alert = EmergencyCallAlert(
            id = UUID.randomUUID().toString(),
            callerLabel = callerLabel,
            callerNumber = number,
            reason = reason,
        )
        summaryStore.addAlert(alert)
        _alerts.value = summaryStore.emergencyAlerts()

        val nm = app.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(EMERGENCY_CHANNEL, "Emergency Call Alerts", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
            },
        )
        val open = PendingIntent.getActivity(
            app,
            11,
            Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notif = NotificationCompat.Builder(app, EMERGENCY_CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("${Branding.ASSISTANT_NAME} Emergency Call Alert")
            .setContentText("$callerLabel: $reason")
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { nm.notify(alert.id.hashCode(), notif) }
    }

    /** Linear PCM 16-bit mono resampler (e.g., 24 kHz Gemini output -> 16 kHz P2P). */
    private fun resamplePcm16(pcm: ByteArray, fromRate: Int, toRate: Int): ByteArray {
        val inSamples = pcm.size / 2
        if (inSamples <= 1 || fromRate == toRate) return pcm
        val ratio = fromRate.toDouble() / toRate.toDouble()
        val outSamples = (inSamples / ratio).toInt().coerceAtLeast(1)
        val out = ByteArray(outSamples * 2)
        for (i in 0 until outSamples) {
            val pos = i * ratio
            val idx = pos.toInt().coerceAtMost(inSamples - 1)
            val next = (idx + 1).coerceAtMost(inSamples - 1)
            val frac = pos - idx
            val s0 = ((pcm[idx * 2 + 1].toInt() shl 8) or (pcm[idx * 2].toInt() and 0xFF)).toShort()
            val s1 = ((pcm[next * 2 + 1].toInt() shl 8) or (pcm[next * 2].toInt() and 0xFF)).toShort()
            val v = (s0 + (s1 - s0) * frac).toInt().toShort()
            out[i * 2] = (v.toInt() and 0xFF).toByte()
            out[i * 2 + 1] = ((v.toInt() shr 8) and 0xFF).toByte()
        }
        return out
    }

    companion object {
        private const val EMERGENCY_CHANNEL = "jarvis_call_emergency"

        @Volatile private var instance: CallCoordinator? = null

        fun get(app: Application): CallCoordinator =
            instance ?: synchronized(this) { instance ?: CallCoordinator(app).also { instance = it } }
    }
}

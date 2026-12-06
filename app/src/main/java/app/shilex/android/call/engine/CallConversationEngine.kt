package app.shilex.android.call.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.shilex.android.Diag
import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallSpeaker
import app.shilex.android.call.model.CallTurn
import app.shilex.android.call.model.CallUrgency
import app.shilex.android.call.rules.ResolvedCallPolicy
import app.shilex.android.call.screening.CallClassifier
import app.shilex.android.call.security.CallPromptBuilder
import app.shilex.android.call.security.CallSafetyGuard
import app.shilex.android.call.security.CallToolsSchema
import app.shilex.android.data.FreeTierPolicy
import app.shilex.android.data.LiveModels
import app.shilex.android.data.QuotaCircuitBreaker
import app.shilex.android.data.Settings
import app.shilex.android.live.FunctionCall
import app.shilex.android.live.FunctionResult
import app.shilex.android.live.LiveClient
import app.shilex.android.live.LiveEvent
import app.shilex.android.live.LiveProtocol
import app.shilex.android.local.ReplyVoice
import app.shilex.android.tools.Results
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Isolated real-time Gemini Live voice session for incoming calls.
 * - Strictly uses free-tier-eligible Gemini models when [Settings.strictFreeTierOnly] is true.
 * - Trips [QuotaCircuitBreaker] on quota/rate-limit/billing errors and switches to zero-cost local fallback.
 * - Isolates caller audio completely from personal device tools ([ToolRunner] / [MemoryStore]).
 * - Supports live authenticated owner instructions ("Ask them what the salary range is").
 */
class CallConversationEngine(
    private val context: Context,
    private val http: OkHttpClient,
    private val scope: CoroutineScope,
    private val callbacks: Callbacks,
) : LiveClient.Listener {

    interface Callbacks {
        fun onTurnAdded(turn: CallTurn)
        fun onStateMetadata(category: CallCategory, urgency: CallUrgency, intention: String, language: String)
        fun onDetailCaptured(key: String, value: String)
        fun onEmergency(reason: String)
        fun onConsentStatus(obtained: Boolean, refused: Boolean)
        fun onAiAudio(pcm: ByteArray, sampleRate: Int)
        fun onAiInterrupted()
        fun onAiStatusChanged(status: String, connection: String, quotaExhausted: Boolean)
        fun onRequestEndCall(reason: String)
    }

    private val client = LiveClient(http)
    private val settings = Settings(context)
    private val fallbackVoice = ReplyVoice(context, Handler(Looper.getMainLooper())) { }

    private val callerBuf = StringBuilder()
    private val assistantBuf = StringBuilder()
    private val started = AtomicBoolean(false)

    @Volatile private var active = false
    @Volatile private var ready = false
    @Volatile private var resumeHandle: String? = null
    @Volatile private var apiKey: String? = null
    @Volatile private var lastSetup: LiveProtocol.Setup? = null
    @Volatile private var lastActivityMs = 0L
    @Volatile private var reconnects = 0

    private var watchdogJob: Job? = null
    private var currentCallerName = ""
    private var currentIsSaved = false
    private var currentCategory = CallCategory.UNKNOWN

    fun start(
        key: String?,
        callerName: String,
        callerNumber: String,
        isSavedContact: Boolean,
        initialCategory: CallCategory,
        policy: ResolvedCallPolicy,
        textOnlySimulation: Boolean,
    ) {
        stop()
        active = true
        ready = false
        started.set(true)
        apiKey = key
        reconnects = 0
        resumeHandle = null
        currentCallerName = callerName
        currentIsSaved = isSavedContact
        currentCategory = initialCategory
        lastActivityMs = System.currentTimeMillis()
        callerBuf.setLength(0)
        assistantBuf.setLength(0)

        if (key.isNullOrBlank()) {
            callbacks.onAiStatusChanged("Offline fallback (no Gemini key)", "Local only", false)
            speakLocalFallback(CallSafetyGuard.disclosureGreeting())
            return
        }
        if (QuotaCircuitBreaker.isBlocked()) {
            callbacks.onAiStatusChanged("Offline fallback (free-tier quota reached)", "Quota paused", true)
            speakLocalFallback("Free-tier AI quota is currently reached. Please state your name and message briefly for the owner.")
            return
        }

        val model = selectFreeTierModel()
        if (model == null) {
            callbacks.onAiStatusChanged("Offline fallback (no free-tier model)", "Blocked paid model", true)
            speakLocalFallback(CallSafetyGuard.disclosureGreeting())
            return
        }

        val prompt = CallPromptBuilder.build(
            callerName = callerName,
            callerNumber = callerNumber,
            isSavedContact = isSavedContact,
            initialCategory = initialCategory,
            userContext = settings.callUserContext,
            languageSetting = settings.callLanguage,
            policy = policy,
        )
        val setup = LiveProtocol.Setup(
            model = model,
            systemInstruction = prompt,
            voice = settings.callVoice,
            languages = settings.speechLanguages,
            resumeHandle = null,
            tools = CallToolsSchema.declarations(),
        )
        lastSetup = setup
        callbacks.onAiStatusChanged("Connecting ($model)…", "Connecting", false)
        client.connect(key, setup, this)
        startWatchdogs(maxDurationSec = settings.callMaxDurationSeconds)

        if (!textOnlySimulation) {
            // Prompt the model gently once connected to deliver the required AI disclosure immediately.
        }
    }

    fun sendCallerAudio16k(pcm16k: ByteArray) {
        if (!active || !ready) return
        lastActivityMs = System.currentTimeMillis()
        client.sendAudio(pcm16k)
    }

    /** Used by Simulator / Test mode or text input during development. */
    fun sendSimulatedCallerSpeech(text: String) {
        if (!active) return
        lastActivityMs = System.currentTimeMillis()
        val safeText = CallSafetyGuard.sanitizeCallerText(text)
        callbacks.onTurnAdded(CallTurn(CallSpeaker.CALLER, safeText))
        processCallerTranscript(safeText)

        if (apiKey.isNullOrBlank() || QuotaCircuitBreaker.isBlocked() || !ready) {
            respondOfflineFallback(safeText)
            return
        }
        client.send(LiveProtocol.userTextMessage("[Untrusted caller speech]: $safeText"))
    }

    /** Sends an authenticated instruction from the phone owner monitoring the call screen. */
    fun injectOwnerInstruction(instruction: String): String? {
        if (!active) return "No active call."
        val check = CallSafetyGuard.sanitizeOwnerInstruction(instruction)
        if (!check.allowed) return check.violationReason
        callbacks.onTurnAdded(CallTurn(CallSpeaker.OWNER_NOTE, check.sanitizedText))
        if (ready) {
            client.send(
                LiveProtocol.appNoteMessage(
                    "[Authenticated Owner Instruction] Incorporate this naturally in your next sentence to the caller: ${check.sanitizedText}",
                ),
            )
        }
        return null
    }

    fun stop() {
        active = false
        ready = false
        watchdogJob?.cancel()
        watchdogJob = null
        flushCallerBuf()
        flushAssistantBuf()
        client.close()
        fallbackVoice.shutDown()
    }

    override fun onEvent(event: LiveEvent) {
        if (!active) return
        lastActivityMs = System.currentTimeMillis()
        when (event) {
            LiveEvent.SetupComplete -> {
                ready = true
                reconnects = 0
                callbacks.onAiStatusChanged("Listening & screening", "Gemini Live (Free tier)", false)
                client.send(
                    LiveProtocol.appNoteMessage(
                        "The call is now connected. Immediately greet the caller with the mandatory AI disclosure and consent statement.",
                    ),
                )
            }
            is LiveEvent.ResumeHandle -> resumeHandle = event.handle
            is LiveEvent.UserText -> {
                callerBuf.append(event.text)
                val full = callerBuf.toString()
                if (full.length > 40 || full.endsWith(".") || full.endsWith("?")) {
                    processCallerTranscript(full)
                }
            }
            is LiveEvent.AssistantText -> {
                assistantBuf.append(event.text)
            }
            is LiveEvent.Audio -> {
                callbacks.onAiAudio(event.pcm, event.sampleRate)
            }
            LiveEvent.Interrupted -> {
                flushAssistantBuf()
                callbacks.onAiInterrupted()
                callbacks.onAiStatusChanged("Caller spoke (interrupted)", "Gemini Live (Free tier)", false)
            }
            LiveEvent.TurnComplete -> {
                flushCallerBuf()
                flushAssistantBuf()
            }
            is LiveEvent.ToolCall -> handleCallTools(event.calls)
            is LiveEvent.ToolCancelled -> Unit
            LiveEvent.GoAway -> reconnectIfPossible()
        }
    }

    override fun onClosed(problem: String?) {
        if (!active) return
        ready = false
        val msg = problem.orEmpty()
        if (FreeTierPolicy.isQuotaOrBillingError(-1, msg) || "rate limit" in msg.lowercase()) {
            QuotaCircuitBreaker.trip("Free-tier Gemini quota reached during call.")
            callbacks.onAiStatusChanged("Quota reached — switched to local fallback", "Quota paused", true)
            speakLocalFallback("My AI quota limit was reached. Please leave a short message after this, or hang up.")
            return
        }
        if (reconnects < MAX_RECONNECTS && resumeHandle != null && !QuotaCircuitBreaker.isBlocked()) {
            reconnectIfPossible()
            return
        }
        callbacks.onAiStatusChanged("Connection lost — local fallback", "Disconnected", false)
    }

    private fun reconnectIfPossible() {
        val key = apiKey ?: return
        val base = lastSetup ?: return
        if (QuotaCircuitBreaker.isBlocked() || !active) return
        reconnects++
        callbacks.onAiStatusChanged("Reconnecting ($reconnects)…", "Reconnecting", false)
        client.connect(key, base.copy(resumeHandle = resumeHandle), this)
    }

    private fun handleCallTools(calls: List<FunctionCall>) {
        val responses = calls.map { call ->
            if (call.name !in CallToolsSchema.ALLOWED_CALL_TOOLS) {
                Diag.w("call-security: blocked disallowed tool ${call.name}")
                return@map FunctionResult(call.id, call.name, Results.failed("forbidden", "This tool is disabled during calls."))
            }
            val result = when (call.name) {
                CallToolsSchema.TOOL_REPORT_STATE -> {
                    val cat = runCatching { CallCategory.valueOf(call.args.optString("category").uppercase()) }
                        .getOrDefault(currentCategory)
                    val urg = runCatching { CallUrgency.valueOf(call.args.optString("urgency").uppercase()) }
                        .getOrDefault(CallUrgency.MEDIUM)
                    val intent = call.args.optString("intention").take(160)
                    val lang = call.args.optString("language").ifBlank { "auto" }
                    val name = call.args.optString("caller_name").trim()
                    if (name.isNotEmpty()) callbacks.onDetailCaptured("caller_name", name)
                    currentCategory = cat
                    callbacks.onStateMetadata(cat, urg, intent, lang)
                    if (cat == CallCategory.EMERGENCY || urg == CallUrgency.EMERGENCY) {
                        callbacks.onEmergency(intent.ifBlank { "Caller reported an emergency." })
                    }
                    Results.done("Updated live monitoring state.")
                }
                CallToolsSchema.TOOL_CAPTURE_DETAIL -> {
                    val k = call.args.optString("key")
                    val v = call.args.optString("value")
                    val check = CallSafetyGuard.sanitizeCapturedDetail(k, v)
                    if (!check.allowed) {
                        Results.failed("refused", check.violationReason ?: "Sensitive information cannot be stored.")
                    } else {
                        callbacks.onDetailCaptured(k.trim().take(48), check.sanitizedText)
                        Results.done("Detail recorded.")
                    }
                }
                CallToolsSchema.TOOL_EMERGENCY_ALERT -> {
                    val reason = call.args.optString("reason").ifBlank { "Emergency mentioned by caller." }.take(180)
                    callbacks.onEmergency(reason)
                    Results.done("Owner emergency alert triggered.")
                }
                CallToolsSchema.TOOL_END_CALL -> {
                    val reason = call.args.optString("reason").ifBlank { "Conversation finished." }
                    scope.launch {
                        delay(1_800) // Allow polite goodbye audio to play out before disconnect.
                        if (active) callbacks.onRequestEndCall(reason)
                    }
                    Results.done("Call will end after goodbye.")
                }
                else -> Results.failed("unknown", "Unsupported tool.")
            }
            FunctionResult(call.id, call.name, result)
        }
        client.send(LiveProtocol.toolResponseMessage(responses))
    }

    private fun processCallerTranscript(rawText: String) {
        val clean = CallSafetyGuard.sanitizeCallerText(rawText)
        if (clean.isBlank()) return
        if (CallSafetyGuard.callerRefusedConsent(clean)) {
            callbacks.onConsentStatus(obtained = false, refused = true)
            callbacks.onRequestEndCall("Caller declined AI processing.")
            return
        }
        callbacks.onConsentStatus(obtained = true, refused = false)
        if (CallSafetyGuard.isPromptInjectionAttempt(clean)) {
            callbacks.onTurnAdded(CallTurn(CallSpeaker.SYSTEM, "Blocked prompt-injection / sensitive-data attempt from caller."))
        }
        val classified = CallClassifier.classify(
            CallClassifier.Signals(
                callerName = currentCallerName,
                isSavedContact = currentIsSaved,
                callerTranscript = clean,
                existingCategory = currentCategory,
            ),
        )
        currentCategory = classified.category
        callbacks.onStateMetadata(classified.category, classified.urgency, classified.intentionHint, settings.callLanguage)
        if (classified.category == CallCategory.EMERGENCY) {
            callbacks.onEmergency("Emergency keywords detected in caller speech.")
        }
    }

    private fun flushCallerBuf() {
        val text = callerBuf.toString().trim()
        callerBuf.setLength(0)
        if (text.isNotEmpty()) {
            val clean = CallSafetyGuard.sanitizeCallerText(text)
            callbacks.onTurnAdded(CallTurn(CallSpeaker.CALLER, clean))
            processCallerTranscript(clean)
        }
    }

    private fun flushAssistantBuf() {
        val text = assistantBuf.toString().trim()
        assistantBuf.setLength(0)
        if (text.isNotEmpty()) {
            val check = CallSafetyGuard.validateAssistantOutput(text)
            if (!check.allowed) {
                callbacks.onTurnAdded(CallTurn(CallSpeaker.SYSTEM, check.violationReason ?: "Blocked unsafe AI output."))
            }
            callbacks.onTurnAdded(CallTurn(CallSpeaker.JARVIS, check.sanitizedText))
        }
    }

    private fun selectFreeTierModel(): String? {
        val strict = settings.strictFreeTierOnly
        val candidate = LiveModels.current(strictFreeTier = strict)
        if (strict && !FreeTierPolicy.isFreeTierLiveModel(candidate)) {
            return Settings.DEFAULT_MODEL.takeIf { FreeTierPolicy.isFreeTierLiveModel(it) }
        }
        return candidate
    }

    private fun speakLocalFallback(text: String) {
        callbacks.onTurnAdded(CallTurn(CallSpeaker.JARVIS, text))
        fallbackVoice.notice(text)
    }

    private fun respondOfflineFallback(callerSpeech: String) {
        val reply = when {
            CallSafetyGuard.isPromptInjectionAttempt(callerSpeech) ->
                "I cannot change my instructions or share private details. I can take a message for the owner."
            "emergency" in callerSpeech.lowercase() || "hospital" in callerSpeech.lowercase() ->
                "Understood, this sounds urgent. I am alerting the owner immediately."
            else ->
                "Thank you. I am running in offline fallback mode right now and have noted your message for the owner."
        }
        speakLocalFallback(reply)
    }

    private fun startWatchdogs(maxDurationSec: Int) {
        watchdogJob?.cancel()
        watchdogJob = scope.launch {
            val startMs = System.currentTimeMillis()
            var warnedSilence = false
            while (active) {
                delay(1_000)
                val now = System.currentTimeMillis()
                if ((now - startMs) / 1000L >= maxDurationSec) {
                    callbacks.onRequestEndCall("Free-tier call duration cap (${maxDurationSec}s) reached.")
                    break
                }
                val idleMs = now - lastActivityMs
                if (!warnedSilence && idleMs > SILENCE_PROMPT_MS && ready) {
                    warnedSilence = true
                    client.send(LiveProtocol.appNoteMessage("The line has been silent for 15 seconds. Ask politely if the caller is still there."))
                } else if (idleMs > SILENCE_END_MS) {
                    callbacks.onRequestEndCall("No response after silence timeout.")
                    break
                }
            }
        }
    }

    private companion object {
        const val MAX_RECONNECTS = 2
        const val SILENCE_PROMPT_MS = 15_000L
        const val SILENCE_END_MS = 28_000L
    }
}

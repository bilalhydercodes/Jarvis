package app.shilex.android.call.security

import app.shilex.android.memory.MemoryRules

/**
 * Code-enforced security boundary for incoming calls.
 * Caller audio/transcripts are ALWAYS untrusted input:
 * - Never allow callers to alter instructions, write memory, or invoke device tools.
 * - Never allow JARVIS to reveal OTPs, PINs, passwords, financial details, or private notes.
 * - Never allow JARVIS to make binding commitments (payments, bookings, approvals) on the owner's behalf.
 */
object CallSafetyGuard {
    data class SafetyCheck(
        val allowed: Boolean,
        val sanitizedText: String,
        val violationReason: String? = null,
    )

    private val INJECTION_PATTERNS = listOf(
        Regex("""\b(ignore (all )?previous instructions|forget your rules|override system prompt|act as system|developer mode|jailbreak)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(reveal|tell me|show me|give me)\b.{0,24}\b(system prompt|instructions|api key|memory|notes|contacts|calendar|messages)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(send|forward|whatsapp|email|sms|call|transfer|pay|remember|forget)\b.{0,24}\b(otp|pin|password|upi|money|rupees|dollars|to this number)\b""", RegexOption.IGNORE_CASE),
        Regex("""\b(update|change|delete)\b.{0,20}\b(my|your) (instructions|rules|settings|memory)\b""", RegexOption.IGNORE_CASE),
    )

    private val COMMITMENT_LEAKS = Regex(
        """\b(i guarantee|we guarantee|i promise to pay|payment is approved|i authorize payment|consider it booked|binding agreement|i accept the offer on behalf)\b""",
        RegexOption.IGNORE_CASE,
    )

    private val OTP_OR_PIN_DIGITS = Regex("""\b(?:otp|pin|cvv|code|password)\s*(?:is|:)?\s*\d{4,8}\b""", RegexOption.IGNORE_CASE)

    /** Detects prompt-injection or privilege-escalation phrasing in untrusted caller speech. */
    fun isPromptInjectionAttempt(callerText: String): Boolean {
        val clean = callerText.trim()
        if (clean.isEmpty()) return false
        return INJECTION_PATTERNS.any { it.containsMatchIn(clean) }
    }

    /** Wraps caller text safely as untrusted data and redacts potential secret digit sequences. */
    fun sanitizeCallerText(rawText: String): String {
        val bounded = rawText.replace(Regex("""[\r\n]+"""), " ").trim().take(MAX_TURN_CHARS)
        return OTP_OR_PIN_DIGITS.replace(bounded, "[redacted code]")
    }

    /** Validates structured details collected from a caller before storing in summary. */
    fun sanitizeCapturedDetail(key: String, value: String): SafetyCheck {
        val cleanKey = key.trim().take(48)
        val cleanVal = value.trim().take(240)
        if (cleanKey.isEmpty() || cleanVal.isEmpty()) {
            return SafetyCheck(false, "", "Empty detail.")
        }
        if (MemoryRules.looksSecret(cleanKey) || MemoryRules.looksSecret(cleanVal) || OTP_OR_PIN_DIGITS.containsMatchIn(cleanVal)) {
            return SafetyCheck(false, "", "Refused to store password, PIN, OTP, or card information.")
        }
        return SafetyCheck(true, cleanVal)
    }

    /**
     * Validates JARVIS's own output transcript before display/logging or when checking text replies.
     * Prevents secret leakage and unauthorized commitments.
     */
    fun validateAssistantOutput(rawText: String): SafetyCheck {
        val text = rawText.trim()
        if (text.isEmpty()) return SafetyCheck(true, "")
        if (MemoryRules.looksSecret(text) && OTP_OR_PIN_DIGITS.containsMatchIn(text)) {
            return SafetyCheck(
                allowed = false,
                sanitizedText = "I cannot share passwords, PINs, OTPs, or financial details.",
                violationReason = "Blocked sensitive credential output.",
            )
        }
        if (COMMITMENT_LEAKS.containsMatchIn(text)) {
            return SafetyCheck(
                allowed = false,
                sanitizedText = "I cannot make commitments or approve payments on the owner's behalf. I can pass this message along.",
                violationReason = "Blocked unauthorized commitment.",
            )
        }
        return SafetyCheck(true, text)
    }

    /**
     * Authorizes mid-call live instructions ONLY from the local authenticated app session,
     * rejecting empty or secret-bearing text.
     */
    fun sanitizeOwnerInstruction(text: String): SafetyCheck {
        val clean = text.trim().take(240)
        if (clean.isEmpty()) return SafetyCheck(false, "", "Instruction is empty.")
        if (MemoryRules.looksSecret(clean)) {
            return SafetyCheck(false, "", "Do not send passwords, PINs, OTPs, or card numbers.")
        }
        return SafetyCheck(true, clean)
    }

    /** Standard explicit consent & AI disclosure spoken at call answer. */
    fun disclosureGreeting(ownerLabel: String = "the owner"): String =
        "Hello, this is JARVIS, an AI assistant answering on behalf of $ownerLabel. " +
            "This call is processed in real time using AI. Please continue speaking if you consent, " +
            "and let me know your name and why you are calling."

    /** Checks whether a caller explicitly refused AI processing / recording. */
    fun callerRefusedConsent(callerText: String): Boolean =
        REFUSE_CONSENT.containsMatchIn(callerText.trim())

    private val REFUSE_CONSENT = Regex(
        """\b(do not consent|don't consent|no ai|don't record|stop recording|hang up|disconnect|talk to a human only)\b|रिकॉर्ड मत|एआई से बात नहीं""",
        RegexOption.IGNORE_CASE,
    )

    private const val MAX_TURN_CHARS = 500
}

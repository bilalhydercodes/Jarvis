package app.shilex.android.data

import app.shilex.android.Diag

/**
 * Enforces JARVIS's strict zero-cost Gemini policy:
 * - Only select models eligible for the Google AI Studio free tier (Flash / Hydrogen / Live Flash).
 * - Never switch automatically to a paid-only model (`pro`, `ultra`, `argon`, `neon`, `carbon`, etc.).
 * - Trip a circuit breaker immediately on quota exhaustion (`429`, `RESOURCE_EXHAUSTED`, billing/prepayment)
 *   so AI calls halt cleanly with zero charges and no retry loops.
 */
object FreeTierPolicy {
    /** Live-voice models denied in strict free-tier mode (paid-only or high-cost tiers). */
    private val PAID_OR_EXCLUDED = listOf(
        "pro",
        "ultra",
        "argon",
        "neon",
        "carbon",
        "extended-thinking",
        "translate",
        "deep-research",
        "transcribe",
        "tts",
        "image",
        "thinking",
        "embedding",
        "robotics",
        "computer-use",
    )

    /** Text models eligible for free-tier structured call summaries / Teach JARVIS parsing. */
    val FREE_TEXT_MODELS = listOf(
        "gemini-2.5-flash",
        "gemini-2.5-flash-lite",
        "gemini-3-flash-preview",
        "gemini-4-hydrogen",
    )

    const val DEFAULT_TEXT_MODEL = "gemini-2.5-flash"

    /** True when [modelName] (without "models/") is eligible for strict free-tier live voice use. */
    fun isFreeTierLiveModel(modelName: String): Boolean {
        val lower = modelName.removePrefix("models/").lowercase().trim()
        if (!lower.startsWith("gemini-")) return false
        if (PAID_OR_EXCLUDED.any { it in lower }) return false
        return "flash" in lower || "hydrogen" in lower || lower == "gemini-4-live" || lower == "gemini-3.8-live"
    }

    /** True when [modelName] is eligible for strict free-tier text generation (`generateContent`). */
    fun isFreeTierTextModel(modelName: String): Boolean {
        val lower = modelName.removePrefix("models/").lowercase().trim()
        if (!lower.startsWith("gemini-")) return false
        if (PAID_OR_EXCLUDED.any { it in lower }) return false
        return "flash" in lower || "hydrogen" in lower
    }

    /** Picks the highest-ranked free-tier text model from a `/v1beta/models` JSON payload. */
    fun rankTextModels(json: String): List<String> {
        val models = runCatching { org.json.JSONObject(json).optJSONArray("models") }.getOrNull() ?: return emptyList()
        return (0 until models.length()).mapNotNull { i ->
            val m = models.optJSONObject(i) ?: return@mapNotNull null
            val methods = m.optJSONArray("supportedGenerationMethods")
            val canGenerate = methods != null && (0 until methods.length()).any { methods.optString(it) == "generateContent" }
            val name = m.optString("name").removePrefix("models/")
            name.takeIf { canGenerate && isFreeTierTextModel(it) }
        }.distinct().sortedWith(
            compareByDescending<String> { LiveModels.version(it) }
                .thenBy { if ("lite" in it) 1 else 0 }
                .thenBy { if ("preview" in it || "exp" in it) 1 else 0 }
                .thenBy { it.length },
        )
    }

    /** Detects quota exhaustion, rate-limit, or billing-required responses from REST or WebSocket errors. */
    fun isQuotaOrBillingError(code: Int, message: String): Boolean {
        if (code == 429 || code == 402) return true
        val lower = message.lowercase()
        return QUOTA_KEYWORDS.any { it in lower }
    }

    private val QUOTA_KEYWORDS = listOf(
        "quota",
        "rate limit",
        "resource_exhausted",
        "exceeded",
        "prepayment",
        "billing",
        "credits depleted",
        "free tier",
    )
}

/**
 * In-process circuit breaker protecting the user from quota retry loops or accidental charges.
 * When tripped, call AI turns off until [cooldownUntilMillis] or manual reset by the user.
 */
object QuotaCircuitBreaker {
    data class State(
        val exhausted: Boolean = false,
        val reason: String = "",
        val trippedAtMillis: Long = 0L,
        val cooldownUntilMillis: Long = 0L,
    )

    @Volatile private var state = State()

    fun current(nowMillis: Long = System.currentTimeMillis()): State {
        val s = state
        if (s.exhausted && nowMillis >= s.cooldownUntilMillis) {
            state = State()
            return state
        }
        return s
    }

    fun isBlocked(nowMillis: Long = System.currentTimeMillis()): Boolean = current(nowMillis).exhausted

    fun trip(reason: String, cooldownMs: Long = DEFAULT_COOLDOWN_MS, nowMillis: Long = System.currentTimeMillis()) {
        val cleanReason = reason.trim().ifEmpty { "Free-tier Gemini quota reached." }
        state = State(
            exhausted = true,
            reason = cleanReason,
            trippedAtMillis = nowMillis,
            cooldownUntilMillis = nowMillis + cooldownMs,
        )
        Diag.w("quota: circuit breaker tripped for ${cooldownMs / 1000}s")
    }

    fun reset() {
        state = State()
    }

    private const val DEFAULT_COOLDOWN_MS = 15 * 60 * 1000L
}

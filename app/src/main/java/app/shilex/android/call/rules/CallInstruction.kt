package app.shilex.android.call.rules

import app.shilex.android.call.model.CallCategory

/**
 * Scope of a "Teach JARVIS" call-handling instruction.
 * Ordered roughly from lowest to highest default specificity.
 */
enum class InstructionScope(val label: String, val defaultPriority: Int) {
    GLOBAL("Global", 10),
    CONTEXT("Context-aware", 20),
    CATEGORY("Caller category", 30),
    TEMPORARY("Temporary", 40),
    CONTACT("Contact-specific", 50),
    EMERGENCY_ESCALATE("Emergency escalation", 90),
    NEVER_ANSWER("Never answer", 100),
}

/**
 * One persisted owner instruction for incoming calls. Kept strictly isolated from
 * general memory notes so untrusted caller speech can never read or modify it.
 */
data class CallInstruction(
    val id: String,
    val scope: InstructionScope,
    val instructionText: String,
    val targetContactName: String = "",
    val targetNumber: String = "",
    val targetCategory: CallCategory? = null,
    /** e.g. "busy", "meeting", "sleeping", "driving", "studying", or "" for any context. */
    val contextCondition: String = "",
    val priority: Int = scope.defaultPriority,
    val expiresAtMillis: Long? = null,
    val enabled: Boolean = true,
    val createdAtMillis: Long = System.currentTimeMillis(),
) {
    fun isExpired(nowMillis: Long = System.currentTimeMillis()): Boolean =
        expiresAtMillis != null && nowMillis >= expiresAtMillis
}

/** Two enabled instructions at the same target/scope with contradictory directives. */
data class InstructionConflict(
    val primary: CallInstruction,
    val overridden: CallInstruction,
    val reason: String,
)

/** Outcome of resolving all active instructions for a specific incoming caller & user context. */
data class ResolvedCallPolicy(
    val shouldNeverAnswer: Boolean,
    val forceHandleAll: Boolean,
    val matchedInstructions: List<CallInstruction>,
    val emergencyKeywordsEscalation: Boolean,
    val conflicts: List<InstructionConflict>,
)

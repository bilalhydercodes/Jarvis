package app.shilex.android.call.rules

import app.shilex.android.call.model.CallCategory

/**
 * Resolves applicable "Teach JARVIS" instructions for an incoming call by priority,
 * expiration, contact/number match, category, and user context, and surfaces conflicts.
 * Pure functions, unit-tested without Android.
 */
object InstructionResolver {

    fun resolve(
        all: List<CallInstruction>,
        callerName: String,
        callerNumber: String,
        category: CallCategory,
        userContext: String,
        nowMillis: Long = System.currentTimeMillis(),
    ): ResolvedCallPolicy {
        val active = all.filter { it.enabled && !it.isExpired(nowMillis) }
        val matching = active.filter { matches(it, callerName, callerNumber, category, userContext) }
            .sortedWith(compareByDescending<CallInstruction> { it.priority }.thenByDescending { it.createdAtMillis })

        val conflicts = detectConflicts(matching)
        val neverAnswer = matching.any { it.scope == InstructionScope.NEVER_ANSWER }
        val forceAll = matching.any {
            (it.scope == InstructionScope.TEMPORARY || it.scope == InstructionScope.GLOBAL) &&
                HANDLE_ALL_HINT.containsMatchIn(it.instructionText)
        }
        val emergencyRule = active.any { it.scope == InstructionScope.EMERGENCY_ESCALATE }

        return ResolvedCallPolicy(
            shouldNeverAnswer = neverAnswer,
            forceHandleAll = forceAll,
            matchedInstructions = matching,
            emergencyKeywordsEscalation = emergencyRule,
            conflicts = conflicts,
        )
    }

    fun matches(
        rule: CallInstruction,
        callerName: String,
        callerNumber: String,
        category: CallCategory,
        userContext: String,
    ): Boolean {
        if (rule.contextCondition.isNotBlank() &&
            !rule.contextCondition.equals(userContext, ignoreCase = true)
        ) {
            return false
        }
        return when (rule.scope) {
            InstructionScope.GLOBAL, InstructionScope.TEMPORARY, InstructionScope.EMERGENCY_ESCALATE, InstructionScope.CONTEXT -> true
            InstructionScope.CATEGORY -> rule.targetCategory == null || rule.targetCategory == category
            InstructionScope.CONTACT, InstructionScope.NEVER_ANSWER -> matchesContactOrNumber(rule, callerName, callerNumber, category)
        }
    }

    private fun matchesContactOrNumber(
        rule: CallInstruction,
        callerName: String,
        callerNumber: String,
        category: CallCategory,
    ): Boolean {
        val ruleDigits = rule.targetNumber.filter(Char::isDigit).takeLast(10)
        val callerDigits = callerNumber.filter(Char::isDigit).takeLast(10)
        if (ruleDigits.length >= 6 && callerDigits.endsWith(ruleDigits)) return true

        val ruleName = rule.targetContactName.trim().lowercase()
        val callerLower = callerName.trim().lowercase()
        if (ruleName.isNotEmpty() && callerLower.isNotEmpty()) {
            if (callerLower == ruleName || ruleName in callerLower || callerLower in ruleName) return true
            if (ruleName in MOTHER_ALIASES && MOTHER_ALIASES.any { it in callerLower }) return true
            if (ruleName in FATHER_ALIASES && FATHER_ALIASES.any { it in callerLower }) return true
        }
        if (rule.targetCategory != null && rule.targetCategory == category && ruleName.isEmpty() && ruleDigits.isEmpty()) {
            return true
        }
        return false
    }

    fun detectConflicts(instructions: List<CallInstruction>): List<InstructionConflict> {
        val sorted = instructions.sortedWith(compareByDescending<CallInstruction> { it.priority }.thenByDescending { it.createdAtMillis })
        val conflicts = mutableListOf<InstructionConflict>()
        val hasNeverAnswer = sorted.firstOrNull { it.scope == InstructionScope.NEVER_ANSWER }
        if (hasNeverAnswer != null) {
            sorted.filter { it.id != hasNeverAnswer.id && (it.scope == InstructionScope.CONTACT || it.scope == InstructionScope.CATEGORY) }
                .forEach { other ->
                    conflicts += InstructionConflict(
                        primary = hasNeverAnswer,
                        overridden = other,
                        reason = "\"Never answer\" overrides \"${other.instructionText.take(48)}\".",
                    )
                }
        }
        // Check same-scope contradictory instructions (e.g., decline vs ask/collect).
        val byBucket = sorted.groupBy { Triple(it.scope, it.targetContactName.lowercase(), it.targetCategory) }
        byBucket.values.filter { it.size > 1 }.forEach { group ->
            val top = group.first()
            group.drop(1).forEach { lower ->
                if (contradicts(top.instructionText, lower.instructionText)) {
                    conflicts += InstructionConflict(
                        primary = top,
                        overridden = lower,
                        reason = "Higher-priority/newer rule takes precedence.",
                    )
                }
            }
        }
        return conflicts
    }

    private fun contradicts(a: String, b: String): Boolean {
        val declineA = DECLINE_HINT.containsMatchIn(a)
        val declineB = DECLINE_HINT.containsMatchIn(b)
        val collectA = COLLECT_HINT.containsMatchIn(a)
        val collectB = COLLECT_HINT.containsMatchIn(b)
        return (declineA && collectB) || (declineB && collectA)
    }

    private val MOTHER_ALIASES = setOf("mom", "mother", "mummy", "maa", "ma", "amma", "aai")
    private val FATHER_ALIASES = setOf("dad", "father", "papa", "appa", "baba", "abba")
    private val HANDLE_ALL_HINT = Regex("""\b(handle my calls|screen all|answer my calls|pick up all)\b""", RegexOption.IGNORE_CASE)
    private val DECLINE_HINT = Regex("""\b(decline|reject|refuse|never answer|don't answer|hang up|say no)\b""", RegexOption.IGNORE_CASE)
    private val COLLECT_HINT = Regex("""\b(collect|ask|take|note|get details|talk)\b""", RegexOption.IGNORE_CASE)
}

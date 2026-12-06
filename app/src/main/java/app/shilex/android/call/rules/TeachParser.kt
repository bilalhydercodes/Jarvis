package app.shilex.android.call.rules

import app.shilex.android.call.model.CallCategory
import app.shilex.android.memory.MemoryRules
import java.util.UUID

/**
 * Pure, deterministic natural-language parser for "Teach JARVIS" call instructions.
 * Supports English, Hindi, and Hinglish patterns without needing any paid LLM call.
 */
object TeachParser {
    sealed interface ParseResult {
        data class Parsed(val instruction: CallInstruction) : ParseResult
        data class Rejected(val reason: String) : ParseResult
    }

    private val DURATION_HOURS = Regex("""\b(\d+(?:\.\d+)?|one|two|three|four|five|six|ek|do|teen|char)\s*(?:hours?|hrs?|ghante|ghanta)\b""", RegexOption.IGNORE_CASE)
    private val DURATION_MINUTES = Regex("""\b(\d+|ten|fifteen|twenty|thirty|forty[- ]five|das|pandrah|bees|tees)\s*(?:minutes?|mins?|minute)\b""", RegexOption.IGNORE_CASE)
    private val NEVER_ANSWER = Regex("""\b(never answer|do not answer|don't answer|mat uthao|kabhi mat uthana|block calls? from)\b""", RegexOption.IGNORE_CASE)
    private val EMERGENCY = Regex("""\b(emergency|urgent|accident|hospital|medical|help immediately|immediately notify|turant batao)\b""", RegexOption.IGNORE_CASE)
    private val CONTEXTS = mapOf(
        "meeting" to Regex("""\b(in a meeting|during meeting|meeting mein|meeting)\b""", RegexOption.IGNORE_CASE),
        "sleeping" to Regex("""\b(sleeping|asleep|at night|so raha|so rahi)\b""", RegexOption.IGNORE_CASE),
        "driving" to Regex("""\b(driving|on the road|gaadi chala)\b""", RegexOption.IGNORE_CASE),
        "studying" to Regex("""\b(studying|in class|lecture|padhai|exam)\b""", RegexOption.IGNORE_CASE),
        "busy" to Regex("""\b(when i'?m busy|when busy|busy|vyast)\b""", RegexOption.IGNORE_CASE),
    )

    private val CONTACT_HINTS = listOf(
        Regex("""(?:if|when)\s+(?:my\s+)?([a-zA-Z\u0900-\u097F][a-zA-Z\u0900-\u097F0-9 .'-]{1,32}?)\s+(?:calls?|rings?|phone kare|call kare)\b""", RegexOption.IGNORE_CASE),
        Regex("""(?:from|for)\s+contact\s+([a-zA-Z\u0900-\u097F][a-zA-Z\u0900-\u097F0-9 .'-]{1,32}?)(?:,|$)""", RegexOption.IGNORE_CASE),
        Regex("""never answer calls?\s+from\s+([a-zA-Z\u0900-\u097F0-9 +'-]{2,40})""", RegexOption.IGNORE_CASE),
    )

    private val PHONE_IN_TEXT = Regex("""(\+?\d[\d\s-]{6,15}\d)""")

    private val CATEGORY_PATTERNS = listOf(
        CallCategory.RECRUITMENT to Regex("""\b(recruiter|hr|hiring|interview|job offer|talent acquisition)\b""", RegexOption.IGNORE_CASE),
        CallCategory.DELIVERY to Regex("""\b(delivery|courier|amazon|flipkart|swiggy|zomato|blinkit|zepto|parcel|package)\b""", RegexOption.IGNORE_CASE),
        CallCategory.PROMOTIONAL to Regex("""\b(salesperson|sales|marketing|telemarketer|promotional|credit card|loan offer|insurance agent|spam)\b""", RegexOption.IGNORE_CASE),
        CallCategory.FAMILY to Regex("""\b(family|mother|mom|mummy|maa|father|dad|papa|sister|brother|wife|husband|parents)\b""", RegexOption.IGNORE_CASE),
        CallCategory.FRIENDS to Regex("""\b(friend|friends|dost|buddy)\b""", RegexOption.IGNORE_CASE),
        CallCategory.COLLEGE to Regex("""\b(college|university|professor|teacher|dean|classmate|campus)\b""", RegexOption.IGNORE_CASE),
        CallCategory.BUSINESS to Regex("""\b(client|customer|business|vendor|boss|manager|colleague|teammate)\b""", RegexOption.IGNORE_CASE),
    )

    private val GENERIC_SUBJECTS = setOf(
        "anyone", "someone", "anybody", "everybody", "everyone", "unknown", "stranger", "a person",
        "a recruiter", "recruiter", "a delivery person", "delivery person", "a salesperson", "salesperson",
        "a friend", "friend", "my friend", "family", "a client", "client", "a caller", "caller",
    )

    fun parse(rawText: String, nowMillis: Long = System.currentTimeMillis()): ParseResult {
        val text = rawText.trim().replace(Regex("\\s+"), " ")
        if (text.length < 4) return ParseResult.Rejected("Please enter a clearer instruction.")
        if (MemoryRules.looksSecret(text)) {
            return ParseResult.Rejected("Instructions cannot contain passwords, PINs, OTPs, or card numbers.")
        }

        val durationMs = parseDurationMillis(text)
        val expiresAt = durationMs?.let { nowMillis + it }
        val context = CONTEXTS.entries.firstOrNull { (_, rx) -> rx.containsMatchIn(text) }?.key.orEmpty()
        val phone = PHONE_IN_TEXT.find(text)?.groupValues?.get(1)?.trim().orEmpty()
        val category = CATEGORY_PATTERNS.firstOrNull { (_, rx) -> rx.containsMatchIn(text) }?.first

        val rawContact = CONTACT_HINTS.firstNotNullOfOrNull { rx ->
            rx.find(text)?.groupValues?.getOrNull(1)?.trim()
        }?.takeUnless { candidate ->
            candidate.lowercase() in GENERIC_SUBJECTS ||
                candidate.lowercase().startsWith("these ") ||
                candidate.lowercase().startsWith("selected ")
        }.orEmpty()

        // Family terms like "my mother" can match both Family category and Contact alias "Mom"/"Mother".
        val isFamilyAlias = rawContact.lowercase() in setOf("mother", "mom", "mummy", "maa", "father", "dad", "papa", "wife", "husband")

        val scope = when {
            NEVER_ANSWER.containsMatchIn(text) -> InstructionScope.NEVER_ANSWER
            EMERGENCY.containsMatchIn(text) && (category == null && rawContact.isEmpty()) -> InstructionScope.EMERGENCY_ESCALATE
            rawContact.isNotEmpty() || phone.isNotEmpty() -> InstructionScope.CONTACT
            durationMs != null && category == null -> InstructionScope.TEMPORARY
            category != null -> InstructionScope.CATEGORY
            context.isNotEmpty() -> InstructionScope.CONTEXT
            else -> InstructionScope.GLOBAL
        }

        val contactName = when {
            isFamilyAlias -> rawContact.replaceFirstChar { it.uppercase() }
            scope == InstructionScope.NEVER_ANSWER && rawContact.isEmpty() && phone.isEmpty() -> ""
            else -> rawContact
        }

        val instruction = CallInstruction(
            id = UUID.randomUUID().toString(),
            scope = scope,
            instructionText = text,
            targetContactName = contactName,
            targetNumber = phone,
            targetCategory = if (contactName.isEmpty() || isFamilyAlias) category else null,
            contextCondition = context,
            priority = scope.defaultPriority + if (expiresAt != null && scope != InstructionScope.TEMPORARY) 5 else 0,
            expiresAtMillis = expiresAt,
            createdAtMillis = nowMillis,
        )
        return ParseResult.Parsed(instruction)
    }

    fun parseDurationMillis(text: String): Long? {
        DURATION_HOURS.find(text)?.let { m ->
            val hours = parseWordOrNumber(m.groupValues[1]) ?: return@let
            return (hours * 3_600_000.0).toLong().coerceAtLeast(60_000L)
        }
        DURATION_MINUTES.find(text)?.let { m ->
            val mins = parseWordOrNumber(m.groupValues[1]) ?: return@let
            return (mins * 60_000.0).toLong().coerceAtLeast(60_000L)
        }
        return null
    }

    private fun parseWordOrNumber(token: String): Double? = token.toDoubleOrNull() ?: when (token.lowercase().replace('-', ' ')) {
        "one", "ek" -> 1.0
        "two", "do" -> 2.0
        "three", "teen" -> 3.0
        "four", "char" -> 4.0
        "five" -> 5.0
        "six" -> 6.0
        "ten", "das" -> 10.0
        "fifteen", "pandrah" -> 15.0
        "twenty", "bees" -> 20.0
        "thirty", "tees" -> 30.0
        "forty five" -> 45.0
        else -> null
    }
}

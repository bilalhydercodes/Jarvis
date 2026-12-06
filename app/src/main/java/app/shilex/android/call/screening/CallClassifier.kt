package app.shilex.android.call.screening

import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallUrgency

/**
 * Multi-signal call screening classifier combining contact relationship and conversational context
 * (never relying solely on phone numbers). Safe by default: important categories are never
 * auto-rejected purely from AI heuristics. Pure functions, unit-tested.
 */
object CallClassifier {
    data class Signals(
        val callerName: String,
        val isSavedContact: Boolean,
        val callerTranscript: String = "",
        val existingCategory: CallCategory = CallCategory.UNKNOWN,
    )

    data class Classification(
        val category: CallCategory,
        val urgency: CallUrgency,
        val intentionHint: String,
        val canAutoReject: Boolean,
    )

    private val EMERGENCY_RX = Regex(
        """\b(emergency|urgent|accident|hospital|icu|ambulance|police|fire|critical|help immediately|emergency hai|hospital mein)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SCAM_RX = Regex(
        """\b(share otp|tell me the otp|kyc suspended|account blocked|lottery|prize won|remote access|anydesk|teamviewer|digital arrest|customs parcel|transfer money now|upi pin)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val PROMO_RX = Regex(
        """\b(credit card|personal loan|pre-approved|insurance policy|real estate|investment plan|special offer|limited time offer|free demo|subscription upgrade|telemarketing)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val RECRUIT_RX = Regex(
        """\b(recruiter|hiring|interview|job opportunity|opening|resume|cv|hr calling|talent acquisition|ctc|package|salary)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val DELIVERY_RX = Regex(
        """\b(delivery|courier|parcel|package|swiggy|zomato|amazon|flipkart|blinkit|zepto|blue dart|delhivery|gate|security|otp for delivery)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val FAMILY_NAME_RX = Regex("""\b(mom|mother|mummy|maa|dad|father|papa|sister|brother|wife|husband|family|home|bhai|didi|bhaiya)\b""", RegexOption.IGNORE_CASE)
    private val COLLEGE_RX = Regex("""\b(college|university|professor|dean|hod|exam|assignment|campus|placement|classmate)\b""", RegexOption.IGNORE_CASE)
    private val BUSINESS_RX = Regex("""\b(client|project|meeting|invoice|contract|vendor|office|manager|team|standup)\b""", RegexOption.IGNORE_CASE)

    fun classify(signals: Signals): Classification {
        val text = signals.callerTranscript.trim()
        val name = signals.callerName.trim()

        val category = when {
            EMERGENCY_RX.containsMatchIn(text) -> CallCategory.EMERGENCY
            SCAM_RX.containsMatchIn(text) -> CallCategory.SUSPECTED_SCAM
            RECRUIT_RX.containsMatchIn(text) -> CallCategory.RECRUITMENT
            DELIVERY_RX.containsMatchIn(text) -> CallCategory.DELIVERY
            PROMO_RX.containsMatchIn(text) -> CallCategory.PROMOTIONAL
            COLLEGE_RX.containsMatchIn(text) || COLLEGE_RX.containsMatchIn(name) -> CallCategory.COLLEGE
            BUSINESS_RX.containsMatchIn(text) -> CallCategory.BUSINESS
            FAMILY_NAME_RX.containsMatchIn(name) || FAMILY_NAME_RX.containsMatchIn(text) -> CallCategory.FAMILY
            signals.existingCategory != CallCategory.UNKNOWN -> signals.existingCategory
            signals.isSavedContact -> CallCategory.FRIENDS
            else -> CallCategory.UNKNOWN
        }

        val urgency = when {
            category == CallCategory.EMERGENCY -> CallUrgency.EMERGENCY
            category == CallCategory.DELIVERY || category == CallCategory.RECRUITMENT -> CallUrgency.HIGH
            category == CallCategory.FAMILY || category == CallCategory.BUSINESS || category == CallCategory.COLLEGE -> CallUrgency.MEDIUM
            category == CallCategory.PROMOTIONAL || category == CallCategory.SUSPECTED_SCAM -> CallUrgency.LOW
            else -> CallUrgency.MEDIUM
        }

        val intention = when (category) {
            CallCategory.EMERGENCY -> "Urgent / emergency matter"
            CallCategory.SUSPECTED_SCAM -> "Potential scam or OTP/KYC phishing"
            CallCategory.DELIVERY -> "Delivery or courier coordination"
            CallCategory.RECRUITMENT -> "Job / recruitment inquiry"
            CallCategory.PROMOTIONAL -> "Sales or promotional offer"
            CallCategory.BUSINESS -> "Work or business call"
            CallCategory.COLLEGE -> "College or academic matter"
            CallCategory.FAMILY -> "Family check-in"
            CallCategory.FRIENDS -> "Personal / friend call"
            CallCategory.UNKNOWN -> if (text.isBlank()) "Identifying caller..." else "General inquiry"
        }

        // Safety invariant: never auto-reject potentially important calls based solely on AI classification.
        val canAutoReject = !signals.isSavedContact &&
            !category.protectedFromAutoReject &&
            (category == CallCategory.PROMOTIONAL || category == CallCategory.SUSPECTED_SCAM)

        return Classification(
            category = category,
            urgency = urgency,
            intentionHint = intention,
            canAutoReject = canAutoReject,
        )
    }
}

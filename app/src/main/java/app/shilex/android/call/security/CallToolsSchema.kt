package app.shilex.android.call.security

import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallUrgency
import app.shilex.android.tools.Schema
import org.json.JSONArray

/**
 * Isolated function declarations exposed ONLY to the incoming-call Gemini Live session.
 * Personal device tools (WhatsApp, SMS, Calls, Calendar, Memory, UI Automation, Notifications)
 * are strictly excluded by architecture so an untrusted caller can never reach them.
 */
object CallToolsSchema {
    const val TOOL_REPORT_STATE = "report_call_state"
    const val TOOL_CAPTURE_DETAIL = "capture_call_detail"
    const val TOOL_EMERGENCY_ALERT = "request_emergency_alert"
    const val TOOL_END_CALL = "end_call_politely"

    val ALLOWED_CALL_TOOLS = setOf(
        TOOL_REPORT_STATE,
        TOOL_CAPTURE_DETAIL,
        TOOL_EMERGENCY_ALERT,
        TOOL_END_CALL,
    )

    fun declarations(): JSONArray = JSONArray().apply {
        put(
            Schema.function(
                TOOL_REPORT_STATE,
                "Updates the caller's identified category, intention, urgency, and language for the live monitoring screen.",
                Schema.string("category", "Caller category.", required = true, choices = CallCategory.entries.map { it.name }),
                Schema.string("urgency", "Estimated urgency.", required = true, choices = CallUrgency.entries.map { it.name }),
                Schema.string("intention", "Short summary of why they are calling.", required = true),
                Schema.string("caller_name", "Caller's name or organization if stated."),
                Schema.string("language", "Detected language such as en, hi, hinglish, kn."),
                Schema.boolean("callback_requested", "True if caller asked for a callback."),
            ),
        )
        put(
            Schema.function(
                TOOL_CAPTURE_DETAIL,
                "Records one structured non-sensitive detail mentioned by the caller (company, role, salary range, order/package info, deadline). Never record OTPs, PINs, passwords, or bank numbers.",
                Schema.string("key", "Short label such as company, role, salary_range, delivery_from, deadline.", required = true),
                Schema.string("value", "Short factual value stated by the caller.", required = true),
            ),
        )
        put(
            Schema.function(
                TOOL_EMERGENCY_ALERT,
                "Triggers an immediate urgent alert on the owner's phone when the caller reports a genuine emergency.",
                Schema.string("reason", "Brief description of the emergency.", required = true),
            ),
        )
        put(
            Schema.function(
                TOOL_END_CALL,
                "Ends the call after saying goodbye politely (e.g. caller refused AI consent, finished leaving message, or spam/promotional offer declined).",
                Schema.string("reason", "Why the call is ending.", required = true),
            ),
        )
    }
}

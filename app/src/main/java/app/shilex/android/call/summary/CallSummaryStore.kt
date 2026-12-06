package app.shilex.android.call.summary

import android.content.Context
import app.shilex.android.call.model.CallCategory
import app.shilex.android.call.model.CallSpeaker
import app.shilex.android.call.model.CallTransport
import app.shilex.android.call.model.CallTurn
import app.shilex.android.call.model.CallUrgency
import org.json.JSONArray
import org.json.JSONObject

/**
 * Local private storage for call summaries and emergency alerts (`SharedPreferences`, never backed up).
 * Provides keyword/category search and retention deletion controls.
 */
class CallSummaryStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("call_summaries", Context.MODE_PRIVATE)

    fun all(): List<CallSummary> {
        val raw = runCatching { JSONArray(prefs.getString(KEY_SUMMARIES, "[]")) }.getOrDefault(JSONArray())
        return (0 until raw.length()).mapNotNull { i -> decodeSummary(raw.optJSONObject(i)) }
            .sortedByDescending { it.timestampMillis }
    }

    fun search(query: String, category: CallCategory? = null): List<CallSummary> {
        val q = query.trim().lowercase()
        return all().filter { s ->
            (category == null || s.category == category) && (
                q.isEmpty() ||
                    s.callerName.lowercase().contains(q) ||
                    s.callerNumber.lowercase().contains(q) ||
                    s.reason.lowercase().contains(q) ||
                    s.conciseSummary.lowercase().contains(q) ||
                    s.importantDetails.values.any { it.lowercase().contains(q) } ||
                    s.requestedActions.any { it.lowercase().contains(q) }
                )
        }
    }

    fun add(summary: CallSummary) {
        val updated = (listOf(summary) + all().filterNot { it.id == summary.id }).take(MAX_SUMMARIES)
        saveSummaries(updated)
    }

    fun delete(id: String) = saveSummaries(all().filterNot { it.id == id })

    fun clearAll() {
        saveSummaries(emptyList())
        saveAlerts(emptyList())
    }

    fun emergencyAlerts(): List<EmergencyCallAlert> {
        val raw = runCatching { JSONArray(prefs.getString(KEY_ALERTS, "[]")) }.getOrDefault(JSONArray())
        return (0 until raw.length()).mapNotNull { i ->
            val o = raw.optJSONObject(i) ?: return@mapNotNull null
            EmergencyCallAlert(
                id = o.optString("id").ifEmpty { return@mapNotNull null },
                callerLabel = o.optString("caller"),
                callerNumber = o.optString("number"),
                reason = o.optString("reason"),
                atMillis = o.optLong("at", 0L),
                acknowledged = o.optBoolean("ack", false),
            )
        }.sortedByDescending { it.atMillis }
    }

    fun addAlert(alert: EmergencyCallAlert) {
        val updated = (listOf(alert) + emergencyAlerts().filterNot { it.id == alert.id }).take(MAX_ALERTS)
        saveAlerts(updated)
    }

    fun acknowledgeAlert(id: String) {
        saveAlerts(emergencyAlerts().map { if (it.id == id) it.copy(acknowledged = true) else it })
    }

    private fun saveSummaries(list: List<CallSummary>) {
        val arr = JSONArray()
        list.forEach { arr.put(encodeSummary(it)) }
        prefs.edit().putString(KEY_SUMMARIES, arr.toString()).apply()
    }

    private fun saveAlerts(list: List<EmergencyCallAlert>) {
        val arr = JSONArray()
        list.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("caller", it.callerLabel)
                    .put("number", it.callerNumber)
                    .put("reason", it.reason)
                    .put("at", it.atMillis)
                    .put("ack", it.acknowledged),
            )
        }
        prefs.edit().putString(KEY_ALERTS, arr.toString()).apply()
    }

    private fun encodeSummary(s: CallSummary): JSONObject {
        val detailsObj = JSONObject()
        s.importantDetails.forEach { (k, v) -> detailsObj.put(k, v) }
        val turnsArr = JSONArray()
        s.retainedTranscript.forEach { t ->
            turnsArr.put(JSONObject().put("speaker", t.speaker.name).put("text", t.text).put("at", t.atMillis))
        }
        return JSONObject()
            .put("id", s.id)
            .put("name", s.callerName)
            .put("number", s.callerNumber)
            .put("category", s.category.name)
            .put("urgency", s.urgency.name)
            .put("reason", s.reason)
            .put("summary", s.conciseSummary)
            .put("details", detailsObj)
            .put("actions", JSONArray(s.requestedActions))
            .put("callback", s.callbackRecommendation)
            .put("deadlines", JSONArray(s.deadlines))
            .put("duration", s.durationSeconds)
            .put("transport", s.transport.name)
            .put("consent", s.aiConsentObtained)
            .put("takenOver", s.takenOverByOwner)
            .put("quotaFallback", s.quotaFallbackUsed)
            .put("ts", s.timestampMillis)
            .put("transcript", turnsArr)
    }

    private fun decodeSummary(o: JSONObject?): CallSummary? {
        o ?: return null
        val id = o.optString("id").ifEmpty { return null }
        val category = runCatching { CallCategory.valueOf(o.optString("category")) }.getOrDefault(CallCategory.UNKNOWN)
        val urgency = runCatching { CallUrgency.valueOf(o.optString("urgency")) }.getOrDefault(CallUrgency.MEDIUM)
        val transport = runCatching { CallTransport.valueOf(o.optString("transport")) }.getOrDefault(CallTransport.SIMULATOR)
        val details = linkedMapOf<String, String>()
        o.optJSONObject("details")?.let { obj ->
            obj.keys().forEach { k -> details[k] = obj.optString(k) }
        }
        val actionsArr = o.optJSONArray("actions") ?: JSONArray()
        val actions = (0 until actionsArr.length()).mapNotNull { actionsArr.optString(it).takeIf(String::isNotBlank) }
        val deadlinesArr = o.optJSONArray("deadlines") ?: JSONArray()
        val deadlines = (0 until deadlinesArr.length()).mapNotNull { deadlinesArr.optString(it).takeIf(String::isNotBlank) }
        val turnsArr = o.optJSONArray("transcript") ?: JSONArray()
        val transcript = (0 until turnsArr.length()).mapNotNull { i ->
            val t = turnsArr.optJSONObject(i) ?: return@mapNotNull null
            val sp = runCatching { CallSpeaker.valueOf(t.optString("speaker")) }.getOrNull() ?: return@mapNotNull null
            CallTurn(sp, t.optString("text"), t.optLong("at"))
        }
        return CallSummary(
            id = id,
            callerName = o.optString("name"),
            callerNumber = o.optString("number"),
            category = category,
            urgency = urgency,
            reason = o.optString("reason"),
            conciseSummary = o.optString("summary"),
            importantDetails = details,
            requestedActions = actions,
            callbackRecommendation = o.optString("callback"),
            deadlines = deadlines,
            durationSeconds = o.optLong("duration", 0L),
            transport = transport,
            aiConsentObtained = o.optBoolean("consent", false),
            takenOverByOwner = o.optBoolean("takenOver", false),
            quotaFallbackUsed = o.optBoolean("quotaFallback", false),
            timestampMillis = o.optLong("ts", 0L),
            retainedTranscript = transcript,
        )
    }

    private companion object {
        const val KEY_SUMMARIES = "summaries"
        const val KEY_ALERTS = "emergency_alerts"
        const val MAX_SUMMARIES = 100
        const val MAX_ALERTS = 30
    }
}

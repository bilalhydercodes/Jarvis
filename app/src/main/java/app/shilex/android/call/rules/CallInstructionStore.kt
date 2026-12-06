package app.shilex.android.call.rules

import android.content.Context
import app.shilex.android.call.model.CallCategory
import app.shilex.android.memory.MemoryRules
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists "Teach JARVIS" call-handling rules in a dedicated app-private SharedPreferences file,
 * strictly isolated from general MemoryStore notes so caller speech can never read or mutate them.
 */
class CallInstructionStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("call_instructions", Context.MODE_PRIVATE)

    fun all(includeExpired: Boolean = true, nowMillis: Long = System.currentTimeMillis()): List<CallInstruction> {
        val raw = runCatching { JSONArray(prefs.getString(KEY_RULES, "[]")) }.getOrDefault(JSONArray())
        val parsed = (0 until raw.length()).mapNotNull { i -> decode(raw.optJSONObject(i)) }
        return if (includeExpired) parsed else parsed.filter { !it.isExpired(nowMillis) }
    }

    fun addOrUpdate(rule: CallInstruction): Boolean {
        if (MemoryRules.looksSecret(rule.instructionText)) return false
        val others = all().filterNot { it.id == rule.id }
        save(others + rule)
        return true
    }

    fun delete(id: String) {
        save(all().filterNot { it.id == id })
    }

    fun setEnabled(id: String, enabled: Boolean) {
        save(all().map { if (it.id == id) it.copy(enabled = enabled) else it })
    }

    fun pruneExpired(nowMillis: Long = System.currentTimeMillis()) {
        save(all().filterNot { it.isExpired(nowMillis) })
    }

    fun clearAll() = save(emptyList())

    /** Seeds sensible starter presets only if requested by the user from UI. */
    fun seedDefaultsIfEmpty(nowMillis: Long = System.currentTimeMillis()) {
        if (all().isNotEmpty()) return
        val presets = listOf(
            "If my mother calls, ask whether everything is okay.",
            "If a recruiter calls, collect their name, company, position, and callback details.",
            "If a delivery person calls, collect the delivery details without revealing sensitive information.",
            "If a salesperson calls, politely decline their offer.",
            "If anyone mentions an emergency, immediately notify me.",
        ).mapNotNull { text ->
            (TeachParser.parse(text, nowMillis) as? TeachParser.ParseResult.Parsed)?.instruction
        }
        save(presets)
    }

    private fun save(list: List<CallInstruction>) {
        val array = JSONArray()
        list.takeLast(MAX_INSTRUCTIONS).forEach { array.put(encode(it)) }
        prefs.edit().putString(KEY_RULES, array.toString()).apply()
    }

    private fun encode(r: CallInstruction): JSONObject = JSONObject()
        .put("id", r.id)
        .put("scope", r.scope.name)
        .put("text", r.instructionText)
        .put("contact", r.targetContactName)
        .put("number", r.targetNumber)
        .put("category", r.targetCategory?.name ?: "")
        .put("context", r.contextCondition)
        .put("priority", r.priority)
        .put("expiresAt", r.expiresAtMillis ?: -1L)
        .put("enabled", r.enabled)
        .put("createdAt", r.createdAtMillis)

    private fun decode(o: JSONObject?): CallInstruction? {
        o ?: return null
        val scope = runCatching { InstructionScope.valueOf(o.optString("scope")) }.getOrNull() ?: return null
        val catName = o.optString("category")
        val cat = if (catName.isNotEmpty()) runCatching { CallCategory.valueOf(catName) }.getOrNull() else null
        val exp = o.optLong("expiresAt", -1L).takeIf { it > 0L }
        return CallInstruction(
            id = o.optString("id").ifEmpty { return null },
            scope = scope,
            instructionText = o.optString("text").ifEmpty { return null },
            targetContactName = o.optString("contact"),
            targetNumber = o.optString("number"),
            targetCategory = cat,
            contextCondition = o.optString("context"),
            priority = o.optInt("priority", scope.defaultPriority),
            expiresAtMillis = exp,
            enabled = o.optBoolean("enabled", true),
            createdAtMillis = o.optLong("createdAt", 0L),
        )
    }

    private companion object {
        const val KEY_RULES = "rules"
        const val MAX_INSTRUCTIONS = 100
    }
}

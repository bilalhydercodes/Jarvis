package app.shilex.android.wake

import org.json.JSONArray
import org.json.JSONObject

/**
 * The wake phrase, in one place for a future rename. It only wakes JARVIS: it is never proof of
 * who is speaking (anyone, or a video, can say it), so nothing sensitive is unlocked by it.
 */
object WakePhrase {
    /** What the user says and what the screens show. */
    const val PHRASE = "Hey Jarvis"

    /** The words the offline engine listens for (lower case, words in its vocabulary). */
    val WORDS: List<String> = PHRASE.lowercase().split(" ")

    /** Vosk grammar: the phrase, or "anything else". Anything else must not wake. */
    fun grammar(): String = JSONArray(listOf(WORDS.joinToString(" "), WORDS.last(), "[unk]")).toString()

    /**
     * True when a Vosk result (with word confidences) contains the whole phrase, each word heard
     * with at least [minConf]. Pure, so the accept rule is unit-tested.
     */
    /** Openers people use before the name ("hey/hi/ok jarvis"); the name itself must be heard. */
    private val OPENERS = setOf("hey", "hi", "hay", "a", "ok", "okay", "he")

    fun inPartial(partial: String): Boolean = Regex("\\b${WORDS.last()}\\b").containsMatchIn(partial)

    fun matches(resultJson: String, minConf: Double, needOpener: Boolean = false): Boolean =
        (confidence(resultJson, needOpener) ?: -1.0) >= minConf

    /** True if [text] (what the command recogniser heard) is nothing but the wake phrase again. */
    fun onlyThePhrase(text: String): Boolean {
        val words = text.lowercase().replace(Regex("[^a-z ]"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        return words.isNotEmpty() && words.size <= 3 && words.all { it in OPENERS || it.startsWith(WORDS.last().take(4)) }
    }

    /** The weakest word confidence of the best full phrase in a Vosk result, or null if the phrase isn't there. */
    fun confidence(resultJson: String, needOpener: Boolean = false): Double? {
        val words = runCatching { JSONObject(resultJson).optJSONArray("result") }.getOrNull() ?: return null
        val heard = (0 until words.length()).map { words.getJSONObject(it) }
        // The name must be heard clearly, right after an opener ("hey jarvis") or at the start of
        // what was said; the opener itself is often swallowed, so only the name's confidence counts.
        var best: Double? = null
        val name = WORDS.last()
        heard.forEachIndexed { i, w ->
            if (w.optString("word") != name) return@forEachIndexed
            val opener = i > 0 && heard[i - 1].optString("word") in OPENERS
            // Under a playing video the name alone is common ("Jarvis" in a film): require the opener.
            if (!opener && (needOpener || i != 0)) return@forEachIndexed
            val conf = w.optDouble("conf", 0.0)
            if (best == null || conf > best!!) best = conf
        }
        return best
    }
}

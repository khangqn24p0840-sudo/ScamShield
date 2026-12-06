package vn.scamshield

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** User suggestions stay local and pending until a reviewer confirms them. */
object UserTrainingFeedback {
    private const val PREFS = "scamshield_ml_feedback"
    private const val KEY = "entries"
    private const val MAX_ENTRIES = 500
    private val stage1 = setOf("legitimate", "spam", "scam", "uncertain")
    private val stage2 = setOf("phishing", "financial_scam", "job_scam", "impersonation_scam")

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun read(c: Context): JSONArray = try {
        JSONArray(prefs(c).getString(KEY, "[]") ?: "[]")
    } catch (_: Exception) { JSONArray() }

    @Synchronized
    fun add(c: Context, content: String, label: String, subtype: String, source: String, predictedScore: Int, predictedLevel: String): Boolean {
        val text = content.trim().take(2000)
        if (text.isBlank() || label !in stage1 || (label == "scam" && subtype.isNotBlank() && subtype !in stage2)) return false
        val safeSubtype = if (label == "scam") subtype else ""
        val idInput = ScamDetector.norm(text) + "|" + label + "|" + safeSubtype
        val id = MessageDigest.getInstance("SHA-256").digest(idInput.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> (byte.toInt() and 0xff).toString(16).padStart(2, '0') }
        val entries = read(c)
        for (i in 0 until entries.length()) {
            if (entries.optJSONObject(i)?.optString("id") == id) return false
        }
        val status = if (label == "uncertain") "uncertain" else "pending_review"
        entries.put(JSONObject()
            .put("id", id).put("content", text)
            .put("suggested_stage1_label", if (label == "uncertain") "" else label)
            .put("suggested_stage2_label", safeSubtype).put("source", source.take(32))
            .put("predicted_risk_score", predictedScore.coerceIn(0, 100))
            .put("predicted_risk_level", predictedLevel.take(24))
            .put("created_at_ms", System.currentTimeMillis()).put("review_status", status))
        val capped = JSONArray()
        val start = (entries.length() - MAX_ENTRIES).coerceAtLeast(0)
        for (i in start until entries.length()) capped.put(entries.get(i))
        prefs(c).edit().putString(KEY, capped.toString()).apply()
        return true
    }

    fun count(c: Context): Int = read(c).length()

    fun exportCsv(c: Context): String {
        val columns = listOf("content", "suggested_stage1_label", "suggested_stage2_label", "source", "predicted_risk_score", "predicted_risk_level", "created_at_ms", "review_status")
        fun cell(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""
        val rows = mutableListOf(columns.joinToString(",") { cell(it) })
        val entries = read(c)
        for (i in 0 until entries.length()) {
            val item = entries.optJSONObject(i) ?: continue
            rows += columns.joinToString(",") { key -> cell(item.optString(key)) }
        }
        return "\uFEFF" + rows.joinToString("\r\n") + "\r\n"
    }
}

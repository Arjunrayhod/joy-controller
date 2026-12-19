package inc.`fun`.joyride

import android.content.Context
import org.json.JSONArray

/**
 * Persistent on-device memory for workflows, preferences, and skills
 * the agent learns from the user across sessions—no APK rebuild required.
 */
class AgentMemoryStore(context: Context) {
    companion object {
        private const val PREFS_NAME = "agent_memory"
        private const val KEY_RULES = "learned_rules"
        private const val MAX_RULES = 25
    }

    private val store = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getAll(): List<String> {
        val raw = store.getString(KEY_RULES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.getOrDefault(emptyList())
    }

    fun addRule(rule: String): Boolean {
        val clean = rule.trim().replace("\n", " ").take(240)
        if (clean.isEmpty()) return false
        val current = getAll().toMutableList()
        if (current.any { it.equals(clean, ignoreCase = true) }) return true
        if (current.size >= MAX_RULES) current.removeAt(0)
        current.add(clean)
        store.edit().putString(KEY_RULES, JSONArray(current).toString()).apply()
        return true
    }

    fun clear() {
        store.edit().remove(KEY_RULES).apply()
    }

    fun formatForPrompt(): String {
        val rules = getAll()
        if (rules.isEmpty()) return ""
        return buildString {
            appendLine("\n[LEARNED_USER_PREFERENCES_AND_WORKFLOWS]")
            rules.forEachIndexed { idx, r -> appendLine("${idx + 1}. $r") }
        }.trimEnd()
    }
}

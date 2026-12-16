package app.livetranslate

import android.content.Context

class Prefs(context: Context) {
    private val sp = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var source: String
        get() = sp.getString("source", "ko") ?: "ko"
        set(v) = sp.edit().putString("source", v).apply()

    var target: String
        get() = sp.getString("target", "th") ?: "th"
        set(v) = sp.edit().putString("target", v).apply()

    /** "gemini" หรือ "mlkit" */
    var engine: String
        get() = sp.getString("engine", "claude") ?: "claude"
        set(v) = sp.edit().putString("engine", v).apply()

    var apiKey: String
        get() = sp.getString("apiKey", "") ?: ""
        set(v) = sp.edit().putString("apiKey", v.trim()).apply()

    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) = sp.edit().putString("model", v.trim().ifEmpty { DEFAULT_MODEL }).apply()

    var claudeKey: String
        get() = sp.getString("claudeKey", "") ?: ""
        set(v) = sp.edit().putString("claudeKey", v.trim()).apply()

    var claudeModel: String
        get() = sp.getString("claudeModel", DEFAULT_CLAUDE) ?: DEFAULT_CLAUDE
        set(v) = sp.edit().putString("claudeModel", v.trim().ifEmpty { DEFAULT_CLAUDE }).apply()

    var settleMs: Long
        get() = sp.getLong("settleMs", 400L)
        set(v) = sp.edit().putLong("settleMs", v).apply()

    companion object {
        const val DEFAULT_MODEL = "gemini-3.8-flash"
        const val DEFAULT_CLAUDE = "claude-haiku-5-5"
    }
}

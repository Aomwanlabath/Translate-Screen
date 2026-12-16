package app.livetranslate

import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/** เรียกจาก background thread เท่านั้น (บล็อกจนเสร็จ) */
interface TextTranslator {
    fun translate(texts: List<String>): List<String>
    fun close() {}
}

class GeminiTranslator(
    private val apiKey: String,
    private val model: String,
    private val src: String,
    private val tgt: String,
) : TextTranslator {

    private val system =
        "You are a professional translator of comics (manhwa, manga, webtoons). " +
            "The user sends a JSON array of strings: speech bubbles and captions from ONE page, in reading order. " +
            "Translate every item from ${Langs.english(src)} to ${Langs.english(tgt)}. " +
            "Use the other items as context. Keep each translation natural, in spoken style, " +
            "and as short as possible so it fits in a speech bubble. " +
            "Translate sound effects into short equivalents. Add no notes. " +
            "Return ONLY a JSON array of strings with exactly the same number of items in the same order."

    override fun translate(texts: List<String>): List<String> {
        if (texts.isEmpty()) return emptyList()

        val body = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
            )
            .put(
                "contents",
                JSONArray().put(
                    JSONObject().put("role", "user").put(
                        "parts",
                        JSONArray().put(JSONObject().put("text", JSONArray(texts).toString()))
                    )
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.3)
                    .put("responseMimeType", "application/json")
                    .put(
                        "responseSchema",
                        JSONObject().put("type", "ARRAY")
                            .put("items", JSONObject().put("type", "STRING"))
                    )
            )

        val url = URL("https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}:generateContent")
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 40_000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("x-goog-api-key", apiKey)
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IOException("Gemini $code: ${errorMessage(text)}")

            val out = JSONObject(text)
                .getJSONArray("candidates").getJSONObject(0)
                .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                .getString("text")
            val arr = JSONArray(out)
            return List(texts.size) { i -> arr.optString(i, texts[i]).ifBlank { texts[i] } }
        } finally {
            conn.disconnect()
        }
    }

    private fun errorMessage(raw: String): String = try {
        JSONObject(raw).getJSONObject("error").getString("message")
    } catch (e: Exception) {
        raw.take(200)
    }
}

class MlKitTranslator(src: String, tgt: String) : TextTranslator {
    private val translator: Translator = Translation.getClient(
        TranslatorOptions.Builder()
            .setSourceLanguage(src)
            .setTargetLanguage(tgt)
            .build()
    )
    private var ready = false

    override fun translate(texts: List<String>): List<String> {
        if (!ready) {
            // ครั้งแรกจะดาวน์โหลดโมเดลภาษา (ต้องมีเน็ต)
            Tasks.await(translator.downloadModelIfNeeded(DownloadConditions.Builder().build()), 120, TimeUnit.SECONDS)
            ready = true
        }
        return texts.map { Tasks.await(translator.translate(it), 30, TimeUnit.SECONDS) }
    }

    override fun close() {
        translator.close()
    }
}

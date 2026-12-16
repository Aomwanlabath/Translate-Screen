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


/** POST JSON แบบกำหนดความยาวตายตัว + ลองใหม่ 1 ครั้งเมื่อการเชื่อมต่อหลุด */
internal fun postJson(url: String, headers: Map<String, String>, body: String): Pair<Int, String> {
    val bytes = body.toByteArray(Charsets.UTF_8)
    var last: IOException? = null
    repeat(2) { attempt ->
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 45_000
            conn.doOutput = true
            conn.useCaches = false
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.setRequestProperty("Connection", "close")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            conn.outputStream.use { it.write(bytes) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            return code to text
        } catch (e: IOException) {
            last = e
            if (attempt == 0) Thread.sleep(400)
        } finally {
            conn.disconnect()
        }
    }
    throw IOException("เชื่อมต่อเซิร์ฟเวอร์ไม่ได้ (${last?.message}) ตรวจสอบอินเทอร์เน็ต", last)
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

        // โมเดลหลักก่อน ถ้า Google ตอบว่าคนใช้เยอะ (429/500/503/504) ลองซ้ำแล้วสลับไปโมเดลสำรอง
        val models = listOf(model.trim(), model.trim(), "gemini-3.5-flash-lite", "gemini-3.5-flash-lite")
            .let { l -> if (model.trim() == "gemini-3.5-flash-lite") listOf(l[0], l[0], l[0]) else l }
        var code = 0
        var text = ""
        for ((i, m) in models.withIndex()) {
            val r = postJson(
                "https://generativelanguage.googleapis.com/v1beta/models/$m:generateContent",
                mapOf("x-goog-api-key" to apiKey),
                body.toString()
            )
            code = r.first
            text = r.second
            if (code in 200..299 || code !in listOf(429, 500, 503, 504)) break
            if (i < models.size - 1) Thread.sleep(700)
        }
        if (code !in 200..299) throw IOException("Gemini $code: ${errorMessage(text)}")

        val out = JSONObject(text)
            .getJSONArray("candidates").getJSONObject(0)
            .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
            .getString("text")
        val arr = JSONArray(out)
        return List(texts.size) { i -> arr.optString(i, texts[i]).ifBlank { texts[i] } }
    }

    private fun errorMessage(raw: String): String = try {
        JSONObject(raw).getJSONObject("error").getString("message")
    } catch (e: Exception) {
        raw.take(200)
    }
}

class ClaudeTranslator(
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
            "Reply with ONLY a JSON array of strings, exactly the same number of items in the same order, no code fences."

    override fun translate(texts: List<String>): List<String> {
        if (texts.isEmpty()) return emptyList()

        val body = JSONObject()
            .put("model", model.trim())
            .put("max_tokens", 2048)
            .put("system", system)
            .put(
                "messages",
                JSONArray().put(
                    JSONObject().put("role", "user").put("content", JSONArray(texts).toString())
                )
            )

        val (code, text) = postJson(
            "https://api.anthropic.com/v1/messages",
            mapOf("x-api-key" to apiKey, "anthropic-version" to "2023-06-01"),
            body.toString()
        )
        if (code !in 200..299) {
            val msg = try {
                JSONObject(text).getJSONObject("error").getString("message")
            } catch (e: Exception) {
                text.take(200)
            }
            throw IOException("Claude $code: $msg")
        }

        var out = JSONObject(text).getJSONArray("content").getJSONObject(0).getString("text")
        val s = out.indexOf('[')
        val e = out.lastIndexOf(']')
        if (s >= 0 && e > s) out = out.substring(s, e + 1)
        val arr = JSONArray(out)
        return List(texts.size) { i -> arr.optString(i, texts[i]).ifBlank { texts[i] } }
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

package com.rescuesos

import java.net.HttpURLConnection
import java.net.URL
import org.json.JSONArray
import org.json.JSONObject

object ChatClient {
    data class Reply(
        val text: String?,
        val source: String,
        val urgent: Boolean,
        val sessionId: String,
        val legalTopics: List<String> = emptyList(),
        val actionPlan: List<LegalLibrary.Step> = emptyList()
    )

    private const val SYSTEM_PROMPT =
        "You are a warm, careful listener for Safe Skies, a private safety support chat " +
            "for people in India dealing with harassment, abuse, intimidation, or feeling unsafe. " +
            "Acknowledge what they actually said. Answer in natural sentences. " +
            "Do not use rigid headers. Never claim to be a counsellor, lawyer, police officer, or emergency service. " +
            "If they may be in immediate danger, calmly mention India emergency 112, women helpline 1091, " +
            "and the in-app SOS button. Do not dump statutes or section numbers in the chat. " +
            "This is not legal advice. Keep replies concise. Reply in plain text only, not JSON."

    fun groqReady(): Boolean = BuildConfig.GROQ_API_KEY.isNotBlank()

    fun sendGroq(history: List<Pair<Boolean, String>>, message: String): Reply {
        val key = BuildConfig.GROQ_API_KEY.trim()
        if (key.isBlank()) {
            throw IllegalStateException("no_groq_key")
        }
        val models = linkedSetOf(
            BuildConfig.GROQ_MODEL.trim().ifBlank { "openai/gpt-oss-20b" },
            "openai/gpt-oss-20b"
        )
        var lastError = "groq_failed"
        for (model in models) {
            try {
                return requestGroq(key, model, history, message)
            } catch (error: Exception) {
                lastError = error.message ?: error.javaClass.simpleName
                android.util.Log.w("RescueSOS", "Groq $model failed: $lastError")
            }
        }
        throw IllegalStateException(lastError)
    }

    private fun requestGroq(
        key: String,
        model: String,
        history: List<Pair<Boolean, String>>,
        message: String
    ): Reply {
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
        history.takeLast(12).forEach { (fromUser, text) ->
            messages.put(
                JSONObject()
                    .put("role", if (fromUser) "user" else "assistant")
                    .put("content", text)
            )
        }
        messages.put(JSONObject().put("role", "user").put("content", message))
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("temperature", 0.6)
            .put("max_tokens", 1600)
        val connection = URL("https://api.groq.com/openai/v1/chat/completions")
            .openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.setRequestProperty("Authorization", "Bearer $key")
        connection.setRequestProperty("Content-Type", "application/json")
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "SafeSkies/1.3")
        connection.connectTimeout = 10000
        connection.readTimeout = 20000
        connection.doOutput = true
        connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        val code = connection.responseCode
        val raw = try {
            (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
        } finally {
            connection.disconnect()
        }
        if (code !in 200..299) {
            val err = try {
                JSONObject(raw.ifBlank { "{}" }).optJSONObject("error")?.optString("code")
            } catch (_: Exception) {
                ""
            }
            throw IllegalStateException(
                if (err.isNullOrBlank()) "groq_http_$code" else "groq_http_${code}_$err"
            )
        }
        val json = JSONObject(raw.ifBlank { "{}" })
        val message = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        val text = listOf(
            message?.optString("content").orEmpty(),
            message?.optString("reasoning").orEmpty()
        ).joinToString("\n")
            .replace(Regex("(?is)<think>[\\s\\S]*?</think>"), "")
            .trim()
        if (text.isBlank()) {
            throw IllegalStateException("groq_empty")
        }
        return parsePayload(text)
    }

    fun send(base: String, sessionId: String, message: String): Reply {
        val body = JSONObject()
            .put("session_id", sessionId)
            .put("message", message)
        val connection = URL("$base/chat").openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.setRequestProperty("Content-Type", "application/json")
        connection.connectTimeout = 12000
        connection.readTimeout = 28000
        connection.doOutput = true
        connection.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = connection.responseCode
        val raw = try {
            (if (code in 200..299) connection.inputStream else connection.errorStream)
                ?.bufferedReader()?.readText().orEmpty()
        } finally {
            connection.disconnect()
        }
        if (code !in 200..299) {
            throw IllegalStateException("HTTP $code")
        }
        val json = JSONObject(raw.ifBlank { "{}" })
        return Reply(
            text = json.optString("reply", "").ifBlank { null },
            source = json.optString("source", "local"),
            urgent = json.optBoolean("urgent", false),
            sessionId = json.optString("session_id", sessionId),
            legalTopics = stringList(json.optJSONArray("legal_topics")),
            actionPlan = stepList(json.optJSONArray("action_plan"))
        )
    }

    fun clear(base: String, sessionId: String) {
        postEmpty("$base/chat/$sessionId/clear")
    }

    fun delete(base: String, sessionId: String) {
        val connection = URL("$base/chat/$sessionId").openConnection() as HttpURLConnection
        connection.requestMethod = "DELETE"
        connection.connectTimeout = 4000
        connection.readTimeout = 4000
        try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }

    private fun parsePayload(content: String): Reply {
        val cleaned = content
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        if (cleaned.startsWith("{")) {
            val obj = JSONObject(cleaned)
            val reply = obj.optString("reply", "").ifBlank { null } ?: cleaned
            return Reply(
                text = reply,
                source = "groq",
                urgent = false,
                sessionId = "",
                legalTopics = stringList(obj.optJSONArray("legal_topics")),
                actionPlan = stepList(obj.optJSONArray("action_plan"))
            )
        }
        return Reply(text = content.ifBlank { null }, source = "groq", urgent = false, sessionId = "")
    }

    private fun stringList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { value -> value.isNotBlank() } }
    }

    private fun stepList(arr: JSONArray?): List<LegalLibrary.Step> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val item = arr.optJSONObject(i) ?: return@mapNotNull null
            val title = item.optString("title").trim()
            val description = item.optString("description").trim()
            if (title.isBlank() || description.isBlank()) null
            else LegalLibrary.Step(title, description)
        }
    }

    private fun postEmpty(url: String) {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 4000
        connection.readTimeout = 4000
        try {
            connection.responseCode
        } finally {
            connection.disconnect()
        }
    }
}

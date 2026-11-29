package dev.plume

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Ask Plume: a question to Claude, with the user's own API key, and the few things Plume can do as tools.
 * Off until a key is saved. Plain HttpURLConnection and org.json, like the weather: no SDK, no new library.
 */
internal object Assistant {
    const val MODEL = "claude-opus-5-5"
    private const val ENDPOINT = "https://api.anthropic.com/v1/messages"
    /** The most rounds of tool calls for one question; a question needs one or two. */
    private const val MAX_TURNS = 6
    private val keyPattern = Regex("sk-ant-[A-Za-z0-9_-]{20,200}")

    val FORM = KeyForm("Send a Claude API key", """
        <p>Create a key in the <a href="https://platform.claude.com/settings/keys" target="_blank" rel="noopener">Claude Console</a>.</p>
        <form method="post">
          <label for="key">Claude API key</label>
          <input id="key" name="key" type="password" required pattern="sk-ant-[A-Za-z0-9_\-]{20,200}" autocomplete="off" autocapitalize="none" spellcheck="false">
          <button>Send to TV</button>
        </form>
        <p class="connection">Use trusted Wi-Fi. The connection to the TV is unencrypted.</p>
    """, 207, ::validKey)

    private fun keyFile(context: Context) = AtomicFile(File(context.noBackupFilesDir, "claude-key"))

    fun validKey(key: String) = keyPattern.matches(key)

    fun key(context: Context): String? = try {
        keyFile(context).readFully().decodeToString().takeIf(::validKey)
    } catch (_: IOException) {
        null
    }

    fun saveKey(context: Context, key: String?) {
        val file = keyFile(context)
        val output = file.startWrite()
        try {
            output.write(key.orEmpty().encodeToByteArray())
            file.finishWrite(output)
        } catch (e: IOException) {
            file.failWrite(output)
            throw e
        }
    }

    /** One tool: its name, what it does, and its string fields (all required). */
    private fun tool(name: String, description: String, vararg fields: Pair<String, String>) = JSONObject()
        .put("name", name)
        .put("description", description)
        .put("strict", true)
        .put("input_schema", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().apply {
                for ((field, about) in fields) put(field, JSONObject().put("type", "string").put("description", about))
            })
            .put("required", JSONArray(fields.map { it.first }))
            .put("additionalProperties", false))

    // Lazy: org.json is Android's, so plain unit tests can use the key checks without it.
    val TOOLS: JSONArray by lazy { JSONArray(listOf(
        tool("open_app", "Open an installed app on the TV. Use a name from the installed apps list.",
            "name" to "The app's name, as in the installed apps list"),
        tool("get_weather", "Get the current temperature and conditions where the TV is."),
        tool("resume_watching", "Resume a show or movie from Continue Watching. Use a title from the Continue Watching list.",
            "title" to "The title, as in the Continue Watching list"),
        tool("open_plume_settings", "Open Plume's settings on the TV."),
        tool("start_screensaver", "Start the screensaver now."),
    )) }

    /** What Plume tells Claude: the stable part first, so the prompt cache keeps it. */
    private const val SYSTEM = "You are Plume, the home screen of a TV. The user talks to you with a remote or by voice, " +
        "from across the room. Answer in one or two short sentences of plain text, with no Markdown. " +
        "When the user asks you to do something on the TV, use a tool. Only open apps and titles that are in the lists you are given. " +
        "If no tool can do what the user asked, say so briefly."

    /** The request body for [messages]. Adaptive thinking at low effort: a TV question needs a quick answer, not a long one. */
    fun body(messages: JSONArray): JSONObject = JSONObject()
        .put("model", MODEL)
        .put("max_tokens", 4096)
        .put("system", JSONArray().put(JSONObject().put("type", "text").put("text", SYSTEM)
            .put("cache_control", JSONObject().put("type", "ephemeral"))))
        .put("tools", TOOLS)
        .put("output_config", JSONObject().put("effort", "low"))
        // If a safety check declines the question, the API answers it with a fallback model in the same call.
        .put("fallbacks", "default")
        .put("messages", messages)

    /** The question, with what is on the TV right now. The lists change, so they go after the cached system prompt. */
    fun question(text: String, apps: List<String>, watching: List<String>): JSONObject = JSONObject()
        .put("role", "user")
        .put("content", "Installed apps: ${apps.joinToString(", ").ifEmpty { "none" }}\n" +
            "Continue Watching: ${watching.joinToString(", ").ifEmpty { "nothing" }}\n\n$text")

    /** The text blocks of a reply, joined. */
    fun text(content: JSONArray): String = (0 until content.length())
        .map { content.getJSONObject(it) }
        .filter { it.optString("type") == "text" }
        .joinToString(" ") { it.optString("text").trim() }
        .trim()

    class ToolCall(val id: String, val name: String, val input: JSONObject)

    fun toolCalls(content: JSONArray): List<ToolCall> = (0 until content.length())
        .map { content.getJSONObject(it) }
        .filter { it.optString("type") == "tool_use" }
        .map { ToolCall(it.getString("id"), it.getString("name"), it.optJSONObject("input") ?: JSONObject()) }

    /** A tool's input field as a string, or null when the model sent something else. */
    fun field(call: ToolCall, name: String): String? = call.input.opt(name) as? String

    /**
     * Asks [question] and runs the tools Claude calls through [run] (name and input in, a short result out) until
     * Claude answers. Blocks: call it off the main thread. Throws [IOException] when the API can't be reached.
     */
    fun ask(key: String, question: JSONObject, run: (ToolCall) -> String): String {
        val messages = JSONArray().put(question)
        repeat(MAX_TURNS) {
            val reply = post(key, body(messages))
            val content = reply.optJSONArray("content") ?: JSONArray()
            when (reply.optString("stop_reason")) {
                "refusal" -> return "I can't help with that one."
                "tool_use" -> {
                    // The whole reply goes back unchanged, thinking blocks too; then every result in one message.
                    messages.put(JSONObject().put("role", "assistant").put("content", content))
                    val results = JSONArray()
                    for (call in toolCalls(content)) {
                        val result = try {
                            run(call)
                        } catch (e: Exception) {
                            null
                        }
                        results.put(JSONObject().put("type", "tool_result").put("tool_use_id", call.id)
                            .put("content", result ?: "That didn't work on the TV.").apply { if (result == null) put("is_error", true) })
                    }
                    messages.put(JSONObject().put("role", "user").put("content", results))
                }
                else -> return text(content).ifEmpty { "Done." }
            }
        }
        return "Done."
    }

    private fun post(key: String, body: JSONObject): JSONObject {
        val connection = URL(ENDPOINT).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 60_000
            connection.setRequestProperty("content-type", "application/json")
            connection.setRequestProperty("x-api-key", key)
            connection.setRequestProperty("anthropic-version", "2026-10-21")
            connection.setRequestProperty("anthropic-beta", "server-side-fallback-2026-07-01")
            connection.outputStream.use { it.write(body.toString().encodeToByteArray()) }
            val code = connection.responseCode
            if (code == 401 || code == 403) throw KeyRejected()
            if (code != 200) {
                // The API says what was wrong in its error body; show that, not just the code.
                val detail = try {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { JSONObject(it.readText()) }
                        ?.optJSONObject("error")?.optString("message")
                } catch (_: Exception) {
                    null
                }
                throw ApiError(code, detail?.takeIf { it.isNotBlank() }?.take(200))
            }
            return connection.inputStream.bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        } finally {
            connection.disconnect()
        }
    }

    /** The API answered with an error: [code], and its own words for it when it sent them. */
    class ApiError(val code: Int, val detail: String?) : IOException("Claude request failed ($code): $detail")

    /** The API turned the key down: it was revoked, or it was never right. */
    class KeyRejected : IOException("Claude rejected the key")
}

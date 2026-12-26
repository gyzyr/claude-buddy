package app.claudebuddy.data

import app.claudebuddy.ui.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class PcProject(val name: String, val sessions: Int)

/** Звонок от Claude: [from] — claude (Claude Code сам), user (звоню я), test (тестовый). */
data class CallInfo(val id: String, val reason: String, val message: String, val project: String?, val from: String) {
    companion object {
        fun from(j: JSONObject) = CallInfo(j.optString("id"), j.optString("reason"), j.optString("message"),
            j.optString("project").takeIf { it.isNotBlank() && it != "null" }, j.optString("from", "claude"))
    }
}

/** Что делает мини-Claude на ПК. [activity]: coding / alert / idle. */
data class PcStatus(
    val activity: String,
    val project: String?,
    val lastActiveMinutesAgo: Int?,
    val sessionsToday: Int,
    val projects: List<PcProject>,
)

/** HTTP-клиент мини-Claude на ПК (через USB-проброс или Tailscale). */
class PcClient(private val baseUrl: String, private val token: String) {

    /**
     * Сначала адрес из настроек (Tailscale — работает везде), потом кабель (adb reverse на 127.0.0.1).
     * Последний сработавший адрес пробуем первым, чтобы не ждать таймаут каждый раз.
     */
    private suspend fun request(path: String, body: JSONObject? = null, readTimeout: Int = 10_000): JSONObject {
        val urls = listOfNotNull(lastGood, baseUrl.trimEnd('/'), LOCAL).distinct()
        var last: Exception? = null
        for (u in urls) {
            try { return requestAt(u, path, body, readTimeout).also { lastGood = u } }
            catch (e: java.io.IOException) {
                // не достучались — пробуем следующий адрес; медленный ответ уже дошедшего ПК не повторяем
                if (!noConnect(e)) throw e
                last = e
                if (lastGood == u) lastGood = null
            }
        }
        throw last ?: java.io.IOException("ПК недоступен")
    }

    private fun noConnect(e: java.io.IOException) = e is java.net.ConnectException || e is java.net.NoRouteToHostException ||
        e is java.net.UnknownHostException ||
        (e is java.net.SocketTimeoutException && e.message?.contains("connect", ignoreCase = true) == true)

    private suspend fun requestAt(base: String, path: String, body: JSONObject?, readTimeout: Int): JSONObject =
        withContext(Dispatchers.IO) {
            val c = (URL("$base$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_500
                this.readTimeout = readTimeout
                if (token.isNotBlank()) setRequestProperty("X-Token", token.trim())
                if (body != null) {
                    requestMethod = "POST"; doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
            }
            try {
                if (body != null) c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (c.responseCode != 200) error("HTTP ${c.responseCode}")
                JSONObject(c.inputStream.bufferedReader(Charsets.UTF_8).readText())
            } finally { c.disconnect() }
        }

    suspend fun status(): PcStatus? = runCatching {
        val j = request("/status")
        val today = j.optJSONObject("today") ?: JSONObject()
        val arr = today.optJSONArray("projects") ?: JSONArray()
        PcStatus(
            activity = j.optString("activity", "idle"),
            project = j.optString("project").takeIf { it.isNotBlank() && it != "null" },
            lastActiveMinutesAgo = if (j.isNull("lastActiveMinutesAgo")) null else j.optInt("lastActiveMinutesAgo"),
            sessionsToday = today.optInt("sessions"),
            projects = (0 until arr.length()).map { i -> arr.getJSONObject(i).let { PcProject(it.optString("name"), it.optInt("sessions")) } },
        )
    }.getOrNull()

    suspend fun summary(context: JSONObject): String? =
        runCatching { request("/summary", context, readTimeout = 60_000).optString("text") }.getOrNull()

    /** Снимок дня с телефона — чтобы мини-Claude на ПК знал про ленты и расписание. */
    suspend fun pushPhone(context: JSONObject) { request("/phone", context) }

    /** Ответ мини-Claude; если он дал задание компьютеру — ещё id задачи (ответ забирать через [codeJob]). */
    suspend fun chat(messages: List<ChatMessage>, context: JSONObject): Pair<String, String?> =
        request("/chat", JSONObject()
            .put("messages", JSONArray(messages.map { JSONObject().put("role", it.role).put("text", it.text) }))
            .put("context", context), readTimeout = 120_000).let { it.optString("reply") to it.optString("job").ifBlank { null } }

    /** Команды для телефона от Claude на ПК (например, «сбросить счётчик лент»). Забранные — удаляются на ПК. */
    suspend fun commands(): List<String> = runCatching {
        val arr = request("/phone/commands").optJSONArray("commands") ?: JSONArray()
        (0 until arr.length()).map { arr.getString(it) }
    }.getOrDefault(emptyList())

    /** Новое сообщение из мессенджера/почты — ПК решит, важно ли, и покажет облачко над мини-Claude. */
    suspend fun notify(item: JSONObject) { request("/notify", item) }

    /** Проекты на ПК, где можно поговорить с Claude Code. */
    suspend fun projects(): List<String>? = runCatching {
        val arr = request("/projects").optJSONArray("projects") ?: JSONArray()
        (0 until arr.length()).map { arr.getJSONObject(it).optString("name") }.filter { it.isNotBlank() }
    }.getOrNull()

    /** Отдать сообщение Claude Code в проекте; возвращает id задачи — ответ забирать через [codeJob]. */
    suspend fun codeStart(project: String, text: String, newSession: Boolean = false): String =
        request("/code", JSONObject().put("project", project).put("text", text).put("newSession", newSession).put("lang", app.claudebuddy.ui.Lang.code)).getString("job")

    /** Статус задачи: null — ещё работает; иначе (успех?, текст). Задача пропала — ошибка. */
    suspend fun codeJob(id: String): Pair<Boolean, String>? {
        val j = try { request("/code/$id") } catch (e: IllegalStateException) {
            if (e.message?.contains("404") == true) return false to tr("Задача потерялась — ПК перезапускался. Отправь ещё раз.", "The task was lost — the PC restarted. Please send it again.")
            throw e
        }
        return when (j.optString("status")) {
            "running" -> null
            "done" -> true to j.optString("reply")
            else -> false to j.optString("reply", "ошибка")
        }
    }

    // ---------- Голосовые звонки (pc/calls.mjs) ----------

    /** Ждёт входящего звонка до ~25 с (ПК держит запрос открытым). null — звонка нет. */
    suspend fun callWait(): CallInfo? =
        request("/call/wait", readTimeout = 40_000).optJSONObject("call")?.let { CallInfo.from(it) }

    /** Начать звонок: from = "user" (звоню я, сразу разговор) или "test" (ПК позвонит телефону). */
    suspend fun callStart(from: String, project: String?, reason: String, message: String, lang: String, chats: JSONArray? = null): JSONObject =
        request("/call/start", JSONObject().put("from", from).put("project", project ?: JSONObject.NULL)
            .put("reason", reason).put("message", message).put("lang", lang).put("chats", chats ?: JSONArray()))

    /** Ответили; [chats] — чаты приложения, чтобы Claude в разговоре мог в них заглянуть. */
    suspend fun callAnswer(id: String, chats: JSONArray? = null) { request("/call/answer", JSONObject().put("id", id).put("chats", chats ?: JSONArray())) }
    suspend fun callDecline(id: String, reason: String) { request("/call/decline", JSONObject().put("id", id).put("reason", reason)) }
    suspend fun callConfirm(id: String, text: String) { request("/call/confirm", JSONObject().put("id", id).put("text", text)) }

    /** Фраза → mp3 нейроголосом Microsoft на ПК; null — недоступно (тогда озвучит телефон). */
    suspend fun callTts(text: String, lang: String, gender: String, rate: Float, voice: String = ""): ByteArray? = withContext(Dispatchers.IO) {
        val body = JSONObject().put("text", text).put("lang", lang).put("gender", gender).put("rate", rate.toDouble()).put("voice", voice)
            .toString().toByteArray(Charsets.UTF_8)
        for (base in listOfNotNull(lastGood, baseUrl.trimEnd('/'), LOCAL).distinct()) {
            val c = (URL("$base/call/tts").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_500; readTimeout = 30_000
                requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (token.isNotBlank()) setRequestProperty("X-Token", token.trim())
            }
            try {
                c.outputStream.use { it.write(body) }
                if (c.responseCode != 200) return@withContext null
                lastGood = base
                return@withContext c.inputStream.use { it.readBytes() }
            } catch (e: java.io.IOException) { if (!noConnect(e)) return@withContext null }
            finally { c.disconnect() }
        }
        null
    }

    /** Завершить звонок; ПК подведёт итог (что решили и что дальше). */
    suspend fun callEnd(id: String): String = request("/call/end", JSONObject().put("id", id), readTimeout = 120_000).optString("summary")

    /**
     * Сказать Claude [text]; ответ приходит потоком событий: {"s": предложение}, {"chat": код/ссылки}, {"confirm": что}, {"done": true}.
     * Отмена корутины обрывает соединение — ПК перестаёт думать.
     */
    /** [voice] — голос звонка (gender, rate, neural): ПК начинает озвучивать фразы сразу, как Claude их пишет. */
    suspend fun callSay(id: String, text: String, lang: String, voice: JSONObject? = null, onEvent: suspend (JSONObject) -> Unit) = withContext(Dispatchers.IO) {
        val body = JSONObject().put("id", id).put("text", text).put("lang", lang).also { b ->
            voice?.keys()?.forEach { k -> b.put(k, voice.get(k)) }
        }.toString().toByteArray(Charsets.UTF_8)
        var last: Exception? = null
        for (base in listOfNotNull(lastGood, baseUrl.trimEnd('/'), LOCAL).distinct()) {
            val c = (URL("$base/call/say").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2_500; readTimeout = 200_000
                requestMethod = "POST"; doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                if (token.isNotBlank()) setRequestProperty("X-Token", token.trim())
            }
            val hook = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { runCatching { c.disconnect() } }
            try {
                try { c.outputStream.use { it.write(body) } }
                catch (e: java.io.IOException) { if (noConnect(e)) { last = e; if (lastGood == base) lastGood = null; continue }; throw e }
                if (c.responseCode != 200) error("HTTP ${c.responseCode}")
                lastGood = base
                c.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (l in lines) { coroutineContext.ensureActive(); if (l.isNotBlank()) onEvent(JSONObject(l)) }
                }
                return@withContext
            } finally { hook?.dispose(); c.disconnect() }
        }
        throw last ?: java.io.IOException("ПК недоступен")
    }

    companion object {
        const val LOCAL = "http://127.0.0.1:8787"
        @Volatile private var lastGood: String? = null
    }
}

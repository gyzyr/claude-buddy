package app.claudebuddy.call

import android.content.Context
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/**
 * Тихое время: в эти дни недели с [from] до [to] (минуты от полуночи) Claude не звонит.
 * [days] — дни 1..7 (пн..вс). Если [to] <= [from], промежуток идёт через полночь в следующий день
 * (например, пн 23:00 → вт 08:00).
 */
data class QuietSlot(val days: Set<Int>, val from: Int, val to: Int) {
    fun covers(now: LocalDateTime): Boolean {
        val d = now.dayOfWeek.value
        val m = now.hour * 60 + now.minute
        val prev = if (d == 1) 7 else d - 1
        return if (from < to) d in days && m >= from && m < to
        else (d in days && m >= from) || (prev in days && m < to)
    }

    fun json(): JSONObject = JSONObject().put("days", JSONArray(days.sorted())).put("from", from).put("to", to)

    companion object {
        fun parse(o: JSONObject) = QuietSlot(
            (0 until (o.optJSONArray("days")?.length() ?: 0)).map { o.getJSONArray("days").getInt(it) }.toSet(),
            o.optInt("from", 23 * 60), o.optInt("to", 8 * 60),
        )
        val NIGHTS = QuietSlot((1..7).toSet(), 23 * 60, 8 * 60)
    }
}

/** Настройки звонков: вкл/выкл, тихое время по дням недели, язык, голос, скорость речи, динамик. */
data class CallConfig(
    val enabled: Boolean = true,
    val quietOn: Boolean = true,
    /** Когда нельзя звонить — промежутки по дням недели. */
    val quiet: List<QuietSlot> = listOf(QuietSlot.NIGHTS),
    /** ru / en / he */
    val lang: String = "ru",
    /** Имя голоса TextToSpeech; "" — по умолчанию для языка. */
    val voice: String = "",
    val rate: Float = 1.0f,
    val speaker: Boolean = true,
    /** Нейроголос Microsoft с ПК (естественный); false — встроенный голос телефона. */
    val neural: Boolean = true,
    /** f — женский, m — мужской (для нейроголоса). */
    val gender: String = "m",
    /** Голос ПК: "silero:eugene" (локальный, русский) или имя голоса Microsoft ("he-IL-AvriNeural"). */
    val ttsVoice: String = "silero:eugene",
) {
    val locale: Locale get() = when (lang) { "en" -> Locale.US; "he" -> Locale.forLanguageTag("he-IL"); else -> Locale.forLanguageTag("ru-RU") }
    val langTag: String get() = when (lang) { "en" -> "en-US"; "he" -> "he-IL"; else -> "ru-RU" }
}

object CallPrefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("calls", Context.MODE_PRIVATE)

    fun get(ctx: Context): CallConfig = p(ctx).run {
        CallConfig(
            enabled = getBoolean("enabled", true), quietOn = getBoolean("quiet_on", true),
            quiet = getString("quiet_slots", null)?.let { j ->
                runCatching { JSONArray(j).let { a -> (0 until a.length()).map { QuietSlot.parse(a.getJSONObject(it)) } } }.getOrNull()
            } ?: listOf(QuietSlot((1..7).toSet(), getInt("quiet_from", 23) * 60, getInt("quiet_to", 8) * 60)),
            lang = getString("lang", "ru") ?: "ru", voice = getString("voice", "") ?: "",
            rate = getFloat("rate", 1.0f), speaker = getBoolean("speaker", true),
            neural = getBoolean("neural", true), gender = getString("gender", "m") ?: "m",
            ttsVoice = getString("tts_voice", "silero:eugene") ?: "silero:eugene",
        )
    }

    fun set(ctx: Context, c: CallConfig) = p(ctx).edit()
        .putBoolean("enabled", c.enabled).putBoolean("quiet_on", c.quietOn)
        .putString("quiet_slots", JSONArray(c.quiet.map { it.json() }).toString()).putString("lang", c.lang).putString("voice", c.voice)
        .putFloat("rate", c.rate).putBoolean("speaker", c.speaker)
        .putBoolean("neural", c.neural).putString("gender", c.gender).putString("tts_voice", c.ttsVoice).apply()

    fun inQuietHours(c: CallConfig, now: LocalDateTime = LocalDateTime.now()): Boolean =
        c.quietOn && c.quiet.any { it.covers(now) }

    /** Почему нельзя звонить сейчас (disabled / quiet) или null — можно. Для звонков, которые начал Claude. */
    fun refusal(ctx: Context): String? {
        val c = get(ctx)
        return when {
            !c.enabled -> "disabled"
            inQuietHours(c) -> "quiet"
            else -> null
        }
    }
}

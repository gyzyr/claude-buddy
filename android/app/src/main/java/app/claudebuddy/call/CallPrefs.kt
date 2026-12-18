package app.claudebuddy.call

import android.content.Context
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/** Настройки звонков: вкл/выкл, тихие часы, лимит в день, язык, голос, скорость речи, динамик. */
data class CallConfig(
    val enabled: Boolean = true,
    val quietOn: Boolean = true,
    val quietFrom: Int = 23,
    val quietTo: Int = 8,
    val perDay: Int = 5,
    /** ru / en / he */
    val lang: String = "ru",
    /** Имя голоса TextToSpeech; "" — по умолчанию для языка. */
    val voice: String = "",
    val rate: Float = 1.0f,
    val speaker: Boolean = true,
    /** Нейроголос Microsoft с ПК (естественный); false — встроенный голос телефона. */
    val neural: Boolean = true,
    /** f — женский, m — мужской (для нейроголоса). */
    val gender: String = "f",
) {
    val locale: Locale get() = when (lang) { "en" -> Locale.US; "he" -> Locale.forLanguageTag("he-IL"); else -> Locale.forLanguageTag("ru-RU") }
    val langTag: String get() = when (lang) { "en" -> "en-US"; "he" -> "he-IL"; else -> "ru-RU" }
}

object CallPrefs {
    private fun p(ctx: Context) = ctx.getSharedPreferences("calls", Context.MODE_PRIVATE)

    fun get(ctx: Context): CallConfig = p(ctx).run {
        CallConfig(
            enabled = getBoolean("enabled", true), quietOn = getBoolean("quiet_on", true),
            quietFrom = getInt("quiet_from", 23), quietTo = getInt("quiet_to", 8), perDay = getInt("per_day", 5),
            lang = getString("lang", "ru") ?: "ru", voice = getString("voice", "") ?: "",
            rate = getFloat("rate", 1.0f), speaker = getBoolean("speaker", true),
            neural = getBoolean("neural", true), gender = getString("gender", "f") ?: "f",
        )
    }

    fun set(ctx: Context, c: CallConfig) = p(ctx).edit()
        .putBoolean("enabled", c.enabled).putBoolean("quiet_on", c.quietOn).putInt("quiet_from", c.quietFrom)
        .putInt("quiet_to", c.quietTo).putInt("per_day", c.perDay).putString("lang", c.lang).putString("voice", c.voice)
        .putFloat("rate", c.rate).putBoolean("speaker", c.speaker)
        .putBoolean("neural", c.neural).putString("gender", c.gender).apply()

    fun inQuietHours(c: CallConfig, now: LocalTime = LocalTime.now()): Boolean {
        if (!c.quietOn || c.quietFrom == c.quietTo) return false
        val h = now.hour
        return if (c.quietFrom < c.quietTo) h in c.quietFrom until c.quietTo else h >= c.quietFrom || h < c.quietTo
    }

    fun callsToday(ctx: Context): Int {
        val today = LocalDate.now().toString()
        return if (p(ctx).getString("count_day", "") == today) p(ctx).getInt("count", 0) else 0
    }

    fun noteCall(ctx: Context) {
        val today = LocalDate.now().toString()
        p(ctx).edit().putString("count_day", today).putInt("count", callsToday(ctx) + 1).apply()
    }

    /** Почему нельзя звонить сейчас (disabled / quiet / limit) или null — можно. Для звонков, которые начал Claude. */
    fun refusal(ctx: Context): String? {
        val c = get(ctx)
        return when {
            !c.enabled -> "disabled"
            inQuietHours(c) -> "quiet"
            callsToday(ctx) >= c.perDay -> "limit"
            else -> null
        }
    }
}

package app.claudebuddy.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import app.claudebuddy.call.CallActivity
import app.claudebuddy.call.CallConfig
import app.claudebuddy.call.CallManager
import app.claudebuddy.call.CallPrefs
import kotlinx.coroutines.launch

private fun Context.micOn() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
private fun Context.notifOn() = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

/** Карточка «Звонки Claude» в настройках: доступы, тихие часы, лимит, язык, голос, скорость, «Прослушать», «Позвони мне». */
@Composable
fun CallSettingsCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf(CallPrefs.get(ctx)) }
    fun save(c: CallConfig) { cfg = c; CallPrefs.set(ctx, c) }

    var mic by remember { mutableStateOf(ctx.micOn()) }
    var fsi by remember { mutableStateOf(CallManager.canFullScreen(ctx)) }
    var notif by remember { mutableStateOf(ctx.notifOn()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { mic = ctx.micOn(); fsi = CallManager.canFullScreen(ctx); notif = ctx.notifOn() }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { mic = it }
    val askNotif = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { notif = it }

    // голос: TextToSpeech для «Прослушать» и списка голосов
    var ttsReady by remember { mutableStateOf(false) }
    var ttsVersion by remember { mutableIntStateOf(0) }
    val tts = remember { arrayOfNulls<TextToSpeech>(1) }
    DisposableEffect(Unit) {
        tts[0] = TextToSpeech(ctx) { st -> ttsReady = st == TextToSpeech.SUCCESS; ttsVersion++ }
        onDispose { tts[0]?.shutdown(); tts[0] = null }
    }
    val voices: List<Voice> = remember(ttsReady, ttsVersion, cfg.lang) {
        if (!ttsReady) emptyList() else runCatching {
            tts[0]?.voices.orEmpty().filter { it.locale.language == cfg.locale.language || (cfg.lang == "he" && it.locale.language == "iw") }
                .sortedWith(compareBy({ it.isNetworkConnectionRequired }, { it.name }))
        }.getOrDefault(emptyList())
    }
    val langMissing = ttsReady && runCatching { (tts[0]?.isLanguageAvailable(cfg.locale) ?: 0) < TextToSpeech.LANG_AVAILABLE }.getOrDefault(false)
    var voiceMenu by remember { mutableStateOf(false) }

    Card {
        CardTitle(tr("Звонки Claude", "Claude calls"))
        Muted(tr("Claude Code звонит, когда закончил большую задачу, застрял или нужно твоё решение. Разговор — голосом, бесплатно: распознавание и озвучка встроены в телефон.",
            "Claude Code calls when a big task is done, it's stuck, or it needs your decision. Talk by voice, free: recognition and speech are built into the phone."))
        Spacer(Modifier.height(8.dp))

        ToggleRow(tr("Звонки включены", "Calls enabled"), cfg.enabled) { save(cfg.copy(enabled = it)) }

        // доступы
        Spacer(Modifier.height(4.dp))
        PermRow(tr("Микрофон (только во время звонка)", "Microphone (only during a call)"), mic) { askMic.launch(Manifest.permission.RECORD_AUDIO) }
        PermRow(tr("Уведомления", "Notifications"), notif) { askNotif.launch(Manifest.permission.POST_NOTIFICATIONS) }
        PermRow(tr("Полноэкранный звонок (и на блокировке)", "Full-screen call (also on lock screen)"), fsi) {
            val i = if (Build.VERSION.SDK_INT >= 34) Intent(AndroidSettings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:${ctx.packageName}"))
                    else Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, ctx.packageName)
            runCatching { ctx.startActivity(i) }.onFailure {
                ctx.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
            }
        }
        if (!fsi) Muted(tr("Без этого разрешения звонок придёт обычным уведомлением с кнопками «Ответить» и «Отклонить».",
            "Without it, calls arrive as a regular notification with Answer and Decline buttons."), Modifier.padding(bottom = 4.dp))

        // тихие часы и лимит
        Spacer(Modifier.height(6.dp))
        ToggleRow(tr("Тихие часы", "Quiet hours"), cfg.quietOn) { save(cfg.copy(quietOn = it)) }
        if (cfg.quietOn) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("с", "from"), color = Ink); Stepper("%02d:00".format(cfg.quietFrom), { save(cfg.copy(quietFrom = (cfg.quietFrom + 23) % 24)) }, { save(cfg.copy(quietFrom = (cfg.quietFrom + 1) % 24)) })
            Text(tr("до", "to"), color = Ink); Stepper("%02d:00".format(cfg.quietTo), { save(cfg.copy(quietTo = (cfg.quietTo + 23) % 24)) }, { save(cfg.copy(quietTo = (cfg.quietTo + 1) % 24)) })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Не больше звонков в день:", "Max calls per day:"), color = Ink, modifier = Modifier.weight(1f))
            Stepper("${cfg.perDay}", { save(cfg.copy(perDay = (cfg.perDay - 1).coerceAtLeast(1))) }, { save(cfg.copy(perDay = (cfg.perDay + 1).coerceAtMost(30))) })
        }
        Muted(tr("Сегодня звонков: ${CallPrefs.callsToday(ctx)}", "Calls today: ${CallPrefs.callsToday(ctx)}"))

        // язык и голос
        Spacer(Modifier.height(10.dp))
        Text(tr("Язык разговора", "Call language"), color = Ink, fontSize = 15.sp)
        Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("ru" to "Русский", "en" to "English", "he" to "עברית").forEach { (code, label) ->
                Chip(label, cfg.lang == code) { save(cfg.copy(lang = code, voice = "")) }
            }
        }
        ToggleRow(tr("Нейроголос Microsoft — звучит как живой (через ПК)", "Microsoft neural voice — sounds natural (via PC)"), cfg.neural) { save(cfg.copy(neural = it)) }
        if (cfg.neural) {
            val names = when (cfg.lang) { "en" -> "Ava" to "Andrew"; "he" -> "הילה" to "אברי"; else -> "Светлана" to "Дмитрий" }
            Row(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Chip("♀ ${names.first}", cfg.gender == "f") { save(cfg.copy(gender = "f")) }
                Chip("♂ ${names.second}", cfg.gender == "m") { save(cfg.copy(gender = "m")) }
            }
            Muted(tr("Текст ответа озвучивается на ПК сервисом Microsoft. Если ПК или интернет недоступны — заговорит голос телефона.",
                "The reply text is voiced on the PC by a Microsoft service. If the PC or internet is unavailable, the phone voice takes over."), Modifier.padding(top = 4.dp))
        }
        if (!cfg.neural && langMissing) {
            Muted(tr("На телефоне нет голоса для этого языка. Скачай: Настройки → Система → Языки → Синтез речи → Google → Установить голосовые данные.",
                "There's no voice for this language. Get it: Settings → System → Languages → Text-to-speech → Google → Install voice data."), Modifier.padding(top = 6.dp))
            OutlinedButton({ runCatching { ctx.startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) } }, shape = RoundedCornerShape(12.dp)) {
                Text(tr("Скачать голос", "Get a voice"), color = Ink)
            }
        }
        if (!cfg.neural) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(tr("Голос:", "Voice:"), color = Ink)
            Box {
                TextButton({ voiceMenu = true }) {
                    Text(cfg.voice.ifBlank { tr("по умолчанию", "default") } + " ▾", color = ClaudeOrange)
                }
                DropdownMenu(voiceMenu, { voiceMenu = false }) {
                    DropdownMenuItem({ Text(tr("По умолчанию", "Default")) }, { save(cfg.copy(voice = "")); voiceMenu = false })
                    voices.forEach { v ->
                        DropdownMenuItem({ Text(v.name + if (v.isNetworkConnectionRequired) " 🌐" else "") }, { save(cfg.copy(voice = v.name)); voiceMenu = false })
                    }
                }
            }
        }
        Text(tr("Скорость речи: ", "Speech rate: ") + "%.1f×".format(cfg.rate), color = Ink, modifier = Modifier.padding(top = 4.dp))
        Slider(cfg.rate, { cfg = cfg.copy(rate = (it * 10).toInt() / 10f) }, valueRange = 0.5f..2.0f,
            onValueChangeFinished = { CallPrefs.set(ctx, cfg) })

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({
                val sample = when (cfg.lang) { "en" -> "Hi! This is how I'll sound on a call."; "he" -> "שלום! ככה אני אשמע בשיחה."; else -> "Привет! Вот так я буду звучать в звонке." }
                if (cfg.neural) {
                    scope.launch {
                        val bytes = runCatching { CallManager.client(ctx).callTts(sample, cfg.lang, cfg.gender, cfg.rate) }.getOrNull()
                        if (bytes == null) { Toast.makeText(ctx, tr("Нейроголос недоступен — ПК не отвечает", "Neural voice unavailable — the PC isn't responding"), Toast.LENGTH_SHORT).show(); return@launch }
                        val f = java.io.File.createTempFile("sample", ".mp3", ctx.cacheDir).apply { writeBytes(bytes) }
                        android.media.MediaPlayer().apply {
                            setDataSource(f.path); setOnCompletionListener { it.release(); f.delete() }; prepare(); start()
                        }
                    }
                    return@OutlinedButton
                }
                val t = tts[0] ?: return@OutlinedButton
                t.language = cfg.locale
                if (cfg.voice.isNotBlank()) runCatching { t.voices?.firstOrNull { it.name == cfg.voice }?.let { t.voice = it } }
                t.setSpeechRate(cfg.rate)
                t.speak(when (cfg.lang) { "en" -> "Hi! This is how I'll sound on a call."; "he" -> "שלום! ככה אני אשמע בשיחה."; else -> "Привет! Вот так я буду звучать в звонке." },
                    TextToSpeech.QUEUE_FLUSH, null, "sample")
            }, shape = RoundedCornerShape(14.dp), enabled = ttsReady || cfg.neural) { Text(tr("Прослушать", "Listen"), color = Ink) }
            Button({
                scope.launch {
                    val err = CallManager.testRing(ctx)
                    Toast.makeText(ctx, err ?: tr("Звоню… подожди пару секунд", "Calling… give it a few seconds"), Toast.LENGTH_SHORT).show()
                }
            }, shape = RoundedCornerShape(14.dp), colors = ButtonDefaults.buttonColors(containerColor = ClaudeOrange)) { Text(tr("Позвони мне", "Call me")) }
        }
    }
}

@Composable
private fun ToggleRow(title: String, on: Boolean, set: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Ink, modifier = Modifier.weight(1f))
        Switch(on, set, colors = SwitchDefaults.colors(checkedTrackColor = ClaudeOrange))
    }

@Composable
private fun PermRow(title: String, on: Boolean, open: () -> Unit) =
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text((if (on) "✅ " else "⚠️ ") + title, color = Ink, modifier = Modifier.weight(1f))
        if (!on) OutlinedButton(onClick = open, shape = RoundedCornerShape(12.dp)) { Text(tr("Включить", "Enable"), color = Ink) }
    }

@Composable
private fun Stepper(value: String, minus: () -> Unit, plus: () -> Unit) =
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(minus) { Text("−", color = ClaudeOrange, fontSize = 20.sp) }
        Text(value, color = Ink, fontSize = 16.sp)
        TextButton(plus) { Text("+", color = ClaudeOrange, fontSize = 20.sp) }
    }

@Composable
private fun Chip(label: String, sel: Boolean, onClick: () -> Unit) =
    Text(label,
        Modifier.clip(RoundedCornerShape(50)).background(if (sel) ClaudeOrange else Color.White)
            .border(1.dp, ClaudeOrange.copy(alpha = if (sel) 0f else 0.4f), RoundedCornerShape(50))
            .clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp),
        color = if (sel) Color.White else Ink, fontSize = 15.sp)

/** Диалог «Позвонить Claude»: выбрать проект (или мини-Claude) — и сразу разговор. */
@Composable
fun CallClaudeDialog(projects: List<String>, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun start(project: String?) {
        if (busy) return
        busy = true
        scope.launch {
            val (call, err) = CallManager.startUserCall(ctx, project)
            busy = false
            if (call != null) { ctx.startActivity(CallActivity.intent(ctx, call, CallActivity.ACTION_ACTIVE)); onDismiss() }
            else Toast.makeText(ctx, err, Toast.LENGTH_LONG).show()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Позвонить Claude", "Call Claude")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Muted(tr("О каком проекте поговорим? Claude будет знать его контекст.", "Which project should we talk about? Claude will know its context."))
                Spacer(Modifier.height(8.dp))
                (projects.map { it to "📁 $it" } + listOf<Pair<String?, String>>(null to tr("💬 Мини-Claude (без проекта)", "💬 Mini-Claude (no project)"))).forEach { (p, label) ->
                    Text(label, Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { start(p) }.padding(12.dp), color = Ink, fontSize = 16.sp)
                }
                if (busy) Muted(tr("Соединяю…", "Connecting…"), Modifier.padding(top = 6.dp))
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Отмена", "Cancel")) } },
    )
}


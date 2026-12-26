package app.claudebuddy.call

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import app.claudebuddy.data.CallInfo
import app.claudebuddy.data.ChatMessage
import app.claudebuddy.data.ChatStore
import app.claudebuddy.ui.Activity
import app.claudebuddy.ui.ClaudeOrange
import app.claudebuddy.ui.Mascot
import app.claudebuddy.ui.Mood
import app.claudebuddy.ui.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Экран звонка Claude: входящий («Claude звонит», работает и на заблокированном экране) и сам разговор.
 * Разговор без кнопки «отправить»: SpeechRecognizer слушает, после ~1,5 с тишины фраза уходит Claude;
 * ответ приходит по предложениям и сразу озвучивается TextToSpeech (и виден текстом).
 * Пока Claude говорит, микрофон выключен; договорил — микрофон включается сам. Касание экрана перебивает Claude.
 */
class CallActivity : ComponentActivity() {
    companion object {
        const val ACTION_RING = "app.claudebuddy.call.RING"
        const val ACTION_ANSWER = "app.claudebuddy.call.ANSWER"
        const val ACTION_ACTIVE = "app.claudebuddy.call.ACTIVE"
        const val ACTION_SHOW = "app.claudebuddy.call.SHOW"
        private const val SILENCE_MS = 1_500L

        fun intent(ctx: Context, call: CallInfo, action: String): Intent = Intent(ctx, CallActivity::class.java).setAction(action)
            .putExtra("id", call.id).putExtra("reason", call.reason).putExtra("message", call.message)
            .putExtra("project", call.project).putExtra("from", call.from)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)

        private fun callOf(i: Intent?): CallInfo? {
            val id = i?.getStringExtra("id") ?: return null
            return CallInfo(id, i.getStringExtra("reason") ?: "", i.getStringExtra("message") ?: "", i.getStringExtra("project"), i.getStringExtra("from") ?: "claude")
        }
    }

    enum class Phase { RINGING, CONNECTING, LISTENING, THINKING, SPEAKING, MUTED }
    data class Line(val who: String, val text: String)
    data class Hint(val text: String, val action: String? = null, val run: (() -> Unit)? = null)

    private lateinit var call: CallInfo
    private var phase by mutableStateOf(Phase.RINGING)
    private val lines = mutableStateListOf<Line>()
    private var partial by mutableStateOf("")
    private val confirms = mutableStateListOf<String>()
    private var muted by mutableStateOf(false)
    private var speaker by mutableStateOf(true)
    private var hint by mutableStateOf<Hint?>(null)

    private var cfg = CallConfig()
    private var active = false
    private var ended = false
    private var talked = false
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var recognizer: SpeechRecognizer? = null
    private var turnJob: Job? = null
    private var streamDone = true
    private var interrupted = false
    private var gotSentence = false
    private var claudeIdx = -1
    private var pending = 0
    private var utt = 0
    private var recErrors = 0
    // очередь озвучки: фразы играются строго по порядку; mp3 нейроголоса готовится заранее, параллельно
    private class Utterance(val text: String, val gen: Int, val audio: Deferred<java.io.File?>?)
    private val speech = Channel<Utterance>(Channel.UNLIMITED)
    private var speechGen = 0
    private var player: MediaPlayer? = null
    private var playDone: CompletableDeferred<Unit>? = null
    private var ttsDone: CompletableDeferred<Unit>? = null
    private val handler = Handler(Looper.getMainLooper())
    private val silence = Runnable { runCatching { recognizer?.stopListening() } }
    private val am by lazy { getSystemService(AudioManager::class.java) }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) beginConversation()
        else hint = Hint(tr("Без доступа к микрофону разговор не получится. Разреши микрофон и перезвони.",
            "Without microphone access the call can't work. Allow the microphone and call again."))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        call = callOf(intent) ?: run { finish(); return }
        cfg = CallPrefs.get(this)
        speaker = cfg.speaker
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (active) moveTaskToBack(true) } // разговор продолжается
        })
        setContent { CallScreen() }
        handle(intent)
        // звонок перестал звонить (30 с без ответа, отклонили из шторки) — закрываем экран
        lifecycleScope.launch {
            CallManager.ringing.collect { r -> if (phase == Phase.RINGING && !active && r?.id != call.id) { ended = true; finish() } }
        }
        lifecycleScope.launch { CallManager.hangup.collect { if (it == call.id) endCall() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (callOf(intent)?.id == call.id) handle(intent)
    }

    private fun handle(i: Intent?) {
        when (i?.action) {
            ACTION_ANSWER -> answer()
            ACTION_ACTIVE -> { phase = Phase.CONNECTING; ensureMic() }
            ACTION_RING -> if (!active) phase = Phase.RINGING
        }
    }

    // ---------- входящий ----------

    private fun answer() {
        if (active || ended) return
        phase = Phase.CONNECTING
        CallManager.answered(this, call)
        ensureMic()
    }

    private fun decline() {
        if (ended) return
        ended = true
        CallManager.decline(this, call, "declined")
        finish()
    }

    private fun ensureMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) beginConversation()
        else micPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    // ---------- разговор ----------

    private fun beginConversation() {
        if (active || ended) return
        active = true
        CallService.start(this, call)
        setupRecognizer()
        tts = TextToSpeech(this) { st -> runOnUiThread { onTtsReady(st == TextToSpeech.SUCCESS) } }
    }

    private fun onTtsReady(ok: Boolean) {
        if (ended) return
        val t = tts
        if (ok && t != null) {
            val res = t.setLanguage(cfg.locale)
            if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) hint = Hint(
                tr("На телефоне нет голоса для этого языка — отвечу только текстом. Скачай голос: Настройки → Система → Языки → Синтез речи → Google → Установить голосовые данные.",
                    "No voice for this language on the phone — I'll answer in text only. Get one: Settings → System → Languages → Text-to-speech → Google → Install voice data."),
                tr("Скачать голос", "Get a voice")) { runCatching { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
            else {
                if (cfg.voice.isNotBlank()) runCatching { t.voices?.firstOrNull { it.name == cfg.voice }?.let { t.voice = it } }
                ttsReady = true
            }
            t.setSpeechRate(cfg.rate)
            t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) {}
                override fun onDone(id: String?) { ttsDone?.complete(Unit) }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) { ttsDone?.complete(Unit) }
                override fun onError(id: String?, code: Int) { ttsDone?.complete(Unit) }
            })
            applySpeaker()
        } else if (!cfg.neural) hint = Hint(tr("Синтез речи недоступен — отвечу только текстом.", "Text-to-speech is unavailable — I'll answer in text only."))
        lifecycleScope.launch { playLoop() }

        if (call.from != "user" && call.message.isNotBlank()) { // Claude звонил — он и говорит первым
            lines.add(Line("claude", call.message))
            speak(call.message)
        } else listen()
    }

    /** Динамик — громко (как ассистент); иначе — в разговорный динамик у уха. */
    private fun applySpeaker() {
        val t = tts
        if (speaker) {
            runCatching { am.clearCommunicationDevice(); am.mode = AudioManager.MODE_NORMAL }
            t?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        } else {
            runCatching {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                am.availableCommunicationDevices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE }?.let { am.setCommunicationDevice(it) }
            }
            t?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        }
    }

    private fun setupRecognizer() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            hint = Hint(tr("На телефоне нет распознавания речи — установи или включи приложение Google.",
                "Speech recognition isn't available — install or enable the Google app."))
            return
        }
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onPartialResults(b: Bundle?) {
                    val t = b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                    if (t.isNotBlank() && phase == Phase.LISTENING) {
                        partial = t
                        handler.removeCallbacks(silence)
                        handler.postDelayed(silence, SILENCE_MS) // замолчал на 1,5 с — отправляем
                    }
                }
                override fun onResults(b: Bundle?) {
                    handler.removeCallbacks(silence)
                    val t = (b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() } ?: partial).trim()
                    partial = ""
                    recErrors = 0
                    if (phase != Phase.LISTENING || ended) return
                    if (t.isBlank()) listen() else userSaid(t)
                }
                override fun onError(error: Int) {
                    handler.removeCallbacks(silence)
                    if (ended || phase != Phase.LISTENING) return
                    val p = partial.trim()
                    when (error) {
                        SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT ->
                            if (p.isNotBlank()) { partial = ""; userSaid(p) } else retryListen(150)
                        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> { runCatching { recognizer?.cancel() }; retryListen(500) }
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> hint = Hint(tr("Нет доступа к микрофону.", "No microphone access."))
                        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED, SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> {
                            hint = Hint(tr("Распознавание этого языка не скачано: Настройки → Google → Голосовой ввод → Распознавание речи офлайн.",
                                "This language isn't downloaded for recognition: Settings → Google → Voice → Offline speech recognition."))
                            retryListen(3_000)
                        }
                        else -> {
                            if (++recErrors > 6) hint = Hint(tr("Распознавание речи не отвечает — проверь интернет.", "Speech recognition isn't responding — check the internet."))
                            retryListen(if (recErrors > 6) 3_000 else 700)
                        }
                    }
                }
            })
        }
    }

    private fun recIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, cfg.langTag)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_MS)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, SILENCE_MS)
    }

    private fun listen() {
        if (ended || !active) return
        if (muted) { phase = Phase.MUTED; return }
        phase = Phase.LISTENING
        partial = ""
        handler.removeCallbacks(silence)
        val r = recognizer ?: return
        try { r.startListening(recIntent()) } catch (e: Exception) { retryListen(800) }
    }

    private fun retryListen(ms: Long) = handler.postDelayed({ if (phase == Phase.LISTENING && !ended) listen() }, ms)

    private fun filler() = when (cfg.lang) { "en" -> "One second, let me look."; "he" -> "רגע, אני בודק."; else -> "Секунду, смотрю." }

    /** Фраза пользователя → Claude; ответ потоком предложений, каждое — сразу вслух. */
    private fun userSaid(text: String) {
        turnJob?.cancel()
        talked = true
        lines.add(Line("user", text))
        partial = ""
        phase = Phase.THINKING
        streamDone = false; interrupted = false; gotSentence = false; claudeIdx = -1
        stopSpeech()
        turnJob = lifecycleScope.launch {
            val slow = launch { delay(3_000); if (!gotSentence && !interrupted) speak(filler()) }
            try {
                CallManager.client(this@CallActivity).callSay(call.id, text, cfg.lang, org.json.JSONObject().put("gender", cfg.gender).put("rate", cfg.rate.toDouble()).put("neural", cfg.neural).put("voice", cfg.ttsVoice)) { ev -> withContext(Dispatchers.Main) { onEvent(ev) } }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                lines.add(Line("system", tr("Нет связи с ПК: ", "No connection to the PC: ") + (e.message ?: "")))
                if (!interrupted) speak(when (cfg.lang) { "en" -> "I lost the connection to the computer."; "he" -> "החיבור למחשב נותק."; else -> "Связь с компьютером пропала." })
            } finally { slow.cancel() }
            streamDone = true
            maybeListen()
        }
    }

    private fun onEvent(ev: org.json.JSONObject) {
        if (ended) return
        when {
            ev.has("s") -> {
                val s = ev.getString("s")
                gotSentence = true
                if (claudeIdx in lines.indices) lines[claudeIdx] = Line("claude", lines[claudeIdx].text + " " + s)
                else { lines.add(Line("claude", s)); claudeIdx = lines.lastIndex }
                if (!interrupted) speak(s)
            }
            ev.has("chat") -> {
                ChatStore.get(this).add(ChatMessage("assistant", ev.getString("chat"), System.currentTimeMillis(), channel = call.project ?: ""))
                lines.add(Line("system", tr("📎 Отправил в чат", "📎 Sent to the chat")))
                claudeIdx = -1
            }
            ev.has("confirm") -> ev.getString("confirm").let { if (it !in confirms) confirms.add(it) }
        }
    }

    private fun speak(text: String) {
        if (!cfg.neural && (tts == null || !ttsReady)) { maybeListen(); return } // нет голоса — только текст
        pending++
        phase = Phase.SPEAKING
        val gen = speechGen
        val audio = if (cfg.neural) lifecycleScope.async(Dispatchers.IO) { fetchAudio(text) } else null
        speech.trySend(Utterance(text, gen, audio))
    }

    private fun isWav(b: ByteArray) = b.size > 4 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() && b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte()

    /** Аудио голоса ПК (wav Silero или mp3 Microsoft) во временный файл. */
    private suspend fun fetchAudio(text: String): java.io.File? {
        // две попытки; голос телефона — только для фразы, которую ПК так и не смог озвучить
        var bytes: ByteArray? = null
        for (i in 0 until 2) {
            bytes = runCatching { CallManager.client(this).callTts(text, cfg.lang, cfg.gender, cfg.rate, cfg.ttsVoice) }.getOrNull()
            if (bytes != null && bytes.isNotEmpty()) break
        }
        if (bytes == null || bytes.isEmpty()) return null
        return java.io.File.createTempFile("say", if (isWav(bytes)) ".wav" else ".mp3", cacheDir).apply { writeBytes(bytes) }
    }

    /** Играет фразы по одной, по порядку. Перебили — старые фразы ([speechGen]) пропускаются. */
    private suspend fun playLoop() {
        for (u in speech) {
            if (ended) break
            if (u.gen != speechGen) continue
            val file = u.audio?.await()
            if (u.gen != speechGen || ended) { file?.delete(); continue }
            if (file != null) { playFile(file); file.delete() } else speakPhone(u.text)
            if (u.gen != speechGen) continue
            utteranceFinished()
        }
    }

    private suspend fun playFile(f: java.io.File) {
        val done = CompletableDeferred<Unit>()
        playDone = done
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(speechAttrs())
            mp.setDataSource(f.path)
            mp.setOnCompletionListener { done.complete(Unit) }
            mp.setOnErrorListener { _, _, _ -> done.complete(Unit); true }
            mp.prepare()
            mp.start()
            done.await()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { /* не сыграло — идём дальше */ }
        finally { runCatching { mp.release() }; if (player === mp) player = null }
    }

    /** Запасной путь: встроенный голос телефона. */
    private suspend fun speakPhone(text: String) {
        val t = tts ?: return
        if (!ttsReady) return
        val done = CompletableDeferred<Unit>()
        ttsDone = done
        if (t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "u${utt++}") == TextToSpeech.SUCCESS) done.await()
    }

    private fun speechAttrs(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(if (speaker) AudioAttributes.USAGE_ASSISTANT else AudioAttributes.USAGE_VOICE_COMMUNICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()

    /** Замолчать сразу: текущая фраза обрывается, очередь сбрасывается. */
    private fun stopSpeech() {
        speechGen++
        pending = 0
        runCatching { player?.stop() }
        playDone?.complete(Unit)
        runCatching { tts?.stop() }
        ttsDone?.complete(Unit)
    }

    private fun utteranceFinished() {
        if (pending > 0) pending--
        if (pending == 0 && !streamDone && phase == Phase.SPEAKING) phase = Phase.THINKING
        maybeListen()
    }

    private fun maybeListen() {
        if (!ended && active && streamDone && pending == 0 && phase != Phase.LISTENING && phase != Phase.MUTED) listen()
    }

    /** Касание экрана: Claude замолкает, микрофон сразу слушает. */
    private fun interrupt() {
        if (phase != Phase.SPEAKING) return
        interrupted = true
        stopSpeech()
        listen()
    }

    private fun toggleMute() {
        muted = !muted
        if (muted) {
            handler.removeCallbacks(silence)
            runCatching { recognizer?.cancel() }
            partial = ""
            if (phase == Phase.LISTENING) phase = Phase.MUTED
        } else if (phase == Phase.MUTED) listen()
    }

    private fun toggleSpeaker() {
        speaker = !speaker
        applySpeaker()
        CallPrefs.set(this, CallPrefs.get(this).copy(speaker = speaker))
    }

    private fun confirm(what: String) {
        confirms.remove(what)
        lines.add(Line("system", "✅ " + tr("Подтверждено кнопкой: ", "Confirmed with the button: ") + what))
        lifecycleScope.launch { runCatching { CallManager.client(this@CallActivity).callConfirm(call.id, what) } }
    }

    private fun release() {
        handler.removeCallbacksAndMessages(null)
        turnJob?.cancel()
        stopSpeech()
        speech.close()
        runCatching { recognizer?.destroy() }; recognizer = null
        runCatching { tts?.stop(); tts?.shutdown() }; tts = null
        runCatching { am.clearCommunicationDevice(); am.mode = AudioManager.MODE_NORMAL }
        CallService.stop(this)
    }

    private fun endCall() {
        if (ended) return
        ended = true
        release()
        if (active) CallManager.ended(this, call, talked)
        finish()
    }

    override fun onDestroy() {
        if (!ended) { // экран закрыли системно — звонок тоже заканчиваем
            ended = true
            release()
            if (active) CallManager.ended(this, call, talked)
            else if (CallManager.ringing.value?.id == call.id) CallManager.decline(this, call, "declined")
        }
        super.onDestroy()
    }

    // ---------- экран ----------

    @Composable
    private fun CallScreen() {
        val bg = Brush.verticalGradient(listOf(Color(0xFF2B1B14), Color(0xFF4A2B1F)))
        Box(Modifier.fillMaxSize().background(bg).systemBarsPadding()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { interrupt() }) {
            if (phase == Phase.RINGING) Ringing() else Conversation()
        }
    }

    @Composable
    private fun Ringing() {
        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.weight(0.6f))
            Mascot(Mood.HAPPY, size = 150.dp, activity = Activity.ALERT)
            Spacer(Modifier.height(20.dp))
            Text(tr("Claude звонит", "Claude is calling"), color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            Text(call.reason, color = Color.White.copy(alpha = 0.9f), fontSize = 18.sp, textAlign = TextAlign.Center)
            call.project?.let { Text("📁 $it", color = Color.White.copy(alpha = 0.6f), fontSize = 15.sp, modifier = Modifier.padding(top = 6.dp)) }
            Spacer(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth().padding(bottom = 24.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                RoundButton("✕", tr("Отклонить", "Decline"), Color(0xFFE5484D)) { decline() }
                RoundButton("📞", tr("Ответить", "Answer"), Color(0xFF30A46C)) { answer() }
            }
        }
    }

    @Composable
    private fun Conversation() {
        val list = rememberLazyListState()
        LaunchedEffect(lines.size, partial, confirms.size) {
            val n = lines.size + (if (partial.isNotBlank()) 1 else 0)
            if (n > 0) list.animateScrollToItem(n - 1)
        }
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Mascot(if (phase == Phase.THINKING) Mood.THINKING else Mood.HAPPY, size = 64.dp,
                    activity = if (phase == Phase.THINKING) Activity.CODING else Activity.IDLE)
                Column(Modifier.padding(start = 12.dp)) {
                    Text("Claude" + (call.project?.let { " · $it" } ?: ""), color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Text(statusText(), color = statusColor(), fontSize = 15.sp)
                }
            }
            hint?.let { h ->
                Column(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color.White.copy(alpha = 0.1f)).padding(12.dp)) {
                    Text(h.text, color = Color.White, fontSize = 14.sp)
                    if (h.action != null && h.run != null)
                        Button(onClick = h.run, colors = ButtonDefaults.buttonColors(containerColor = ClaudeOrange), modifier = Modifier.padding(top = 8.dp)) { Text(h.action) }
                }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(vertical = 12.dp), state = list, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(lines) { _, l -> Bubble(l) }
                if (partial.isNotBlank()) item { Bubble(Line("partial", partial)) }
            }
            confirms.forEach { c ->
                Button(onClick = { confirm(c) }, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ClaudeOrange), shape = RoundedCornerShape(14.dp)) {
                    Text("✅ " + tr("Подтвердить: ", "Confirm: ") + c)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                RoundButton(if (muted) "🔇" else "🎙", if (muted) tr("Включить", "Unmute") else tr("Без звука", "Mute"),
                    if (muted) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.18f), small = true) { toggleMute() }
                RoundButton("🔊", tr("Динамик", "Speaker"),
                    if (speaker) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.18f), small = true) { toggleSpeaker() }
                RoundButton("✆", tr("Завершить", "End"), Color(0xFFE5484D), small = true) { endCall() }
            }
        }
    }

    private fun statusText() = when (phase) {
        Phase.CONNECTING -> tr("Соединяю…", "Connecting…")
        Phase.LISTENING -> tr("Слушаю…", "Listening…")
        Phase.THINKING -> tr("Думаю…", "Thinking…")
        Phase.SPEAKING -> tr("Говорю… коснись экрана, чтобы перебить", "Speaking… tap to interrupt")
        Phase.MUTED -> tr("Микрофон выключен", "Microphone off")
        Phase.RINGING -> ""
    }

    private fun statusColor() = when (phase) {
        Phase.LISTENING -> Color(0xFF7EE2A8)
        Phase.SPEAKING -> Color(0xFFFFC58A)
        else -> Color.White.copy(alpha = 0.7f)
    }

    @Composable
    private fun Bubble(l: Line) {
        when (l.who) {
            "system" -> Text(l.text, color = Color.White.copy(alpha = 0.55f), fontSize = 13.sp, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            else -> {
                val mine = l.who == "user" || l.who == "partial"
                Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
                    Text(l.text,
                        Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(16.dp))
                            .background(if (mine) ClaudeOrange.copy(alpha = if (l.who == "partial") 0.45f else 0.9f) else Color.White.copy(alpha = 0.12f))
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        color = Color.White, fontSize = 16.sp, fontStyle = if (l.who == "partial") FontStyle.Italic else FontStyle.Normal)
                }
            }
        }
    }

    @Composable
    private fun RoundButton(icon: String, label: String, color: Color, small: Boolean = false, onClick: () -> Unit) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(if (small) 62.dp else 76.dp).clip(CircleShape).background(color).clickable(onClick = onClick),
                contentAlignment = Alignment.Center) { Text(icon, fontSize = if (small) 24.sp else 30.sp, color = Color.White) }
            Text(label, color = Color.White.copy(alpha = 0.85f), fontSize = 13.sp, modifier = Modifier.padding(top = 6.dp))
        }
    }
}

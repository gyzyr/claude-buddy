package app.claudebuddy.call

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build
import android.util.Log
import app.claudebuddy.R
import app.claudebuddy.data.CallInfo
import app.claudebuddy.data.ChatMessage
import app.claudebuddy.data.ChatStore
import app.claudebuddy.data.FeedStore
import app.claudebuddy.data.PcClient
import app.claudebuddy.ui.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Звонки Claude ↔ телефон.
 *  • [startPolling]: держим открытый запрос к ПК (GET /call/wait) — звонок приходит сразу;
 *  • входящий: уведомление CallStyle + полноэкранный экран (и на заблокированном экране), рингтон, вибрация;
 *  • 30 с без ответа или «Отклонить» → сообщение Claude уходит текстом в чат;
 *  • после разговора — итог в чат (что решили и что дальше).
 */
object CallManager {
    private const val TAG = "ClaudeCall"
    const val CH_INCOMING = "claude_call_incoming_v1"
    const val CH_ONGOING = "claude_call_ongoing_v1"
    private const val CH_MISSED = "claude_call_missed_v1"
    const val NOTIF_INCOMING = 7001
    const val NOTIF_ONGOING = 7002
    private const val NOTIF_MISSED = 7003
    const val RING_TIMEOUT_MS = 30_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pollJob: Job? = null
    private var timeoutJob: Job? = null
    private val handled = LinkedHashSet<String>()

    /** Звонок, который сейчас звонит (ещё не ответили). */
    val ringing = MutableStateFlow<CallInfo?>(null)
    /** Просьба завершить разговор из уведомления «идёт звонок». */
    val hangup = MutableSharedFlow<String>(extraBufferCapacity = 1)

    suspend fun client(ctx: Context): PcClient {
        val s = FeedStore.get(ctx).settings.first()
        return PcClient(s.brainUrl, s.brainToken)
    }

    /** Чаты приложения (мини-Claude и проекты) — для Claude в разговоре: последние 150 сообщений. */
    fun chatsJson(ctx: Context): org.json.JSONArray {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.ROOT)
        return org.json.JSONArray(ChatStore.get(ctx).messages.value.takeLast(150).map {
            org.json.JSONObject().put("channel", it.channel).put("role", it.role).put("text", it.text.take(1500))
                .put("time", fmt.format(java.util.Date(it.time)))
        })
    }

    fun startPolling(ctx: Context) {
        if (pollJob?.isActive == true) return
        val app = ctx.applicationContext
        pollJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                val r = runCatching { client(app).callWait() }
                val call = r.getOrNull()
                when {
                    r.isFailure -> delay(5_000)                 // ПК офлайн — попробуем позже
                    call == null -> {}                          // 25 с без звонков — сразу ждём снова
                    call.id in handled -> delay(2_000)          // этот звонок уже показываем
                    else -> launch(Dispatchers.Main) { onIncoming(app, call) }
                }
            }
        }
    }

    fun stopPolling() { pollJob?.cancel(); pollJob = null }

    private fun onIncoming(ctx: Context, call: CallInfo) {
        if (!handled.add(call.id)) return
        while (handled.size > 50) handled.remove(handled.first())
        if (ringing.value != null) { // уже звонит другой — этот отклоняем
            scope.launch { runCatching { client(ctx).callDecline(call.id, "busy") } }
            return
        }
        val refuse = if (call.from == "test") null else CallPrefs.refusal(ctx)
        if (refuse != null) {
            Log.i(TAG, "звонок ${call.id} не показан: $refuse")
            scope.launch { runCatching { client(ctx).callDecline(call.id, refuse) } }
            noteMissed(ctx, call, refuse)
            return
        }
        ringing.value = call
        showIncoming(ctx, call)
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(RING_TIMEOUT_MS)
            if (ringing.value?.id == call.id) decline(ctx, call, "missed")
        }
    }

    /** Тестовая кнопка «Позвони мне»: ПК создаёт звонок, телефон сразу звонит. */
    suspend fun testRing(ctx: Context): String? {
        val c = CallPrefs.get(ctx)
        val reason = tr("Тестовый звонок", "Test call")
        val msg = when (c.lang) {
            "en" -> "Hi! This is a test call. Say something and I'll answer."
            "he" -> "שלום! זו שיחת ניסיון. תגיד משהו ואני אענה."
            else -> "Привет! Это тестовый звонок. Скажи что-нибудь — я отвечу."
        }
        val r = runCatching { client(ctx).callStart("test", null, reason, msg, c.lang) }
            .getOrElse { return tr("ПК не отвечает — проверь связь в «Настройках».", "The PC isn't responding — check the connection in Settings.") }
        val id = r.optString("id")
        if (id.isBlank()) return r.optString("text", tr("Звонок не получился", "The call failed"))
        onIncoming(ctx.applicationContext, CallInfo(id, reason, msg, null, "test"))
        return null
    }

    /** Я звоню Claude (в проект или мини-Claude). Возвращает звонок или текст ошибки. */
    suspend fun startUserCall(ctx: Context, project: String?): Pair<CallInfo?, String?> {
        val c = CallPrefs.get(ctx)
        val r = runCatching { client(ctx).callStart("user", project, tr("Ты звонишь Claude", "You're calling Claude"), "", c.lang, chatsJson(ctx)) }
            .getOrElse { return null to tr("ПК не отвечает — звонок невозможен.", "The PC isn't responding — can't call.") }
        val id = r.optString("id")
        if (id.isBlank()) return null to r.optString("text", tr("Звонок не получился", "The call failed"))
        return CallInfo(id, tr("Ты звонишь Claude", "You're calling Claude"), "", project, "user") to null
    }

    // ---------- входящий: уведомление CallStyle + полный экран ----------

    private fun channels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH_INCOMING) == null) {
            nm.createNotificationChannel(NotificationChannel(CH_INCOMING, tr("Звонки Claude", "Claude calls"), NotificationManager.IMPORTANCE_HIGH).apply {
                setSound(RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 800, 600, 800, 600, 800)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            })
        }
        if (nm.getNotificationChannel(CH_ONGOING) == null)
            nm.createNotificationChannel(NotificationChannel(CH_ONGOING, tr("Идёт звонок", "Ongoing call"), NotificationManager.IMPORTANCE_LOW))
        if (nm.getNotificationChannel(CH_MISSED) == null)
            nm.createNotificationChannel(NotificationChannel(CH_MISSED, tr("Пропущенные звонки", "Missed calls"), NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun person(ctx: Context): Person = Person.Builder().setName("Claude").setImportant(true)
        .setIcon(Icon.createWithResource(ctx, R.drawable.ic_mascot)).build()

    private fun pi(ctx: Context, code: Int, i: Intent) =
        PendingIntent.getActivity(ctx, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** Можно ли показывать полноэкранный звонок (Android 14+ спрашивает разрешение отдельно). */
    fun canFullScreen(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 34 || ctx.getSystemService(NotificationManager::class.java).canUseFullScreenIntent()

    private fun showIncoming(ctx: Context, call: CallInfo) {
        channels(ctx)
        if (ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // уведомления запрещены — открываем экран звонка напрямую (сработает, если приложение на экране)
            runCatching { ctx.startActivity(CallActivity.intent(ctx, call, CallActivity.ACTION_RING).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return
        }
        val full = pi(ctx, 11, CallActivity.intent(ctx, call, CallActivity.ACTION_RING))
        val answer = pi(ctx, 12, CallActivity.intent(ctx, call, CallActivity.ACTION_ANSWER))
        val decline = PendingIntent.getBroadcast(ctx, 13,
            Intent(ctx, CallReceiver::class.java).setAction(CallReceiver.ACTION_DECLINE).putExtra("id", call.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val title = tr("Claude звонит", "Claude is calling")
        val text = call.reason + (call.project?.let { " · $it" } ?: "")
        fun base() = Notification.Builder(ctx, CH_INCOMING)
            .setSmallIcon(R.drawable.ic_mascot).setContentTitle(title).setContentText(text)
            .setCategory(Notification.CATEGORY_CALL).setOngoing(true).setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC).setContentIntent(full)
            .setFullScreenIntent(full, true).setTimeoutAfter(RING_TIMEOUT_MS + 2_000)
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val styled = runCatching { base().setStyle(Notification.CallStyle.forIncomingCall(person(ctx), decline, answer)).build() }.getOrNull()
        val n = styled ?: base()
            .addAction(Notification.Action.Builder(null, tr("Отклонить", "Decline"), decline).build())
            .addAction(Notification.Action.Builder(null, tr("Ответить", "Answer"), answer).build()).build()
        n.flags = n.flags or Notification.FLAG_INSISTENT // рингтон звучит, пока не ответят
        try { nm.notify(NOTIF_INCOMING, n) }
        catch (e: Exception) {
            // CallStyle не приняли (например, без полноэкранного режима) — обычное уведомление с кнопками
            Log.w(TAG, "CallStyle отклонён: ${e.message}")
            val plain = base().addAction(Notification.Action.Builder(null, tr("Отклонить", "Decline"), decline).build())
                .addAction(Notification.Action.Builder(null, tr("Ответить", "Answer"), answer).build()).build()
            plain.flags = plain.flags or Notification.FLAG_INSISTENT
            nm.notify(NOTIF_INCOMING, plain)
        }
    }

    private fun clearIncoming(ctx: Context) {
        timeoutJob?.cancel()
        ctx.getSystemService(NotificationManager::class.java).cancel(NOTIF_INCOMING)
    }

    /** Ответили (кнопкой на экране или в уведомлении). */
    fun answered(ctx: Context, call: CallInfo) {
        if (ringing.value?.id == call.id) ringing.value = null
        clearIncoming(ctx)
        scope.launch { runCatching { client(ctx).callAnswer(call.id, chatsJson(ctx)) } }
    }

    /** Отклонили или не ответили за 30 с: сообщение Claude — текстом в чат, Claude не перезванивает сразу. */
    fun decline(ctx: Context, call: CallInfo, reason: String) {
        if (ringing.value?.id == call.id) ringing.value = null
        clearIncoming(ctx)
        scope.launch { runCatching { client(ctx).callDecline(call.id, reason) } }
        noteMissed(ctx, call, reason)
    }

    /** Канал без звука и вибрации: «Claude хотел позвонить» в тихое время. */
    private fun quietChannel(ctx: Context): String {
        val id = "claude_call_quiet_v1"
        ctx.getSystemService(NotificationManager::class.java).createNotificationChannel(
            android.app.NotificationChannel(id, tr("Звонки в тихое время", "Calls during quiet time"), NotificationManager.IMPORTANCE_LOW))
        return id
    }

    private fun noteMissed(ctx: Context, call: CallInfo, reason: String) {
        if (call.from == "test") return
        val why = when (reason) {
            "declined" -> tr("ты отклонил звонок", "you declined the call")
            "quiet" -> tr("тихое время — не стал звонить", "quiet time — didn't ring")
            "disabled" -> tr("звонки выключены — не стал звонить", "calls are off — didn't ring")
            else -> tr("ты не ответил", "you didn't answer")
        }
        val text = "📞 " + (if (reason == "quiet" || reason == "disabled") tr("Claude хотел позвонить: ", "Claude wanted to call: ") else tr("Claude звонил: ", "Claude called: ")) + call.reason + " ($why)" +
            (if (call.message.isNotBlank()) "\n\n" + call.message else "")
        ChatStore.get(ctx).add(ChatMessage("assistant", text, System.currentTimeMillis(), channel = call.project ?: ""))
        if (ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        channels(ctx)
        val open = PendingIntent.getActivity(ctx, 14, Intent(ctx, app.claudebuddy.ui.MainActivity::class.java).putExtra("tab", "chat"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        ctx.getSystemService(NotificationManager::class.java).notify(NOTIF_MISSED,
            Notification.Builder(ctx, if (reason == "quiet" || reason == "disabled") quietChannel(ctx) else CH_MISSED).setSmallIcon(R.drawable.ic_mascot)
                .setContentTitle(when (reason) {
                    "quiet" -> tr("Claude хотел позвонить — тихое время", "Claude wanted to call — quiet time")
                    "disabled" -> tr("Claude хотел позвонить — звонки выключены", "Claude wanted to call — calls are off")
                    "declined" -> tr("Ты отклонил звонок Claude", "You declined Claude's call")
                    else -> tr("Пропущенный звонок от Claude", "Missed call from Claude")
                })
                .setContentText(call.reason).setStyle(Notification.BigTextStyle().bigText(call.reason + "\n" + call.message))
                .setContentIntent(open).setAutoCancel(true).build())
    }

    /** Разговор окончен: итог — в чат; если звонил я из проекта, Claude Code продолжает работу по решениям. */
    fun ended(ctx: Context, call: CallInfo, talked: Boolean) {
        val app = ctx.applicationContext
        scope.launch {
            val chat = ChatStore.get(app)
            val ch = call.project ?: ""
            val summary = runCatching { client(app).callEnd(call.id) }.getOrNull()
            if (!talked) return@launch
            chat.add(ChatMessage("assistant", "📞 " + tr("Итог звонка", "Call summary") + ":\n" +
                (summary?.ifBlank { null } ?: tr("итог не получился — ПК не ответил.", "couldn't get a summary — the PC didn't respond.")),
                System.currentTimeMillis(), channel = ch))
            // звонил Claude Code — решения он получит сам (инструмент call_user ждёт итога)
            if (call.from == "user" && call.project != null && summary != null) {
                val text = tr("Мы закончили голосовой звонок. Если в нём договорились что-то сделать — сделай это сейчас и коротко отчитайся. Если ничего не решили — просто ответь «Ок».",
                    "We just finished a voice call. If we agreed to do something in it, do it now and report briefly. If nothing was decided, just reply \"OK\".")
                runCatching { client(app).codeStart(call.project, text) }.onSuccess { id -> chat.setJob(call.project, id) }
            }
        }
    }

    // ---------- уведомление «идёт звонок» (для службы микрофона) ----------

    fun ongoingNotification(ctx: Context, call: CallInfo): Notification {
        channels(ctx)
        val open = pi(ctx, 21, CallActivity.intent(ctx, call, CallActivity.ACTION_SHOW))
        val hang = PendingIntent.getBroadcast(ctx, 22,
            Intent(ctx, CallReceiver::class.java).setAction(CallReceiver.ACTION_HANGUP).putExtra("id", call.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val b = Notification.Builder(ctx, CH_ONGOING).setSmallIcon(R.drawable.ic_mascot)
            .setContentTitle(tr("Звонок с Claude", "Call with Claude")).setContentText(call.reason)
            .setCategory(Notification.CATEGORY_CALL).setOngoing(true).setContentIntent(open)
        return runCatching { b.setStyle(Notification.CallStyle.forOngoingCall(person(ctx), hang)).build() }.getOrElse {
            b.setStyle(null).addAction(Notification.Action.Builder(null, tr("Завершить", "Hang up"), hang).build()).build()
        }
    }
}

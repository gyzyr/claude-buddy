// Голосовые звонки Claude ↔ телефон.
//  • Claude Code звонит сам через MCP-инструмент call_user (pc/call-mcp.mjs) → POST /call/start;
//  • телефон держит открытый запрос GET /call/wait и звонит, как только появляется звонок;
//  • разговор: телефон распознаёт речь сам и шлёт текст в POST /call/say, а ответ приходит потоком
//    по предложениям (NDJSON), чтобы озвучивать с первого готового предложения;
//  • POST /call/end → короткий итог; его же получает Claude Code, который звонил (GET /call/result/:id).
// Разговор идёт в КОПИИ сессии Claude Code, из которой позвонили (--fork-session): исходная сессия не трогается.
// Во время звонка Claude ничего не меняет (Edit/Write/Bash запрещены) — решения выполняет исходная сессия после звонка.
import { spawn } from "node:child_process";
import { randomBytes } from "node:crypto";
import { readdirSync, statSync, existsSync, writeFileSync } from "node:fs";
import { join, basename, dirname } from "node:path";
import { fileURLToPath } from "node:url";

const CHATS_MCP = join(dirname(fileURLToPath(import.meta.url)), "chats-mcp.mjs");
const TTS_PY = join(dirname(fileURLToPath(import.meta.url)), "tts.py");

// ---------- Нейроголос Microsoft (edge-tts) для озвучки ответов ----------
// Помощник pc/tts.py работает постоянно и синтезирует фразы параллельно (~1 с на фразу).
// Нет Python/edge-tts или нет интернета — телефон озвучит своим встроенным голосом.
const VOICES = {
  ru: { f: "ru-RU-SvetlanaNeural", m: "ru-RU-DmitryNeural" },
  en: { f: "en-US-AvaNeural", m: "en-US-AndrewNeural" },
  he: { f: "he-IL-HilaNeural", m: "he-IL-AvriNeural" },
};
let ttsPort = null, ttsStarting = null, ttsChild = null;
/** Запустить помощника озвучки (если ещё не запущен) и узнать его порт. */
function ttsReady() {
  if (ttsPort && ttsChild && ttsChild.exitCode === null) return Promise.resolve(ttsPort);
  if (ttsStarting) return ttsStarting;
  ttsStarting = new Promise((resolve) => {
    const child = spawn(process.env.PYTHON || "python", ["-X", "utf8", "-W", "ignore", TTS_PY], { windowsHide: true });
    ttsChild = child;
    let out = "";
    const done = (port) => { ttsStarting = null; ttsPort = port; resolve(port); };
    const t = setTimeout(() => { console.log("[tts] помощник не запустился"); done(null); }, 15_000);
    child.stdout.on("data", (d) => {
      out += d;
      const m = out.match(/PORT (\d+)/);
      if (m && !ttsPort) { clearTimeout(t); done(Number(m[1])); }
    });
    child.stderr.on("data", (d) => console.log("[tts]", String(d).trim().slice(0, 200)));
    child.on("exit", () => { if (ttsChild === child) { ttsPort = null; ttsChild = null; } });
    child.on("error", (e) => { clearTimeout(t); console.log("[tts] не запускается:", e.message); done(null); });
  });
  return ttsStarting;
}
ttsReady(); // заранее: первый звонок не ждёт запуска Python

// по одной фразе и по порядку: сервис Microsoft тормозит при параллельных запросах, а по одной — ~1 с
let ttsBusy = 0;
const ttsQueue = [];
async function ttsSlot() {
  if (ttsBusy < 1) { ttsBusy++; return; }
  await new Promise((r) => ttsQueue.push(r));
}
function ttsFree() { const next = ttsQueue.shift(); if (next) next(); else ttsBusy--; }

async function synthNow(text, voice, rate) {
  await ttsSlot();
  try { return await synthOnce(text, voice, rate); } finally { ttsFree(); }
}

async function synthOnce(text, voice, rate) {
  for (let attempt = 0; attempt < 2; attempt++) {
    const port = await ttsReady();
    if (!port) return null;
    try {
      const r = await fetch(`http://127.0.0.1:${port}/tts`, {
        method: "POST", headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ text, voice, rate }), signal: AbortSignal.timeout(25_000),
      });
      if (r.ok) return Buffer.from(await r.arrayBuffer());
      console.log("[tts] не вышло:", (await r.text()).slice(0, 150));
      return null;
    } catch (e) {
      console.log("[tts] помощник не ответил:", e.message);
      if (ttsChild) ttsChild.kill(); // перезапустим и попробуем ещё раз
      ttsPort = null;
    }
  }
  return null;
}

// Готовые и готовящиеся фразы: озвучка начинается, как только Claude написал фразу,
// телефон потом просто забирает готовый mp3.
const ttsCache = new Map(); // key → { p: Promise<Buffer|null>, at }
const SILERO_MALE = new Set(["aidar", "eugene"]);
/** Голос: Silero (локально) — только для русского; иначе Microsoft того же пола. */
function pickVoice(lang, gender, wanted) {
  const w = String(wanted || "");
  if (w.startsWith("silero:")) {
    if ((lang || "ru") === "ru") return w;
    gender = SILERO_MALE.has(w.slice(7)) ? "m" : "f";
  } else if (/^[a-z]{2}-[A-Z]{2}-\w+Neural$/.test(w) && w.slice(0, 2) === (VOICES[lang] ? lang : "ru")) return w;
  else if (!w && (lang || "ru") === "ru") return gender === "f" ? "silero:xenia" : "silero:eugene";
  return (VOICES[lang] || VOICES.ru)[gender === "f" ? "f" : "m"];
}
function synth(text, lang, gender, rate, wanted) {
  const voice = pickVoice(lang, gender, wanted);
  const pct = Math.round((Math.min(2, Math.max(0.5, Number(rate) || 1)) - 1) * 100);
  const r = (pct >= 0 ? "+" : "") + pct + "%";
  const t = String(text).slice(0, 1000);
  const key = `${voice}|${r}|${t}`;
  const now = Date.now();
  for (const [k, v] of ttsCache) if (now - v.at > 5 * 60_000) ttsCache.delete(k);
  let e = ttsCache.get(key);
  if (!e) {
    e = { at: now, p: synthNow(t, voice, r) };
    e.p.then((b) => { if (!b) ttsCache.delete(key); });
    ttsCache.set(key, e);
  }
  return e.p;
}

let D = null; // зависимости из brain-server: CLAUDE_BIN, PROJECTS, SANDBOX, sessionCwd, listProjects, readJson, onUserCallEnded
export function initCalls(deps) { D = deps; }

const calls = new Map();          // id → звонок
const phoneWaiters = new Set();   // открытые GET /call/wait от телефона

const LANG_NAME = { ru: "русском", en: "английском (English)", he: "иврите (עברית)" };

function publicCall(c) {
  return { id: c.id, reason: c.reason, message: c.message, project: c.project, from: c.from, status: c.status, lang: c.lang };
}

/** Самая свежая сессия Claude Code в папке cwd — та, что сейчас звонит (она только что писала в свой журнал). */
function newestSession(cwd) {
  let best = null, bestMs = 0;
  let dirs = [];
  try { dirs = readdirSync(D.PROJECTS, { withFileTypes: true }).filter((d) => d.isDirectory()); } catch { return null; }
  const want = cwd.toLowerCase().replace(/[\\/]+$/, "");
  for (const d of dirs) {
    let files = [];
    try {
      files = readdirSync(join(D.PROJECTS, d.name)).filter((f) => f.endsWith(".jsonl"))
        .map((f) => ({ f, ms: statSync(join(D.PROJECTS, d.name, f)).mtimeMs }));
    } catch { continue; }
    for (const { f, ms } of files) {
      if (ms <= bestMs) continue;
      const c = D.sessionCwd(join(D.PROJECTS, d.name, f));
      if (c && c.toLowerCase().replace(/[\\/]+$/, "") === want) { best = basename(f, ".jsonl"); bestMs = ms; }
    }
  }
  return best;
}

function wakePhone() {
  const ringing = [...calls.values()].find((c) => c.status === "ringing");
  if (!ringing) return;
  for (const w of phoneWaiters) w(ringing);
  phoneWaiters.clear();
}

/** Телефон не забрал звонок (офлайн, служба выключена) — через 45 с считаем пропущенным, чтобы не блокировал следующие. */
function expireRinging() {
  for (const c of calls.values()) if (c.status === "ringing" && Date.now() - c.createdAt > 45_000) {
    c.status = "missed"; c.refuse = "missed";
    console.log(`[call] ${c.id}: телефон не ответил за 45 с`);
  }
}

function activeCall() { return [...calls.values()].find((c) => c.status === "ringing" || c.status === "active"); }

function startCall(b) {
  for (const [k, c] of calls) if (Date.now() - c.createdAt > 6 * 3600_000) calls.delete(k);
  const from = ["claude", "user", "test"].includes(b.from) ? b.from : "claude";
  if (activeCall()) return { status: "busy", text: "Сейчас уже идёт другой звонок." };

  // проект: от Claude Code — его папка; от пользователя — выбранный в приложении
  let cwd = b.cwd ? String(b.cwd) : null, project = null;
  if (!cwd && b.project) cwd = D.listProjects().find((p) => p.name === b.project)?.cwd || null;
  if (cwd && !existsSync(cwd)) cwd = null;
  if (cwd) project = basename(cwd);
  // сессия, из которой звонят (hook передаёт её id), иначе — самая свежая в этой папке
  const given = /^[0-9a-f-]{36}$/i.test(String(b.sessionId || "")) ? String(b.sessionId) : null;
  const sid = given || (cwd ? newestSession(cwd) : null);

  const id = randomBytes(6).toString("hex");
  const c = {
    id, from, project, cwd, sourceSid: sid, forkSid: null,
    reason: String(b.reason || (from === "user" ? "Ты позвонил Claude" : "Звонок от Claude")).slice(0, 200),
    message: String(b.message || "").slice(0, 1500),
    lang: ["ru", "en", "he"].includes(b.lang) ? b.lang : "ru",
    status: from === "user" ? "active" : "ringing",
    createdAt: Date.now(), transcript: [], confirmed: [], summary: null,
    phoneChats: cleanChats(b.chats),
  };
  if (from !== "user" && c.message) c.transcript.push({ who: "claude", text: c.message });
  calls.set(id, c);
  console.log(`[call] ${from} → ${c.status}: ${c.reason}${project ? ` (${project})` : ""}`);
  wakePhone();
  return { id, status: c.status };
}

/** Чаты приложения на телефоне (мини-Claude и проекты): последние 150 сообщений. */
function cleanChats(arr) {
  if (!Array.isArray(arr)) return [];
  return arr.slice(-150).map((m) => ({
    channel: String(m.channel || ""), role: m.role === "user" ? "user" : "claude",
    text: String(m.text || "").slice(0, 1500), time: String(m.time || "").slice(0, 16),
  }));
}

/** Конфиг MCP для хода разговора: только сервер «chats» (быстрый старт, без остальных плагинов). */
function mcpConfig(c) {
  const file = join(D.SANDBOX, `call-mcp-${c.id}.json`);
  writeFileSync(file, JSON.stringify({ mcpServers: { chats: { command: process.execPath, args: [CHATS_MCP], env: { CALL_ID: c.id } } } }));
  return file;
}

function voicePrompt(c) {
  const who = c.from === "claude"
    ? `Это ТЫ позвонил пользователю. Причина звонка: «${c.reason}». Первым ты уже сказал: «${c.message}».`
    : c.from === "test" ? "Это тестовый звонок — пользователь проверяет, как работают звонки."
    : "Пользователь сам позвонил тебе, чтобы обсудить проект.";
  return `Сейчас ты разговариваешь с пользователем ГОЛОСОМ по телефону (приложение Claude Buddy): твои слова озвучивает синтезатор речи.
${who}
Правила звонка:
- Отвечай на ${LANG_NAME[c.lang]} языке, коротко: 1–3 простых разговорных предложения. Без markdown, списков, заголовков и эмодзи.${c.lang === "ru" ? " Тебя озвучивает русский синтезатор: английские названия пиши русскими буквами (StudyCrew → Стади Крю, GitHub → Гитхаб), числа и даты — словами." : ""}
- Никогда не произноси код, пути к файлам, ссылки и команды. Если они нужны — помести их в блок [[CHAT]]…[[/CHAT]] (он уйдёт текстом в чат), а вслух скажи, что отправил в чат.
- Во время звонка ничего не меняй и не запускай: только обсуждай и при необходимости читай файлы. Договорённости выполнятся после звонка.
- Удаление файлов, публикация, git push, оплата голосом НЕ подтверждаются. Если на такое нужно согласие — добавь отдельной строкой [[CONFIRM: что именно]], у пользователя появится кнопка. Подтверждено только то, что он нажал.
- У тебя есть доступ ко всем чатам Claude пользователя на этом ПК и телефоне: инструменты chats — list_sessions, read_session и search_chats (все сессии Claude Code по всем проектам) и phone_chats (чаты в приложении на телефоне: мини-Claude и проекты). Если он спрашивает про другой разговор, проект или «что мы там решили» — найди и перескажи коротко. Обычные чаты claude.ai и приложения Claude тебе недоступны — так и скажи, если спросят.
- Если пользователь прощается — коротко попрощайся.`;
}

/** Один ход разговора: текст пользователя → ответ Claude потоком предложений (NDJSON). */
async function say(req, res, b) {
  const c = calls.get(String(b.id));
  if (!c || c.status !== "active") { res.writeHead(404, { "Content-Type": "application/json" }); return res.end(JSON.stringify({ error: "звонок не найден" })); }
  const text = String(b.text || "").trim().slice(0, 4000);
  if (!text) { res.writeHead(400); return res.end(); }
  if (b.lang && LANG_NAME[b.lang]) c.lang = b.lang;
  if (b.gender) c.voice = { gender: b.gender, rate: b.rate, neural: b.neural !== false, id: b.voice };
  // «Секунду, смотрю» телефон говорит, если Claude думает дольше 3 с — пусть будет готово заранее
  const FILLER = { ru: "Секунду, смотрю.", en: "One second, let me look.", he: "רגע, אני בודק." };
  if (c.voice?.neural) synth(FILLER[c.lang] || FILLER.ru, c.lang, c.voice.gender, c.voice.rate, c.voice.id);
  c.transcript.push({ who: "user", text });

  res.writeHead(200, { "Content-Type": "application/x-ndjson; charset=utf-8", "Cache-Control": "no-cache" });
  const emit = (o) => {
    // фразу начинаем озвучивать сразу — к запросу телефона mp3 уже готов
    if (o.s && c.voice?.neural) synth(o.s, c.lang, c.voice.gender, c.voice.rate, c.voice.id);
    if (!res.writableEnded) res.write(JSON.stringify(o) + "\n");
  };

  const run = (resumeArgs, prompt) => new Promise((resolve) => {
    const args = ["-p", "--output-format", "stream-json", "--verbose", "--include-partial-messages",
      "--disallowedTools", "Edit", "Write", "NotebookEdit", "Bash",
      // из MCP — только «chats» (все чаты Claude): без остальных плагинов старт заметно быстрее
      "--strict-mcp-config", "--mcp-config", mcpConfig(c), "--allowedTools", "mcp__chats", ...(process.env.CALL_MODEL ? ["--model", process.env.CALL_MODEL] : []),
      "--append-system-prompt", voicePrompt(c), ...resumeArgs];
    const child = spawn(D.CLAUDE_BIN, args, { cwd: c.cwd || D.SANDBOX, shell: false, windowsHide: true });
    let buf = "", line = "", full = "", sawDelta = false, err = "", any = false;
    const timer = setTimeout(() => child.kill(), 180_000);
    res.on("close", () => { if (!res.writableFinished) try { child.kill(); } catch {} });

    // текст → предложения; блоки [[CHAT]]…[[/CHAT]] и ```код``` — в чат; [[CONFIRM: …]] — кнопка
    const pump = (final) => {
      for (;;) {
        const chatAt = buf.indexOf("[[CHAT]]"), fenceAt = buf.indexOf("```"), confAt = buf.indexOf("[[CONFIRM:");
        const special = [chatAt, fenceAt, confAt].filter((i) => i >= 0).sort((a, b2) => a - b2)[0];
        const head = special === undefined ? buf : buf.slice(0, special);
        const m = head.match(/^[\s\S]*?[.!?…](?=\s|$)(?=[\s\S])|^[\s\S]*?\n/);
        if (m && (m[0].length < head.length || final || special !== undefined)) {
          const s = m[0].trim(); buf = buf.slice(m[0].length);
          if (s) { emit({ s }); full += s + " "; any = true; }
          continue;
        }
        if (special !== undefined && special > 0) { const s = head.trim(); buf = buf.slice(special); if (s) { emit({ s }); full += s + " "; any = true; } continue; }
        if (special === 0) {
          if (buf.startsWith("[[CHAT]]")) {
            const end = buf.indexOf("[[/CHAT]]");
            if (end < 0) { if (final) { emit({ chat: buf.slice(8).trim() }); buf = ""; } break; }
            emit({ chat: buf.slice(8, end).trim() }); buf = buf.slice(end + 9); continue;
          }
          if (buf.startsWith("```")) {
            const end = buf.indexOf("```", 3);
            if (end < 0) { if (final) { emit({ chat: buf.trim() }); buf = ""; } break; }
            emit({ chat: buf.slice(0, end + 3).trim() }); buf = buf.slice(end + 3); continue;
          }
          const end = buf.indexOf("]]");
          if (end < 0) { if (final) buf = ""; break; }
          const what = buf.slice(10, end).trim(); buf = buf.slice(end + 2);
          if (what) emit({ confirm: what });
          continue;
        }
        if (final && buf.trim()) { const s = buf.trim(); emit({ s }); full += s; any = true; buf = ""; }
        break;
      }
    };

    child.stdout.on("data", (d) => {
      line += d;
      let nl;
      while ((nl = line.indexOf("\n")) >= 0) {
        const raw = line.slice(0, nl); line = line.slice(nl + 1);
        let j; try { j = JSON.parse(raw); } catch { continue; }
        if (j.type === "system" && j.subtype === "init" && j.session_id) c.forkSid = j.session_id;
        else if (j.type === "stream_event" && j.event?.type === "content_block_delta" && j.event.delta?.type === "text_delta") {
          sawDelta = true; buf += j.event.delta.text; pump(false);
        } else if (j.type === "stream_event" && j.event?.type === "message_stop") { buf += "\n"; pump(false); }
        else if (j.type === "assistant" && !sawDelta) {
          for (const p of j.message?.content || []) if (p.type === "text") buf += p.text + "\n";
          pump(false);
        } else if (j.type === "result" && j.session_id) c.forkSid = j.session_id;
      }
    });
    child.stderr.on("data", (d) => (err += d));
    child.on("error", (e) => { clearTimeout(timer); resolve({ ok: false, err: e.message }); });
    child.on("close", (code) => {
      clearTimeout(timer); pump(true);
      resolve({ ok: any, code, err: err.slice(0, 300), full: full.trim() });
    });
    child.stdin.end(prompt);
  });

  const first = !c.forkSid;
  const prompt = first && c.from === "claude" ? `[Голосовой звонок, пользователь ответил] Пользователь сказал: «${text}»` : text;
  let r;
  if (c.forkSid) r = await run(["--resume", c.forkSid], prompt);
  else if (c.sourceSid) r = await run(["--resume", c.sourceSid, "--fork-session"], prompt);
  // сессию не удалось продолжить — начинаем новую в папке проекта, с кратким контекстом звонка
  if (!r || (!r.ok && !res.destroyed && (c.sourceSid || c.forkSid) && !r.full)) {
    if (r) console.log(`[call] не удалось продолжить сессию (${r.code}): ${r.err}`);
    c.forkSid = null; c.sourceSid = null;
    const ctx = c.transcript.slice(0, -1).map((t) => `${t.who === "user" ? "Пользователь" : "Ты"}: ${t.text}`).join("\n");
    r = await run([], (ctx ? `Начало разговора:\n${ctx}\n\n` : "") + `Пользователь сказал: «${text}»`);
  }
  if (r.full) c.transcript.push({ who: "claude", text: r.full });
  if (!r.ok && !res.destroyed) emit({ s: c.lang === "en" ? "Sorry, I couldn't get an answer, please repeat." : "Не получилось ответить, повтори, пожалуйста." });
  emit({ done: true });
  res.end();
}

/** Итог звонка: что решили и что дальше — для чата и для Claude Code, который звонил. */
function summarize(c) {
  if (!c.transcript.some((t) => t.who === "user")) return Promise.resolve(c.from === "claude" ? "Пользователь ответил, но ничего не сказал." : "Звонок без разговора.");
  const conv = c.transcript.map((t) => `${t.who === "user" ? "Пользователь" : "Claude"}: ${t.text}`).join("\n").slice(-12000);
  const confirmed = c.confirmed.length ? c.confirmed.map((x) => "- " + x).join("\n") : "нет";
  const prompt = `Вот голосовой разговор с пользователем:\n${conv}\n\nПодтверждено кнопкой на экране:\n${confirmed}\n\n` +
    `Напиши короткий итог на ${LANG_NAME[c.lang]} языке, 2–5 пунктов: что решили и что делать дальше. ` +
    `Удаление, публикация, push и оплата считаются разрешёнными ТОЛЬКО если они есть в списке «подтверждено кнопкой» (если таких действий не обсуждали — не упоминай это). Если ничего не решили — одна строка. Только итог, без вступления.`;
  return new Promise((resolve) => {
    const child = spawn(D.CLAUDE_BIN, ["-p", "--model", "haiku", "--output-format", "json", "--tools", "", "--strict-mcp-config",
      "--setting-sources", "", "--no-session-persistence"], { cwd: D.SANDBOX, shell: false, windowsHide: true });
    let out = "";
    const timer = setTimeout(() => child.kill(), 90_000);
    child.stdout.on("data", (d) => (out += d));
    child.on("error", () => { clearTimeout(timer); resolve(null); });
    child.on("close", () => { clearTimeout(timer); try { resolve(String(JSON.parse(out).result || "").trim() || null); } catch { resolve(null); } });
    child.stdin.end(prompt);
  });
}

/** Ответ Claude Code, который звонил: чем закончился звонок. */
function resultFor(c) {
  const conv = c.transcript.map((t) => `${t.who === "user" ? "Пользователь" : "Ты"}: ${t.text}`).join("\n").slice(-6000);
  switch (c.status) {
    case "ringing": case "active": case "summarizing": return { done: false, status: c.status };
    case "ended": return { done: true, status: "ended", text:
      `Звонок состоялся. Итог:\n${c.summary || "(итог не получился)"}\n\n` +
      (c.confirmed.length ? `Подтверждено пользователем кнопкой: ${c.confirmed.join("; ")}\n\n` : "Опасные действия (удаление, публикация, push, оплата) кнопкой НЕ подтверждены.\n\n") +
      `Разговор:\n${conv}\n\nПродолжай работу по этим решениям.` };
    case "missed": return { done: true, status: "missed", text: "Пользователь не ответил на звонок. Твоё сообщение показано ему текстом в чате. Продолжай то, что можешь сделать сам, а решение жди в терминале; перезвони, только если появится что-то новое и важное." };
    case "declined": return { done: true, status: "declined", text: "Пользователь отклонил звонок. Сообщение показано ему текстом в чате. Не перезванивай сразу." };
    default: return { done: true, status: c.status, text: `Звонок не состоялся (${c.refuse || c.status}): у пользователя ${c.refuse === "quiet" ? "тихое время" : "звонки выключены"}. Сообщение показано текстом в чате.` };
  }
}

/** Маршруты /call/*. Возвращает true, если запрос обработан. */
export async function handleCall(req, res, send) {
  const url = req.url;
  if (!url.startsWith("/call/")) return false;
  expireRinging();

  // телефон ждёт звонка (держим запрос до 25 с)
  if (req.method === "GET" && url === "/call/wait") {
    const ringing = [...calls.values()].find((c) => c.status === "ringing");
    if (ringing) { send(200, { call: publicCall(ringing) }); return true; }
    let done = false;
    const w = (c) => { if (done) return; done = true; clearTimeout(t); send(200, { call: publicCall(c) }); };
    const t = setTimeout(() => { if (done) return; done = true; phoneWaiters.delete(w); send(200, { call: null }); }, 25_000);
    res.on("close", () => { phoneWaiters.delete(w); clearTimeout(t); done = true; }); // телефон оборвал запрос
    phoneWaiters.add(w);
    return true;
  }
  if (req.method === "GET" && url.startsWith("/call/phone-chats/")) {
    const c = calls.get(url.slice(18));
    if (!["127.0.0.1", "::1", "::ffff:127.0.0.1"].includes(req.socket.remoteAddress)) { send(403, { error: "только локально" }); return true; }
    send(c ? 200 : 404, { chats: c?.phoneChats || [] });
    return true;
  }
  if (req.method === "GET" && url.startsWith("/call/result/")) {
    const c = calls.get(url.slice(13));
    send(c ? 200 : 404, c ? resultFor(c) : { done: true, status: "lost", text: "Звонок потерялся (ПК перезапускался)." });
    return true;
  }
  if (req.method !== "POST") return false;
  const b = await D.readJson(req).catch(() => ({}));
  const c = b.id ? calls.get(String(b.id)) : null;

  if (url === "/call/start") { send(200, startCall(b)); return true; }
  // фраза → mp3 нейроголосом (для разговора и кнопки «Прослушать» в настройках)
  if (url === "/call/tts") {
    const audio = String(b.text || "").trim() ? await synth(String(b.text), b.lang, b.gender, b.rate, b.voice) : null;
    if (!audio) { send(503, { error: "нейроголос недоступен" }); return true; }
    const wav = audio.subarray(0, 4).toString("latin1") === "RIFF";
    res.writeHead(200, { "Content-Type": wav ? "audio/wav" : "audio/mpeg", "Content-Length": audio.length });
    res.end(audio);
    return true;
  }
  if (url === "/call/say") { await say(req, res, b); return true; }
  if (!c) { send(404, { error: "звонок не найден" }); return true; }

  if (url === "/call/answer") {
    if (c.status === "ringing") c.status = "active";
    if (Array.isArray(b.chats)) c.phoneChats = cleanChats(b.chats);
    send(200, { ok: c.status === "active", call: publicCall(c) });
  } else if (url === "/call/decline") {
    if (c.status === "ringing") {
      const why = String(b.reason || "declined");
      c.status = why === "missed" ? "missed" : why === "declined" ? "declined" : "refused";
      c.refuse = why;
      console.log(`[call] ${c.id}: ${why}`);
    }
    send(200, { ok: true });
  } else if (url === "/call/confirm") {
    const what = String(b.text || "").slice(0, 300);
    if (what && !c.confirmed.includes(what)) c.confirmed.push(what);
    console.log(`[call] подтверждено кнопкой: ${what}`);
    send(200, { ok: true });
  } else if (url === "/call/end") {
    if (c.status === "active") {
      c.status = "summarizing";
      c.summary = (await summarize(c)) || "Итог не получился — разговор сохранён в журнале звонка.";
      c.status = "ended";
      console.log(`[call] ${c.id} окончен, ${c.transcript.length} реплик`);
      // звонил пользователь из проекта — чат этого проекта продолжит разговор из звонка
      if (c.from === "user" && c.cwd && c.forkSid) D.onUserCallEnded?.(c.cwd, c.forkSid);
    }
    send(200, { summary: c.summary || "", project: c.project, from: c.from });
  } else send(404, { error: "not found" });
  return true;
}

// Автоматический звонок на телефон из любой сессии Claude Code (hook в ~/.claude/settings.json).
//   node call-hook.mjs stop          — Claude закончил ход. Если тебя давно нет за ПК — звонит и рассказывает,
//                                      а решения из разговора возвращает в сессию, и Claude продолжает работу.
//   node call-hook.mjs prompt        — ты написал в сессию (UserPromptSubmit): запоминаем время.
//   node call-hook.mjs notification  — Claude ждёт разрешения, а тебя нет за ПК — запускает AnyDesk
//                                      (из «Загрузок») и звонит: подтвердить можно с телефона через AnyDesk.
// Звонок после хода — только после долгой работы (CALL_WORK_MIN, по умолчанию 10 минут с твоего сообщения).
// «Нет за ПК» = мышь и клавиатура не трогались CALL_IDLE_MIN минут (по умолчанию 5) и ты не писал в сессию
// столько же (так не будет звонков, когда ты пишешь Claude с телефона через Remote Control).
// Тихое время и выключенные звонки проверяет телефон. Своих `claude -p` «мозга» hook не касается.
import { execFileSync, spawn } from "node:child_process";
import { readFileSync, statSync, openSync, readSync, closeSync, existsSync, writeFileSync, mkdirSync } from "node:fs";
import { basename, join } from "node:path";
import { homedir, tmpdir } from "node:os";

const BRAIN = process.env.BRAIN_URL || "http://127.0.0.1:8787";
const IDLE_MIN = Number(process.env.CALL_IDLE_MIN || 5);
// звонок после хода — только если Claude долго работал сам: с твоего сообщения прошло столько минут
const WORK_MIN = Number(process.env.CALL_WORK_MIN || 10);
const mode = process.argv[2] || "stop";

const quit = (out) => { if (out) process.stdout.write(JSON.stringify(out)); process.exit(0); };

let input = {};
try { input = JSON.parse(readFileSync(0, "utf8") || "{}"); } catch {}
if (process.env.CLAUDE_BUDDY_NO_CALL) quit();

// когда пользователь последний раз писал в сессию (надёжнее журнала: строка со скриншотом бывает на мегабайты)
const PROMPTS = join(tmpdir(), "claude-buddy-prompts");
const promptFile = join(PROMPTS, String(input.session_id || "none").replace(/[^\w-]/g, "") + ".txt");
if (mode === "prompt") {
  try { mkdirSync(PROMPTS, { recursive: true }); writeFileSync(promptFile, String(Date.now())); } catch {}
  quit();
}
let promptAt = 0;
try { promptAt = Number(readFileSync(promptFile, "utf8")) || 0; } catch {}
if (input.stop_hook_active) quit(); // уже продолжаем после звонка — не звоним по кругу

/** Сколько секунд не трогали мышь и клавиатуру (Windows GetLastInputInfo). */
function idleSeconds() {
  try {
    const ps = `Add-Type @'
using System; using System.Runtime.InteropServices;
public static class Idle { [StructLayout(LayoutKind.Sequential)] struct L { public uint s; public uint t; }
[DllImport("user32.dll")] static extern bool GetLastInputInfo(ref L l);
public static uint Sec() { L l = new L(); l.s = 8; GetLastInputInfo(ref l); return ((uint)Environment.TickCount - l.t) / 1000; } }
'@; [Idle]::Sec()`;
    return Number(execFileSync("powershell.exe", ["-NoProfile", "-NonInteractive", "-Command", ps], { encoding: "utf8", windowsHide: true, timeout: 15000 }).trim());
  } catch { return 0; }
}

/** Хвост журнала сессии: когда пользователь писал последний раз и последний текст Claude. */
function fromTranscript(file) {
  let lastUserAt = 0, lastClaude = "", called = false;
  try {
    const size = statSync(file).size, len = Math.min(size, 8_000_000);
    const fd = openSync(file, "r"), buf = Buffer.alloc(len);
    readSync(fd, buf, 0, len, size - len); closeSync(fd);
    for (const line of buf.toString("utf8").split("\n")) {
      let j; try { j = JSON.parse(line); } catch { continue; }
      if (j.isSidechain || j.isMeta) continue;
      const c = j.message?.content;
      if (j.type === "user") {
        const text = typeof c === "string" ? c : Array.isArray(c) ? c.filter((p) => p.type === "text").map((p) => p.text).join(" ") : "";
        if (text.trim() && !text.startsWith("<")) { lastUserAt = Date.parse(j.timestamp) || lastUserAt; called = false; }
      } else if (j.type === "assistant" && Array.isArray(c)) {
        const t = c.filter((p) => p.type === "text").map((p) => p.text).join("\n").trim();
        if (t) lastClaude = t;
        if (c.some((p) => p.type === "tool_use" && /call_user$/.test(p.name || ""))) called = true;
      }
    }
  } catch {}
  return { lastUserAt, lastClaude, called };
}

/** Запустить AnyDesk (портативный, из «Загрузок»), если он ещё не запущен. true — AnyDesk работает. */
function startAnyDesk() {
  const exe = process.env.ANYDESK_EXE || join(homedir(), "Downloads", "AnyDesk.exe");
  try {
    const list = execFileSync("tasklist", ["/FI", "IMAGENAME eq AnyDesk.exe", "/NH"], { encoding: "utf8", windowsHide: true });
    if (/AnyDesk\.exe/i.test(list)) return true;
  } catch {}
  if (!existsSync(exe)) return false;
  try {
    spawn(exe, [], { detached: true, stdio: "ignore" }).unref();
    return true;
  } catch { return false; }
}

const idle = idleSeconds();
if (idle < IDLE_MIN * 60) quit();
const { lastUserAt, lastClaude, called } = fromTranscript(input.transcript_path || "");
const lastAt = Math.max(lastUserAt, promptAt);
if (lastAt && Date.now() - lastAt < IDLE_MIN * 60_000) quit();
if (mode === "stop" && (!lastAt || Date.now() - lastAt < WORK_MIN * 60_000)) quit(); // короткий ответ — не звоним
if (called && mode === "stop") quit(); // Claude уже сам звонил в этом ходе

const project = basename(input.cwd || process.cwd());
const plain = (t) => t.replace(/```[\s\S]*?```/g, " (код — в терминале) ").replace(/[#*_`>|]/g, "").replace(/\s+/g, " ").trim();

let reason, message;
if (mode === "notification") {
  const note = String(input.message || "");
  if (!/permission|разрешени|approv/i.test(note) && input.notification_type !== "permission_prompt") quit();
  const anydesk = startAnyDesk();
  reason = `Claude ждёт разрешения (${project})`;
  message = `В проекте ${project} мне нужно твоё разрешение: ${note}. ` + (anydesk
    ? "Я запустил AnyDesk на компьютере — если ты не рядом, подключись с телефона и подтверди там."
    : "Подтвердить можно только за компьютером: AnyDesk в «Загрузках» не нашёлся.");
} else {
  reason = `Claude закончил ход (${project})`;
  message = plain(lastClaude).slice(0, 600) || `В проекте ${project} я закончил и жду тебя.`;
}

let start;
try {
  start = await (await fetch(`${BRAIN}/call/start`, {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ from: "claude", cwd: input.cwd, sessionId: input.session_id, reason, message }),
    signal: AbortSignal.timeout(5000),
  })).json();
} catch { quit(); } // мини-Claude не запущен — молча
if (!start?.id) quit();
if (mode === "notification") quit(); // разрешение всё равно даётся за компьютером — результат ждать незачем

// ждём, чем кончится звонок (до 40 минут), и возвращаем решения в сессию
const until = Date.now() + 40 * 60_000;
while (Date.now() < until) {
  await new Promise((r) => setTimeout(r, 2000));
  let r; try { r = await (await fetch(`${BRAIN}/call/result/${start.id}`, { signal: AbortSignal.timeout(5000) })).json(); } catch { continue; }
  if (!r?.done) continue;
  if (r.status === "ended") quit({ decision: "block", reason: "Пользователь поговорил с тобой по телефону. " + r.text });
  quit(); // не ответил / отклонил / тихое время — сообщение уже в чате телефона
}
quit();

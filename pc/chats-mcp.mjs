// MCP-сервер «chats» для разговора по телефону: доступ ко всем чатам Claude, что есть на этом ПК и телефоне.
//  • сессии Claude Code (терминал, VS Code, вкладка Code в приложении) — журналы ~/.claude/projects/*/*.jsonl;
//  • чаты приложения Claude Buddy на телефоне (мини-Claude и чаты проектов) — телефон передаёт их при звонке.
// Только чтение. Запускается из calls.mjs для каждого хода разговора (CALL_ID — текущий звонок).
import { createInterface } from "node:readline";
import { readdirSync, statSync, openSync, readSync, closeSync, readFileSync } from "node:fs";
import { join, basename } from "node:path";
import { homedir } from "node:os";

const PROJECTS = join(homedir(), ".claude", "projects");
const BRAIN = process.env.BRAIN_URL || "http://127.0.0.1:8787";
const CALL_ID = process.env.CALL_ID || "";
const SKIP_DIRS = /claude-phone-brain/i; // служебные запросы «мозга» телефона
/** Местное время «2026-12-18 12:33». */
const local = (d) => { const x = new Date(d); return isNaN(x) ? "" : new Date(x - x.getTimezoneOffset() * 60000).toISOString().slice(0, 16).replace("T", " "); };

function readChunk(file, fromEnd, size = 96 * 1024) {
  try {
    const len = statSync(file).size;
    const start = fromEnd ? Math.max(0, len - size) : 0;
    const fd = openSync(file, "r");
    const buf = Buffer.alloc(Math.min(size, len));
    const n = readSync(fd, buf, 0, buf.length, start);
    closeSync(fd);
    return buf.toString("utf8", 0, n);
  } catch { return ""; }
}

/** Текст реплики без служебных вставок; null — не реплика человека/Claude. */
function lineText(j) {
  if (j.isSidechain || j.isMeta) return null;
  if (j.type !== "user" && j.type !== "assistant") return null;
  const c = j.message?.content;
  let t = typeof c === "string" ? c : Array.isArray(c) ? c.filter((p) => p.type === "text").map((p) => p.text).join("\n") : "";
  t = t.replace(/<system-reminder>[\s\S]*?<\/system-reminder>/g, "").replace(/<(command|local-command)[\s\S]*?<\/\1[^>]*>/g, "").trim();
  if (!t || t.startsWith("[Request interrupted") || t.startsWith("<")) return null;
  return { who: j.type === "user" ? "user" : "claude", text: t, time: j.timestamp || "" };
}

function sessions() {
  const out = [];
  let dirs = [];
  try { dirs = readdirSync(PROJECTS, { withFileTypes: true }).filter((d) => d.isDirectory() && !SKIP_DIRS.test(d.name)); } catch { return out; }
  for (const d of dirs) {
    let files = [];
    try { files = readdirSync(join(PROJECTS, d.name)).filter((f) => f.endsWith(".jsonl")); } catch { continue; }
    for (const f of files) {
      const file = join(PROJECTS, d.name, f);
      let st; try { st = statSync(file); } catch { continue; }
      out.push({ id: basename(f, ".jsonl"), file, ms: st.mtimeMs, size: st.size, dir: d.name });
    }
  }
  return out.sort((a, b) => b.ms - a.ms);
}

function meta(s) {
  const head = readChunk(s.file, false);
  const tail = readChunk(s.file, true);
  const cwd = head.match(/"cwd":"((?:[^"\\]|\\.)*)"/) || tail.match(/"cwd":"((?:[^"\\]|\\.)*)"/);
  const project = cwd ? basename(JSON.parse(`"${cwd[1]}"`)) : s.dir;
  let title = null;
  for (const m of tail.matchAll(/"(?:aiTitle|customTitle|summary)":"((?:[^"\\]|\\.)*)"/g)) title = JSON.parse(`"${m[1]}"`);
  let first = null;
  if (!title) for (const l of head.split("\n")) { try { const t = lineText(JSON.parse(l)); if (t?.who === "user") { first = t.text.slice(0, 120); break; } } catch {} }
  return { session_id: s.id, project, title: title || first || "(без названия)", last_active: local(s.ms) };
}

function listSessions(a) {
  const q = (a.project || "").toLowerCase();
  const limit = Math.min(Number(a.limit) || 20, 60);
  const res = [];
  for (const s of sessions()) {
    const m = meta(s);
    if (q && !m.project.toLowerCase().includes(q)) continue;
    res.push(m);
    if (res.length >= limit) break;
  }
  return res.length ? res.map((m) => `${m.session_id} | ${m.project} | ${m.last_active} | ${m.title}`).join("\n") : "Сессий не найдено.";
}

function readTurns(file) {
  let raw = ""; try { raw = readFileSync(file, "utf8"); } catch { return []; }
  const turns = [];
  for (const l of raw.split("\n")) { if (!l) continue; try { const t = lineText(JSON.parse(l)); if (t) turns.push(t); } catch {} }
  return turns;
}

function readSession(a) {
  const s = sessions().find((x) => x.id === a.session_id || x.id.startsWith(String(a.session_id || "")));
  if (!s || !a.session_id) return "Нет такой сессии. Возьми session_id из list_sessions или search_chats.";
  const turns = readTurns(s.file);
  const last = Math.min(Number(a.last) || 30, 120);
  const m = meta(s);
  let out = turns.slice(-last).map((t) => `${t.who === "user" ? "Пользователь" : "Claude"}: ${t.text.slice(0, 1500)}`).join("\n\n");
  if (out.length > 24000) out = "…" + out.slice(-24000);
  return `Сессия «${m.title}» (${m.project}, ${m.last_active}), всего реплик: ${turns.length}, показаны последние ${Math.min(last, turns.length)}:\n\n${out}`;
}

function searchChats(a) {
  const q = String(a.query || "").toLowerCase().trim();
  if (!q) return "Нужен query.";
  const limit = Math.min(Number(a.limit) || 10, 30);
  const since = Date.now() - (Number(a.days) || 60) * 86400_000;
  const hits = [];
  for (const s of sessions()) {
    if (s.ms < since || hits.length >= limit) break;
    for (const t of readTurns(s.file)) {
      const i = t.text.toLowerCase().indexOf(q);
      if (i < 0) continue;
      const m = meta(s);
      hits.push(`${s.id} | ${m.project} | ${local(t.time)} | ${t.who === "user" ? "пользователь" : "Claude"}: …${t.text.slice(Math.max(0, i - 120), i + 200).replace(/\s+/g, " ")}…`);
      if (hits.length >= limit) break;
    }
  }
  return hits.length ? hits.join("\n") : `Ничего не нашёл по «${a.query}» в сессиях Claude Code за ${Number(a.days) || 60} дней.`;
}

async function phoneChats(a) {
  if (!CALL_ID) return "Нет данных о звонке.";
  try {
    const r = await fetch(`${BRAIN}/call/phone-chats/${CALL_ID}`);
    const j = await r.json();
    const list = (j.chats || []).filter((m) => !a.channel || (m.channel || "мини-Claude").toLowerCase().includes(String(a.channel).toLowerCase()));
    if (!list.length) return "Телефон не передал чатов (или они пустые).";
    return list.map((m) => `[${m.channel || "мини-Claude"}] ${m.time || ""} ${m.role === "user" ? "Пользователь" : "Claude"}: ${m.text}`).join("\n").slice(-24000);
  } catch (e) { return "Не получилось: " + e.message; }
}

const TOOLS = [
  { name: "list_sessions", description: "Список сессий Claude Code на ПК пользователя (все проекты: терминал, VS Code, приложение), свежие первыми: id | проект | когда | название.",
    inputSchema: { type: "object", properties: { project: { type: "string", description: "Часть имени проекта (необязательно)" }, limit: { type: "number" } } } },
  { name: "read_session", description: "Прочитать разговор из сессии Claude Code: последние реплики пользователя и Claude (без вызовов инструментов).",
    inputSchema: { type: "object", properties: { session_id: { type: "string" }, last: { type: "number", description: "Сколько последних реплик (по умолчанию 30)" } }, required: ["session_id"] } },
  { name: "search_chats", description: "Найти текст во всех сессиях Claude Code на ПК (по умолчанию за 60 дней). Возвращает сессию, проект, время и кусок реплики.",
    inputSchema: { type: "object", properties: { query: { type: "string" }, days: { type: "number" }, limit: { type: "number" } }, required: ["query"] } },
  { name: "phone_chats", description: "Чаты в приложении Claude Buddy на телефоне пользователя: мини-Claude и чаты с проектами (последние сообщения).",
    inputSchema: { type: "object", properties: { channel: { type: "string", description: "Имя проекта или «мини-Claude» (необязательно)" } } } },
];
const RUN = { list_sessions: listSessions, read_session: readSession, search_chats: searchChats, phone_chats: phoneChats };

const send = (o) => process.stdout.write(JSON.stringify(o) + "\n");
createInterface({ input: process.stdin }).on("line", async (line) => {
  let m; try { m = JSON.parse(line); } catch { return; }
  if (m.id === undefined) return;
  try {
    if (m.method === "initialize") send({ jsonrpc: "2.0", id: m.id, result: {
      protocolVersion: m.params?.protocolVersion || "2025-06-18", capabilities: { tools: {} }, serverInfo: { name: "chats", version: "1.0.0" } } });
    else if (m.method === "tools/list") send({ jsonrpc: "2.0", id: m.id, result: { tools: TOOLS } });
    else if (m.method === "tools/call") {
      const fn = RUN[m.params?.name];
      if (!fn) throw new Error("нет такого инструмента");
      const text = await fn(m.params.arguments || {});
      send({ jsonrpc: "2.0", id: m.id, result: { content: [{ type: "text", text: String(text) }] } });
    } else if (m.method === "ping") send({ jsonrpc: "2.0", id: m.id, result: {} });
    else send({ jsonrpc: "2.0", id: m.id, error: { code: -32601, message: "method not found" } });
  } catch (e) { send({ jsonrpc: "2.0", id: m.id, error: { code: -32603, message: e.message } }); }
});

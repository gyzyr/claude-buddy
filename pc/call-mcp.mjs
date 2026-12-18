// MCP-сервер для Claude Code: инструмент call_user — позвонить пользователю на телефон (Claude Buddy).
// Звонок идёт через локальный «мозг» (pc/brain-server.mjs, порт 8787); инструмент ждёт, пока разговор
// закончится, и возвращает итог и решения — чтобы сессия продолжила работу с ними.
// Подключить: claude mcp add claude-buddy-call --scope user -- node "<путь>/pc/call-mcp.mjs"
import { createInterface } from "node:readline";

const BRAIN = process.env.BRAIN_URL || "http://127.0.0.1:8787";
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const TOOLS = [{
  name: "call_user",
  description:
    "Позвонить пользователю на телефон (приложение Claude Buddy) и обсудить голосом. Он ответит голосом; инструмент ждёт конца " +
    "звонка и возвращает итог: что решили и что делать дальше. Звони ТОЛЬКО когда: большая задача закончена и нужно рассказать результат; " +
    "ты застрял и без человека дальше нельзя; нужно его решение, без которого работа стоит. НЕ звони по мелочам, ради статуса, " +
    "уточнений, которые можно решить самому, и если только что звонил. Если звонок не принят — сообщение придёт ему текстом в чат.",
  inputSchema: {
    type: "object",
    properties: {
      reason: { type: "string", description: "Причина звонка, 3–8 слов — её видно на экране входящего звонка. Например: «Нужно твоё решение по базе данных»." },
      message: { type: "string", description: "Что сказать первым, когда он ответит: 1–3 коротких разговорных предложения, без кода и ссылок." },
      language: { type: "string", enum: ["ru", "en", "he"], description: "Язык разговора. По умолчанию ru." },
    },
    required: ["reason", "message"],
  },
}];

async function brain(path, body) {
  const r = await fetch(BRAIN + path, body ? { method: "POST", headers: { "Content-Type": "application/json" }, body: JSON.stringify(body) } : {});
  return r.json();
}

async function callUser(a) {
  let start;
  try {
    start = await brain("/call/start", { from: "claude", reason: a.reason, message: a.message, lang: a.language || "ru", cwd: process.cwd() });
  } catch {
    return "Не получилось позвонить: на ПК не запущен мост Claude Buddy (pc/start-brain.cmd или питомец). Сообщи пользователю текстом.";
  }
  if (!start.id) return start.text || "Звонок не состоялся.";
  const until = Date.now() + 45 * 60_000; // разговор может быть долгим
  while (Date.now() < until) {
    await sleep(2000);
    try {
      const r = await brain("/call/result/" + start.id);
      if (r.done) return r.text;
    } catch { /* мост перезапускается — подождём */ }
  }
  return "Звонок слишком затянулся — не дождался итога. Спроси пользователя текстом.";
}

const send = (o) => process.stdout.write(JSON.stringify(o) + "\n");
const rl = createInterface({ input: process.stdin });
rl.on("line", async (line) => {
  let m; try { m = JSON.parse(line); } catch { return; }
  if (m.id === undefined) return; // уведомления
  try {
    if (m.method === "initialize") send({ jsonrpc: "2.0", id: m.id, result: {
      protocolVersion: m.params?.protocolVersion || "2025-06-18", capabilities: { tools: {} }, serverInfo: { name: "claude-buddy-call", version: "1.0.0" } } });
    else if (m.method === "tools/list") send({ jsonrpc: "2.0", id: m.id, result: { tools: TOOLS } });
    else if (m.method === "tools/call") {
      if (m.params?.name !== "call_user") throw new Error("нет такого инструмента");
      const text = await callUser(m.params.arguments || {});
      send({ jsonrpc: "2.0", id: m.id, result: { content: [{ type: "text", text }] } });
    }
    else if (m.method === "ping") send({ jsonrpc: "2.0", id: m.id, result: {} });
    else send({ jsonrpc: "2.0", id: m.id, error: { code: -32601, message: "method not found" } });
  } catch (e) { send({ jsonrpc: "2.0", id: m.id, error: { code: -32603, message: e.message } }); }
});

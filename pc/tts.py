# Озвучка для звонков: нейроголоса Microsoft (пакет edge-tts) — звучат почти как живой человек.
# Работает постоянно рядом с «мозгом»: читает JSON-строки {"id","text","voice","rate"} из stdin,
# отвечает {"id","ok","b64"} (mp3 в base64) или {"id","ok":false,"error"}. Запросы идут параллельно.
import asyncio
import base64
import json
import sys
import threading

import edge_tts

sys.stdin.reconfigure(encoding="utf-8")
sys.stdout.reconfigure(encoding="utf-8")
out_lock = threading.Lock()


def reply(obj):
    with out_lock:
        print(json.dumps(obj), flush=True)


async def synth(req):
    out = {"id": req.get("id")}
    for attempt in range(2):  # сервис иногда рвёт соединение — одна повторная попытка
        try:
            buf = bytearray()
            com = edge_tts.Communicate(req["text"], req.get("voice") or "ru-RU-SvetlanaNeural", rate=req.get("rate") or "+0%")
            async for chunk in com.stream():
                if chunk["type"] == "audio":
                    buf += chunk["data"]
            if not buf:
                raise RuntimeError("пустой ответ")
            out.update(ok=True, b64=base64.b64encode(bytes(buf)).decode())
            break
        except Exception as e:  # сеть, неверный голос — телефон озвучит своим голосом
            out.update(ok=False, error=str(e)[:200])
    reply(out)


def main():
    loop = asyncio.new_event_loop()
    threading.Thread(target=loop.run_forever, daemon=True).start()
    for line in sys.stdin:
        try:
            req = json.loads(line)
        except ValueError:
            continue
        asyncio.run_coroutine_threadsafe(synth(req), loop)
    # stdin закрыт — дождаться незаконченных
    pending = asyncio.run_coroutine_threadsafe(asyncio.sleep(0), loop)
    pending.result()
    while len(asyncio.all_tasks(loop)) > 0:
        threading.Event().wait(0.2)


main()

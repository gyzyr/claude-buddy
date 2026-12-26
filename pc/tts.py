# Озвучка для звонков. Маленький локальный HTTP-сервер (только 127.0.0.1):
#   POST /tts {"text","voice","rate"} → аудио (audio/wav для Silero, audio/mpeg для Microsoft).
#   voice: "silero:<голос>" — локальный русский голос Silero (без интернета, ~0,5 с на фразу);
#          иначе — имя нейроголоса Microsoft (edge-tts, нужен интернет), например "he-IL-AvriNeural".
#   rate: "+0%", "-20%", "+30%"…
# Первая строка в stdout — "PORT <номер>", её читает calls.mjs. Живёт, пока открыт stdin.
import asyncio
import io
import os
import re
import sys
import threading
import wave

import edge_tts
from aiohttp import web

sys.stdout.reconfigure(encoding="utf-8")
HERE = os.path.dirname(os.path.abspath(__file__))
SILERO_RU = os.path.join(HERE, "models", "v4_ru.pt")
SILERO_VOICES = {"aidar", "eugene", "xenia", "baya", "kseniya"}
RATE_HZ = 24000

# ---------- Silero (локально) ----------
_silero = None
_silero_lock = threading.Lock()


def silero_model():
    global _silero
    if _silero is None:
        import torch
        torch.set_num_threads(max(1, min(4, (os.cpu_count() or 2) // 2)))
        # torch не открывает пути с русскими буквами — даём уже открытый файл
        with open(SILERO_RU, "rb") as f:
            m = torch.package.PackageImporter(f).load_pickle("tts_models", "model")
        m.to("cpu")
        _silero = m
    return _silero


LAT = {"a": "а", "b": "б", "c": "к", "d": "д", "e": "е", "f": "ф", "g": "г", "h": "х", "i": "и", "j": "дж",
       "k": "к", "l": "л", "m": "м", "n": "н", "o": "о", "p": "п", "q": "к", "r": "р", "s": "с", "t": "т",
       "u": "у", "v": "в", "w": "в", "x": "кс", "y": "й", "z": "з"}
LETTER = {"a": "эй", "b": "би", "c": "си", "d": "ди", "e": "и", "f": "эф", "g": "джи", "h": "эйч", "i": "ай",
          "j": "джей", "k": "кей", "l": "эл", "m": "эм", "n": "эн", "o": "оу", "p": "пи", "q": "кью", "r": "ар",
          "s": "эс", "t": "ти", "u": "ю", "v": "ви", "w": "дабл ю", "x": "экс", "y": "уай", "z": "зед"}
WORDS = {"claude": "клод", "code": "код", "studycrew": "стади крю", "study": "стади", "crew": "крю",
         "github": "гитхаб", "git": "гит", "push": "пуш", "pull": "пулл", "request": "реквест", "android": "андроид",
         "windows": "виндоус", "python": "пайтон", "app": "апп", "web": "веб", "site": "сайт", "ok": "окей",
         "youtube": "ютуб", "minecraft": "майнкрафт", "discord": "дискорд", "telegram": "телеграм", "pc": "пи си",
         "ai": "эй ай", "api": "эй пи ай", "id": "ай ди", "ui": "ю ай", "pr": "пи ар", "mcp": "эм си пи",
         "smp": "эс эм пи", "lifesteal": "лайфстил", "yt": "ютуб", "clips": "клипс", "mini": "мини"}


def latin_word(w: str) -> str:
    lw = w.lower()
    if lw in WORDS:
        return WORDS[lw]
    if w.isupper() and len(w) <= 4:  # аббревиатура: по буквам
        return " ".join(LETTER.get(ch, "") for ch in lw)
    parts = re.findall(r"[A-Z]?[a-z]+|[A-Z]+(?![a-z])", w)  # CamelCase → части
    if len(parts) > 1:
        return " ".join(latin_word(p) for p in parts)
    out = lw.replace("sh", "ш").replace("ch", "ч").replace("th", "т").replace("ee", "и").replace("oo", "у")
    return "".join(LAT.get(ch, ch) for ch in out)


def speakable_ru(text: str) -> str:
    """Silero не читает цифры и латиницу: числа — словами, английские слова — русскими буквами."""
    from num2words import num2words
    n = lambda s: num2words(int(s), lang="ru")
    t = re.sub(r"https?://\S+", "ссылка", text)
    t = re.sub(r"(\d+)\s*%", lambda m: n(m.group(1)) + " процентов", t)
    t = re.sub(r"(\d+)[.,](\d+)", lambda m: f"{n(m.group(1))} и {n(m.group(2))}", t)
    t = re.sub(r"\d+", lambda m: n(m.group(0)) if len(m.group(0)) < 13 else m.group(0), t)
    t = re.sub(r"[A-Za-z][A-Za-z']*", lambda m: latin_word(m.group(0)), t)
    t = re.sub(r"[«»\"“”„*_#`~<>\[\]{}|\\/]", " ", t)
    t = re.sub(r"\s+", " ", t).strip()
    return t if re.search(r"[а-яА-ЯёЁ]", t) else "Хорошо."


def silero_wav(text: str, voice: str, rate: str) -> bytes:
    import torch
    pct = int(rate.replace("%", "") or 0)
    speed = "x-slow" if pct <= -35 else "slow" if pct <= -12 else "x-fast" if pct >= 40 else "fast" if pct >= 12 else None
    clean = speakable_ru(text)
    with _silero_lock:
        m = silero_model()
        if speed:
            audio = m.apply_tts(ssml_text=f'<speak><prosody rate="{speed}">{clean.replace("&", " и ")}</prosody></speak>',
                                speaker=voice, sample_rate=RATE_HZ, put_accent=True, put_yo=True)
        else:
            audio = m.apply_tts(text=clean, speaker=voice, sample_rate=RATE_HZ, put_accent=True, put_yo=True)
    pcm = bytes((audio.clamp(-1, 1) * 32767).to(torch.int16).contiguous().untyped_storage())
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE_HZ)
        w.writeframes(pcm)
    return buf.getvalue()


# ---------- Microsoft (edge-tts, онлайн) — для иврита и английского ----------
async def edge_once(text: str, voice: str, rate: str) -> bytes:
    buf = bytearray()
    async for chunk in edge_tts.Communicate(text, voice, rate=rate).stream():
        if chunk["type"] == "audio":
            buf += chunk["data"]
    if not buf:
        raise RuntimeError("пустой ответ")
    return bytes(buf)


async def edge(text: str, voice: str, rate: str) -> bytes:
    """Обычно ~1 с, но сервис иногда задумывается на 5–8 с. Если ответа нет за 1,8 с — один запасной
    такой же запрос, берём тот, что пришёл первым. Больше параллельных запросов сервис сам тормозит."""
    last = None
    for attempt in range(3):
        main = asyncio.create_task(edge_once(text, voice, rate))
        done, _ = await asyncio.wait({main}, timeout=1.8)
        tasks = {main}
        if not done:
            tasks.add(asyncio.create_task(edge_once(text, voice, rate)))
        while tasks:
            done, tasks = await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            for t in done:
                if t.exception() is None:
                    for other in tasks:
                        other.cancel()
                    return t.result()
                last = t.exception()
        await asyncio.sleep(0.3)
    raise last or RuntimeError("нет ответа")


async def tts(request: web.Request) -> web.Response:
    try:
        req = await request.json()
        text, voice, rate = req["text"], req.get("voice") or "silero:eugene", req.get("rate") or "+0%"
        if voice.startswith("silero:") and voice[7:] in SILERO_VOICES and os.path.exists(SILERO_RU):
            audio = await asyncio.get_running_loop().run_in_executor(None, silero_wav, text, voice[7:], rate)
            return web.Response(body=audio, content_type="audio/wav")
        if voice.startswith("silero:"):
            voice = "ru-RU-DmitryNeural"
        audio = await asyncio.wait_for(edge(text, voice, rate), 20)
        return web.Response(body=audio, content_type="audio/mpeg")
    except Exception as e:
        print("tts error:", str(e)[:200], file=sys.stderr, flush=True)
        return web.json_response({"error": str(e)[:200]}, status=502)


async def main():
    app = web.Application()
    app.router.add_post("/tts", tts)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    site = web.TCPSite(runner, "127.0.0.1", 0)
    await site.start()
    port = site._server.sockets[0].getsockname()[1]
    print(f"PORT {port}", flush=True)
    loop = asyncio.get_running_loop()
    # модель Silero грузим заранее, чтобы первая фраза звонка не ждала
    if os.path.exists(SILERO_RU):
        loop.run_in_executor(None, silero_wav, "Привет.", "eugene", "+0%")
    # живём, пока жив «мозг»: он держит наш stdin открытым
    await loop.run_in_executor(None, sys.stdin.read)


asyncio.run(main())

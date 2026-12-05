#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Генератор голосового пакета OfflineAutoNav (запасний варіант, коли в системі немає української TTS).

Створює voice.zip з файлами <ключ>.mp3, які VoiceAnnouncer відтворює за ключем фрази:
  radar_far, radar_near, overspeed, reb, reb_clear, offroad, arrive, reroute,
  turn_left, turn_right, slight_left, slight_right, uturn, limit_<N> (20…130)

Рушій: edge-tts (голоси uk-UA-PolinaNeural / uk-UA-OstapNeural) — потрібен інтернет лише під час генерації.
Або власні записи: покладіть <ключ>.mp3/.ogg/.wav у теку і запустіть з --pack-dir.

Імпорт у додатку: Бази → Імпорт пакета → voice.zip.
Залежності: pip install edge-tts
"""
import argparse
import asyncio
import os
import zipfile

# Фрази без чисел — у записаному пакеті відстань не озвучується
PHRASES = {
    "radar_far": "Попереду камера контролю швидкості",
    "radar_near": "Увага! Камера поруч",
    "overspeed": "Перевищення швидкості",
    "reb": "Увага! Підміна GPS. Навігація за власними датчиками",
    "reb_clear": "Сигнал GPS відновлено",
    "offroad": "Ви з'їхали з дороги. Записую слід",
    "arrive": "Ви прибули до місця призначення",
    "reroute": "Маршрут перебудовано",
    "turn_left": "Поверніть ліворуч",
    "turn_right": "Поверніть праворуч",
    "slight_left": "Тримайтеся лівіше",
    "slight_right": "Тримайтеся правіше",
    "uturn": "Розверніться",
}
for v in (20, 30, 40, 50, 60, 70, 80, 90, 100, 110, 120, 130):
    PHRASES[f"limit_{v}"] = f"Обмеження {v}"


async def synth(out_dir, voice):
    import edge_tts

    os.makedirs(out_dir, exist_ok=True)
    for key, text in PHRASES.items():
        path = os.path.join(out_dir, f"{key}.mp3")
        await edge_tts.Communicate(text, voice, rate="+5%").save(path)
        print(f"{key}: {text}")


def pack(src_dir, zip_path):
    files = [f for f in sorted(os.listdir(src_dir)) if f.rsplit(".", 1)[-1].lower() in ("mp3", "ogg", "wav")]
    if not files:
        raise SystemExit(f"У {src_dir} немає аудіофайлів")
    with zipfile.ZipFile(zip_path, "w", zipfile.ZIP_STORED) as z:
        z.writestr("voice.json", '{"kind": "offlineautonav-voice", "version": 1}')
        for f in files:
            z.write(os.path.join(src_dir, f), f)
    print(f"Голосовий пакет: {zip_path} ({len(files)} фраз)")


def main():
    ap = argparse.ArgumentParser(description="Голосовий пакет OfflineAutoNav")
    ap.add_argument("--voice", default="uk-UA-PolinaNeural", help="uk-UA-PolinaNeural або uk-UA-OstapNeural")
    ap.add_argument("--work", default="tools/work/voice")
    ap.add_argument("--out", default="tools/out/voice.zip")
    ap.add_argument("--pack-dir", help="лише запакувати власні записи з цієї теки")
    a = ap.parse_args()
    os.makedirs(os.path.dirname(os.path.abspath(a.out)), exist_ok=True)
    if a.pack_dir:
        pack(a.pack_dir, a.out)
        return
    asyncio.run(synth(a.work, a.voice))
    pack(a.work, a.out)


if __name__ == "__main__":
    main()

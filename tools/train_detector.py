#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Навчання детектора радарів / камер / знаків для OfflineAutoNav (YOLOv8n → TFLite).

Дані:
  1) розмічений датасет у форматі YOLO (--data dataset.yaml) — наприклад, власна розмітка в CVAT/Label Studio;
  2) додатково — семпли самонавчання з експорту знань додатку (--knowledge knowledge.zip):
     кадри з learning_samples/ копіюються в <work>/to_label/<label>/ для ручної розмітки.

Результат: <out>/detector.tflite + <out>/labels.txt + models.zip (імпортується в додатку: Бази → Імпорт,
або публікується в реліз models-latest — тоді CI вбудує модель в APK).

Залежності: pip install ultralytics==8.3.* tensorflow==2.16.*
"""
import argparse
import os
import shutil
import sqlite3
import zipfile

CLASSES = ["speed_camera", "cctv", "speed_sign", "redlight_camera", "average_speed_sign"]


def extract_samples(knowledge_zip, work):
    dest = os.path.join(work, "to_label")
    tmp = os.path.join(work, "knowledge")
    shutil.rmtree(tmp, ignore_errors=True)
    with zipfile.ZipFile(knowledge_zip) as z:
        for info in z.infolist():
            target = os.path.realpath(os.path.join(tmp, info.filename))
            if not target.startswith(os.path.realpath(tmp) + os.sep):
                continue  # захист від zip-slip
            z.extract(info, tmp)
    db_path = os.path.join(tmp, "knowledge.db")
    if not os.path.exists(db_path):
        print("knowledge.db не знайдено — пропуск семплів")
        return 0
    db = sqlite3.connect(db_path)
    n = 0
    for file_name, label in db.execute("SELECT file, label FROM learning_samples"):
        src = os.path.join(tmp, "learning_samples", file_name)
        if os.path.exists(src):
            d = os.path.join(dest, label)
            os.makedirs(d, exist_ok=True)
            shutil.copy2(src, d)
            n += 1
    print(f"Скопійовано {n} семплів у {dest} — розмітьте їх і додайте до датасету")
    return n


def write_default_yaml(path, root):
    with open(path, "w", encoding="utf-8") as f:
        f.write(f"path: {root}\ntrain: images/train\nval: images/val\nnames:\n")
        for i, c in enumerate(CLASSES):
            f.write(f"  {i}: {c}\n")


def train(data_yaml, out, epochs, imgsz):
    from ultralytics import YOLO

    model = YOLO("yolov8n.pt")
    model.train(data=data_yaml, epochs=epochs, imgsz=imgsz, batch=16, patience=30, project=out, name="train", exist_ok=True)
    best = os.path.join(out, "train", "weights", "best.pt")
    tuned = YOLO(best)
    # float32 TFLite (без NMS — NMS виконує додаток, ObjectDetector.kt)
    exported = tuned.export(format="tflite", imgsz=imgsz, int8=False, nms=False)
    tfl = None
    if isinstance(exported, str) and exported.endswith(".tflite"):
        tfl = exported
    else:
        for root, _, files in os.walk(os.path.join(out, "train", "weights")):
            for fn in files:
                if fn.endswith("float32.tflite"):
                    tfl = os.path.join(root, fn)
    if not tfl:
        raise SystemExit("Експорт TFLite не вдався")
    shutil.copy2(tfl, os.path.join(out, "detector.tflite"))
    names = tuned.names
    with open(os.path.join(out, "labels.txt"), "w", encoding="utf-8") as f:
        for i in range(len(names)):
            f.write(names[i] + "\n")
    with zipfile.ZipFile(os.path.join(out, "models.zip"), "w", zipfile.ZIP_DEFLATED) as z:
        z.write(os.path.join(out, "detector.tflite"), "detector.tflite")
        z.write(os.path.join(out, "labels.txt"), "labels.txt")
    print(f"Готово: {out}/detector.tflite, labels.txt, models.zip")


def main():
    ap = argparse.ArgumentParser(description="Навчання детектора OfflineAutoNav")
    ap.add_argument("--data", help="dataset.yaml у форматі YOLO")
    ap.add_argument("--knowledge", help="ZIP експорту знань з додатку (семпли самонавчання)")
    ap.add_argument("--out", default="tools/out/models")
    ap.add_argument("--work", default="tools/work/detector")
    ap.add_argument("--epochs", type=int, default=120)
    ap.add_argument("--imgsz", type=int, default=416)
    ap.add_argument("--init-dataset", help="створити порожню структуру датасету в цій теці")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    os.makedirs(a.work, exist_ok=True)
    if a.init_dataset:
        for sub in ("images/train", "images/val", "labels/train", "labels/val"):
            os.makedirs(os.path.join(a.init_dataset, sub), exist_ok=True)
        write_default_yaml(os.path.join(a.init_dataset, "dataset.yaml"), os.path.abspath(a.init_dataset))
        print(f"Створено {a.init_dataset}/dataset.yaml з класами: {', '.join(CLASSES)}")
    if a.knowledge:
        extract_samples(a.knowledge, a.work)
    if a.data:
        train(a.data, a.out, a.epochs, a.imgsz)


if __name__ == "__main__":
    main()

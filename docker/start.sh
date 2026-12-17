#!/bin/sh
set -e
# 先启动本地 OCR 服务（RapidOCR，模型已随镜像打包，运行时完全离线），再启动 Spring Boot。
# Java 端通过 APP_HMI_OCR_SERVICE_URL（默认 http://127.0.0.1:8100）调用它；
# OCR 服务不可用时 Java 会自动降级到内置 Tesseract，接口始终可用。
/opt/ocr-venv/bin/python -m uvicorn app:app --app-dir /app/ocr-service --host 127.0.0.1 --port 8100 &
exec java -jar /app/app.jar

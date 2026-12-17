#!/bin/sh
set -e
# 先启动本地 OCR 服务（RapidOCR，模型已随镜像打包，运行时完全离线），再启动 Spring Boot。
# Java 端通过 APP_HMI_OCR_SERVICE_URL（默认 http://127.0.0.1:8100）调用它；
# OCR 服务不可用时 Java 会自动降级到内置 Tesseract，接口始终可用。
/opt/ocr-venv/bin/python -m uvicorn app:app --app-dir /app/ocr-service --host 127.0.0.1 --port 8100 &

# 等 OCR 服务把模型加载完再启动 Java：两个进程的启动内存峰值错开，
# 避免在 512MB 的免费实例上"同时初始化"直接把内存撑爆。
for i in $(seq 1 60); do
    if /opt/ocr-venv/bin/python -c "import urllib.request;urllib.request.urlopen('http://127.0.0.1:8100/health', timeout=2)" 2>/dev/null; then
        echo "OCR 服务已就绪（第 ${i} 次探测）"
        break
    fi
    sleep 1
done

exec java -jar /app/app.jar

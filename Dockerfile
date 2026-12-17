FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build
COPY server/pom.xml ./
COPY server/maven-settings.xml ./
RUN mvn -B -q -s maven-settings.xml -Dmaven.wagon.http.retryHandler.count=3 dependency:go-offline || true
COPY server/src ./src
RUN mvn -B -q -s maven-settings.xml -Dmaven.wagon.http.retryHandler.count=3 clean package -Dmaven.test.skip=true

# jammy(22.04) 自带 Python 3.10：RapidOCR 的依赖在 3.10 上 wheel 最齐全，
# 换成更新的基础镜像会装到 Python 3.13，部分依赖没有对应 wheel。
FROM eclipse-temurin:17-jre-jammy
# HMI 识别用的 Python OCR 服务（RapidOCR，开源 PP-OCR 模型）。
# 模型随 pip 包一起装进镜像，运行时不出网、无调用费用。
# opencv 运行需要 libgl1 / libglib2.0-0。
RUN apt-get update && apt-get install -y --no-install-recommends \
    python3 python3-venv python3-pip libgl1 libglib2.0-0 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY server/ocr-service/requirements.txt /app/ocr-requirements.txt
RUN python3 -m venv /opt/ocr-venv \
    && /opt/ocr-venv/bin/pip install --no-cache-dir --retries 5 --timeout 120 \
       -r /app/ocr-requirements.txt
COPY server/ocr-service/app.py /app/ocr-service/app.py
ENV APP_HMI_OCR_SERVICE_URL="http://127.0.0.1:8100"
# Render 免费层只有 512MB 内存，两个进程必须都压到很小：
# Java 堆 140MB + 元空间 96MB + 代码缓存/直接内存各 48MB（RSS 约 230MB），
# OCR 服务约 130~160MB，合计留出约 100MB 系统余量。
# TieredStopAtLevel=1 只做 C1 编译，省代码缓存和编译内存，启动也更快；
# OCR 计算在 Python 侧，Java 侧降编译等级对识别速度没有影响。
ENV JAVA_TOOL_OPTIONS="-Xmx140m -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=48m -XX:TieredStopAtLevel=1 -XX:+UseSerialGC"
# onnxruntime 默认按 CPU 核数开线程，容器里能看到宿主的几十个核，
# 线程一多每个线程都有内存 arena，很容易撑爆 512MB，这里统一限成 1。
ENV OMP_NUM_THREADS="1"
ENV OPENBLAS_NUM_THREADS="1"
ENV MKL_NUM_THREADS="1"
COPY --from=build /build/target/*.jar app.jar
# 降级用的 Tesseract 语言包：RapidOCR 不可用时 Java 会自动改用它，保证接口始终可用
COPY server/tessdata /app/tessdata
ENV APP_HMI_TESSDATA_DIR="/app/tessdata"
COPY docker/start.sh /app/start.sh
RUN chmod +x /app/start.sh
EXPOSE 8080
# 同一容器内跑两个进程：Python OCR 服务 + Java 应用（内存已按免费层 512MB 调过）。
ENTRYPOINT ["/app/start.sh"]

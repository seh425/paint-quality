"""HMI 屏幕文字识别服务。

引擎是 RapidOCR（PP-OCR 开源模型）：离线运行、无调用费用、无次数限制。
只负责"图片 -> 带坐标的文字框"，车号列/车型列的版面解析仍在 Java 服务端完成，
识别引擎因此可以随时替换，不影响业务逻辑。
"""
import time

import cv2
import numpy as np
from fastapi import FastAPI, File, Form, UploadFile
from rapidocr_onnxruntime import RapidOCR

app = FastAPI(title="HMI OCR")

# PP-OCR 默认按"短边不小于 736"检测，一张 3072x4096 的拍屏照片会全尺寸跑检测，
# 单张要 6~18 秒。这里限制检测长边、关闭方向分类、加大识别批量，把耗时压到秒级。
# 注意：rapidocr 只要传了 det_/rec_ 参数就必须同时给 model_path（空串表示沿用内置模型），
# 否则它内部的参数合并逻辑会 KeyError。
engine = RapidOCR(
    use_angle_cls=False,
    # 512MB 容器里批次越大内存峰值越高，4 已经够用（框数量本来就少）
    rec_batch_num=4,
    rec_model_path="",
    det_limit_side_len=1600,
    det_limit_type="max",
    det_model_path="",
)


def decode(data: bytes) -> np.ndarray:
    image = cv2.imdecode(np.frombuffer(data, dtype=np.uint8), cv2.IMREAD_COLOR)
    if image is None:
        raise ValueError("无法解析图片")
    return image


@app.get("/health")
def health():
    return {"status": "ok"}


def candidate_indices(dt_boxes):
    """在检测框里挑出"像车号/车型列"的框，其余不送识别。

    HMI 表格的车号列和车型列是几列等宽、等高的短框（宽高比 2~8）；
    日期时间列更宽、中文表头接近正方形、底部菜单是长条，都可以排除。
    同一列至少有 4 行才保留，孤立的中文表头/菜单自然被丢掉。
    拿不准时返回全部，宁可慢一点也不能漏识别。
    """
    items = []
    for index, box in enumerate(dt_boxes):
        xs = [point[0] for point in box]
        ys = [point[1] for point in box]
        w = max(xs) - min(xs)
        h = max(ys) - min(ys)
        if h < 8 or w <= 0:
            continue
        ratio = w / h
        if 2.2 <= ratio <= 8.5:
            items.append({"index": index, "cx": (min(xs) + max(xs)) / 2, "h": h})
    if len(items) < 4:
        return list(range(len(dt_boxes)))
    items.sort(key=lambda item: item["cx"])
    median_h = sorted(item["h"] for item in items)[len(items) // 2]
    tolerance = max(20, median_h * 2)
    columns = []
    current = []
    center = 0.0
    for item in items:
        if not current or abs(item["cx"] - center) > tolerance:
            current = []
            columns.append(current)
        current.append(item)
        center = sum(entry["cx"] for entry in current) / len(current)
    kept = [item["index"] for column in columns if len(column) >= 4 for item in column]
    if len(kept) < 4:
        return list(range(len(dt_boxes)))
    return sorted(kept)


def recognize(image):
    """检测 -> 只识别候选列 -> [(box, text, score)]。候选太少时退回整图识别。"""
    dt_boxes, _ = engine.text_detector(image)
    if dt_boxes is None or len(dt_boxes) == 0:
        return []
    dt_boxes = engine.sorted_boxes(dt_boxes)
    indices = candidate_indices(dt_boxes)
    candidates = [dt_boxes[i] for i in indices]
    crops = engine.get_crop_img_list(image, candidates)
    rec_res, _ = engine.text_recognizer(crops)
    words = []
    for box, item in zip(candidates, rec_res):
        text, score = item
        if score < 0.5 or not text.strip():
            continue
        words.append((box, text, score))
    if len(words) < 4:
        result, _ = engine(image)
        return list(result or [])
    return words


@app.post("/ocr")
async def ocr(file: UploadFile = File(...), max_side: int = Form(0)):
    """整图识别，返回所有文字框（坐标已换算回原图）。"""
    started = time.time()
    image = decode(await file.read())
    height, width = image.shape[:2]
    scale = 1.0
    if max_side > 0:
        scale = min(1.0, max_side / max(height, width))
        if scale < 1.0:
            image = cv2.resize(
                image,
                (max(1, round(width * scale)), max(1, round(height * scale))),
                interpolation=cv2.INTER_AREA,
            )
    result = recognize(image)
    words = []
    for box, text, score in result:
        xs = [point[0] for point in box]
        ys = [point[1] for point in box]
        words.append({
            "text": text,
            "score": round(float(score), 4),
            "left": round(float(min(xs)) / scale, 1),
            "top": round(float(min(ys)) / scale, 1),
            "right": round(float(max(xs)) / scale, 1),
            "bottom": round(float(max(ys)) / scale, 1),
        })
    return {
        "elapsedMs": int((time.time() - started) * 1000),
        "width": width,
        "height": height,
        "words": words,
    }


@app.post("/ocr/region")
async def region(
    file: UploadFile = File(...),
    left: int = Form(...),
    top: int = Form(...),
    right: int = Form(...),
    bottom: int = Form(...),
):
    """只识别指定矩形区域，用于整图定位后补认单个车号/车型格。"""
    started = time.time()
    image = decode(await file.read())
    height, width = image.shape[:2]
    left = max(0, min(left, width - 1))
    right = max(left + 1, min(right, width))
    top = max(0, min(top, height - 1))
    bottom = max(top + 1, min(bottom, height))
    crop = image[top:bottom, left:right]
    # 太小的格子识别率低，统一放大到约 96px 高
    if crop.shape[0] < 96:
        factor = 96 / crop.shape[0]
        crop = cv2.resize(
            crop,
            (max(1, round(crop.shape[1] * factor)), 96),
            interpolation=cv2.INTER_CUBIC,
        )
    result, _ = engine(crop)
    text = "".join(item[1] for item in result or [])
    return {"text": text, "elapsedMs": int((time.time() - started) * 1000)}

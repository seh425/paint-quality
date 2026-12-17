package com.example.paintquality.hmi;

/**
 * 一个 OCR 识别出来的词以及它在图片上的像素框。
 *
 * <p>Android 端用的是 ML Kit 的 {@code Text.Element}，服务端用 Tesseract 的
 * {@code Word}，两者粒度和坐标系一致（都是整图像素坐标），所以解析算法可以
 * 共用同一套思路。</p>
 */
record OcrWord(String text, int left, int top, int right, int bottom, String lineText) {

    static OcrWord of(String text, int left, int top, int right, int bottom) {
        return new OcrWord(text, left, top, right, bottom, "");
    }

    OcrWord withLineText(String value) {
        return new OcrWord(text, left, top, right, bottom, value);
    }

    int centerX() {
        return (left + right) / 2;
    }

    int centerY() {
        return (top + bottom) / 2;
    }

    int height() {
        return Math.max(1, bottom - top);
    }

    int width() {
        return Math.max(1, right - left);
    }
}

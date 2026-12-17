package com.example.paintquality.hmi;

import net.sourceforge.tess4j.ITessAPI;
import net.sourceforge.tess4j.Tesseract;
import net.sourceforge.tess4j.Word;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Tesseract 引擎封装：只负责“图片 -> 带像素坐标的词”。
 *
 * <p>Tess4J 自带 Windows 原生库；Linux 上需要系统安装 tesseract-ocr，
 * 详见 {@code HmiOcrService}。</p>
 */
final class TesseractOcr {

    /** 单块文本，适合 HMI 这种规整表格 */
    static final int PSM_BLOCK = 6;
    /** 稀疏文本，整块识别失败时兜底（换个切分方式常能把车号重新切出来） */
    static final int PSM_SPARSE = 11;
    /** 单行文本，用于逐格重识别 */
    static final int PSM_SINGLE_LINE = 7;

    private final Tesseract tesseract;

    TesseractOcr(String tessdataDir) {
        File dir = new File(tessdataDir);
        if (!dir.isDirectory() || !new File(dir, "eng.traineddata").isFile()) {
            throw new IllegalStateException(
                    "找不到 Tesseract 语言包：" + new File(dir, "eng.traineddata").getAbsolutePath());
        }
        Engine engine = new Engine();
        engine.initialize(dir.getAbsolutePath());
        tesseract = engine;
    }

    synchronized List<OcrWord> words(BufferedImage image, int pageSegMode, String whitelist) {
        return scan(image, pageSegMode, whitelist, ITessAPI.TessPageIteratorLevel.RIL_WORD);
    }

    /**
     * 逐字符框。HMI 是等宽点阵字体，整行常被 Tesseract 合并成一个长词，
     * 用车号列/车型列的坐标切分时只能靠字符框重建单元格。
     */
    synchronized List<OcrWord> symbols(BufferedImage image, int pageSegMode, String whitelist) {
        return scan(image, pageSegMode, whitelist, ITessAPI.TessPageIteratorLevel.RIL_SYMBOL);
    }

    private List<OcrWord> scan(BufferedImage image, int pageSegMode, String whitelist,
                               int level) {
        tesseract.setPageSegMode(pageSegMode);
        tesseract.setVariable("tessedit_char_whitelist", whitelist);
        List<Word> found;
        try {
            found = tesseract.getWords(image, level);
        } catch (Exception error) {
            throw new IllegalStateException("OCR 识别失败：" + error.getMessage(), error);
        }
        List<OcrWord> words = new ArrayList<>();
        for (Word word : found) {
            String text = word.getText();
            if (text == null || text.isBlank()) {
                continue;
            }
            Rectangle box = word.getBoundingBox();
            if (box == null || box.width <= 0 || box.height <= 0) {
                continue;
            }
            words.add(OcrWord.of(text.trim(), box.x, box.y, box.x + box.width, box.y + box.height));
        }
        return words;
    }

    /**
     * Tess4J 的 {@code Tesseract} 只有 {@code init()} 之后才能设置 psm 和白名单
     * （初始化前调用会静默失败，白名单形同虚设，数字会被读成 B/O/S）。这里把
     * 受保护的 {@code init()} 暴露出来，初始化顺序由自己控制。
     */
    private static final class Engine extends Tesseract {

        void initialize(String datapath) {
            setDatapath(datapath);
            setLanguage("eng");
            init();
        }
    }
}

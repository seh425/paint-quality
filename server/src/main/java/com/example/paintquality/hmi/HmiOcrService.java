package com.example.paintquality.hmi;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 服务端 HMI 识别：图片进来，最多 5 行“车号 + 车型”出去。
 *
 * <p>两段式，和安卓端结论一致：</p>
 * <ol>
 *   <li><b>定位</b>：整图二值化后取字符框，拼成词，找出车号列/车型列和 5 个行中心；</li>
 *   <li><b>识别</b>：按行中心把每个单元格从原图裁出来，放大 + 二值化后单独识别，
 *       多种预处理投票。整图里车号只有几十像素高，直接整图识别错得离谱，
 *       单格放大后 psm 8 的准确率才够用。</li>
 * </ol>
 */
@Service
public class HmiOcrService {

    /** 定位用的整图长边（太小会把小字行整片漏掉，宁可贵一点） */
    private static final int MAX_LAYOUT_SIDE = 2200;
    private static final String ALNUM_WHITELIST = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String DIGIT_WHITELIST = "0123456789";
    /** 逐格识别时把单元格放大到约 120px 高 */
    private static final int CELL_TARGET_HEIGHT = 120;
    /**
     * 整图定位时依次尝试的模糊半径。手机拍屏幕会有像素网格造成的摩尔纹，轻模糊
     * 二值化后网格变成满屏噪点，Tesseract 一个车号都读不出来；加重模糊反而能把
     * 点阵字还原成干净的黑字。所以由轻到重逐级重试。
     */
    private static final int[] LAYOUT_BLUR_RADII = {1, 3};

    private final String tessdataDir;
    private final RapidOcrClient rapid;
    private final String engineName;
    private volatile TesseractOcr engine;

    public HmiOcrService(@Value("${app.hmi.tessdata-dir:./tessdata}") String tessdataDir,
                         @Value("${app.hmi.engine:rapid}") String engineName,
                         RapidOcrClient rapid) {
        this.tessdataDir = tessdataDir;
        this.engineName = engineName;
        this.rapid = rapid;
    }

    Result recognize(InputStream input, Set<String> knownCodes) throws IOException {
        long startedAt = System.currentTimeMillis();
        byte[] bytes = input.readAllBytes();
        BufferedImage source = ImageIO.read(new java.io.ByteArrayInputStream(bytes));
        if (source == null) {
            throw new IllegalArgumentException("无法解析图片，请上传 JPG 或 PNG");
        }
        if ("rapid".equalsIgnoreCase(engineName)) {
            try {
                return recognizeWithRapid(bytes, source, knownCodes, startedAt);
            } catch (Exception error) {
                // 识别服务没启动或调用失败时，退回内置 Tesseract，保证接口始终可用
                System.err.println("RapidOCR 调用失败，改用 Tesseract：" + error.getMessage());
            }
        }
        BufferedImage enhanced = enhance(source);
        double scale = Math.min(1.0,
                MAX_LAYOUT_SIDE / (double) Math.max(enhanced.getWidth(), enhanced.getHeight()));
        BufferedImage layoutBase = scale < 1.0 ? resize(enhanced, scale) : enhanced;
        HmiTextParser.Layout layout = bestLayout(layoutBase, knownCodes);
        List<HmiTextParser.Row> rows = toSourceScale(layout.rows(), scale);
        List<HmiTextParser.Row> refined = refineCells(enhanced, layout, rows, scale, knownCodes, null);
        return new Result(refined, System.currentTimeMillis() - startedAt);
    }

    /**
     * 网页上框选 5 行后的识别：图片已经只包含车号列和车型列，直接识别整张小图。
     * 图小、框少，识别量只有整屏的几分之一，所以又快又稳。
     * RapidOCR 不可用时退回 Tesseract，仍然只处理这张小图。
     */
    Result recognizeCropped(InputStream input, Set<String> knownCodes) throws IOException {
        long startedAt = System.currentTimeMillis();
        byte[] bytes = input.readAllBytes();
        if ("rapid".equalsIgnoreCase(engineName)) {
            try {
                List<OcrWord> words = rapid.ocr(bytes);
                if (Boolean.getBoolean("hmi.debug")) {
                    for (OcrWord word : words) {
                        System.out.println("crop [" + word.text() + "] x=" + word.left()
                                + " y=" + word.centerY());
                    }
                }
                List<HmiTextParser.Row> rows = HmiTextParser.parseCropped(words, knownCodes);
                if (!rows.isEmpty()) {
                    rows = applyCarPrefixConsistency(applyModelConsistency(rows));
                    return new Result(rows, System.currentTimeMillis() - startedAt);
                }
            } catch (Exception error) {
                System.err.println("RapidOCR 裁剪识别失败，改用 Tesseract：" + error.getMessage());
            }
        }
        BufferedImage source = ImageIO.read(new java.io.ByteArrayInputStream(bytes));
        if (source == null) {
            throw new IllegalArgumentException("无法解析图片，请重新框选后再试");
        }
        BufferedImage enhanced = enhance(source);
        double scale = Math.min(1.0,
                MAX_LAYOUT_SIDE / (double) Math.max(enhanced.getWidth(), enhanced.getHeight()));
        BufferedImage layoutBase = scale < 1.0 ? resize(enhanced, scale) : enhanced;
        HmiTextParser.Layout layout = bestLayout(layoutBase, knownCodes);
        List<HmiTextParser.Row> rows = toSourceScale(layout.rows(), scale);
        List<HmiTextParser.Row> refined = refineCells(enhanced, layout, rows, scale, knownCodes, null);
        return new Result(refined, System.currentTimeMillis() - startedAt);
    }

    /**
     * RapidOCR 路径：整图识别一次拿到所有文字框（含坐标），直接做版面解析。
     * RapidOCR 对拍屏照片的识别率远高于 Tesseract，定位因此也更稳，不再需要
     * 二值化/多轮模糊那套兜底；只有识别不出来的格子才单独补认。
     */
    private Result recognizeWithRapid(byte[] bytes, BufferedImage source, Set<String> knownCodes,
                                      long startedAt) throws IOException {
        List<OcrWord> words = rapid.ocr(bytes);
        if (Boolean.getBoolean("hmi.debug")) {
            for (OcrWord word : words) {
                System.out.println("word [" + word.text() + "] x=" + word.left()
                        + " y=" + word.centerY() + " w=" + word.width() + " h=" + word.height());
            }
        }
        BufferedImage enhanced = enhance(source);
        HmiTextParser.Layout layout = HmiTextParser.parseLayout(words, knownCodes);
        List<HmiTextParser.Row> refined = refineCells(
                enhanced, layout, layout.rows(), 1.0, knownCodes, bytes);
        return new Result(refined, System.currentTimeMillis() - startedAt);
    }

    /**
     * 整图定位：由轻到重试不同模糊半径，行数够 3 行就收手；都不行时退到灰度图。
     * 行数最多的那次胜出，后续逐格重识别完全依赖它给出的列范围和行中心。
     */
    private HmiTextParser.Layout bestLayout(BufferedImage layoutBase, Set<String> knownCodes) {
        HmiTextParser.Layout best = new HmiTextParser.Layout(List.of(), -1, -1, -1, -1);
        for (int radius : LAYOUT_BLUR_RADII) {
            List<OcrWord> tokens = layoutTokens(binarize(layoutBase, radius), radius);
            HmiTextParser.Layout layout = HmiTextParser.parseLayout(tokens, knownCodes);
            if (layout.rows().size() > best.rows().size()) {
                best = layout;
            }
            if (best.rows().size() >= 3) {
                return best;
            }
        }
        // 反光/明暗不匀时二值化会把字打断，这时直接拿灰度图再定位一次
        List<OcrWord> grayTokens = layoutTokens(layoutBase, 0);
        HmiTextParser.Layout grayLayout = HmiTextParser.parseLayout(grayTokens, knownCodes);
        return grayLayout.rows().size() > best.rows().size() ? grayLayout : best;
    }

    private List<OcrWord> layoutTokens(BufferedImage image, int blurRadius) {
        List<OcrWord> tokens = groupTokens(
                engine().symbols(image, TesseractOcr.PSM_BLOCK, ALNUM_WHITELIST));
        if (Boolean.getBoolean("hmi.debug")) {
            System.out.println("--- layout tokens blur=" + blurRadius + " count=" + tokens.size());
            for (OcrWord token : tokens) {
                System.out.println("token [" + token.text() + "] x=" + token.left()
                        + " y=" + token.centerY() + " w=" + token.width() + " h=" + token.height());
            }
        }
        return tokens;
    }

    /**
     * 按定位结果逐格重识别。行中心来自真实识别到的车号行，检测不足 5 行时按行距
     * 补齐，所以即使整图只认出 2 行车号，5 个格子仍然都在正确位置上。
     */
    private List<HmiTextParser.Row> refineCells(BufferedImage image, HmiTextParser.Layout layout,
                                                List<HmiTextParser.Row> rows, double scale,
                                                Set<String> knownCodes, byte[] rapidSource) {
        if (rows.isEmpty()) {
            return rows;
        }
        int carLeft = scaled(layout.carLeft(), scale);
        int carRight = scaled(layout.carRight(), scale);
        int pitch = Math.max(8, pitchOf(rows));

        // 定位阶段的框来自整图小字，行心常常偏上/偏下几个像素，而单格识别对切边很敏感。
        // 用车号列的墨量投影把每一行的行心吸到文字真正所在的位置，再取出这一行
        // 文字真实的上下边界去裁格子——按行距/2 固定高度裁，行心一旦偏了就会把
        // 相邻半行裁进来，车号被读成 570090 这种样子。
        int[] carInk = columnInk(image, carLeft, carRight);
        List<HmiTextParser.Row> centered = new ArrayList<>();
        List<int[]> bands = new ArrayList<>();
        for (HmiTextParser.Row row : rows) {
            int centerY = bestCenter(carInk, row.centerY(), pitch);
            centered.add(new HmiTextParser.Row(row.carNumber(), row.modelValue(), centerY,
                    row.height(), row.carLeft(), row.carRight()));
            bands.add(textBand(carInk, centerY, pitch));
        }

        int modelLeft = scaled(layout.modelLeft(), scale);
        int modelRight = scaled(layout.modelRight(), scale);
        // 车型列优先用定位阶段“识别到车型码的那一列”的框：它来自真实的词框，
        // 边界是准的。墨量投影只是兜底——表头汉字、列分隔线和鼠标箭头都在
        // 车号列右侧，投影很容易把一整片区域当成车型列。
        if (modelRight <= modelLeft && carRight > carLeft) {
            int[] range = nextColumn(image, carRight, carRight - carLeft,
                    centered.get(0).centerY() - pitch / 2,
                    centered.get(centered.size() - 1).centerY() + pitch / 2);
            int width = range[1] - range[0];
            int carWidth = carRight - carLeft;
            if (range[0] >= 0 && width >= carWidth * 0.25f && width <= carWidth * 4.5f) {
                modelLeft = range[0];
                modelRight = range[1];
            }
        }

        List<HmiTextParser.Row> refined = new ArrayList<>();
        boolean debug = Boolean.getBoolean("hmi.debug");
        if (debug) {
            System.out.println("car x=" + carLeft + ".." + carRight
                    + " model x=" + modelLeft + ".." + modelRight + " pitch=" + pitch);
        }
        for (int i = 0; i < centered.size(); i++) {
            HmiTextParser.Row row = centered.get(i);
            int top = bands.get(i)[0];
            int bottom = bands.get(i)[1];
            // 补齐出来的第 5 行常常落在第 4 行同一片文字上，重复读一遍只会读出
            // 670914 这种被裁掉一半的假车号，所以同一片文字只认一次。
            boolean duplicated = i > 0 && bands.get(i - 1)[0] == top && bands.get(i - 1)[1] == bottom;
            String car = "";
            String model = "";
            if (!duplicated) {
                // RapidOCR 整图识别已经把每一格的文字都读出来了，只有空格才需要
                // 单独补认；逐格重读不仅慢，还会把相邻车号粘进车型格里。
                if (carRight > carLeft && (rapidSource == null || row.carNumber().isEmpty())) {
                    int pad = Math.max(4, (carRight - carLeft) / 8);
                    car = readCell(image, carLeft - pad, top, carRight + pad, bottom, true,
                            knownCodes, rapidSource);
                }
                if (modelRight > modelLeft && (rapidSource == null || row.modelValue().isEmpty())) {
                    int pad = Math.max(4, (modelRight - modelLeft) / 8);
                    model = readCell(image, modelLeft - pad, top, modelRight + pad, bottom, false,
                            knownCodes, rapidSource);
                }
            }
            // 整图定位是按整整一行去识别的，有行内上下文，实测比裁成小格再看更准；
            // 单格重识别只在定位没认出这一格时补位。
            car = car.isEmpty() ? row.carNumber() : car;
            model = pickModel(row.modelValue(), model, knownCodes);
            if (debug) {
                System.out.println("row y=" + row.centerY() + " band=" + top + ".." + bottom
                        + " lay=[" + row.carNumber() + "/" + row.modelValue() + "]"
                        + " cell=[" + car + "/" + model + "]");
            }
            refined.add(new HmiTextParser.Row(car, model, row.centerY(), row.height(),
                    row.carLeft(), row.carRight()));
        }
        return applyCarPrefixConsistency(applyModelConsistency(refined));
    }

    /**
     * 同一屏 HMI 显示的是连续的车身序列号，前两位（工厂/车型代码）一致。
     * 点阵字体下 OCR 很容易把首位的 5 读成 6，570792 就变成 670792。
     * 当大多数行前缀一致时，把少数行的前两位纠正过来；前缀本就五花八门时不动。
     */
    private static List<HmiTextParser.Row> applyCarPrefixConsistency(List<HmiTextParser.Row> rows) {
        Map<String, Integer> prefixes = new LinkedHashMap<>();
        int total = 0;
        for (HmiTextParser.Row row : rows) {
            String car = row.carNumber();
            if (car != null && car.length() == 6) {
                prefixes.merge(car.substring(0, 2), 1, Integer::sum);
                total++;
            }
        }
        if (total < 3) {
            return rows;
        }
        String dominant = null;
        int max = 0;
        for (Map.Entry<String, Integer> entry : prefixes.entrySet()) {
            if (entry.getValue() > max) {
                max = entry.getValue();
                dominant = entry.getKey();
            }
        }
        if (dominant == null || max * 2 < total) {
            return rows;
        }
        List<HmiTextParser.Row> corrected = new ArrayList<>();
        for (HmiTextParser.Row row : rows) {
            String car = row.carNumber();
            if (car != null && car.length() == 6 && !car.startsWith(dominant)) {
                car = dominant + car.substring(2);
            }
            corrected.add(new HmiTextParser.Row(car, row.modelValue(), row.centerY(),
                    row.height(), row.carLeft(), row.carRight()));
        }
        return corrected;
    }

    /**
     * 补认车型格时，车号末三位常被一起裁进来（92488 = 570924 的 924 + 88）。
     * 识别串以某个已知车型码结尾时，取那个车型码。
     */
    private static String extractKnownModel(String text, Set<String> knownCodes) {
        if (text == null || text.isEmpty() || knownCodes == null || knownCodes.isEmpty()) {
            return text;
        }
        for (String code : knownCodes) {
            if (!code.isEmpty() && text.length() > code.length() && text.endsWith(code)) {
                return code;
            }
        }
        return text;
    }

    /** 车型优先要“命中已知车型码”的那个：单格裁得太紧时常只认出 E2YB 的 E。 */
    private static String pickModel(String layoutValue, String cellValue, Set<String> knownCodes) {
        String layout = layoutValue == null ? "" : layoutValue;
        String cell = cellValue == null ? "" : cellValue;
        if (knownCodes != null && !knownCodes.isEmpty()) {
            if (isKnownModel(cell, knownCodes)) {
                return cell;
            }
            if (isKnownModel(layout, knownCodes)) {
                return layout;
            }
        }
        return layout.isEmpty() ? cell : layout;
    }

    private static boolean isKnownModel(String value, Set<String> knownCodes) {
        if (value.isEmpty()) {
            return false;
        }
        for (String code : knownCodes) {
            if (code.equalsIgnoreCase(value)) {
                return true;
            }
        }
        return false;
    }

    /** 某横向范围内每一行的墨量（暗像素个数），用于对齐行心和找列边界。 */
    private int[] columnInk(BufferedImage image, int left, int right) {
        int width = image.getWidth();
        int height = image.getHeight();
        int l = Math.max(0, left);
        int r = Math.min(width, right);
        int[] ink = new int[height];
        if (r <= l) {
            return ink;
        }
        byte[] data = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        for (int y = 0; y < height; y++) {
            int rowOffset = y * width;
            int count = 0;
            for (int x = l; x < r; x++) {
                if ((data[rowOffset + x] & 0xff) < 128) {
                    count++;
                }
            }
            ink[y] = count;
        }
        return ink;
    }

    /** 在 ±pitch/2 的窗口里找墨量最大的那一行，作为该行的新行心。 */
    private static int bestCenter(int[] ink, int centerY, int pitch) {
        int top = Math.max(0, centerY - pitch / 2);
        int bottom = Math.min(ink.length - 1, centerY + pitch / 2);
        if (bottom <= top) {
            return centerY;
        }
        int peak = top;
        int peakInk = -1;
        for (int y = top; y <= bottom; y++) {
            if (ink[y] > peakInk) {
                peakInk = ink[y];
                peak = y;
            }
        }
        // 以峰值为中心取上下各 0.4 倍字高的加权重心，避免只吸到文字的上沿
        int from = Math.max(top, peak - Math.round(pitch * 0.35f));
        int to = Math.min(bottom, peak + Math.round(pitch * 0.35f));
        long weighted = 0;
        long total = 0;
        for (int y = from; y <= to; y++) {
            weighted += (long) y * ink[y];
            total += ink[y];
        }
        return total > 0 ? (int) (weighted / total)
                : Math.max(0, Math.min(ink.length - 1, peak));
    }

    /**
     * 一行文字真实的上下边界：从行心向上下两侧扩展，直到墨量掉到峰值的 20% 以下。
     * 句子被拍歪时同一行的两侧高度不同，固定高度裁剪必然会切到字。
     */
    private static int[] textBand(int[] ink, int centerY, int pitch) {
        int cy = Math.max(0, Math.min(ink.length - 1, centerY));
        int half = Math.max(3, Math.round(pitch * 0.45f));
        int top = Math.max(0, cy - half);
        int bottom = Math.min(ink.length - 1, cy + half);
        int peak = 0;
        for (int y = top; y <= bottom; y++) {
            peak = Math.max(peak, ink[y]);
        }
        int threshold = Math.max(1, Math.round(peak * 0.2f));
        int start = cy;
        while (start > top && ink[start] >= threshold) {
            start--;
        }
        int end = cy;
        while (end < bottom && ink[end] >= threshold) {
            end++;
        }
        if (end - start < pitch * 0.15f) {
            start = Math.max(0, cy - Math.round(pitch * 0.3f));
            end = Math.min(ink.length - 1, cy + Math.round(pitch * 0.3f));
        }
        int pad = Math.max(2, Math.round((end - start) * 0.18f));
        return new int[]{Math.max(0, start - pad), Math.min(ink.length - 1, end + pad)};
    }

    /** 车号列右侧的第一块有墨量的区域，就是车型列。 */
    private int[] nextColumn(BufferedImage image, int fromX, int carWidth, int top, int bottom) {
        int width = image.getWidth();
        int height = image.getHeight();
        int right = (int) Math.min(width, fromX + carWidth * 4.5f);
        int t = Math.max(0, top);
        int b = Math.min(height, bottom);
        if (right <= fromX || b <= t) {
            return new int[]{-1, -1};
        }
        byte[] data = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        int[] ink = new int[right - fromX];
        for (int y = t; y < b; y++) {
            int rowOffset = y * width;
            for (int x = fromX; x < right; x++) {
                if ((data[rowOffset + x] & 0xff) < 128) {
                    ink[x - fromX]++;
                }
            }
        }
        int threshold = Math.max(2, (b - t) / 40);
        int start = -1;
        int end = -1;
        for (int i = 0; i < ink.length; i++) {
            if (ink[i] >= threshold) {
                if (start < 0) {
                    start = i;
                }
                end = i;
            } else if (start >= 0 && i - end > Math.max(6, Math.round(carWidth * 0.6f))) {
                break;
            }
        }
        if (start < 0) {
            return new int[]{-1, -1};
        }
        return new int[]{fromX + start, fromX + end};
    }

    /**
     * 单元格识别：放大 + （可选）Otsu 两种预处理各识别一次投票。
     * 形近数字（6/8、5/6）靠投票比单次识别稳。
     */
    private String readCell(BufferedImage image, int left, int top, int right, int bottom,
                            boolean digits, Set<String> knownCodes, byte[] rapidSource) {
        if (rapidSource != null) {
            // RapidOCR 单格识别远比 Tesseract 稳，不需要多预处理投票
            try {
                String text = rapid.region(rapidSource, left, top, right, bottom)
                        .toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
                if (digits) {
                    String car = HmiTextParser.carValue(text);
                    return car == null ? "" : car;
                }
                return HmiTextParser.snapToKnown(extractKnownModel(text, knownCodes), knownCodes);
            } catch (IOException error) {
                // 补认失败就让外层用整图定位时读到的值兜底
                return "";
            }
        }
        BufferedImage cell = crop(image, left, top, right, bottom);
        if (cell == null) {
            return "";
        }
        BufferedImage upscaled = upscale(cell, CELL_TARGET_HEIGHT);
        Map<String, Integer> votes = new LinkedHashMap<>();
        String whitelist = digits ? DIGIT_WHITELIST : ALNUM_WHITELIST;
        collectVote(votes, upscaled, whitelist, digits, knownCodes);
        collectVote(votes, binarize(upscaled), whitelist, digits, knownCodes);
        if (needsTieBreak(votes)) {
            collectVote(votes, binarize(upscale(cell, CELL_TARGET_HEIGHT * 2)),
                    whitelist, digits, knownCodes);
        }
        String best = "";
        int bestCount = 0;
        for (Map.Entry<String, Integer> entry : votes.entrySet()) {
            if (entry.getValue() > bestCount) {
                bestCount = entry.getValue();
                best = entry.getKey();
            }
        }
        return best;
    }

    private void collectVote(Map<String, Integer> votes, BufferedImage image, String whitelist,
                             boolean digits, Set<String> knownCodes) {
        List<OcrWord> words = engine().words(image, 8, whitelist);
        List<OcrWord> sorted = new ArrayList<>(words);
        sorted.sort(Comparator.comparingInt(OcrWord::left));
        StringBuilder builder = new StringBuilder();
        for (OcrWord word : sorted) {
            if (digits) {
                for (char ch : word.text().toUpperCase(Locale.ROOT).toCharArray()) {
                    Character digit = digitFor(ch);
                    if (digit != null) {
                        builder.append(digit);
                    }
                }
            } else {
                builder.append(word.text().toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", ""));
            }
        }
        String value = digits ? sixDigits(builder.toString()) : builder.toString();
        if (value.isEmpty()) {
            return;
        }
        if (!digits) {
            value = snapModel(value, knownCodes);
        }
        votes.merge(value, 1, Integer::sum);
    }

    private static boolean needsTieBreak(Map<String, Integer> votes) {
        int max = 0;
        for (int count : votes.values()) {
            max = Math.max(max, count);
        }
        int leaders = 0;
        for (int count : votes.values()) {
            if (count == max) {
                leaders++;
            }
        }
        return leaders > 1;
    }

    /** 同一次检查的 5 辆车车型通常一样，用占多数的值补齐空值和一位之差。 */
    private static List<HmiTextParser.Row> applyModelConsistency(List<HmiTextParser.Row> rows) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (HmiTextParser.Row row : rows) {
            if (!row.modelValue().isEmpty()) {
                counts.merge(row.modelValue(), 1, Integer::sum);
            }
        }
        String dominant = null;
        int bestCount = 1;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount) {
                bestCount = entry.getValue();
                dominant = entry.getKey();
            }
        }
        if (dominant == null || bestCount < 3) {
            return rows;
        }
        List<HmiTextParser.Row> fixed = new ArrayList<>();
        for (HmiTextParser.Row row : rows) {
            String model = row.modelValue();
            if (model.isEmpty() || editDistance(model, dominant) <= 1) {
                model = dominant;
            }
            fixed.add(new HmiTextParser.Row(row.carNumber(), model, row.centerY(), row.height(),
                    row.carLeft(), row.carRight()));
        }
        return fixed;
    }

    private static String sixDigits(String text) {
        if (text.length() == 6) {
            return text;
        }
        return text.length() > 6 ? text.substring(0, 6) : "";
    }

    /** 车型只有 4 位左右，且取值集合固定，直接用配置过的车型码纠一位错。 */
    private static String snapModel(String value, Set<String> knownCodes) {
        if (knownCodes == null || knownCodes.isEmpty()) {
            return value;
        }
        String best = value;
        int bestDistance = 2;
        for (String code : knownCodes) {
            String normalized = code.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "");
            if (Math.abs(normalized.length() - value.length()) > 1) {
                continue;
            }
            int distance = editDistance(value, normalized);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = normalized;
            }
        }
        return bestDistance <= 1 ? best : value;
    }

    private static int editDistance(String left, String right) {
        int[] previous = new int[right.length() + 1];
        int[] current = new int[right.length() + 1];
        for (int j = 0; j <= right.length(); j++) {
            previous[j] = j;
        }
        for (int i = 1; i <= left.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= right.length(); j++) {
                int cost = left.charAt(i - 1) == right.charAt(j - 1) ? 0 : 1;
                current[j] = Math.min(Math.min(current[j - 1] + 1, previous[j] + 1),
                        previous[j - 1] + cost);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[right.length()];
    }

    /**
     * 把字符框拼成词：HMI 是等宽点阵字体，整行常常被识别成一长串字符，
     * 只能靠“字间距明显变大”判断列边界。
     */
    private List<OcrWord> groupTokens(List<OcrWord> symbols) {
        if (symbols.isEmpty()) {
            return symbols;
        }
        List<OcrWord> sorted = new ArrayList<>(symbols);
        sorted.sort(Comparator.comparingInt(OcrWord::top));
        List<List<OcrWord>> rows = new ArrayList<>();
        for (OcrWord symbol : sorted) {
            List<OcrWord> target = null;
            for (List<OcrWord> row : rows) {
                OcrWord first = row.get(0);
                int overlap = Math.min(first.bottom(), symbol.bottom())
                        - Math.max(first.top(), symbol.top());
                if (overlap >= Math.min(first.height(), symbol.height()) * 0.4f) {
                    target = row;
                    break;
                }
            }
            if (target == null) {
                target = new ArrayList<>();
                rows.add(target);
            }
            target.add(symbol);
        }
        List<OcrWord> tokens = new ArrayList<>();
        for (List<OcrWord> row : rows) {
            row.sort(Comparator.comparingInt(OcrWord::left));
            // 字间距阈值取“本行相邻字符间距的中位数”，不能按字高估：
            // 屏幕点阵字体的字间空隙和行高比例因拍摄距离而变，按字高估会把整行
            // 粘成一个一千多像素的长词，解析就全废了。
            int gapLimit = rowGapLimit(row);
            StringBuilder lineText = new StringBuilder();
            List<OcrWord> rowTokens = new ArrayList<>();
            for (OcrWord symbol : row) {
                OcrWord current = rowTokens.isEmpty() ? null : rowTokens.get(rowTokens.size() - 1);
                boolean glued = current != null && symbol.left() - current.right() <= gapLimit;
                if (glued) {
                    rowTokens.set(rowTokens.size() - 1, new OcrWord(
                            current.text() + symbol.text(), current.left(), current.top(),
                            Math.max(current.right(), symbol.right()),
                            Math.max(current.bottom(), symbol.bottom()), ""));
                } else {
                    rowTokens.add(symbol);
                }
            }
            for (OcrWord token : rowTokens) {
                lineText.append(token.text()).append(' ');
            }
            String text = lineText.toString().toUpperCase(Locale.ROOT);
            for (OcrWord token : rowTokens) {
                tokens.add(token.withLineText(text));
            }
        }
        return tokens;
    }

    private static int rowGapLimit(List<OcrWord> row) {
        if (row.size() < 3) {
            int height = row.isEmpty() ? 0 : row.get(0).height();
            return Math.max(3, Math.round(height * 0.5f));
        }
        List<Integer> gaps = new ArrayList<>();
        for (int i = 1; i < row.size(); i++) {
            int gap = row.get(i).left() - row.get(i - 1).right();
            if (gap >= 0) {
                gaps.add(gap);
            }
        }
        if (gaps.isEmpty()) {
            return Math.max(3, Math.round(row.get(0).height() * 0.5f));
        }
        gaps.sort(Integer::compareTo);
        int median = gaps.get(gaps.size() / 2);
        return Math.max(3, median * 2);
    }

    private TesseractOcr engine() {
        TesseractOcr current = engine;
        if (current == null) {
            synchronized (this) {
                if (engine == null) {
                    engine = new TesseractOcr(tessdataDir);
                }
                current = engine;
            }
        }
        return current;
    }

    private static int scaled(int value, double scale) {
        return value < 0 ? -1 : (int) Math.round(value / scale);
    }

    private static int pitchOf(List<HmiTextParser.Row> rows) {
        List<Integer> gaps = new ArrayList<>();
        for (int i = 1; i < rows.size(); i++) {
            int gap = rows.get(i).centerY() - rows.get(i - 1).centerY();
            if (gap > 3) {
                gaps.add(gap);
            }
        }
        if (gaps.isEmpty()) {
            return Math.max(10, rows.get(0).height() * 2);
        }
        gaps.sort(Integer::compareTo);
        return gaps.get(gaps.size() / 2);
    }

    private List<HmiTextParser.Row> toSourceScale(List<HmiTextParser.Row> rows, double scale) {
        if (scale >= 1.0) {
            return rows;
        }
        List<HmiTextParser.Row> scaled = new ArrayList<>();
        for (HmiTextParser.Row row : rows) {
            scaled.add(new HmiTextParser.Row(row.carNumber(), row.modelValue(),
                    (int) Math.round(row.centerY() / scale),
                    Math.max(1, (int) Math.round(row.height() / scale)),
                    scaled(row.carLeft(), scale), scaled(row.carRight(), scale)));
        }
        return scaled;
    }

    private static Character digitFor(char ch) {
        if (ch >= '0' && ch <= '9') {
            return ch;
        }
        return switch (ch) {
            case 'O', 'Q' -> '0';
            case 'I', 'L' -> '1';
            case 'S' -> '5';
            case 'B' -> '8';
            case 'Z' -> '2';
            case 'G' -> '6';
            default -> null;
        };
    }

    /** 灰度 + 对比度增强，保留原尺寸（与安卓 enhanceForOcr 等价）。 */
    private BufferedImage enhance(BufferedImage source) {
        BufferedImage output = new BufferedImage(source.getWidth(), source.getHeight(),
                BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D graphics = output.createGraphics();
        graphics.drawImage(source, 0, 0, null);
        graphics.dispose();
        byte[] data = ((DataBufferByte) output.getRaster().getDataBuffer()).getData();
        int[] lut = new int[256];
        for (int i = 0; i < 256; i++) {
            lut[i] = Math.max(0, Math.min(255, Math.round(i * 1.7f - 70f)));
        }
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) lut[data[i] & 0xff];
        }
        return output;
    }

    private BufferedImage resize(BufferedImage source, double scale) {
        int width = Math.max(1, (int) Math.round(source.getWidth() * scale));
        int height = Math.max(1, (int) Math.round(source.getHeight() * scale));
        return draw(source, width, height);
    }

    private BufferedImage upscale(BufferedImage source, int targetHeight) {
        float factor = Math.max(1f, Math.min(8f,
                targetHeight / (float) Math.max(1, source.getHeight())));
        if (factor <= 1.05f) {
            return source;
        }
        return draw(source, Math.round(source.getWidth() * factor),
                Math.round(source.getHeight() * factor));
    }

    private BufferedImage draw(BufferedImage source, int width, int height) {
        BufferedImage output = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D graphics = output.createGraphics();
        graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
                RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        graphics.drawImage(source, 0, 0, width, height, null);
        graphics.dispose();
        return output;
    }

    private BufferedImage crop(BufferedImage source, int left, int top, int right, int bottom) {
        int l = Math.max(0, left);
        int t = Math.max(0, top);
        int r = Math.min(source.getWidth(), right);
        int b = Math.min(source.getHeight(), bottom);
        if (r - l < 2 || b - t < 2) {
            return null;
        }
        BufferedImage output = new BufferedImage(r - l, b - t, BufferedImage.TYPE_BYTE_GRAY);
        Graphics2D graphics = output.createGraphics();
        graphics.drawImage(source, 0, 0, r - l, b - t, l, t, r, b, null);
        graphics.dispose();
        return output;
    }

    /** 3x3 模糊 + Otsu 二值化，自动保证白底黑字（与安卓 binarizeForOcr 等价）。 */
    private BufferedImage binarize(BufferedImage source) {
        return binarize(source, 1);
    }

    /**
     * 模糊半径可调的二值化：半径 1 是 3x3，半径 3 是 7x7。小截图用 3x3 足够，
     * 手机拍屏幕要靠 7x7 压掉像素网格的摩尔纹。
     */
    private BufferedImage binarize(BufferedImage source, int blurRadius) {
        int width = source.getWidth();
        int height = source.getHeight();
        byte[] raw = ((DataBufferByte) source.getRaster().getDataBuffer()).getData();
        int[] gray = new int[width * height];
        for (int i = 0; i < gray.length; i++) {
            gray[i] = raw[i] & 0xff;
        }
        int[] horizontal = new int[gray.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int sum = 0;
                int count = 0;
                for (int dx = -blurRadius; dx <= blurRadius; dx++) {
                    int xx = x + dx;
                    if (xx >= 0 && xx < width) {
                        sum += gray[y * width + xx];
                        count++;
                    }
                }
                horizontal[y * width + x] = sum / count;
            }
        }
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int sum = 0;
                int count = 0;
                for (int dy = -blurRadius; dy <= blurRadius; dy++) {
                    int yy = y + dy;
                    if (yy >= 0 && yy < height) {
                        sum += horizontal[yy * width + x];
                        count++;
                    }
                }
                gray[y * width + x] = sum / count;
            }
        }
        int[] histogram = new int[256];
        long total = 0;
        for (int value : gray) {
            histogram[value]++;
            total += value;
        }
        long backgroundSum = 0;
        int backgroundCount = 0;
        double bestVariance = -1;
        int threshold = 127;
        for (int value = 0; value < 256; value++) {
            backgroundCount += histogram[value];
            if (backgroundCount == 0) {
                continue;
            }
            int foregroundCount = gray.length - backgroundCount;
            if (foregroundCount == 0) {
                break;
            }
            backgroundSum += (long) value * histogram[value];
            double backgroundMean = backgroundSum / (double) backgroundCount;
            double foregroundMean = (total - backgroundSum) / (double) foregroundCount;
            double difference = backgroundMean - foregroundMean;
            double variance = (double) backgroundCount * foregroundCount * difference * difference;
            if (variance > bestVariance) {
                bestVariance = variance;
                threshold = value;
            }
        }
        int darkCount = 0;
        for (int value = 0; value <= threshold; value++) {
            darkCount += histogram[value];
        }
        boolean darkBackground = darkCount * 2 > gray.length;
        BufferedImage output = new BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY);
        byte[] out = ((DataBufferByte) output.getRaster().getDataBuffer()).getData();
        for (int i = 0; i < gray.length; i++) {
            boolean darkPixel = gray[i] <= threshold;
            out[i] = (byte) (darkBackground != darkPixel ? 0 : 255);
        }
        return output;
    }

    record Result(List<HmiTextParser.Row> rows, long elapsedMs) {
    }
}

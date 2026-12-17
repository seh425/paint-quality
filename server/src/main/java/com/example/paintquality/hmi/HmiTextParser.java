package com.example.paintquality.hmi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 解析 HMI 表格中的“车号列 + 车型列”，是 Android 端 {@code HmiParser} 的服务端版本
 * （同样的行距估算、车型列投票、已知车型码吸附思路，但不依赖 Android）。
 *
 * <p>输入是 OCR 出来的词和像素框，输出最多 5 行“车号 + 车型”。</p>
 */
final class HmiTextParser {

    private static final Pattern MODEL_DIGITS = Pattern.compile("\\d{2}");
    private static final Pattern MODEL_E_CODE = Pattern.compile("E\\d[A-Z0-9]{1,3}");
    private static final Pattern SIX_DIGITS = Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)");
    private static final Pattern DIGITS_ONLY = Pattern.compile("\\d+");
    /** 日期/时间列：20261216、20261216074600 这类 */
    private static final Pattern DATE_LIKE = Pattern.compile(
            "((19|20)\\d{2}(0[1-9]|1[0-2])([0-2]\\d|3[01]))\\d*");
    private static final Set<String> IGNORED = Set.of(
            "AS", "PLC", "NA", "NOK", "OK", "R1", "R2", "ID", "END");

    private HmiTextParser() {
    }

    static List<Row> parse(List<OcrWord> words, Set<String> knownCodes) {
        return parseLayout(words, knownCodes).rows();
    }

    /** 解析结果：5 行 + 车号列/车型列的横向范围（服务端据此逐格重识别）。 */
    record Layout(List<Row> rows, int carLeft, int carRight, int modelLeft, int modelRight) {
    }

    /**
     * 用户在网页上框选 5 行后的解析：框内只剩"车号列 + 车型列"，没有日期时间列、
     * 表头和底部菜单干扰，所以不需要整屏那套列投票，按行直接配对即可。
     */
    static List<Row> parseCropped(List<OcrWord> words, Set<String> knownCodes) {
        if (words == null || words.isEmpty()) {
            return List.of();
        }
        Set<String> known = normalizeKnown(knownCodes);
        List<Car> candidates = new ArrayList<>();
        for (OcrWord word : words) {
            String value = carValue(word.text());
            if (value != null) {
                candidates.add(new Car(value, word));
            }
        }
        if (candidates.isEmpty()) {
            return List.of();
        }
        candidates.sort(Comparator.comparingInt(car -> car.word().centerY()));
        int tolerance = Math.max(6, Math.round(medianCarHeight(candidates) * 0.5f));
        List<Car> rows = new ArrayList<>();
        for (Car car : candidates) {
            boolean sameRow = false;
            for (Car existing : rows) {
                if (Math.abs(existing.word().centerY() - car.word().centerY()) <= tolerance) {
                    sameRow = true;
                    break;
                }
            }
            if (!sameRow) {
                rows.add(car);
            }
        }
        List<Row> result = new ArrayList<>();
        for (Car car : rows) {
            OcrWord word = car.word();
            OcrWord model = nearestModelRight(words, word);
            String modelValue = model == null ? "" : snapToKnown(normalizeCode(model.text()), known);
            result.add(new Row(car.value(), modelValue, word.centerY(), word.height(),
                    word.left(), word.right()));
        }
        return result;
    }

    /** 车号同一行、位于其右侧最近的一个“像车型码”的词。 */
    private static OcrWord nearestModelRight(List<OcrWord> words, OcrWord car) {
        OcrWord best = null;
        float bestGap = Float.MAX_VALUE;
        float maxGap = car.width() * 4.5f;
        for (OcrWord word : words) {
            if (word.left() <= car.right()) {
                continue;
            }
            float gap = word.left() - car.right();
            if (gap > maxGap) {
                continue;
            }
            if (Math.abs(word.centerY() - car.centerY())
                    > Math.max(word.height(), car.height()) * 0.6f) {
                continue;
            }
            String code = normalizeCode(word.text());
            if (code.isEmpty()) {
                continue;
            }
            if (gap < bestGap) {
                bestGap = gap;
                best = word;
            }
        }
        return best;
    }

    static Layout parseLayout(List<OcrWord> words, Set<String> knownCodes) {
        if (words == null || words.isEmpty()) {
            return new Layout(List.of(), -1, -1, -1, -1);
        }
        Set<String> known = normalizeKnown(knownCodes);
        List<Car> cars = cars(words, known);
        if (cars.isEmpty()) {
            return new Layout(List.of(), -1, -1, -1, -1);
        }
        int spacing = Math.max(4, Math.round(medianGap(cars)));
        List<Integer> centers = planCenters(cars, spacing);
        if (centers.isEmpty()) {
            return new Layout(List.of(), -1, -1, -1, -1);
        }
        // 车号列的横向范围按“中位宽度”算：粘连成 57098088 的框会把左右边界拉宽，
        // 用它去裁下一格就会连带把车型列也裁进来。
        int carWidth = Math.max(8, medianWidth(cars));
        int carCenter = medianCenterX(cars);
        int carLeft = carCenter - carWidth / 2;
        int carRight = carCenter + carWidth / 2;
        int tolerance = Math.max(8, Math.min(Math.round(spacing * 0.4f),
                Math.max(10, Math.round(medianCarHeight(cars) * 0.9f))));

        Column modelColumn = chooseModelColumn(
                clusterColumns(modelCandidates(words, known)), medianCenterX(cars), known);
        int modelLeft = -1;
        int modelRight = -1;
        if (modelColumn != null) {
            for (OcrWord cell : modelColumn.cells) {
                modelLeft = modelLeft < 0 ? cell.left() : Math.min(modelLeft, cell.left());
                modelRight = Math.max(modelRight, cell.right());
            }
        }

        boolean[] used = new boolean[cars.size()];
        List<Row> rows = new ArrayList<>();
        for (Integer center : centers) {
            OcrWord car = null;
            String matchedValue = null;
            int bestIndex = -1;
            float bestDistance = Float.MAX_VALUE;
            for (int i = 0; i < cars.size(); i++) {
                if (used[i]) {
                    continue;
                }
                float distance = Math.abs(cars.get(i).word.centerY() - center);
                if (distance <= tolerance && distance < bestDistance) {
                    bestDistance = distance;
                    bestIndex = i;
                }
            }
            if (bestIndex >= 0) {
                used[bestIndex] = true;
                car = cars.get(bestIndex).word();
                matchedValue = cars.get(bestIndex).value();
            }
            String carNumber = matchedValue == null ? "" : matchedValue;
            OcrWord model = null;
            if (modelColumn != null) {
                float bestDy = Float.MAX_VALUE;
                for (OcrWord candidate : modelColumn.cells) {
                    float dy = Math.abs(candidate.centerY() - center);
                    if (dy <= Math.max(tolerance, candidate.height()) && dy < bestDy) {
                        bestDy = dy;
                        model = candidate;
                    }
                }
            }
            String modelValue = model == null ? "" : normalizeCode(model.text());
            if (modelValue.isEmpty() && car != null) {
                modelValue = inlineModel(car.lineText(), carNumber, known);
            }
            rows.add(new Row(carNumber, snapToKnown(modelValue, known), center,
                    car == null ? spacing : car.height(),
                    car == null ? -1 : car.left(), car == null ? -1 : car.right()));
        }
        return new Layout(rows, carLeft, carRight, modelLeft, modelRight);
    }

    /**
     * 取恰好 5 个行中心：行中心全部来自真实识别到的车号行，只有检测不足 5 行时
     * 才用行距向下补齐，绝不经平均切分（切分会整体错位）。
     */
    private static List<Integer> planCenters(List<Car> cars, int spacing) {
        List<Integer> centers = new ArrayList<>();
        for (Car car : cars) {
            int centerY = car.word.centerY();
            if (centers.isEmpty() || Math.abs(centerY - centers.get(centers.size() - 1)) > 3) {
                centers.add(centerY);
            }
        }
        if (centers.isEmpty()) {
            return centers;
        }
        centers.sort(Integer::compareTo);
        if (centers.size() >= 5) {
            int reference = centers.get((centers.size() - 1) / 2);
            int bestStart = 0;
            long bestScore = Long.MAX_VALUE;
            for (int start = 0; start + 5 <= centers.size(); start++) {
                int mid = (centers.get(start) + centers.get(start + 4)) / 2;
                int span = centers.get(start + 4) - centers.get(start);
                long score = 4L * Math.abs(mid - reference) + Math.abs(span - 4L * spacing);
                if (score < bestScore) {
                    bestScore = score;
                    bestStart = start;
                }
            }
            return new ArrayList<>(centers.subList(bestStart, bestStart + 5));
        }
        List<Integer> padded = new ArrayList<>(centers);
        int last = centers.get(centers.size() - 1);
        while (padded.size() < 5) {
            last += spacing;
            padded.add(last);
        }
        return padded;
    }

    private static List<Car> cars(List<OcrWord> words, Set<String> known) {
        List<Car> candidates = new ArrayList<>();
        for (OcrWord word : words) {
            String value = carValue(word.text());
            if (value != null) {
                candidates.add(new Car(value, word));
            }
        }
        if (candidates.isEmpty()) {
            return candidates;
        }
        // 日期时间列里的“074647”这类时间片段也是 6 位数字，必须靠列来区分：
        // 车号列是一整列等宽、字宽几乎一致的 6 位数字，并且右侧紧贴车型列。
        List<Car> column = mostNumberLikeColumn(candidates, words, known);
        if (column.isEmpty()) {
            column = candidates;
        }
        column.sort(Comparator.comparingInt(car -> car.word.centerY()));
        int tolerance = Math.max(6, Math.round(medianCarHeight(column) * 0.5f));
        List<Car> unique = new ArrayList<>();
        for (Car car : column) {
            boolean sameRow = false;
            for (Car existing : unique) {
                if (Math.abs(existing.word.centerY() - car.word.centerY()) <= tolerance) {
                    sameRow = true;
                    break;
                }
            }
            if (!sameRow) {
                unique.add(car);
            }
        }
        return unique;
    }

    /**
     * 按 x 聚簇成候选列，选出真正的车号列。
     *
     * <p>车号列和右上角日期时间列里的 6 位时间片段（074647、121607）形状完全一样，
     * 只看数字本身分不开，只能看版面：</p>
     * <ul>
     *   <li>车号列右侧紧贴着车型列，时间列右侧还隔着车号列，够不到车型；</li>
     *   <li>时间片段按“时:分:秒”读一定合法，车号（57:08:10）则不合法。</li>
     * </ul>
     * <p>两条证据一起打分，谁分高选谁。</p>
     */
    private static List<Car> mostNumberLikeColumn(List<Car> candidates, List<OcrWord> words,
                                                  Set<String> known) {
        List<Car> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator.comparingInt(car -> car.word().centerX()));
        int tolerance = Math.max(30, medianCarHeight(candidates) * 2);
        List<List<Car>> columns = new ArrayList<>();
        List<Car> current = null;
        int currentCenter = 0;
        for (Car car : sorted) {
            if (current == null || car.word().centerX() - currentCenter > tolerance) {
                current = new ArrayList<>();
                columns.add(current);
                currentCenter = car.word().centerX();
            }
            current.add(car);
        }
        List<OcrWord> modelWords = modelCandidates(words, known);
        boolean debug = Boolean.getBoolean("hmi.debug");
        List<Car> best = new ArrayList<>();
        double bestScore = -Double.MAX_VALUE;
        for (List<Car> column : columns) {
            // 车号列的字框宽度几乎一样，和车型列粘在一起的（57098088）会宽出一截。
            // 用中位宽度先剔掉这类离群项，再判断这一列像不像车号列，
            // 否则一个 1.5 倍宽的粘连框就能把整列否掉。
            int medianWidth = medianWidth(column);
            List<Car> core = new ArrayList<>();
            for (Car car : column) {
                if (Math.abs(car.word().width() - medianWidth) <= medianWidth * 0.25) {
                    core.add(car);
                }
            }
            if (core.size() < 3) {
                continue;
            }
            double spread = widthVariance(core);
            if (spread > 0.12) {
                continue;
            }
            int left = Integer.MAX_VALUE;
            int right = 0;
            for (Car car : core) {
                left = Math.min(left, car.word().left());
                right = Math.max(right, car.word().right());
            }
            int width = Math.max(1, right - left);
            int aligned = 0;
            int nearestGap = Integer.MAX_VALUE;
            for (Car car : core) {
                int rowGap = Integer.MAX_VALUE;
                for (OcrWord model : modelWords) {
                    if (model.left() <= right) {
                        continue;
                    }
                    int dx = model.left() - right;
                    if (dx > width * 4.5f) {
                        continue;
                    }
                    int dy = Math.abs(model.centerY() - car.word().centerY());
                    if (dy > Math.max(car.word().height(), model.height())) {
                        continue;
                    }
                    rowGap = Math.min(rowGap, dx);
                }
                if (rowGap < Integer.MAX_VALUE) {
                    aligned++;
                    nearestGap = Math.min(nearestGap, rowGap);
                }
            }
            double modelRatio = aligned / (double) core.size();
            double gapPenalty = nearestGap == Integer.MAX_VALUE
                    ? 2.0 : Math.min(2.0, nearestGap / (double) width);
            double clockRatio = clockRatio(core);
            double score = modelRatio * 6 - clockRatio * 4 - gapPenalty - spread
                    + Math.min(core.size(), 6) * 0.1;
            if (debug) {
                System.out.println("column x=" + currentCenter + " size=" + column.size()
                        + " core=" + core.size() + " model=" + aligned + " clock=" + clockRatio
                        + " gap=" + nearestGap + " spread=" + String.format(Locale.ROOT, "%.3f", spread)
                        + " score=" + String.format(Locale.ROOT, "%.2f", score));
            }
            if (score > bestScore) {
                bestScore = score;
                best = column;
            }
        }
        return best;
    }

    private static int medianWidth(List<Car> column) {
        List<Integer> values = new ArrayList<>();
        for (Car car : column) {
            values.add(car.word().width());
        }
        return median(values);
    }

    /** 列里被识别成“合法时刻”的比例，用来认定日期时间列。 */
    private static double clockRatio(List<Car> column) {
        if (column.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (Car car : column) {
            if (looksLikeClock(car.value())) {
                count++;
            }
        }
        return count / (double) column.size();
    }

    /** 6 位数字刚好是合法的时:分:秒（00~23:00~59:00~59）。 */
    private static boolean looksLikeClock(String value) {
        if (value == null || value.length() != 6) {
            return false;
        }
        try {
            int hour = Integer.parseInt(value.substring(0, 2));
            int minute = Integer.parseInt(value.substring(2, 4));
            int second = Integer.parseInt(value.substring(4, 6));
            return hour <= 23 && minute <= 59 && second <= 59;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static double widthVariance(List<Car> column) {
        double mean = 0;
        for (Car car : column) {
            mean += car.word.width();
        }
        mean /= column.size();
        if (mean <= 0) {
            return 1;
        }
        double variance = 0;
        for (Car car : column) {
            double diff = (car.word.width() - mean) / mean;
            variance += diff * diff;
        }
        return Math.sqrt(variance / column.size());
    }

    private static List<OcrWord> modelCandidates(List<OcrWord> words, Set<String> known) {
        List<OcrWord> candidates = new ArrayList<>();
        for (OcrWord word : words) {
            if (carValue(word.text()) != null) {
                continue;
            }
            String alnum = normalizeCode(word.text());
            if (alnum.length() < 2 || alnum.length() > 6) {
                continue;
            }
            if (isDateLike(word.text()) || !isModelValue(alnum, known)) {
                continue;
            }
            candidates.add(word);
        }
        return candidates;
    }

    private static List<Column> clusterColumns(List<OcrWord> cells) {
        if (cells.isEmpty()) {
            return new ArrayList<>();
        }
        List<OcrWord> sorted = new ArrayList<>(cells);
        sorted.sort(Comparator.comparingInt(OcrWord::centerX));
        int tolerance = Math.max(28, medianWordHeight(sorted) * 2);
        List<Column> columns = new ArrayList<>();
        Column current = null;
        for (OcrWord cell : sorted) {
            if (current == null || cell.centerX() - current.centerX > tolerance) {
                current = new Column();
                columns.add(current);
            }
            current.add(cell);
        }
        return columns;
    }

    private static Column chooseModelColumn(List<Column> columns, int carColumnX, Set<String> known) {
        Column best = null;
        int bestScore = 0;
        for (Column column : columns) {
            if (column.centerX <= carColumnX) {
                continue;
            }
            int strong = 0;
            int pattern = 0;
            for (OcrWord cell : column.cells) {
                String alnum = normalizeCode(cell.text());
                if (known.contains(alnum)) {
                    strong++;
                }
                if (MODEL_DIGITS.matcher(alnum).matches() || MODEL_E_CODE.matcher(alnum).matches()) {
                    pattern++;
                }
            }
            int score = strong * 4 + pattern;
            if (score > bestScore) {
                bestScore = score;
                best = column;
            }
        }
        return bestScore >= 2 ? best : null;
    }

    private static boolean isModelValue(String alnum, Set<String> known) {
        if (known.contains(alnum)) {
            return true;
        }
        if (IGNORED.contains(alnum)) {
            return false;
        }
        return MODEL_DIGITS.matcher(alnum).matches() || MODEL_E_CODE.matcher(alnum).matches();
    }

    /** 归一化成 6 位车号，顺手修 O/0、I/1、S/5、B/8、Z/2、G/6 这类形近字母。 */
    /** 从一段文本里提取 6 位车号（O/0、S/5 等形近字已归一），提取不到返回 null。 */
    static String carValue(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        boolean hasSeparator = text.contains("/") || text.contains(":")
                || text.contains("-") || text.contains(".");
        String alnum = text.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
        // 车号列和车型列挨得近时，OCR 常把两列粘成一串（570980 + 88 -> 57098088），
        // 这时取前 6 位仍然是对的；但日期列（20261216…）看起来也是长串数字，
        // 必须先按日期形状排除掉，否则日期会被当车号。
        if (!hasSeparator && DIGITS_ONLY.matcher(alnum).matches() && alnum.length() > 6) {
            return DATE_LIKE.matcher(alnum).matches() ? null : alnum.substring(0, 6);
        }
        if (!hasSeparator && alnum.length() == 6) {
            StringBuilder builder = new StringBuilder();
            for (char ch : alnum.toCharArray()) {
                Character digit = digitFor(ch);
                if (digit == null) {
                    builder = null;
                    break;
                }
                builder.append(digit);
            }
            if (builder != null && DIGITS_ONLY.matcher(builder).matches()) {
                return builder.toString();
            }
        }
        Matcher matcher = SIX_DIGITS.matcher(text);
        return matcher.find() ? matcher.group(1) : null;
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

    private static String inlineModel(String lineText, String carNumber, Set<String> known) {
        String text = lineText == null ? "" : lineText;
        int index = text.indexOf(carNumber);
        if (index < 0) {
            return "";
        }
        String rest = text.substring(index + carNumber.length());
        for (String token : rest.split("[^A-Z0-9]+")) {
            if (token.length() < 2 || token.length() > 6) {
                continue;
            }
            if (isModelValue(token, known)) {
                return token;
            }
        }
        return "";
    }

    /** 识别值与已知车型码只差一位时，吸附到已知车型码上。 */
    static String snapToKnown(String value, Set<String> known) {
        if (value.isEmpty() || known.isEmpty() || known.contains(value)) {
            return value;
        }
        String best = null;
        int bestDistance = 2;
        for (String code : known) {
            if (Math.abs(code.length() - value.length()) > 1) {
                continue;
            }
            int distance = editDistance(value, code);
            if (distance < bestDistance) {
                bestDistance = distance;
                best = code;
            }
        }
        return bestDistance <= 1 && best != null ? best : value;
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

    private static Set<String> normalizeKnown(Set<String> knownCodes) {
        Set<String> known = new HashSet<>();
        if (knownCodes != null) {
            for (String code : knownCodes) {
                String normalized = normalizeCode(code);
                if (!normalized.isEmpty()) {
                    known.add(normalized);
                }
            }
        }
        return known;
    }

    private static float medianGap(List<Car> cars) {
        List<Integer> gaps = new ArrayList<>();
        for (int i = 1; i < cars.size(); i++) {
            int gap = cars.get(i).word.centerY() - cars.get(i - 1).word.centerY();
            if (gap > 3) {
                gaps.add(gap);
            }
        }
        if (gaps.isEmpty()) {
            return Math.max(12f, medianCarHeight(cars) * 1.7f);
        }
        gaps.sort(Integer::compareTo);
        float median = gaps.get(gaps.size() / 2);
        List<Integer> real = new ArrayList<>();
        for (Integer gap : gaps) {
            if (gap >= median * 0.6f) {
                real.add(gap);
            }
        }
        if (!real.isEmpty()) {
            median = real.get(real.size() / 2);
        }
        if (cars.size() >= 3) {
            int span = cars.get(cars.size() - 1).word.centerY() - cars.get(0).word.centerY();
            float average = span / (float) (cars.size() - 1);
            if (average >= median * 0.85f && average <= median * 1.5f) {
                return average;
            }
        }
        return median;
    }

    private static int medianCarHeight(List<Car> cars) {
        List<Integer> values = new ArrayList<>();
        for (Car car : cars) {
            values.add(car.word.height());
        }
        return median(values);
    }

    private static int medianWordHeight(List<OcrWord> words) {
        List<Integer> values = new ArrayList<>();
        for (OcrWord word : words) {
            values.add(word.height());
        }
        return median(values);
    }

    private static int median(List<Integer> values) {
        if (values.isEmpty()) {
            return 1;
        }
        values.sort(Integer::compareTo);
        return Math.max(1, values.get(values.size() / 2));
    }

    private static int medianCenterX(List<Car> cars) {
        List<Integer> values = new ArrayList<>();
        for (Car car : cars) {
            values.add(car.word.centerX());
        }
        return median(values);
    }

    private static boolean isDateLike(String raw) {
        String text = raw == null ? "" : raw;
        return text.contains("/") || text.contains(":") || text.contains("-");
    }

    private static String normalizeCode(String text) {
        return text == null ? "" : text.toUpperCase(Locale.ROOT)
                .replace('，', ' ').replace(',', ' ')
                .replace('｜', ' ').replace('|', ' ')
                .replaceAll("[^A-Z0-9]", "");
    }

    private record Car(String value, OcrWord word) {
    }

    private static final class Column {
        final List<OcrWord> cells = new ArrayList<>();
        int centerX;

        void add(OcrWord cell) {
            if (cells.isEmpty()) {
                centerX = cell.centerX();
            } else {
                centerX = (centerX * cells.size() + cell.centerX()) / (cells.size() + 1);
            }
            cells.add(cell);
        }
    }

    /** 一行识别结果；centerY/height/carLeft/carRight 只在服务端做逐格重识别时用。 */
    record Row(String carNumber, String modelValue, int centerY, int height,
               int carLeft, int carRight) {
    }
}


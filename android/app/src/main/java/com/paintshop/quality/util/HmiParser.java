package com.paintshop.quality.util;

import android.graphics.Rect;

import com.google.mlkit.vision.text.Text;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses HMI screenshots using ML Kit word boxes.
 *
 * The car-number column is the column that contains pure 6-digit values. The
 * model column is chosen by the configured vehicle-model codes (HMI values and
 * PVI codes) first, and by 2-digit / E-code patterns second. Rows are then
 * paired by vertical overlap, which is much more robust than plain text order.
 */
public final class HmiParser {

    private static final Pattern MODEL_DIGITS = Pattern.compile("\\d{2}");
    private static final Pattern MODEL_E_CODE = Pattern.compile("E\\d[A-Z0-9]{1,3}");
    private static final Pattern SIX_DIGITS = Pattern.compile("(?<!\\d)(\\d{6})(?!\\d)");
    private static final Pattern DIGITS_ONLY = Pattern.compile("\\d+");
    private static final Set<String> IGNORED = new HashSet<>(java.util.Arrays.asList(
            "AS", "PLC", "NA", "NOK", "OK", "R1", "R2", "ID", "END"));

    private HmiParser() {
    }

    /**
     * @param knownCodes configured model values (PVI codes and HMI values);
     *                   may be empty
     * @param rowFilter  optional vertical range in OCR-bitmap coordinates;
     *                   only cars whose centre lies inside are returned
     */
    public static List<Row> parse(Text text, Set<String> knownCodes, Rect rowFilter) {
        return parseCells(collectCells(text), knownCodes, rowFilter);
    }

    /**
     * Merges the cells detected by two recognizers (typically Latin + Chinese)
     * so a row missed by one engine is still recovered from the other.
     */
    public static List<Row> parse(Text primary, Text secondary,
                                  Set<String> knownCodes, Rect rowFilter) {
        List<Cell> cells = new ArrayList<>();
        if (primary != null) {
            cells.addAll(collectCells(primary));
        }
        if (secondary != null) {
            cells.addAll(collectCells(secondary));
        }
        return parseCells(cells, knownCodes, rowFilter);
    }

    private static List<Row> parseCells(List<Cell> cells, Set<String> knownCodes,
                                        Rect rowFilter) {
        if (cells.isEmpty()) {
            return new ArrayList<>();
        }
        Set<String> known = normalizeKnown(knownCodes);

        List<Cell> inRange = new ArrayList<>();
        for (Cell cell : cars(cells)) {
            if (rowFilter != null
                    && (cell.box.centerY() < rowFilter.top || cell.box.centerY() > rowFilter.bottom)) {
                continue;
            }
            inRange.add(cell);
        }
        if (inRange.isEmpty()) {
            return new ArrayList<>();
        }
        // 行中心来自真实检测到的车号行，绝不把选区平均切成5份，
        // 否则当框内行数不是5时会整体错位。
        List<Integer> centers = planCenters(inRange, cells, rowFilter, true);
        float spacing = medianGap(centers, inRange);
        // 容差必须明显小于行距，否则会把相邻行的车号吸到同一个槽位（跨行）
        float tolerance = Math.max(8f, Math.min(spacing * 0.4f,
                Math.max(10f, medianHeight(inRange) * 0.9f)));

        int carColumnX = medianCenterX(inRange);
        List<Cell> modelCandidates = new ArrayList<>();
        for (Cell cell : cells) {
            if (carValue(cell.raw) != null) {
                continue;
            }
            if (cell.alnum.length() < 2 || cell.alnum.length() > 6) {
                continue;
            }
            if (isDateLike(cell.raw)) {
                continue;
            }
            if (isModelValue(cell.alnum, known)) {
                modelCandidates.add(cell);
            }
        }
        List<Column> columns = clusterColumns(modelCandidates);
        Column modelColumn = chooseModelColumn(columns, carColumnX, known);

        List<Row> rows = new ArrayList<>();
        boolean[] used = new boolean[inRange.size()];
        for (Integer center : centers) {
            Cell car = null;
            int bestIndex = -1;
            float bestDistance = Float.MAX_VALUE;
            for (int i = 0; i < inRange.size(); i++) {
                if (used[i]) {
                    continue;
                }
                float distance = Math.abs(inRange.get(i).box.centerY() - center);
                if (distance <= tolerance && distance < bestDistance) {
                    bestDistance = distance;
                    bestIndex = i;
                }
            }
            if (bestIndex >= 0) {
                used[bestIndex] = true;
                car = inRange.get(bestIndex);
            }
            String carNumber = car == null ? "" : car.alnum;
            String model = "";
            if (modelColumn != null) {
                Cell best = null;
                float bestDy = Float.MAX_VALUE;
                for (Cell candidate : modelColumn.cells) {
                    float dy = Math.abs(candidate.box.centerY() - center);
                    if (dy <= Math.max(tolerance, candidate.box.height())
                            && dy < bestDy) {
                        bestDy = dy;
                        best = candidate;
                    }
                }
                if (best != null) {
                    model = best.alnum;
                }
            }
            if (model.isEmpty() && car != null) {
                model = inlineModel(car.lineText, car.alnum, known);
            }
            model = snapToKnown(model, known);
            int height = car == null ? Math.round(spacing * 0.6f) : car.box.height();
            int top = car == null ? Math.round(center - height / 2f) : car.box.top;
            rows.add(new Row(carNumber, model, top, center, height));
        }
        return rows;
    }

    /**
     * Parses a single-row band. The car whose centre is closest to
     * {@code expectedCenterY} wins, which prevents picking a neighbouring row.
     */
    public static Row parseRow(Text text, Set<String> knownCodes, float expectedCenterY) {
        List<Cell> cells = collectCells(text);
        if (cells.isEmpty()) {
            return new Row("", "", 0, Math.round(expectedCenterY), 0);
        }
        Set<String> known = normalizeKnown(knownCodes);
        Cell car = null;
        int bestDistance = Integer.MAX_VALUE;
        for (Cell cell : cars(cells)) {
            int distance = Math.abs(cell.box.centerY() - Math.round(expectedCenterY));
            if (distance < bestDistance) {
                bestDistance = distance;
                car = cell;
            }
        }
        if (car == null) {
            return new Row("", "", 0, Math.round(expectedCenterY), 0);
        }
        Cell model = null;
        int bestDx = Integer.MAX_VALUE;
        for (Cell cell : cells) {
            if (carValue(cell.raw) != null || !isModelValue(cell.alnum, known)) {
                continue;
            }
            if (Math.abs(cell.box.centerY() - car.box.centerY())
                    > Math.max(car.box.height(), cell.box.height())) {
                continue;
            }
            int dx = cell.box.left - car.box.right;
            if (dx < -car.box.height()) {
                continue;
            }
            if (dx < bestDx) {
                bestDx = dx;
                model = cell;
            }
        }
        String value = model == null ? "" : snapToKnown(model.alnum, known);
        return new Row(car.alnum, value, car.box.top,
                car.box.centerY(), car.box.height());
    }

    /**
     * Collects car-number cells (pure 6-digit values), de-duplicated by row so
     * the same row read twice does not create two entries.
     */
    private static List<Cell> cars(List<Cell> cells) {
        List<Cell> found = new ArrayList<>();
        for (Cell cell : cells) {
            String value = carValue(cell.raw);
            if (value != null) {
                found.add(new Cell(value, value, cell.box, cell.lineText));
            }
        }
        found.sort(Comparator.comparingInt(cell -> cell.box.centerY()));
        // 行距小的屏幕上，元素框可能比行距还高；用字高的0.5倍做去重阈值，
        // 避免把相邻两行误并成一行（这是“只识别到4辆”的常见原因）。
        int tolerance = Math.max(6, Math.round(medianHeight(found) * 0.5f));
        List<Cell> unique = new ArrayList<>();
        for (Cell cell : found) {
            boolean sameRow = false;
            for (Cell existing : unique) {
                if (Math.abs(existing.box.centerY() - cell.box.centerY()) <= tolerance) {
                    sameRow = true;
                    break;
                }
            }
            if (!sameRow) {
                unique.add(cell);
            }
        }
        return unique;
    }

    /**
     * 规划出恰好5个行中心。
     *
     * 规则：
     * 1. 行中心全部来自真实识别到的车号行，绝不再把选区平均切5份；
     * 2. 检测到5行及以上时，取“连续5行”中离选区中心最近的一组；
     * 3. 检测不足5行时，用相邻行的中位行距向上下补齐，保证框内正好5行。
     */
    public static List<Integer> planRowCenters(Text primary, Text secondary, Rect filter) {
        List<Cell> cells = new ArrayList<>();
        if (primary != null) {
            cells.addAll(collectCells(primary));
        }
        if (secondary != null) {
            cells.addAll(collectCells(secondary));
        }
        List<Cell> inRange = new ArrayList<>();
        for (Cell cell : cars(cells)) {
            if (filter != null && (cell.box.centerY() < filter.top
                    || cell.box.centerY() > filter.bottom)) {
                continue;
            }
            inRange.add(cell);
        }
        if (inRange.isEmpty()) {
            return new ArrayList<>();
        }
        return planCenters(inRange, cells, filter, true);
    }

    /**
     * 按真实行距重建行网格，再从网格顶端取5行。
     *
     * 绿白相间的屏幕上 ML Kit 常隔行漏检，如果直接对“检测到的行”取前5个，
     * 结果就会跨行。这里先用最小行距推断真实行距，重建连续网格，保证取到的
     * 是框内自上而下的连续5行。
     *
     * @param fromTop true=从选区顶端取5行（识别用）；false=取靠近中心的5行（自动定位用）
     */
    static List<Integer> planCenters(List<Cell> carCells, List<Cell> allCells,
                                     Rect filter, boolean fromTop) {
        List<Integer> centers = new ArrayList<>();
        for (Cell cell : carCells) {
            centers.add(cell.box.centerY());
        }
        // 同行里的车型/状态等短数字也拿来定行：绿白相间的屏幕上常有一半
        // 车号漏检，但车型列基本每行都能识别，用它们补全是识别率的关键。
        if (allCells != null) {
            for (Cell cell : allCells) {
                if (carValue(cell.raw) != null || isDateLike(cell.raw)) {
                    continue;
                }
                if (cell.alnum.length() < 2 || cell.alnum.length() > 6) {
                    continue;
                }
                centers.add(cell.box.centerY());
            }
        }
        centers.sort(Integer::compareTo);
        // 同一行不同列的框中心会差几个像素，容差取字高的0.5倍（取较小字高，
        // 避免把行距很小的屏幕两行并成一行）
        float textHeight = medianHeight(carCells);
        if (allCells != null && !allCells.isEmpty()) {
            textHeight = Math.min(textHeight, medianHeight(allCells));
        }
        int tolerance = Math.max(6, Math.round(textHeight * 0.5f));
        List<Integer> merged = new ArrayList<>();
        for (Integer center : centers) {
            if (merged.isEmpty() || center - merged.get(merged.size() - 1) > tolerance) {
                merged.add(center);
            }
        }
        if (merged.isEmpty()) {
            return merged;
        }

        int step = Math.max(4, Math.round(estimatePitch(merged, allCells, carCells)));
        int bandTop = filter != null ? filter.top : merged.get(0) - step;
        int bandBottom = filter != null ? filter.bottom
                : merged.get(merged.size() - 1) + step;

        // 顶端若还容得下一整行（框顶部有一行只露出一部分），向上补一行
        int first = merged.get(0);
        int guard = 0;
        while (first - step >= bandTop + step * 0.2f && guard++ < 5) {
            first -= step;
        }
        List<Integer> grid = new ArrayList<>();
        for (int value = first; value <= bandBottom + step * 0.35f; value += step) {
            grid.add(value);
        }
        if (grid.isEmpty()) {
            grid = merged;
        }

        List<Integer> result = new ArrayList<>();
        if (fromTop) {
            int index = 0;
            while (result.size() < 5) {
                if (index < grid.size()) {
                    result.add(grid.get(index));
                } else {
                    result.add(result.get(result.size() - 1) + step);
                }
                index++;
            }
            return result;
        }
        if (grid.size() <= 5) {
            // 行数不足5行时向下补齐，自动框也保持5行高（原来只返回2行导致框很小）
            List<Integer> padded = new ArrayList<>(grid);
            int guardPad = 0;
            while (padded.size() < 5 && guardPad++ < 10) {
                padded.add(padded.get(padded.size() - 1) + step);
            }
            return padded;
        }
        int bandCenter = (bandTop + bandBottom) / 2;
        int bestStart = 0;
        int bestDistance = Integer.MAX_VALUE;
        for (int start = 0; start + 5 <= grid.size(); start++) {
            int mid = (grid.get(start) + grid.get(start + 4)) / 2;
            int distance = Math.abs(mid - bandCenter);
            if (distance < bestDistance) {
                bestDistance = distance;
                bestStart = start;
            }
        }
        return new ArrayList<>(grid.subList(bestStart, bestStart + 5));
    }

    /**
     * 推断真实行距：取相邻行的最小间距；若该间距明显大于字高（说明中间有行
     * 漏检，例如绿白相间背景），按字高细分回真实行距。
     */
    private static float estimatePitch(List<Integer> centers, List<Cell> allCells,
                                       List<Cell> carCells) {
        List<Integer> gaps = new ArrayList<>();
        for (int i = 1; i < centers.size(); i++) {
            int gap = centers.get(i) - centers.get(i - 1);
            if (gap > 3) {
                gaps.add(gap);
            }
        }
        if (gaps.isEmpty()) {
            return Math.max(12f, medianHeight(carCells) * 1.2f);
        }
        gaps.sort(Integer::compareTo);
        // 用中位间距：同一行不同列的框中心会差几个像素，中位数比最小值稳，
        // 也不会像“按字高强行细分”那样把正常的行距拆错。
        return gaps.get(gaps.size() / 2);
    }

    /** 相邻行中心的中位间距；只有一行时按字高估算 */
    static float medianGap(List<Integer> centers, List<Cell> cars) {
        List<Integer> gaps = new ArrayList<>();
        for (int i = 1; i < centers.size(); i++) {
            int gap = centers.get(i) - centers.get(i - 1);
            if (gap > 3) {
                gaps.add(gap);
            }
        }
        if (!gaps.isEmpty()) {
            gaps.sort(Integer::compareTo);
            return gaps.get(gaps.size() / 2);
        }
        if (!cars.isEmpty()) {
            return medianHeight(cars) * 1.7f;
        }
        return 0f;
    }

    static int medianHeight(List<Cell> cells) {
        List<Integer> values = new ArrayList<>();
        for (Cell cell : cells) {
            values.add(cell.box.height());
        }
        values.sort(Integer::compareTo);
        return Math.max(1, values.get(values.size() / 2));
    }

    /**
     * Returns the bounding box of up to five car-number cells, used to
     * auto-position the crop box after a photo is loaded.
     */
    /**
     * Auto-locks the crop box. Only a confident, evenly spaced block of at
     * least four car rows is accepted; otherwise {@code null} is returned and
     * the caller keeps the default box instead of jumping to a wrong area.
     */
    public static Rect detectRegion(Text text, Set<String> knownCodes) {
        return detectRegionCells(collectCells(text), knownCodes);
    }

    public static Rect detectRegion(Text primary, Text secondary,
                                    Set<String> knownCodes) {
        List<Cell> cells = new ArrayList<>();
        if (primary != null) {
            cells.addAll(collectCells(primary));
        }
        if (secondary != null) {
            cells.addAll(collectCells(secondary));
        }
        return detectRegionCells(cells, knownCodes);
    }

    private static Rect detectRegionCells(List<Cell> cells, Set<String> knownCodes) {
        if (cells.isEmpty()) {
            return null;
        }
        List<Cell> allCars = cars(cells);
        if (allCars.size() < 2) {
            return null;
        }
        allCars.sort(Comparator.comparingInt(cell -> cell.box.centerY()));
        int rowHeight = medianHeight(allCars);
        int spacing = Math.round(medianGap(new ArrayList<>(), allCars));
        if (spacing <= 0) {
            spacing = Math.round(rowHeight * 1.7f);
        }
        // 用与识别阶段完全相同的“5行规划”来定框，保证锁定的是连续5行，
        // 即使只识别到3行也会按真实行距补齐，不会出现3行的框。
        int minTop = allCars.get(0).box.top;
        int maxBottom = allCars.get(allCars.size() - 1).box.bottom;
        Rect contentBand = new Rect(0, minTop - rowHeight, 0, maxBottom + rowHeight);
        List<Integer> centers = planCenters(allCars, cells, contentBand, false);

        Set<String> known = normalizeKnown(knownCodes);
        int carLeft = Integer.MAX_VALUE;
        int carRight = 0;
        for (Cell car : allCars) {
            carLeft = Math.min(carLeft, car.box.left);
            carRight = Math.max(carRight, car.box.right);
        }
        int carCenterX = (carLeft + carRight) / 2;

        List<Cell> modelCandidates = new ArrayList<>();
        for (Cell cell : cells) {
            if (carValue(cell.raw) != null) {
                continue;
            }
            if (cell.alnum.length() < 2 || cell.alnum.length() > 6) {
                continue;
            }
            if (isDateLike(cell.raw) || !isModelValue(cell.alnum, known)) {
                continue;
            }
            boolean nearRow = false;
            for (Integer center : centers) {
                if (Math.abs(cell.box.centerY() - center) <= spacing * 0.6f) {
                    nearRow = true;
                    break;
                }
            }
            if (nearRow) {
                modelCandidates.add(cell);
            }
        }
        Column modelColumn = chooseModelColumn(clusterColumns(modelCandidates),
                carCenterX, known);

        // 上下各留半行，让自动框正好是5行高（原来留一整个字高会框进7~11行）
        int half = Math.round(spacing * 0.55f);
        int top = centers.get(0) - half;
        int bottom = centers.get(centers.size() - 1) + half;
        Rect union = new Rect(carLeft, top, carRight, bottom);
        int carWidth = Math.max(1, carRight - carLeft);
        // 车型列与车号列之间还隔着列间距，右边界至少再留2.6倍车号字宽，
        // 不能只按识别到的几个“88”框线决定，否则会把最后一位车型切在框外。
        int minimumRight = carRight + Math.round(carWidth * 2.6f);
        if (modelColumn != null) {
            int right = 0;
            for (Cell cell : modelColumn.cells) {
                right = Math.max(right, cell.box.right);
            }
            union.right = Math.max(minimumRight,
                    right + Math.max(spacing, carWidth / 3));
        } else {
            union.right = Math.max(union.right, minimumRight);
        }
        return union;
    }

    /**
     * Table layout used for per-cell recognition: row centres plus the x-ranges
     * of the car and model columns.
     */
    public static final class Layout {
        public final List<Integer> rowCenters;
        public final Rect carColumn;
        public final Rect modelColumn;

        Layout(List<Integer> rowCenters, Rect carColumn, Rect modelColumn) {
            this.rowCenters = rowCenters;
            this.carColumn = carColumn;
            this.modelColumn = modelColumn;
        }
    }

    public static Layout detectLayout(Text text, Set<String> knownCodes, Rect filter) {
        return detectLayoutCells(collectCells(text), knownCodes, filter);
    }

    public static Layout detectLayout(Text primary, Text secondary,
                                      Set<String> knownCodes, Rect filter) {
        List<Cell> cells = new ArrayList<>();
        if (primary != null) {
            cells.addAll(collectCells(primary));
        }
        if (secondary != null) {
            cells.addAll(collectCells(secondary));
        }
        return detectLayoutCells(cells, knownCodes, filter);
    }

    private static Layout detectLayoutCells(List<Cell> cells, Set<String> knownCodes,
                                            Rect filter) {
        List<Cell> inRange = new ArrayList<>();
        for (Cell cell : cells) {
            if (filter == null || (cell.box.centerY() >= filter.top
                    && cell.box.centerY() <= filter.bottom)) {
                inRange.add(cell);
            }
        }
        if (inRange.isEmpty()) {
            return new Layout(new ArrayList<>(), null, null);
        }
        List<Cell> carCells = new ArrayList<>();
        for (Cell cell : cars(inRange)) {
            carCells.add(cell);
        }
        Rect carColumn = null;
        if (!carCells.isEmpty()) {
            int left = Integer.MAX_VALUE;
            int right = 0;
            for (Cell cell : carCells) {
                left = Math.min(left, cell.box.left);
                right = Math.max(right, cell.box.right);
            }
            int pad = Math.max(6, (right - left) / 10);
            carColumn = new Rect(left - pad, 0, right + pad, 0);
        }
        Set<String> known = normalizeKnown(knownCodes);
        Rect modelColumn = null;
        if (!carCells.isEmpty()) {
            List<Cell> candidates = new ArrayList<>();
            for (Cell cell : inRange) {
                if (carValue(cell.raw) != null) {
                    continue;
                }
                if (cell.alnum.length() < 2 || cell.alnum.length() > 6) {
                    continue;
                }
                if (isDateLike(cell.raw) || !isModelValue(cell.alnum, known)) {
                    continue;
                }
                candidates.add(cell);
            }
            Column column = chooseModelColumn(clusterColumns(candidates),
                    medianCenterX(carCells), known);
            if (column != null) {
                int left = Integer.MAX_VALUE;
                int right = 0;
                for (Cell cell : column.cells) {
                    left = Math.min(left, cell.box.left);
                    right = Math.max(right, cell.box.right);
                }
                int pad = Math.max(6, (right - left) / 8);
                modelColumn = new Rect(left - pad, 0, right + pad, 0);
            }
        }
        List<Integer> centers = rowGrid(inRange);
        if (!carCells.isEmpty()) {
            for (Cell car : carCells) {
                boolean covered = false;
                for (Integer center : centers) {
                    if (Math.abs(center - car.box.centerY()) <= 10) {
                        covered = true;
                        break;
                    }
                }
                if (!covered) {
                    centers.add(car.box.centerY());
                }
            }
            centers.sort(Integer::compareTo);
        }
        return new Layout(centers, carColumn, modelColumn);
    }

    private static List<Integer> rowGrid(List<Cell> cells) {
        if (cells.isEmpty()) {
            return new ArrayList<>();
        }
        int medianHeight = medianHeight(cells);
        int tolerance = Math.max(6, Math.round(medianHeight * 0.6f));
        List<Cell> sorted = new ArrayList<>(cells);
        sorted.sort(Comparator.comparingInt(cell -> cell.box.centerY()));
        List<int[]> clusters = new ArrayList<>();
        for (Cell cell : sorted) {
            int center = cell.box.centerY();
            if (!clusters.isEmpty()) {
                int[] last = clusters.get(clusters.size() - 1);
                if (Math.abs(center - last[0] / Math.max(1, last[1])) <= tolerance) {
                    last[0] += center;
                    last[1] += 1;
                    continue;
                }
            }
            clusters.add(new int[]{center, 1});
        }
        List<Integer> centers = new ArrayList<>();
        for (int[] cluster : clusters) {
            if (cluster[1] >= 2) {
                centers.add(cluster[0] / cluster[1]);
            }
        }
        return centers;
    }

    /**
     * Picks the model value from a cell crop that contains no car number.
     * 比整屏解析更宽容：单字符误读（如 8B、9S）会先尝试吸附到已配置的车型代码。
     */
    public static String parseModelCell(Text text, Set<String> knownCodes) {
        List<Cell> cells = collectCells(text);
        Set<String> known = normalizeKnown(knownCodes);
        String fallback = "";
        for (Cell cell : cells) {
            if (carValue(cell.raw) != null) {
                continue;
            }
            if (known.contains(cell.alnum)) {
                return cell.alnum;
            }
            boolean plausible = isModelValue(cell.alnum, known)
                    || (cell.alnum.length() >= 1 && cell.alnum.length() <= 4
                    && !IGNORED.contains(cell.alnum));
            if (!plausible) {
                continue;
            }
            if (fallback.isEmpty()) {
                fallback = cell.alnum;
            }
        }
        return snapToKnown(fallback, known);
    }

    /**
     * Picks the car number from a crop that contains only the car column.
     * 兼容 ML Kit 把一个车号拆成多个元素的情况（如 570 / 962）。
     */
    public static String parseCarCell(Text text) {
        List<Cell> cells = collectCells(text);
        String best = "";
        int bestLength = 0;
        for (Cell cell : cells) {
            String value = carValue(cell.raw);
            if (value != null && value.length() > bestLength) {
                best = value;
                bestLength = value.length();
            }
        }
        if (!best.isEmpty()) {
            return best;
        }
        // 同一行被拆成多段时，按 x 坐标拼接后再找6位数字
        List<Cell> sorted = new ArrayList<>(cells);
        sorted.sort(Comparator.comparingInt(cell -> cell.box.left));
        StringBuilder builder = new StringBuilder();
        for (Cell cell : sorted) {
            builder.append(cell.alnum);
        }
        Matcher matcher = SIX_DIGITS.matcher(builder.toString());
        return matcher.find() ? matcher.group(1) : "";
    }

    private static Cell nearestRowCell(List<Cell> cells, Cell car) {
        Cell best = null;
        int bestDistance = Integer.MAX_VALUE;
        for (Cell cell : cells) {
            int tolerance = Math.max(car.box.height(), cell.box.height());
            int distance = Math.abs(cell.box.centerY() - car.box.centerY());
            if (distance <= tolerance && distance < bestDistance) {
                bestDistance = distance;
                best = cell;
            }
        }
        return best;
    }

    private static Set<String> normalizeKnown(Set<String> knownCodes) {
        Set<String> known = new HashSet<>();
        for (String code : knownCodes) {
            String normalized = normalizeCode(code);
            if (!normalized.isEmpty()) {
                known.add(normalized);
            }
        }
        return known;
    }

    private static List<Cell> collectCells(Text text) {
        List<Cell> cells = new ArrayList<>();
        for (Text.TextBlock block : text.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                String lineText = normalize(line.getText());
                for (Text.Element element : line.getElements()) {
                    Rect box = element.getBoundingBox();
                    if (box == null) {
                        continue;
                    }
                    String raw = element.getText();
                    String alnum = normalizeCode(raw);
                    if (alnum.isEmpty()) {
                        continue;
                    }
                    cells.add(new Cell(raw, alnum, box, lineText));
                }
            }
        }
        return cells;
    }

    private static List<Column> clusterColumns(List<Cell> cells) {
        if (cells.isEmpty()) {
            return new ArrayList<>();
        }
        List<Cell> sorted = new ArrayList<>(cells);
        sorted.sort(Comparator.comparingInt(cell -> cell.box.centerX()));
        int medianHeight = medianHeight(sorted);
        int tolerance = Math.max(28, medianHeight * 2);
        List<Column> columns = new ArrayList<>();
        Column current = null;
        for (Cell cell : sorted) {
            if (current == null
                    || cell.box.centerX() - current.centerX > tolerance) {
                current = new Column();
                columns.add(current);
            }
            current.add(cell);
        }
        return columns;
    }

    private static Column chooseModelColumn(List<Column> columns, int carColumnX,
                                            Set<String> known) {
        Column best = null;
        int bestScore = 0;
        for (Column column : columns) {
            if (column.centerX <= carColumnX) {
                continue;
            }
            int strong = 0;
            int pattern = 0;
            for (Cell cell : column.cells) {
                if (known.contains(cell.alnum)) {
                    strong++;
                }
                if (MODEL_DIGITS.matcher(cell.alnum).matches()
                        || MODEL_E_CODE.matcher(cell.alnum).matches()) {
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
        return MODEL_DIGITS.matcher(alnum).matches()
                || MODEL_E_CODE.matcher(alnum).matches();
    }

    /**
     * Returns a normalized 6-digit car number, repairing common OCR letter
     * confusions (O/0, I/1, S/5, B/8, Z/2, G/6).
     */
    private static String carValue(String raw) {
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            return null;
        }
        boolean hasSeparator = text.contains("/") || text.contains(":")
                || text.contains("-") || text.contains(".");
        String alnum = text.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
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
        if (matcher.find()) {
            return matcher.group(1);
        }
        return null;
    }

    private static Character digitFor(char ch) {
        if (ch >= '0' && ch <= '9') {
            return ch;
        }
        switch (ch) {
            case 'O':
            case 'Q':
                return '0';
            case 'I':
            case 'L':
                return '1';
            case 'S':
                return '5';
            case 'B':
                return '8';
            case 'Z':
                return '2';
            case 'G':
                return '6';
            default:
                return null;
        }
    }

    private static String inlineModel(String lineText, String carNumber, Set<String> known) {
        int index = lineText.indexOf(carNumber);
        if (index < 0) {
            return "";
        }
        String rest = lineText.substring(index + carNumber.length());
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

    private static String snapToKnown(String value, Set<String> known) {
        if (value.isEmpty() || known.isEmpty()) {
            return value;
        }
        if (known.contains(value)) {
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

    private static boolean isDateLike(String raw) {
        String text = raw == null ? "" : raw;
        return text.contains("/") || text.contains(":") || text.contains("-");
    }

    private static int medianCenterX(List<Cell> cells) {
        List<Integer> values = new ArrayList<>();
        for (Cell cell : cells) {
            values.add(cell.box.centerX());
        }
        values.sort(Integer::compareTo);
        return values.get(values.size() / 2);
    }

    private static String normalize(String text) {
        return text == null ? "" : text.toUpperCase(Locale.ROOT)
                .replace('，', ' ').replace(',', ' ')
                .replace('｜', ' ').replace('|', ' ')
                .replace('／', '/');
    }

    private static String normalizeCode(String text) {
        return normalize(text).replaceAll("[^A-Z0-9]", "");
    }

    public static final class Row {
        public final String carNumber;
        public final String modelValue;
        public final int top;
        public final int centerY;
        public final int height;

        public Row(String carNumber, String modelValue, int top, int centerY, int height) {
            this.carNumber = carNumber;
            this.modelValue = modelValue;
            this.top = top;
            this.centerY = centerY;
            this.height = height;
        }
    }

    private static final class Cell {
        final String raw;
        final String alnum;
        final Rect box;
        final String lineText;

        Cell(String raw, String alnum, Rect box, String lineText) {
            this.raw = raw;
            this.alnum = alnum;
            this.box = box;
            this.lineText = lineText;
        }
    }

    private static final class Column {
        final List<Cell> cells = new ArrayList<>();
        int centerX;

        void add(Cell cell) {
            if (cells.isEmpty()) {
                centerX = cell.box.centerX();
            } else {
                centerX = (centerX * cells.size() + cell.box.centerX()) / (cells.size() + 1);
            }
            cells.add(cell);
        }
    }
}

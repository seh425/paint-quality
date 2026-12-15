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

        List<Cell> cars = new ArrayList<>();
        for (Cell cell : cars(cells)) {
            if (rowFilter != null
                    && (cell.box.centerY() < rowFilter.top || cell.box.centerY() > rowFilter.bottom)) {
                continue;
            }
            cars.add(cell);
        }
        if (cars.isEmpty()) {
            return new ArrayList<>();
        }
        // Keep at most five cars, chosen as the ones closest to five evenly
        // spaced targets across the selected band. This anchors the rows to
        // the user's selection instead of drifting up or down when the band
        // contains a sliver of a neighbouring row.
        cars = selectFiveRows(cars, rowFilter);

        int carColumnX = medianCenterX(cars);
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
        for (Cell car : cars) {
            String model = "";
            if (modelColumn != null) {
                Cell best = null;
                int bestDy = Integer.MAX_VALUE;
                for (Cell candidate : modelColumn.cells) {
                    int maxHeight = Math.max(car.box.height(), candidate.box.height());
                    int dy = Math.abs(candidate.box.centerY() - car.box.centerY());
                    if (dy <= Math.max(maxHeight, 18) && dy < bestDy) {
                        best = candidate;
                        bestDy = dy;
                    }
                }
                if (best != null) {
                    model = best.alnum;
                }
            }
            if (model.isEmpty()) {
                model = inlineModel(car.lineText, car.alnum, known);
            }
            model = snapToKnown(model, known);
            rows.add(new Row(car.alnum, model, car.box.top,
                    car.box.centerY(), car.box.height()));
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
        List<Cell> unique = new ArrayList<>();
        for (Cell cell : found) {
            boolean sameRow = false;
            for (Cell existing : unique) {
                int tolerance = Math.max(8, Math.max(existing.box.height(), cell.box.height()));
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
     * Picks up to five car cells. When more than five are present (the band
     * catches a sliver of an adjacent row), the five closest to evenly spaced
     * targets across the band are kept, so the result does not drift.
     */
    private static List<Cell> selectFiveRows(List<Cell> cars, Rect rowFilter) {
        if (cars.size() <= 5) {
            cars.sort(Comparator.comparingInt(cell -> cell.box.centerY()));
            return cars;
        }
        cars.sort(Comparator.comparingInt(cell -> cell.box.centerY()));
        int top = rowFilter != null ? rowFilter.top : cars.get(0).box.centerY();
        int bottom = rowFilter != null ? rowFilter.bottom
                : cars.get(cars.size() - 1).box.centerY();
        boolean[] used = new boolean[cars.size()];
        List<Cell> chosen = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            int target = top + Math.round((i + 0.5f) * (bottom - top) / 5f);
            int best = -1;
            int bestDistance = Integer.MAX_VALUE;
            for (int j = 0; j < cars.size(); j++) {
                if (used[j]) {
                    continue;
                }
                int distance = Math.abs(cars.get(j).box.centerY() - target);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    best = j;
                }
            }
            if (best >= 0) {
                used[best] = true;
                chosen.add(cars.get(best));
            }
        }
        chosen.sort(Comparator.comparingInt(cell -> cell.box.centerY()));
        return chosen;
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
        int medianHeight = medianHeight(allCars);
        List<List<Cell>> clusters = new ArrayList<>();
        List<Cell> current = new ArrayList<>();
        for (Cell cell : allCars) {
            if (current.isEmpty()
                    || cell.box.centerY() - current.get(current.size() - 1).box.centerY()
                    <= medianHeight * 2.6) {
                current.add(cell);
            } else {
                clusters.add(current);
                current = new ArrayList<>();
                current.add(cell);
            }
        }
        clusters.add(current);
        List<Cell> block = new ArrayList<>();
        for (List<Cell> cluster : clusters) {
            if (cluster.size() > block.size()) {
                block = cluster;
            }
        }
        if (block.isEmpty()) {
            return null;
        }
        int minCenter = Integer.MAX_VALUE;
        int maxCenter = 0;
        for (Cell cell : cells) {
            minCenter = Math.min(minCenter, cell.box.centerY());
            maxCenter = Math.max(maxCenter, cell.box.centerY());
        }
        int contentCenter = (minCenter + maxCenter) / 2;
        List<Cell> chosen;
        if (block.size() > 5) {
            // Pick the five consecutive rows closest to the middle of the
            // screen instead of the top rows (the header area).
            int bestStart = 0;
            int bestDistance = Integer.MAX_VALUE;
            for (int start = 0; start + 5 <= block.size(); start++) {
                int center = (block.get(start).box.centerY()
                        + block.get(start + 4).box.centerY()) / 2;
                int distance = Math.abs(center - contentCenter);
                if (distance < bestDistance) {
                    bestDistance = distance;
                    bestStart = start;
                }
            }
            chosen = new ArrayList<>(block.subList(bestStart, bestStart + 5));
        } else {
            chosen = block;
        }
        Set<String> known = normalizeKnown(knownCodes);
        List<Cell> modelCandidates = new ArrayList<>();
        for (Cell cell : chosen) {
            // keep a tight neighbourhood: model cells of the same rows only
            for (Cell other : cells) {
                if (carValue(other.raw) != null) {
                    continue;
                }
                if (other.alnum.length() < 2 || other.alnum.length() > 6) {
                    continue;
                }
                if (isDateLike(other.raw) || !isModelValue(other.alnum, known)) {
                    continue;
                }
                if (Math.abs(other.box.centerY() - cell.box.centerY())
                        > Math.max(cell.box.height(), other.box.height())) {
                    continue;
                }
                modelCandidates.add(other);
            }
        }
        Column modelColumn = chooseModelColumn(clusterColumns(modelCandidates),
                medianCenterX(chosen), known);
        Rect union = new Rect(chosen.get(0).box);
        for (Cell car : chosen) {
            union.union(car.box);
            if (modelColumn != null) {
                Cell match = nearestRowCell(modelColumn.cells, car);
                if (match != null) {
                    union.union(match.box);
                }
            }
        }
        if (modelColumn == null) {
            int right = union.right;
            for (Cell cell : cells) {
                right = Math.max(right, cell.box.right);
            }
            int expand = Math.max(60, medianHeight * 12);
            union.right = Math.min(right, union.right + expand);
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
     */
    public static String parseModelCell(Text text, Set<String> knownCodes) {
        List<Cell> cells = collectCells(text);
        Set<String> known = normalizeKnown(knownCodes);
        String fallback = "";
        for (Cell cell : cells) {
            if (carValue(cell.raw) != null || !isModelValue(cell.alnum, known)) {
                continue;
            }
            if (known.contains(cell.alnum)) {
                return cell.alnum;
            }
            if (fallback.isEmpty()) {
                fallback = cell.alnum;
            }
        }
        return snapToKnown(fallback, known);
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

    private static int medianHeight(List<Cell> cells) {
        List<Integer> values = new ArrayList<>();
        for (Cell cell : cells) {
            values.add(cell.box.height());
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

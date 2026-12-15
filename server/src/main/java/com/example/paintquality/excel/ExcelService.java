package com.example.paintquality.excel;

import com.example.paintquality.AppProperties;
import com.example.paintquality.common.ApiException;
import com.example.paintquality.record.InspectionStatus;
import com.example.paintquality.record.QualityRecord;
import com.example.paintquality.record.QualityRecordService;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.ClientAnchor;
import org.apache.poi.ss.usermodel.Comment;
import org.apache.poi.ss.usermodel.CreationHelper;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Drawing;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
public class ExcelService {

    private static final Logger log = LoggerFactory.getLogger(ExcelService.class);

    // Legacy layout (1-based rows / columns) of the bundled 密封线 template,
    // used as a fallback when a custom template does not expose the expected
    // header keywords.
    private static final int[] LEGACY_ROUND_START_ROWS = {6, 11, 16, 21, 26};
    private static final int[] LEGACY_CAR_COLUMNS = {3, 6};
    private static final int[] LEGACY_MODEL_COLUMNS = {4, 7};
    private static final int[] LEGACY_STATUS_COLUMNS = {5, 8};
    private static final int LEGACY_INSPECTOR_COLUMN = 11;
    private static final int LEGACY_DATE_ROW = 3;
    private static final int LEGACY_DATE_COLUMN = 1;

    /** 形如 7:00-9:00 的时间区间，用于识别每轮检查的起始行 */
    private static final Pattern TIME_RANGE = Pattern.compile("\\d{1,2}:\\d{2}");
    /** 形如 第一次/第一轮 的轮次标签 */
    private static final Pattern ROUND_LABEL = Pattern.compile("第[一二三四五1-5](次|轮)");

    private final QualityRecordService recordService;
    private final TemplateService templateService;
    private final Clock clock;
    private final Path exportDirectory;

    public ExcelService(QualityRecordService recordService, TemplateService templateService,
                        AppProperties properties, Clock clock) {
        this.recordService = recordService;
        this.templateService = templateService;
        this.clock = clock;
        this.exportDirectory = Paths.get(properties.getDataDir()).toAbsolutePath().normalize()
                .resolve("exports");
    }

    public List<LocalDate> availableDates() {
        return recordService.retainedDates();
    }

    public Path generate(LocalDate workDate, String area) {
        validateDate(workDate);
        List<QualityRecord> records = recordService.findDayEntities(workDate, area);
        Path temporary = null;
        try {
            Files.createDirectories(exportDirectory);
            Path target = exportDirectory.resolve(fileName(workDate, area));
            temporary = Files.createTempFile(exportDirectory, workDate + "-", ".xlsx");
            try (InputStream input = new ByteArrayInputStream(templateService.effectiveTemplate(area));
                 Workbook workbook = WorkbookFactory.create(input)) {
                Sheet sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
                if (sheet == null) {
                    throw ApiException.badRequest("当前模板缺少工作表");
                }
                Layout layout = Layout.detect(sheet);
                clearEntryCells(sheet, layout);
                writeDate(sheet, layout, workDate);
                for (QualityRecord record : records) {
                    writeRecord(workbook, sheet, layout, record);
                }
                writeSignatures(sheet, layout, records);
                try (OutputStream output = Files.newOutputStream(temporary)) {
                    workbook.write(output);
                }
            }
            moveReplacing(temporary, target);
            return target;
        } catch (ApiException exception) {
            throw exception;
        } catch (Exception exception) {
            log.error("Failed to generate Excel for {}", workDate, exception);
            throw new ApiException(HttpStatus.INTERNAL_SERVER_ERROR, "Excel生成失败");
        } finally {
            if (temporary != null) {
                try {
                    Files.deleteIfExists(temporary);
                } catch (IOException ignored) {
                    // Best-effort temporary file cleanup.
                }
            }
        }
    }

    private String fileName(LocalDate workDate, String area) {
        String target = area == null ? "" : area.trim();
        return target.isEmpty() ? workDate + ".xlsx" : target + "-" + workDate + ".xlsx";
    }

    private void validateDate(LocalDate workDate) {
        if (!availableDates().contains(workDate)) {
            throw ApiException.badRequest("只能导出最近7个有检查记录的日期");
        }
    }

    private void writeDate(Sheet sheet, Layout layout, LocalDate workDate) {
        Cell cell = cell(sheet, layout.dateRow, layout.dateColumn);
        cell.setCellValue(workDate.toString());
    }

    private void clearEntryCells(Sheet sheet, Layout layout) {
        for (int round = 0; round < layout.roundStartRows.length; round++) {
            int startRow = layout.roundStartRows[round];
            if (startRow < 0) {
                continue;
            }
            for (int offset = 0; offset < 5; offset++) {
                int rowNumber = startRow + offset;
                Row row = sheet.getRow(rowNumber - 1);
                if (row == null) {
                    continue;
                }
                for (int column : layout.entryColumns()) {
                    Cell cell = row.getCell(column - 1);
                    if (cell != null) {
                        cell.removeCellComment();
                        cell.setBlank();
                    }
                }
                if (offset == 0 && layout.inspectorColumn > 0) {
                    Cell cell = row.getCell(layout.inspectorColumn - 1);
                    if (cell != null) {
                        cell.removeCellComment();
                        cell.setBlank();
                    }
                }
            }
        }
    }

    private void writeRecord(Workbook workbook, Sheet sheet, Layout layout, QualityRecord record) {
        int roundIndex = record.getRoundNumber() - 1;
        if (roundIndex < 0 || roundIndex >= layout.roundStartRows.length
                || layout.roundStartRows[roundIndex] < 0) {
            return;
        }
        int rowNumber = layout.roundStartRows[roundIndex] + record.getVehiclePosition() - 1;
        int lineIndex = Math.min(Math.max(record.getLineNumber() - 1, 0),
                layout.carColumns.length - 1);
        int firstColumn = layout.carColumns[lineIndex];
        cell(sheet, rowNumber, firstColumn).setCellValue(record.getVehicleNumber());
        if (layout.modelColumns[lineIndex] > 0) {
            cell(sheet, rowNumber, layout.modelColumns[lineIndex])
                    .setCellValue(record.getVehicleModel());
        }
        int statusColumn = layout.statusColumns[lineIndex];
        if (statusColumn <= 0) {
            return;
        }
        Cell statusCell = cell(sheet, rowNumber, statusColumn);
        statusCell.removeCellComment();
        String statusText = record.getStatusText();
        if (statusText == null || statusText.isBlank()) {
            statusText = record.getStatus() == null ? "" : record.getStatus().name();
        }
        statusCell.setCellValue(statusText);
        if (statusText.contains("NOK") && record.getIssueNote() != null
                && !record.getIssueNote().isBlank()) {
            CreationHelper helper = workbook.getCreationHelper();
            ClientAnchor anchor = helper.createClientAnchor();
            anchor.setCol1(statusCell.getColumnIndex());
            anchor.setCol2(statusCell.getColumnIndex() + 2);
            anchor.setRow1(statusCell.getRowIndex());
            anchor.setRow2(statusCell.getRowIndex() + 3);
            Drawing<?> drawing = sheet.createDrawingPatriarch();
            Comment comment = drawing.createCellComment(anchor);
            comment.setString(helper.createRichTextString(record.getIssueNote()));
            comment.setAuthor("质量检查");
            statusCell.setCellComment(comment);
        }
    }

    private void writeSignatures(Sheet sheet, Layout layout, List<QualityRecord> records) {
        if (layout.inspectorColumn <= 0) {
            return;
        }
        for (int round = 1; round <= 5; round++) {
            final int roundNumber = round;
            int roundIndex = round - 1;
            if (roundIndex >= layout.roundStartRows.length
                    || layout.roundStartRows[roundIndex] < 0) {
                continue;
            }
            Set<String> inspectors = records.stream()
                    .filter(record -> record.getRoundNumber() == roundNumber)
                    .map(QualityRecord::getInspectorName)
                    .collect(Collectors.toCollection(TreeSet::new));
            cell(sheet, layout.roundStartRows[roundIndex], layout.inspectorColumn)
                    .setCellValue(String.join("、", inspectors));
        }
    }

    private Cell cell(Sheet sheet, int rowNumber, int columnNumber) {
        Row row = sheet.getRow(rowNumber - 1);
        if (row == null) {
            row = sheet.createRow(rowNumber - 1);
        }
        Cell cell = row.getCell(columnNumber - 1);
        return cell == null ? row.createCell(columnNumber - 1) : cell;
    }

    private void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /**
     * Column / row layout resolved by scanning the template for header keywords
     * (车号 / 车型 / 状态 / 检查者 / 顺序 / 时间 / 责任区域) and the round rows.
     * All numbers are 1-based to match the POI helper above. Missing entries
     * fall back to the bundled-template layout so exports never break.
     */
    private static final class Layout {
        final int[] roundStartRows;
        final int[] carColumns;
        final int[] modelColumns;
        final int[] statusColumns;
        final int inspectorColumn;
        final int dateRow;
        final int dateColumn;

        private Layout(int[] roundStartRows, int[] carColumns, int[] modelColumns,
                       int[] statusColumns, int inspectorColumn, int dateRow, int dateColumn) {
            this.roundStartRows = roundStartRows;
            this.carColumns = carColumns;
            this.modelColumns = modelColumns;
            this.statusColumns = statusColumns;
            this.inspectorColumn = inspectorColumn;
            this.dateRow = dateRow;
            this.dateColumn = dateColumn;
        }

        int[] entryColumns() {
            List<Integer> columns = new ArrayList<>();
            for (int value : carColumns) {
                if (value > 0) {
                    columns.add(value);
                }
            }
            for (int value : modelColumns) {
                if (value > 0) {
                    columns.add(value);
                }
            }
            for (int value : statusColumns) {
                if (value > 0) {
                    columns.add(value);
                }
            }
            return columns.stream().mapToInt(Integer::intValue).toArray();
        }

        static Layout detect(Sheet sheet) {
            DataFormatter formatter = new DataFormatter();
            int lastRow = sheet.getLastRowNum();
            int scanEnd = Math.min(lastRow, 40);

            // 1) 定位每轮检查的起始行
            List<Integer> roundRows = new ArrayList<>();
            int sequenceColumn = -1;
            int timeAreaColumn = -1;
            int headerRowIndex = -1;
            for (int row = 0; row <= scanEnd; row++) {
                Row sheetRow = sheet.getRow(row);
                if (sheetRow == null) {
                    continue;
                }
                int sequence = -1;
                int timeArea = -1;
                for (int col = 0; col < sheetRow.getLastCellNum(); col++) {
                    String text = compact(text(sheetRow, col, formatter));
                    if (sequence < 0 && (text.contains("顺序") || text.contains("序号"))) {
                        sequence = col;
                    }
                    if (timeArea < 0 && text.contains("时间")
                            && (text.contains("责任") || text.contains("区域"))) {
                        timeArea = col;
                    }
                }
                if (sequence >= 0 && timeArea >= 0) {
                    headerRowIndex = row;
                    sequenceColumn = sequence;
                    timeAreaColumn = timeArea;
                    break;
                }
            }
            if (headerRowIndex >= 0) {
                for (int row = headerRowIndex + 1; row <= lastRow && roundRows.size() < 5; row++) {
                    Row sheetRow = sheet.getRow(row);
                    if (sheetRow == null) {
                        continue;
                    }
                    String sequence = compact(text(sheetRow, sequenceColumn, formatter));
                    String timeArea = compact(text(sheetRow, timeAreaColumn, formatter));
                    if (!sequence.isEmpty() && !timeArea.isEmpty()) {
                        roundRows.add(row + 1);
                    }
                }
            }
            // 回退1：扫描“时间区间”所在行（适配没有顺序列的模板）
            if (roundRows.isEmpty()) {
                for (int row = 0; row <= lastRow && roundRows.size() < 5; row++) {
                    Row sheetRow = sheet.getRow(row);
                    if (sheetRow != null && hasTimeRange(sheetRow, formatter)) {
                        roundRows.add(row + 1);
                    }
                }
            }
            // 回退2：扫描“第一次检查/第一轮检查”等轮次标签
            if (roundRows.isEmpty()) {
                for (int row = 0; row <= lastRow && roundRows.size() < 5; row++) {
                    Row sheetRow = sheet.getRow(row);
                    if (sheetRow == null) {
                        continue;
                    }
                    for (int col = 0; col < sheetRow.getLastCellNum(); col++) {
                        if (ROUND_LABEL.matcher(compact(text(sheetRow, col, formatter))).find()) {
                            roundRows.add(row + 1);
                            break;
                        }
                    }
                }
            }
            if (roundRows.isEmpty()) {
                return legacy();
            }

            int headerEnd = Math.max(0, Math.min(scanEnd, roundRows.get(0) - 2));

            // 2) 表头关键字定位列：车号 / 车型 / 状态 / 检查人 / 日期
            List<Integer> carColumns = new ArrayList<>();
            for (int row = 0; row <= headerEnd; row++) {
                Row sheetRow = sheet.getRow(row);
                if (sheetRow == null) {
                    continue;
                }
                for (int col = 0; col < sheetRow.getLastCellNum(); col++) {
                    String text = compact(text(sheetRow, col, formatter));
                    boolean isCar = text.contains("车号") || text.contains("车身号")
                            || text.contains("VIN");
                    if (isCar && !carColumns.contains(col + 1)) {
                        carColumns.add(col + 1);
                    }
                }
            }
            carColumns.sort(Integer::compareTo);
            if (carColumns.isEmpty()) {
                return legacy();
            }
            List<Integer> modelColumns = new ArrayList<>();
            List<Integer> statusColumns = new ArrayList<>();
            for (int carColumn : carColumns) {
                modelColumns.add(nearestRight(sheet, headerEnd, carColumn, 8,
                        formatter, "车型", "型号"));
                statusColumns.add(nearestRight(sheet, headerEnd, carColumn, 8,
                        formatter, "状态", "结果", "判定"));
            }
            int inspectorColumn = findHeader(sheet, headerEnd, formatter,
                    "检查人", "检查者", "检验员", "检验人", "签名", "操作人");

            int dateRow = -1;
            int dateColumn = -1;
            for (int row = 0; row <= Math.min(headerEnd, 12) && dateRow < 0; row++) {
                Row sheetRow = sheet.getRow(row);
                if (sheetRow == null) {
                    continue;
                }
                for (int col = 0; col < sheetRow.getLastCellNum(); col++) {
                    String raw = text(sheetRow, col, formatter);
                    if (!compact(raw).contains("日期")) {
                        continue;
                    }
                    // “日期”是独立表头且右侧单元格为空时，写到右侧的值单元格
                    String stripped = compact(raw).replace("日期", "").replace("：", "")
                            .replace(":", "");
                    if (stripped.isEmpty()) {
                        dateRow = row + 1;
                        dateColumn = col + 2;
                    } else {
                        dateRow = row + 1;
                        dateColumn = col + 1;
                    }
                    break;
                }
            }

            int[] rounds = new int[5];
            for (int i = 0; i < 5; i++) {
                rounds[i] = i < roundRows.size() ? roundRows.get(i) : -1;
            }
            return new Layout(rounds,
                    toArray(carColumns), toArray(modelColumns), toArray(statusColumns),
                    inspectorColumn, dateRow > 0 ? dateRow : LEGACY_DATE_ROW,
                    dateColumn > 0 ? dateColumn : LEGACY_DATE_COLUMN);
        }

        private static Layout legacy() {
            return new Layout(LEGACY_ROUND_START_ROWS.clone(),
                    LEGACY_CAR_COLUMNS.clone(), LEGACY_MODEL_COLUMNS.clone(),
                    LEGACY_STATUS_COLUMNS.clone(), LEGACY_INSPECTOR_COLUMN,
                    LEGACY_DATE_ROW, LEGACY_DATE_COLUMN);
        }

        private static boolean hasTimeRange(Row row, DataFormatter formatter) {
            for (int col = 0; col < row.getLastCellNum(); col++) {
                if (TIME_RANGE.matcher(compact(text(row, col, formatter))).find()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Looks right of {@code column} for a header cell containing any of the
         * keywords, returning the nearest hit so 车型/状态 stay paired with their
         * own 车号 column.
         */
        private static int nearestRight(Sheet sheet, int headerEnd, int column, int range,
                                        DataFormatter formatter, String... keywords) {
            for (int offset = 1; offset <= range; offset++) {
                int col = column + offset;
                for (int row = 0; row <= headerEnd; row++) {
                    Row sheetRow = sheet.getRow(row);
                    if (sheetRow == null || col - 1 >= sheetRow.getLastCellNum()) {
                        continue;
                    }
                    String text = compact(text(sheetRow, col - 1, formatter));
                    for (String keyword : keywords) {
                        if (text.contains(keyword)) {
                            return col;
                        }
                    }
                }
            }
            return -1;
        }

        private static int findHeader(Sheet sheet, int headerEnd,
                                      DataFormatter formatter, String... keywords) {
            for (int row = 0; row <= headerEnd; row++) {
                Row sheetRow = sheet.getRow(row);
                if (sheetRow == null) {
                    continue;
                }
                for (int col = 0; col < sheetRow.getLastCellNum(); col++) {
                    String text = compact(text(sheetRow, col, formatter));
                    for (String keyword : keywords) {
                        if (text.contains(keyword)) {
                            return col + 1;
                        }
                    }
                }
            }
            return -1;
        }

        private static String text(Row row, int column, DataFormatter formatter) {
            if (column < 0) {
                return "";
            }
            Cell cell = row.getCell(column);
            return cell == null ? "" : formatter.formatCellValue(cell);
        }

        private static String normalize(String value) {
            if (value == null) {
                return "";
            }
            return value.replace('\n', ' ').replace('\r', ' ').replace('\u00A0', ' ')
                    .replaceAll("\\s+", " ").trim();
        }

        /** 去掉全部空白并按全角冒号归一，避免“车 号”“时间/责任 区域”等写法漏匹配 */
        private static String compact(String value) {
            if (value == null) {
                return "";
            }
            return value.replace('\n', ' ').replace('\r', ' ').replace('\u00A0', ' ')
                    .replaceAll("\\s+", "")
                    .replace('：', ':')
                    .trim();
        }

        private static int[] toArray(List<Integer> values) {
            int[] array = new int[values.size()];
            for (int i = 0; i < values.size(); i++) {
                array[i] = values.get(i);
            }
            return array;
        }
    }
}

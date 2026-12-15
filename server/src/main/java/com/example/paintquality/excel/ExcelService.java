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
                Sheet sheet = workbook.getSheet(TemplateService.SHEET_NAME);
                if (sheet == null) {
                    sheet = workbook.getNumberOfSheets() > 0 ? workbook.getSheetAt(0) : null;
                }
                if (sheet == null) {
                    throw ApiException.badRequest("当前模板缺少5X5X5工作表");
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
            int headerScanEnd = Math.min(lastRow, 25);
            int sequenceColumn = -1;
            int timeAreaColumn = -1;
            int topHeaderRow = -1;
            int subHeaderRow = -1;
            for (int row = 0; row <= headerScanEnd; row++) {
                Row sheetRow = sheet.getRow(row);
                if (sheetRow == null) {
                    continue;
                }
                int lastCell = sheetRow.getLastCellNum();
                int sequence = -1;
                int timeArea = -1;
                boolean hasCar = false;
                for (int col = 0; col < lastCell; col++) {
                    String text = normalize(text(sheetRow, col, formatter));
                    if (sequence < 0 && text.contains("顺序")) {
                        sequence = col;
                    }
                    if (timeArea < 0 && text.contains("时间") && text.contains("责任")) {
                        timeArea = col;
                    }
                    if (!hasCar && text.contains("车号")) {
                        hasCar = true;
                    }
                }
                if (topHeaderRow < 0 && sequence >= 0 && timeArea >= 0) {
                    topHeaderRow = row;
                    sequenceColumn = sequence;
                    timeAreaColumn = timeArea;
                }
                if (subHeaderRow < 0 && hasCar) {
                    subHeaderRow = row;
                }
            }

            List<Integer> carColumns = new ArrayList<>();
            List<Integer> modelColumns = new ArrayList<>();
            List<Integer> statusColumns = new ArrayList<>();
            int inspectorColumn = -1;
            int dateRow = -1;
            int dateColumn = -1;
            if (subHeaderRow >= 0) {
                Row header = sheet.getRow(subHeaderRow);
                int lastCell = header == null ? 0 : header.getLastCellNum();
                for (int col = 0; col < lastCell; col++) {
                    String text = normalize(text(header, col, formatter));
                    if (text.contains("车号") && !carColumns.contains(col + 1)) {
                        carColumns.add(col + 1);
                    }
                }
                for (int carIndex = 0; carIndex < carColumns.size(); carIndex++) {
                    int carCol = carColumns.get(carIndex);
                    int model = nearestHeader(sheet, topHeaderRow, subHeaderRow,
                            carCol, "车型", 5, formatter);
                    int status = nearestHeader(sheet, topHeaderRow, subHeaderRow,
                            carCol, null, 5, formatter);
                    modelColumns.add(model);
                    statusColumns.add(status);
                }
                inspectorColumn = findHeader(sheet, topHeaderRow, subHeaderRow,
                        "检查者", "检查人", "检验员", "签名");
            }
            for (int row = 0; row <= headerScanEnd && dateRow < 0; row++) {
                Row sheetRow = sheet.getRow(row);
                if (sheetRow == null) {
                    continue;
                }
                for (int col = 0; col < sheetRow.getLastCellNum(); col++) {
                    String text = normalize(text(sheetRow, col, formatter));
                    if (text.contains("日期")) {
                        dateRow = row + 1;
                        dateColumn = col + 1;
                        break;
                    }
                }
            }

            List<Integer> roundRows = new ArrayList<>();
            if (topHeaderRow >= 0 && sequenceColumn >= 0 && timeAreaColumn >= 0) {
                for (int row = topHeaderRow + 1; row <= lastRow && roundRows.size() < 5; row++) {
                    Row sheetRow = sheet.getRow(row);
                    if (sheetRow == null) {
                        continue;
                    }
                    String sequence = normalize(text(sheetRow, sequenceColumn, formatter));
                    String timeArea = normalize(text(sheetRow, timeAreaColumn, formatter));
                    if (!sequence.isEmpty() && !timeArea.isEmpty()) {
                        roundRows.add(row + 1);
                    }
                }
            }

            boolean usable = !carColumns.isEmpty() && !roundRows.isEmpty();
            if (!usable) {
                return legacy();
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

        private static int nearestHeader(Sheet sheet, int topHeaderRow, int subHeaderRow,
                                         int carColumn, String keyword, int range,
                                         DataFormatter formatter) {
            int carCol = carColumn - 1;
            for (int col = carCol + 1; col <= carCol + range; col++) {
                for (int row = Math.max(0, topHeaderRow); row <= subHeaderRow + 1; row++) {
                    Row sheetRow = sheet.getRow(row);
                    if (sheetRow == null || col >= sheetRow.getLastCellNum()) {
                        continue;
                    }
                    String text = normalize(text(sheetRow, col, formatter));
                    boolean match;
                    if (keyword == null) {
                        match = text.contains("状态") || text.contains("结果")
                                || text.contains("检查结果");
                    } else {
                        match = text.contains(keyword);
                    }
                    if (match) {
                        return col + 1;
                    }
                }
            }
            return -1;
        }

        private static int findHeader(Sheet sheet, int topHeaderRow, int subHeaderRow,
                                      String... keywords) {
            int best = -1;
            for (int row = Math.max(0, topHeaderRow); row <= subHeaderRow + 1; row++) {
                Row sheetRow = sheet.getRow(row);
                if (sheetRow == null) {
                    continue;
                }
                for (int col = 0; col < sheetRow.getLastCellNum(); col++) {
                    String text = normalize(text(sheetRow, col, new DataFormatter()));
                    for (String keyword : keywords) {
                        if (text.contains(keyword)) {
                            if (best < 0) {
                                best = col + 1;
                            }
                            break;
                        }
                    }
                }
            }
            return best;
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

        private static int[] toArray(List<Integer> values) {
            int[] array = new int[values.size()];
            for (int i = 0; i < values.size(); i++) {
                array[i] = values.get(i);
            }
            return array;
        }
    }
}

package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.Tarification;
import com.karyakina.schedule.dto.ImportReportDto;
import com.karyakina.schedule.dto.ImportRowErrorDto;
import com.karyakina.schedule.repository.TarificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.ss.usermodel.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class TarificationImportService {

    private final ImportPersistenceService persistenceService;
    private final TarificationRepository tarificationRepository;
    private final ScheduleWriteLock writeLock;

    private static final int GROUP_BLOCK_WIDTH = 4;
    private static final Pattern LEADING_NUMBER = Pattern.compile("(\\d+)");

    public static class TarificationRow {
        public String teacherName;
        public String disciplineName;
        public String groupName;
        public String specialty;
        public Integer course;
        public Integer studentCount;
        public Integer hours1;
        public Integer hours2;
        public String control1;
        public String control2;
    }

    public static class ParseResult {
        public List<TarificationRow> rows = new ArrayList<>();
        public List<ImportRowErrorDto> warnings = new ArrayList<>();
        public String sheetName;
        public String fatalError;
    }

    @Transactional
    public ImportReportDto importFile(MultipartFile file, Integer academicYear, String tarificationName,
                                      String importedBy) {
        return importFile(file, academicYear, tarificationName, importedBy, null, null);
    }

    public record Comparison(List<ImportPersistenceService.TariffImpact> rows, String version) {}

    private Comparison comparison(MultipartFile file, Long target, ImportPersistenceService.TariffPlan plan) {
        try {
            var hash = java.security.MessageDigest.getInstance("SHA-256");
            hash.update(file.getBytes());
            hash.update((target + "|" + plan.impacts()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return new Comparison(plan.impacts(), java.util.HexFormat.of().formatHex(hash.digest()));
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException("Не удалось проверить файл", e);
        }
    }

    @Transactional(readOnly = true)
    public Comparison previewUpdate(MultipartFile file, int year, Long target) {
        var parsed = parse(file);
        if (parsed.fatalError != null || parsed.rows.isEmpty()) {
            throw new IllegalArgumentException(parsed.fatalError == null ? "В файле нет строк с часами" : parsed.fatalError);
        }
        var tariff = tarificationRepository.findById(target).filter(t -> t.getAcademicYear() == year)
                .orElseThrow(() -> new IllegalArgumentException("Тарификация не найдена в выбранном году"));
        return comparison(file, target, persistenceService.planTarification(parsed.rows, tariff));
    }

    @Transactional
    public ImportReportDto importFile(MultipartFile file, Integer academicYear, String tarificationName,
                                      String importedBy, Long target, String version) {
        ParseResult parsed = parse(file);
        log.info("Импорт тарификации: файл {}, год {}, лист «{}», строк {}, предупреждений {}{}",
                file.getOriginalFilename(), academicYear, parsed.sheetName, parsed.rows.size(), parsed.warnings.size(),
                parsed.fatalError != null ? ", ОШИБКА: " + parsed.fatalError : "");
        parsed.warnings.stream().limit(20).forEach(w -> log.info("Импорт тарификации: строка {} — {}",
                w.getRowNumber(), w.getMessage()));
        if (parsed.rows.isEmpty() && parsed.fatalError == null) {
            parsed.fatalError = "В тарификации нет распознанных строк с часами.";
        }
        if (parsed.fatalError != null) {
            return ImportReportDto.builder()
                    .success(false)
                    .applied(false)
                    .totalRows(0)
                    .processedRows(0)
                    .errorRows(0)
                    .errors(List.of(ImportRowErrorDto.builder().rowNumber(0).message(parsed.fatalError).build()))
                    .summary(parsed.fatalError)
                    .build();
        }

        String originalFileName = file.getOriginalFilename();
        String name = tarificationName != null && !tarificationName.isBlank()
                ? tarificationName.trim()
                : (originalFileName != null ? originalFileName : "Тарификация " + academicYear);
        writeLock.holdUntilCommit();
        Tarification tarification = target == null ? Tarification.builder().name(name).academicYear(academicYear)
                .sourceFileName(originalFileName).importedBy(importedBy).build()
                : tarificationRepository.lockById(target).filter(t -> t.getAcademicYear().equals(academicYear))
                        .orElseThrow(() -> new IllegalArgumentException("Тарификация не найдена в выбранном году"));
        var plan = persistenceService.planTarification(parsed.rows, tarification);
        if (target != null && !comparison(file, target, plan).version().equals(version)) {
            throw new IllegalStateException("Данные изменились. Повторите сравнение перед обновлением");
        }
        tarification.setImportedBy(importedBy);
        tarification = tarificationRepository.save(tarification);
        ImportPersistenceService.ImportResult result = persistenceService.applyTarificationRows(parsed.rows, tarification, plan);
        for (String kept : result.vacancyKeptWithTeacher) {
            parsed.warnings.add(ImportRowErrorDto.builder()
                    .rowNumber(0)
                    .message("В файле это вакансия, но в расписании пары уже ведёт преподаватель: " + kept
                            + ". Нагрузка оставлена за этим преподавателем вместе с парами и вычитанными часами. Если ведёт другой "
                            + "преподаватель, поменяйте в «Управлении расписанием» → «Изменить».")
                    .rawData(kept)
                    .build());
        }
        for (String stale : result.zeroedButScheduled) {
            parsed.warnings.add(ImportRowErrorDto.builder()
                    .rowNumber(0)
                    .message("Нагрузки больше нет в файле, но по ней уже есть пары или вычитанные часы: " + stale
                            + ". Часы обнулены, пары в расписании остались — снимите их или переназначьте.")
                    .rawData(stale)
                    .build());
        }

        log.info("Импорт тарификации «{}» (id {}): {} — создано нагрузок {}, обновлено {}, убрано {}, "
                        + "новых преподавателей {}, групп {}, дисциплин {}", tarification.getName(), tarification.getId(),
                target == null ? "новая версия" : "обновление", result.createdLoads, result.updatedLoads, result.removedLoads,
                result.createdTeachers, result.createdGroups, result.createdDisciplines);
        String summary = String.format(Locale.ROOT,
                (target == null ? "Создана тарификация «%s». " : "Обновлена тарификация «%s». ")
                        + "Обработано записей: %d. Создано: преподавателей — %d, дисциплин — %d, "
                        + "групп — %d, нагрузок — %d, обновлено нагрузок — %d, убрано отсутствующих в файле — %d.%s",
                tarification.getName(), parsed.rows.size(), result.createdTeachers, result.createdDisciplines,
                result.createdGroups, result.createdLoads, result.updatedLoads, result.removedLoads,
                parsed.warnings.isEmpty() ? "" : " Предупреждений: " + parsed.warnings.size() + ".");

        return ImportReportDto.builder()
                .success(true)
                .applied(true)
                .totalRows(parsed.rows.size())
                .processedRows(result.processedLoads)
                .errorRows(0)
                .createdTeachers(result.createdTeachers)
                .createdDisciplines(result.createdDisciplines)
                .createdGroups(result.createdGroups)
                .createdLoads(result.createdLoads)
                .updatedLoads(result.updatedLoads)
                .tarificationId(tarification.getId())
                .tarificationName(tarification.getName())
                .errors(List.of())
                .splitNotices(parsed.warnings)
                .detectedColumns(List.of("Преподаватель", "Предмет", "Группы (по блокам колонок)", "Семестр I/II"))
                .summary(summary)
                .build();
    }

    public ParseResult parse(MultipartFile file) {
        ParseResult result = new ParseResult();
        try (InputStream is = file.getInputStream();
             Workbook workbook = WorkbookFactory.create(is)) {

            Sheet sheet = findTarificationSheet(workbook);
            if (sheet == null) {
                result.fatalError = "Не найден лист с таблицей тарификации "
                        + "(должна быть колонка \"Преподаватель\" и рядом \"Предмет\").";
                return result;
            }
            result.sheetName = sheet.getSheetName();
            parseSheet(sheet, result);
        } catch (Exception e) {
            log.error("Ошибка разбора файла тарификации", e);
            result.fatalError = "Не удалось прочитать файл: " + e.getMessage();
        }
        return result;
    }

    private Sheet findTarificationSheet(Workbook workbook) {
        for (int s = 0; s < workbook.getNumberOfSheets(); s++) {
            Sheet sheet = workbook.getSheetAt(s);
            if (findHeaderRow(sheet) >= 0) {
                return sheet;
            }
        }
        return null;
    }

    private int findHeaderRow(Sheet sheet) {
        DataFormatter formatter = new DataFormatter();
        int maxRow = Math.min(sheet.getLastRowNum(), 10);
        for (int r = 0; r <= maxRow; r++) {
            Row row = sheet.getRow(r);
            if (row == null) continue;
            for (int c = 0; c < Math.min(row.getLastCellNum(), 6); c++) {
                Cell cell = row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
                if (cell == null) continue;
                String text = normalize(formatter.formatCellValue(cell));
                if (text.contains("преподаватель")) {
                    return r;
                }
            }
        }
        return -1;
    }

    private void parseSheet(Sheet sheet, ParseResult result) {
        DataFormatter formatter = new DataFormatter();
        formatter.setUseCachedValuesForFormulaCells(true);
        FormulaEvaluator evaluator = sheet.getWorkbook().getCreationHelper().createFormulaEvaluator();
        int headerRow = findHeaderRow(sheet);
        if (headerRow < 0) {
            result.fatalError = "Не найдена строка заголовков.";
            return;
        }

        int lastCol = 0;
        for (Row row : sheet) if (row != null) lastCol = Math.max(lastCol, row.getLastCellNum());

        List<String> headerCells = readRowAsText(sheet, headerRow, lastCol, formatter, evaluator);

        int teacherCol = indexOfContaining(headerCells, "преподаватель");
        int disciplineCol = indexOfContaining(headerCells, "предмет");
        if (disciplineCol < 0) disciplineCol = indexOfContaining(headerCells, "дисциплин");
        int markerCol = -1;
        for (int c = disciplineCol + 1; c < Math.min(disciplineCol + 3, headerCells.size()); c++) {
            if (normalize(headerCells.get(c)).contains("час")) { markerCol = c; break; }
        }
        int totalPerSubjectCol = indexOfContaining(headerCells, "всего по предмету");
        int teacherTotalCol = -1;
        for (int c = totalPerSubjectCol + 1; totalPerSubjectCol >= 0 && c < headerCells.size(); c++) {
            if (normalize(headerCells.get(c)).startsWith("итого")) { teacherTotalCol = c; break; }
        }

        if (teacherCol < 0 || disciplineCol < 0 || markerCol < 0 || totalPerSubjectCol < 0) {
            result.fatalError = "Не удалось распознать структуру заголовков листа \"" + sheet.getSheetName()
                    + "\" (ожидались колонки \"Преподаватель\", \"Предмет\", \"Часы\" и \"Всего по предмету\").";
            return;
        }

        int groupNameRowIdx = headerRow + 1;
        int courseRowIdx = headerRow + 2;
        int studentsRowIdx = headerRow + 3;
        int dataStartRow = headerRow + 5;

        List<String> groupNameRow = readRowAsText(sheet, groupNameRowIdx, lastCol, formatter, evaluator);
        List<String> courseRow = readRowAsText(sheet, courseRowIdx, lastCol, formatter, evaluator);
        List<String> studentsRow = readRowAsText(sheet, studentsRowIdx, lastCol, formatter, evaluator);

        int groupsStartCol = -1;
        for (int c = markerCol + 1; c < totalPerSubjectCol; c++) {
            if (!groupNameRow.get(c).isBlank()) { groupsStartCol = c; break; }
        }
        if (groupsStartCol < 0) {
            result.fatalError = "Не найдены колонки учебных групп на листе \"" + sheet.getSheetName() + "\".";
            return;
        }

        List<GroupBlock> blocks = new ArrayList<>();
        int col = groupsStartCol;
        while (col < totalPerSubjectCol) {
            String label = groupNameRow.get(col).trim();
            if (label.isEmpty()) { col++; continue; }
            int blockEnd = col + 1;
            while (blockEnd < totalPerSubjectCol && groupNameRow.get(blockEnd).isBlank()) blockEnd++;

            GroupBlock block = new GroupBlock();
            block.startCol = col;
            block.label = label;
            block.course = parseLeadingInt(courseRow.get(col));
            block.studentCount = parseNumber(studentsRow.get(col));
            blocks.add(block);
            col = blockEnd;
        }

        TeacherBlock current = null;
        List<TeacherBlock> teacherBlocks = new ArrayList<>();
        int lastRow = sheet.getLastRowNum();
        for (int r = dataStartRow; r <= lastRow; r++) {
            List<String> rowCells = readRowAsText(sheet, r, lastCol, formatter, evaluator);
            if (rowCells.stream().allMatch(String::isBlank)) continue;

            String teacherCell = rowCells.get(teacherCol).trim();
            String teacherNorm = normalize(teacherCell);
            if (teacherNorm.startsWith("итог") || teacherNorm.startsWith("всего")) break;

            String discipline = rowCells.get(disciplineCol).trim();
            Integer blockTotal = teacherTotalCol >= 0 ? parseNumber(rowCells.get(teacherTotalCol)) : null;
            if (!teacherCell.isEmpty()) {
                current = new TeacherBlock(r + 1, teacherCell, blockTotal);
                teacherBlocks.add(current);
            } else if (blockTotal != null && !discipline.isEmpty()) {
                // своё итого без фамилии значит начался блок вакансии
                current = new TeacherBlock(r + 1, null, blockTotal);
                teacherBlocks.add(current);
            }

            String marker = normalize(rowCells.get(markerCol));
            if (!marker.isEmpty() && !marker.equals("ч")) continue;
            if (discipline.isEmpty()) continue;
            if (current == null) {
                result.warnings.add(ImportRowErrorDto.builder()
                        .rowNumber(r + 1)
                        .message("Строка с дисциплиной \"" + discipline + "\" без преподавателя — пропущена")
                        .rawData(discipline)
                        .build());
                continue;
            }

            for (GroupBlock block : blocks) {
                Integer hours1 = parseNumber(rowCells.get(block.startCol));
                String control1 = emptyToNull(rowCells.get(block.startCol + 1));
                Integer hours2 = parseNumber(rowCells.get(block.startCol + 2));
                String control2 = emptyToNull(rowCells.get(block.startCol + 3));

                if ((!rowCells.get(block.startCol).isBlank() && hours1 == null)
                        || (!rowCells.get(block.startCol + 2).isBlank() && hours2 == null)
                        || nz(hours1) < 0 || nz(hours2) < 0) {
                    result.fatalError = "Некорректные часы в строке " + (r + 1) + ", группа " + block.label;
                    return;
                }
                if (nz(hours1) == 0 && nz(hours2) == 0) continue;

                TarificationRow tr = new TarificationRow();
                tr.teacherName = current.teacher;
                tr.disciplineName = discipline;
                tr.groupName = block.label;
                tr.specialty = stripGroupNumberPrefix(block.label);
                tr.course = block.course;
                tr.studentCount = block.studentCount;
                tr.hours1 = hours1;
                tr.hours2 = hours2;
                tr.control1 = control1;
                tr.control2 = control2;
                result.rows.add(tr);
                current.parsedHours += nz(hours1) + nz(hours2);
                current.disciplines.add(discipline);
            }
        }

        for (TeacherBlock b : teacherBlocks) {
            if (b.teacher == null && b.parsedHours > 0) {
                result.warnings.add(ImportRowErrorDto.builder()
                        .rowNumber(b.firstRow)
                        .message("Блок без преподавателя (в тарификационном списке это вакансия), " + b.parsedHours
                                + " ч. Загружен как нагрузка без преподавателя — назначить можно при автосоставлении "
                                + "или в «Управлении расписанием».")
                        .rawData(String.join(", ", b.disciplines))
                        .build());
            }
            if (b.fileTotal != null && b.fileTotal != b.parsedHours) {
                result.warnings.add(ImportRowErrorDto.builder()
                        .rowNumber(b.firstRow)
                        .message("У «" + (b.teacher == null ? "вакансии" : b.teacher) + "» в столбце «Итого» "
                                + b.fileTotal + " ч, а по строкам набралось " + b.parsedHours
                                + " ч — проверьте строки этого блока в файле.")
                        .rawData(b.teacher == null ? "" : b.teacher)
                        .build());
            }
        }
    }

    private static class GroupBlock {
        int startCol;
        String label;
        Integer course;
        Integer studentCount;
    }

    private static class TeacherBlock {
        final int firstRow;
        final String teacher;
        final Integer fileTotal;
        int parsedHours;
        final java.util.Set<String> disciplines = new java.util.LinkedHashSet<>();

        TeacherBlock(int firstRow, String teacher, Integer fileTotal) {
            this.firstRow = firstRow;
            this.teacher = teacher;
            this.fileTotal = fileTotal;
        }
    }

    private List<String> readRowAsText(Sheet sheet, int rowIdx, int lastCol, DataFormatter formatter,
                                       FormulaEvaluator evaluator) {
        List<String> cells = new ArrayList<>();
        Row row = sheet.getRow(rowIdx);
        for (int c = 0; c < lastCol; c++) {
            if (row == null) { cells.add(""); continue; }
            Cell cell = row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
            cells.add(cell == null ? "" : cellText(cell, formatter, evaluator));
        }
        return cells;
    }

    // в ячейках бывают формулы вроде =34+36 их надо считать а не читать текстом
    private String cellText(Cell cell, DataFormatter formatter, FormulaEvaluator evaluator) {
        if (cell.getCellType() == CellType.FORMULA) {
            try {
                return formatter.formatCellValue(cell, evaluator).trim();
            } catch (RuntimeException e) {
                return formatter.formatCellValue(cell).trim();
            }
        }
        return formatter.formatCellValue(cell).trim();
    }

    private int indexOfContaining(List<String> cells, String needleLower) {
        for (int i = 0; i < cells.size(); i++) {
            if (normalize(cells.get(i)).contains(needleLower)) return i;
        }
        return -1;
    }

    private String normalize(String s) {
        return s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    private String emptyToNull(String s) {
        return (s == null || s.isBlank()) ? null : s.trim();
    }

    private Integer parseNumber(String s) {
        if (s == null || s.isBlank()) return null;
        String cleaned = s.trim().replace(',', '.').replace(" ", "");
        if (cleaned.equals("-") || cleaned.equals("—") || cleaned.equals("–")) return 0;
        try {
            double number = Double.parseDouble(cleaned);
            if (!Double.isFinite(number) || number < 0 || number > Integer.MAX_VALUE) return null;
            return (int) Math.round(number);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private Integer parseLeadingInt(String s) {
        if (s == null) return null;
        Matcher m = LEADING_NUMBER.matcher(s);
        return m.find() ? Integer.parseInt(m.group(1)) : null;
    }

    private int nz(Integer v) {
        return v == null ? 0 : v;
    }

    private String stripGroupNumberPrefix(String label) {
        return label.replaceFirst("^№\\s*\\d+\\s*", "").trim();
    }
}
